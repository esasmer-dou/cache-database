package com.reactor.cachedb.redis;

import com.reactor.cachedb.core.cache.CachePolicy;
import com.reactor.cachedb.core.config.RedisFunctionsConfig;
import com.reactor.cachedb.core.config.RedisGuardrailConfig;
import com.reactor.cachedb.core.config.WriteBehindConfig;
import com.reactor.cachedb.core.model.OptimisticWriteConflictException;
import com.reactor.cachedb.core.model.WriteOperation;

import redis.clients.jedis.AbstractPipeline;
import redis.clients.jedis.JedisPooled;
import redis.clients.jedis.Response;

import java.util.ArrayList;
import java.util.List;

public final class RedisFunctionExecutor {

    private final RedisClientOperations jedis;
    private final RedisFunctionsConfig config;
    private final RedisGuardrailConfig guardrailConfig;
    private final WriteBehindConfig writeBehindConfig;
    private final RedisFunctionArgsMapper argsMapper;
    private final byte[] upsertFunctionNameBytes;
    private final String upsertBatchFunctionName;
    private final byte[] upsertBatchFunctionNameBytes;
    private final java.util.concurrent.locks.ReentrantLock reloadLock =
            new java.util.concurrent.locks.ReentrantLock();
    private volatile long reloadEpoch;
    private volatile RedisKeyStrategy protectedRuntimeKeys;

    /** Bind the actual runtime strategy once; equal prefixes are not interchangeable capabilities. */
    public synchronized RedisFunctionExecutor withProtectedRuntime(RedisKeyStrategy keys) {
        java.util.Objects.requireNonNull(keys);
        if (protectedRuntimeKeys != null && protectedRuntimeKeys != keys)
            throw new com.reactor.cachedb.core.protection.ProtectionException(
                    com.reactor.cachedb.core.protection.ProtectionException.Code.UNWIRED_PROTOCOL);
        protectedRuntimeKeys = keys;
        return this;
    }

    private boolean missingFunction(redis.clients.jedis.exceptions.JedisDataException failure) {
        String message = failure.getMessage();
        return message != null
                && (message.toLowerCase(java.util.Locale.ROOT).contains("function not found")
                        || message.startsWith("NOSCRIPT"));
    }

    private void reload(long epoch) {
        reloadLock.lock();
        try {
            if (epoch == reloadEpoch) {
                new RedisFunctionLoader(jedis, config, new RedisFunctionLibrarySource())
                        .reloadMissingLibrary();
                reloadEpoch++;
            }
        } finally {
            reloadLock.unlock();
        }
    }

    private Object send(String name, List<String> keys, List<String> args) {
        try { return jedis.fcall(name, keys, args); }
        catch (RuntimeException failure) { RedisTenantProducer.transportFailure(failure); throw failure; }
    }

    private static void checkTenantDataException(redis.clients.jedis.exceptions.JedisDataException failure, String context) {
        String msg = failure.getMessage();
        if (msg == null) return;
        if (msg.contains("CDB_TENANT_OWNER_MIGRATION_REQUIRED")) {
            throw new com.reactor.cachedb.core.protection.ProtectionException(
                    com.reactor.cachedb.core.protection.ProtectionException.Code.MIGRATION_REQUIRED);
        }
        if (msg.contains("CacheDB tenant access denied")) {
            throw new com.reactor.cachedb.core.exception.CacheTenantAccessDeniedException(context);
        }
    }

    private Object call(String name, List<String> keys, List<String> args) {
        long epoch = reloadEpoch;
        try {
            return send(name, keys, args);
        } catch (redis.clients.jedis.exceptions.JedisDataException failure) {
            checkTenantDataException(failure, "atomic write");
            if (!missingFunction(failure) || !config.autoLoadLibrary()) throw failure;
            reload(epoch);
            return send(name, keys, args);
        }
    }

    private Object sendBinary(byte[] name, List<byte[]> keys, List<byte[]> args) {
        try { return jedis.fcallBytes(name, keys, args); }
        catch (RuntimeException failure) { RedisTenantProducer.transportFailure(failure); throw failure; }
    }

    private Object callBinary(byte[] name, List<byte[]> keys, List<byte[]> args) {
        long epoch = reloadEpoch;
        try {
            return sendBinary(name, keys, args);
        } catch (redis.clients.jedis.exceptions.JedisDataException failure) {
            if (failure.getMessage() != null && failure.getMessage().contains("CacheDB tenant access denied"))
                throw new com.reactor.cachedb.core.exception.CacheTenantAccessDeniedException("atomic write");
            if (!missingFunction(failure) || !config.autoLoadLibrary()) throw failure;
            reload(epoch);
            return sendBinary(name, keys, args);
        }
    }

    public RedisFunctionExecutor(
            JedisPooled jedis,
            RedisFunctionsConfig config,
            RedisGuardrailConfig guardrailConfig,
            RedisFunctionArgsMapper argsMapper) {
        this(JedisPooledOperations.of(jedis), config, guardrailConfig, argsMapper);
    }

    public RedisFunctionExecutor(
            RedisClientOperations jedis,
            RedisFunctionsConfig config,
            RedisGuardrailConfig guardrailConfig,
            RedisFunctionArgsMapper argsMapper) {
        this(jedis, config, guardrailConfig, WriteBehindConfig.defaults(), argsMapper);
    }

    public RedisFunctionExecutor(
            JedisPooled jedis,
            RedisFunctionsConfig config,
            RedisGuardrailConfig guardrailConfig,
            WriteBehindConfig writeBehindConfig,
            RedisFunctionArgsMapper argsMapper) {
        this(
                JedisPooledOperations.of(jedis),
                config,
                guardrailConfig,
                writeBehindConfig,
                argsMapper);
    }

    public RedisFunctionExecutor(
            RedisClientOperations jedis,
            RedisFunctionsConfig config,
            RedisGuardrailConfig guardrailConfig,
            WriteBehindConfig writeBehindConfig,
            RedisFunctionArgsMapper argsMapper) {
        this.jedis = jedis;
        this.config = config;
        this.guardrailConfig = guardrailConfig;
        this.writeBehindConfig = writeBehindConfig;
        this.argsMapper = argsMapper;
        this.upsertFunctionNameBytes = config == null || config.upsertFunctionName() == null
                ? null
                : RedisBinaryKeyPrefixes.encodeAsciiOrUtf8(config.upsertFunctionName());
        this.upsertBatchFunctionName = config == null || config.upsertFunctionName() == null
                ? null
                : config.upsertFunctionName() + "_batch";
        this.upsertBatchFunctionNameBytes = upsertBatchFunctionName == null
                ? null
                : RedisBinaryKeyPrefixes.encodeAsciiOrUtf8(upsertBatchFunctionName);
    }

    boolean supportsBatchUpsert() {
        return enabled()
                && upsertBatchFunctionName != null
                && jedis.supportsBatchUpsertPipeline()
                && "/functions/cachedb-functions.lua".equals(config.templateResourcePath())
                && (config.sourceOverride() == null || config.sourceOverride().isBlank());
    }

    record HotSetFusion(
            String hotSetKey,
            byte[] hotSetKeyBytes,
            long nowMillis,
            int hotEntityLimit,
            boolean lruEvict) {}

    private static final byte[] HOTSET_MARKER_BYTES =
            "cachedb:hotset:v1".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    private static final byte[] ZERO_BYTE = new byte[] {'0'};
    private static final byte[] ONE_BYTE = new byte[] {'1'};
    private static final String BATCH_EVICT_SENTINEL = "__CDB_HOT_EVICT__";

    boolean supportsInLuaHotSet() {
        return enabled()
                && "/functions/cachedb-functions.lua".equals(config.templateResourcePath())
                && (config.sourceOverride() == null || config.sourceOverride().isBlank());
    }

    record SingleUpsertWithMeta(
            long version,
            java.util.Map<String, String> priorMeta,
            boolean metaLoaded,
            boolean hotSetApplied,
            List<String> hotSetEvicted,
            List<java.util.Map<String, String>> extraPriorMetas,
            boolean extraMetaLoaded) {
        SingleUpsertWithMeta(long version, java.util.Map<String, String> priorMeta, boolean metaLoaded) {
            this(version, priorMeta, metaLoaded, false, List.of(), List.of(), false);
        }
        SingleUpsertWithMeta(
                long version,
                java.util.Map<String, String> priorMeta,
                boolean metaLoaded,
                boolean hotSetApplied,
                List<String> hotSetEvicted) {
            this(version, priorMeta, metaLoaded, hotSetApplied, hotSetEvicted, List.of(), false);
        }
    }

    record SingleDeleteWithPrefetch(long version, String rawOwner, java.util.Map<String, String> priorMeta, boolean prefetched) {}

    record BatchUpsertWithMeta(
            List<Long> versions,
            List<java.util.Map<String, String>> priorMetas,
            boolean metaLoaded,
            boolean hotSetApplied,
            List<String> hotSetEvicted,
            List<java.util.Map<String, String>> extraPriorMetas,
            boolean extraMetaLoaded) {
        BatchUpsertWithMeta(List<Long> versions, List<java.util.Map<String, String>> priorMetas, boolean metaLoaded) {
            this(versions, priorMetas, metaLoaded, false, List.of(), List.of(), false);
        }
        BatchUpsertWithMeta(
                List<Long> versions,
                List<java.util.Map<String, String>> priorMetas,
                boolean metaLoaded,
                boolean hotSetApplied,
                List<String> hotSetEvicted) {
            this(versions, priorMetas, metaLoaded, hotSetApplied, hotSetEvicted, List.of(), false);
        }
    }

    private record ParsedSingleUpsert(long version, List<String> evicted) {}

    private record ParsedBatchUpsert(List<Long> versions, List<String> evicted) {}

    private static String decodeReplyString(Object value) {
        if (value instanceof byte[] b) {
            return new String(b, java.nio.charset.StandardCharsets.UTF_8);
        }
        return String.valueOf(value);
    }

    private ParsedSingleUpsert parseSingleUpsertResult(Object raw) {
        if (raw instanceof List<?> pair && pair.size() == 2) {
            long version = toLong(pair.get(0));
            Object evObj = pair.get(1);
            List<String> evicted = List.of();
            if (evObj instanceof List<?> evList && !evList.isEmpty()) {
                ArrayList<String> ids = new ArrayList<>(evList.size());
                for (int i = 0; i < evList.size(); i++) {
                    ids.add(decodeReplyString(evList.get(i)));
                }
                evicted = ids;
            }
            return new ParsedSingleUpsert(version, evicted);
        }
        return new ParsedSingleUpsert(toLong(raw), List.of());
    }

    private ParsedBatchUpsert parseBatchUpsertResult(Object raw, int expectedSize) {
        if (raw instanceof List<?> wrapper
                && wrapper.size() == 3
                && !(wrapper.get(0) instanceof Number)
                && BATCH_EVICT_SENTINEL.equals(decodeReplyString(wrapper.get(0)))) {
            List<Long> versions = parseBatchVersions(wrapper.get(1), expectedSize);
            Object evObj = wrapper.get(2);
            List<String> evicted = List.of();
            if (evObj instanceof List<?> evList && !evList.isEmpty()) {
                ArrayList<String> ids = new ArrayList<>(evList.size());
                for (int i = 0; i < evList.size(); i++) {
                    ids.add(decodeReplyString(evList.get(i)));
                }
                evicted = ids;
            }
            return new ParsedBatchUpsert(versions, evicted);
        }
        return new ParsedBatchUpsert(parseBatchVersions(raw, expectedSize), List.of());
    }

    private static List<String> appendHotSetKeyString(List<String> baseKeys, HotSetFusion hotSet) {
        ArrayList<String> out = new ArrayList<>(baseKeys.size() + 1);
        out.addAll(baseKeys);
        out.add(hotSet.hotSetKey());
        return out;
    }

    private static List<String> appendHotSetArgsString(List<String> baseArgs, int hotKeyIndex, HotSetFusion hotSet) {
        int colCount = baseArgs.size() > 19 ? Integer.parseInt(baseArgs.get(19)) : 0;
        // Align trailerIndex + 7 (Lua 1-indexed) = 27 + 2 * colCount (0-indexed) even when near-cache invalidation is absent.
        int minBeforeHotSet = 27 + (colCount * 2);
        int padding = Math.max(0, minBeforeHotSet - baseArgs.size());
        ArrayList<String> out = new ArrayList<>(baseArgs.size() + padding + 5);
        out.addAll(baseArgs);
        for (int i = 0; i < padding; i++) {
            out.add("");
        }
        out.add("cachedb:hotset:v1");
        out.add(Integer.toString(hotKeyIndex));
        out.add(Long.toString(hotSet.nowMillis()));
        out.add(Integer.toString(hotSet.hotEntityLimit()));
        out.add(hotSet.lruEvict() ? "1" : "0");
        return out;
    }

    private static List<byte[]> appendHotSetKeyBytes(List<byte[]> baseKeys, HotSetFusion hotSet) {
        ArrayList<byte[]> out = new ArrayList<>(baseKeys.size() + 1);
        out.addAll(baseKeys);
        out.add(hotSet.hotSetKeyBytes());
        return out;
    }

    private static List<byte[]> appendHotSetArgsBytes(List<byte[]> baseArgs, int hotKeyIndex, HotSetFusion hotSet) {
        int colCount = baseArgs.size() > 19 ? (int) RedisBinaryKeyPrefixes.parseAsciiLong(baseArgs.get(19)) : 0;
        int minBeforeHotSet = 27 + (colCount * 2);
        int padding = Math.max(0, minBeforeHotSet - baseArgs.size());
        ArrayList<byte[]> out = new ArrayList<>(baseArgs.size() + padding + 5);
        out.addAll(baseArgs);
        for (int i = 0; i < padding; i++) {
            out.add(RedisBinaryKeyPrefixes.EMPTY_BYTES);
        }
        out.add(HOTSET_MARKER_BYTES);
        out.add(RedisBinaryKeyPrefixes.encodeLongAscii(hotKeyIndex));
        out.add(RedisBinaryKeyPrefixes.encodeLongAscii(hotSet.nowMillis()));
        out.add(RedisBinaryKeyPrefixes.encodeLongAscii(hotSet.hotEntityLimit()));
        out.add(hotSet.lruEvict() ? ONE_BYTE : ZERO_BYTE);
        return out;
    }

    public boolean enabled() {
        return config.enabled();
    }

    private RedisProtectedFunctionCall.Frame prepareOperation(List<String> keys, List<String> args,
            WriteOperation<?, ?> operation, boolean delete) {
        if (operation.metadata().tenantPurgeEnabled())
            return RedisProtectedFunctionCall.prepare(jedis, config, protectedRuntimeKeys, writeBehindConfig, keys, args, operation, delete);
        return new RedisProtectedFunctionCall.Frame(tenantKeys(keys, operation), args);
    }

    private Object callOperation(String name, List<String> keys, List<String> args,
            WriteOperation<?, ?> operation, boolean delete) {
        var request = prepareOperation(keys, args, operation, delete);
        return call(name, request.keys(), request.args());
    }

    private List<String> tenantKeys(List<String> keys, WriteOperation<?, ?> operation) {
        com.reactor.cachedb.core.protection.TenantProtectionGate.requireLegacy(operation.metadata());
        if (RedisTenantWriteGuard.tenant(operation) == null) return keys;
        var result = new ArrayList<>(keys);
        result.add(keys.get(1) + ":tenant");
        return result;
    }

    public <T, ID> long upsert(
            String entityKey,
            String versionKey,
            String tombstoneKey,
            String streamKey,
            String compactionPayloadKey,
            String compactionPendingKey,
            String compactionStreamKey,
            String compactionStatsKey,
            WriteOperation<T, ID> operation,
            CachePolicy cachePolicy,
            boolean cacheEntity) {
        return upsert(
                entityKey,
                versionKey,
                tombstoneKey,
                streamKey,
                compactionPayloadKey,
                compactionPendingKey,
                compactionStreamKey,
                compactionStatsKey,
                operation,
                cachePolicy,
                cacheEntity,
                -1L);
    }

    public <T, ID> long upsert(
            String entityKey,
            String versionKey,
            String tombstoneKey,
            String streamKey,
            String compactionPayloadKey,
            String compactionPendingKey,
            String compactionStreamKey,
            String compactionStatsKey,
            WriteOperation<T, ID> operation,
            CachePolicy cachePolicy,
            boolean cacheEntity,
            long expectedVersion) {
        Object result =
                callOperation(
                        config.upsertFunctionName(),
                        List.of(
                                entityKey,
                                versionKey,
                                tombstoneKey,
                                streamKey,
                                compactionPayloadKey,
                                compactionPendingKey,
                                compactionStreamKey,
                                compactionStatsKey),
                        argsMapper.upsertArgs(
                                operation,
                                cachePolicy,
                                guardrailConfig,
                                writeBehindConfig,
                                cacheEntity,
                                expectedVersion), operation, false);
        long version = toLong(result);
        if (version < 0L) {
            throw new OptimisticWriteConflictException(
                    operation.metadata().entityName(),
                    operation.id(),
                    expectedVersion,
                    -(version + 1L));
        }
        return version;
    }

    <T, ID> SingleUpsertWithMeta upsertWithMeta(
            String entityKey,
            String versionKey,
            String tombstoneKey,
            String streamKey,
            String compactionPayloadKey,
            String compactionPendingKey,
            String compactionStreamKey,
            String compactionStatsKey,
            WriteOperation<T, ID> operation,
            CachePolicy cachePolicy,
            boolean cacheEntity,
            long expectedVersion,
            String indexMetaKey) {
        return upsertWithMeta(entityKey, versionKey, tombstoneKey, streamKey,
                compactionPayloadKey, compactionPendingKey, compactionStreamKey, compactionStatsKey,
                operation, cachePolicy, cacheEntity, expectedVersion, indexMetaKey, null);
    }

    <T, ID> SingleUpsertWithMeta upsertWithMeta(
            String entityKey,
            String versionKey,
            String tombstoneKey,
            String streamKey,
            String compactionPayloadKey,
            String compactionPendingKey,
            String compactionStreamKey,
            String compactionStatsKey,
            WriteOperation<T, ID> operation,
            CachePolicy cachePolicy,
            boolean cacheEntity,
            long expectedVersion,
            String indexMetaKey,
            HotSetFusion hotSetFusion) {
        return upsertWithMeta(entityKey, versionKey, tombstoneKey, streamKey,
                compactionPayloadKey, compactionPendingKey, compactionStreamKey, compactionStatsKey,
                operation, cachePolicy, cacheEntity, expectedVersion, indexMetaKey, hotSetFusion, null);
    }

    <T, ID> SingleUpsertWithMeta upsertWithMeta(
            String entityKey,
            String versionKey,
            String tombstoneKey,
            String streamKey,
            String compactionPayloadKey,
            String compactionPendingKey,
            String compactionStreamKey,
            String compactionStatsKey,
            WriteOperation<T, ID> operation,
            CachePolicy cachePolicy,
            boolean cacheEntity,
            long expectedVersion,
            String indexMetaKey,
            HotSetFusion hotSetFusion,
            List<String> extraMetaKeys) {
        boolean fuseHotSet = hotSetFusion != null && cacheEntity && supportsInLuaHotSet()
                && !operation.metadata().tenantPurgeEnabled();
        List<String> baseKeys = List.of(entityKey, versionKey, tombstoneKey, streamKey,
                compactionPayloadKey, compactionPendingKey, compactionStreamKey, compactionStatsKey);
        List<String> rawArgs = argsMapper.upsertArgs(operation, cachePolicy, guardrailConfig, writeBehindConfig,
                cacheEntity, expectedVersion);
        if (fuseHotSet) {
            int hotKeyIndex = baseKeys.size() + 1;
            baseKeys = appendHotSetKeyString(baseKeys, hotSetFusion);
            rawArgs = appendHotSetArgsString(rawArgs, hotKeyIndex, hotSetFusion);
        }
        boolean wantExtra = extraMetaKeys != null && !extraMetaKeys.isEmpty();
        if ((indexMetaKey == null && !wantExtra) || !jedis.supportsBatchUpsertPipeline()) {
            ParsedSingleUpsert parsed = parseSingleUpsertResult(
                    callOperation(config.upsertFunctionName(), baseKeys, rawArgs, operation, false));
            long version = parsed.version();
            if (version < 0L) {
                throw new OptimisticWriteConflictException(
                        operation.metadata().entityName(), operation.id(), expectedVersion, -(version + 1L));
            }
            return new SingleUpsertWithMeta(version, null, false, fuseHotSet, parsed.evicted());
        }
        var request = prepareOperation(baseKeys, rawArgs, operation, false);
        AbstractPipeline pipeline = openPipelineQuietly();
        if (pipeline == null) {
            ParsedSingleUpsert parsed = parseSingleUpsertResult(
                    call(config.upsertFunctionName(), request.keys(), request.args()));
            long version = parsed.version();
            if (version < 0L) {
                throw new OptimisticWriteConflictException(
                        operation.metadata().entityName(), operation.id(), expectedVersion, -(version + 1L));
            }
            return new SingleUpsertWithMeta(version, null, false, fuseHotSet, parsed.evicted());
        }
        Response<Object> upsertResp;
        Response<java.util.Map<String, String>> metaResp = null;
        ArrayList<Response<java.util.Map<String, String>>> extraResps =
                wantExtra ? new ArrayList<>(extraMetaKeys.size()) : null;
        try (pipeline) {
            upsertResp = pipeline.fcall(config.upsertFunctionName(), request.keys(), request.args());
            if (indexMetaKey != null) {
                metaResp = pipeline.hgetAll(indexMetaKey);
            }
            if (wantExtra) {
                for (int i = 0; i < extraMetaKeys.size(); i++) {
                    String ek = extraMetaKeys.get(i);
                    extraResps.add(ek == null ? null : pipeline.hgetAll(ek));
                }
            }
            if (upsertResp == null || (indexMetaKey != null && metaResp == null)) {
                ParsedSingleUpsert parsed = parseSingleUpsertResult(
                        call(config.upsertFunctionName(), request.keys(), request.args()));
                long version = parsed.version();
                if (version < 0L) {
                    throw new OptimisticWriteConflictException(
                            operation.metadata().entityName(), operation.id(), expectedVersion, -(version + 1L));
                }
                return new SingleUpsertWithMeta(version, null, false, fuseHotSet, parsed.evicted());
            }
            pipeline.sync();
        } catch (UnsupportedOperationException unsupported) {
            ParsedSingleUpsert parsed = parseSingleUpsertResult(
                    call(config.upsertFunctionName(), request.keys(), request.args()));
            long version = parsed.version();
            if (version < 0L) {
                throw new OptimisticWriteConflictException(
                        operation.metadata().entityName(), operation.id(), expectedVersion, -(version + 1L));
            }
            return new SingleUpsertWithMeta(version, null, false, fuseHotSet, parsed.evicted());
        } catch (RuntimeException failure) {
            RedisTenantProducer.transportFailure(failure);
            throw failure;
        }
        Object result;
        try {
            result = upsertResp.get();
        } catch (redis.clients.jedis.exceptions.JedisDataException failure) {
            checkTenantDataException(failure, "atomic write");
            if (!missingFunction(failure) || !config.autoLoadLibrary()) throw failure;
            result = call(config.upsertFunctionName(), request.keys(), request.args());
        }
        ParsedSingleUpsert parsed = parseSingleUpsertResult(result);
        long version = parsed.version();
        if (version < 0L) {
            throw new OptimisticWriteConflictException(
                    operation.metadata().entityName(), operation.id(), expectedVersion, -(version + 1L));
        }
        return new SingleUpsertWithMeta(
                version,
                metaResp == null ? null : metaResp.get(),
                metaResp != null,
                fuseHotSet,
                parsed.evicted(),
                extractMetas(extraResps, wantExtra),
                wantExtra);
    }

    private AbstractPipeline openPipelineQuietly() {
        try {
            return jedis.pipeline();
        } catch (RuntimeException unsupported) {
            return null;
        }
    }

    private boolean canUseSingleBatchFcallStrings(List<RedisProtectedFunctionCall.Frame> prepared) {
        if (prepared.size() <= 1 || !supportsBatchUpsert()) {
            return false;
        }
        int totalKeys = 0;
        int totalArgs = 1;
        int slot = -1;
        String sharedHashTag = null;
        boolean clustered = jedis.clustered();
        for (int i = 0; i < prepared.size(); i++) {
            var frame = prepared.get(i);
            int kc = frame.keys().size();
            int ac = frame.args().size();
            if (kc < 8 || kc > 16 || ac < 20 || ac > 1024) {
                return false;
            }
            totalKeys += kc;
            totalArgs += 2 + ac;
            if (totalKeys > 16384 || totalArgs > 65536) {
                return false;
            }
            if (clustered) {
                List<String> fKeys = frame.keys();
                for (int j = 0; j < kc; j++) {
                    String key = fKeys.get(j);
                    if (sharedHashTag != null && matchesFirstHashTag(key, sharedHashTag)) {
                        continue;
                    }
                    int s = redis.clients.jedis.util.JedisClusterCRC16.getSlot(key);
                    if (slot < 0) {
                        slot = s;
                        sharedHashTag = extractFirstHashTag(key);
                    } else if (s != slot) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private static String extractFirstHashTag(String key) {
        int open = key.indexOf('{');
        if (open < 0) return null;
        int close = key.indexOf('}', open + 1);
        if (close <= open + 1) return null;
        return key.substring(open, close + 1);
    }

    private static boolean matchesFirstHashTag(String key, String tag) {
        int open = key.indexOf('{');
        return open >= 0 && key.regionMatches(open, tag, 0, tag.length());
    }

    private static byte[] extractFirstHashTagBytes(byte[] key) {
        int open = -1;
        for (int i = 0; i < key.length; i++) {
            if (key[i] == '{') {
                open = i;
                break;
            }
        }
        if (open < 0) return null;
        for (int i = open + 1; i < key.length; i++) {
            if (key[i] == '}') {
                if (i == open + 1) return null;
                return java.util.Arrays.copyOfRange(key, open, i + 1);
            }
        }
        return null;
    }

    private static boolean matchesFirstHashTagBytes(byte[] key, byte[] tag) {
        int tLen = tag.length;
        int limit = key.length - tLen;
        for (int i = 0; i <= limit; i++) {
            if (key[i] == '{') {
                for (int j = 1; j < tLen; j++) {
                    if (key[i + j] != tag[j]) return false;
                }
                return true;
            }
        }
        return false;
    }

    private boolean canUseSingleBatchFcallBytes(List<List<byte[]>> framedKeys, List<List<byte[]>> framedArgs) {
        if (framedKeys.size() <= 1 || !supportsBatchUpsert()) {
            return false;
        }
        int totalKeys = 0;
        int totalArgs = 1;
        int slot = -1;
        byte[] sharedHashTag = null;
        boolean clustered = jedis.clustered();
        for (int i = 0; i < framedKeys.size(); i++) {
            List<byte[]> rk = framedKeys.get(i);
            List<byte[]> ra = framedArgs.get(i);
            int kc = rk.size();
            int ac = ra.size();
            if (kc < 8 || kc > 16 || ac < 20 || ac > 1024) {
                return false;
            }
            totalKeys += kc;
            totalArgs += 2 + ac;
            if (totalKeys > 16384 || totalArgs > 65536) {
                return false;
            }
            if (clustered) {
                for (int j = 0; j < kc; j++) {
                    byte[] key = rk.get(j);
                    if (sharedHashTag != null && matchesFirstHashTagBytes(key, sharedHashTag)) {
                        continue;
                    }
                    int s = redis.clients.jedis.util.JedisClusterCRC16.getSlot(key);
                    if (slot < 0) {
                        slot = s;
                        sharedHashTag = extractFirstHashTagBytes(key);
                    } else if (s != slot) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    public <T, ID> long delete(
            String entityKey,
            String versionKey,
            String tombstoneKey,
            String streamKey,
            String compactionPayloadKey,
            String compactionPendingKey,
            String compactionStreamKey,
            String compactionStatsKey,
            WriteOperation<T, ID> operation) {
        return delete(entityKey, versionKey, tombstoneKey, streamKey, compactionPayloadKey,
                compactionPendingKey, compactionStreamKey, compactionStatsKey, operation, CachePolicy.defaults());
    }

    public <T, ID> long delete(String entityKey, String versionKey, String tombstoneKey, String streamKey,
            String compactionPayloadKey, String compactionPendingKey, String compactionStreamKey,
            String compactionStatsKey, WriteOperation<T, ID> operation, CachePolicy policy) {
        return delete(entityKey, versionKey, tombstoneKey, streamKey, compactionPayloadKey,
                compactionPendingKey, compactionStreamKey, compactionStatsKey, operation, policy, -1);
    }

    public <T, ID> long delete(String entityKey, String versionKey, String tombstoneKey, String streamKey,
            String compactionPayloadKey, String compactionPendingKey, String compactionStreamKey,
            String compactionStatsKey, WriteOperation<T, ID> operation, CachePolicy policy, long expectedVersion) {
        var args = new ArrayList<>(argsMapper.deleteArgs(operation, guardrailConfig, writeBehindConfig, policy));
        if (expectedVersion >= 0) {
            while (args.size() < 20) args.add("");
            args.add(Long.toString(expectedVersion));
        }
        Object result =
                callOperation(
                        config.deleteFunctionName(),
                        List.of(
                                entityKey,
                                versionKey,
                                tombstoneKey,
                                streamKey,
                                compactionPayloadKey,
                                compactionPendingKey,
                                compactionStreamKey,
                                compactionStatsKey),
                        args, operation, true);
        long version = toLong(result);
        if (version < 0) throw new OptimisticWriteConflictException(operation.metadata().entityName(), operation.id(), expectedVersion, -(version + 1));
        return version;
    }

    <T, ID> SingleDeleteWithPrefetch deleteWithPrefetch(
            String entityKey,
            String versionKey,
            String tombstoneKey,
            String streamKey,
            String compactionPayloadKey,
            String compactionPendingKey,
            String compactionStreamKey,
            String compactionStatsKey,
            WriteOperation<T, ID> operation,
            CachePolicy policy,
            long expectedVersion,
            String hotOwnerKey,
            String indexMetaKey) {
        if (hotOwnerKey == null || indexMetaKey == null || !jedis.supportsBatchUpsertPipeline()) {
            long version = delete(entityKey, versionKey, tombstoneKey, streamKey, compactionPayloadKey,
                    compactionPendingKey, compactionStreamKey, compactionStatsKey, operation, policy, expectedVersion);
            return new SingleDeleteWithPrefetch(version, null, null, false);
        }
        var rawArgs = new ArrayList<>(argsMapper.deleteArgs(operation, guardrailConfig, writeBehindConfig, policy));
        if (expectedVersion >= 0) {
            while (rawArgs.size() < 20) rawArgs.add("");
            rawArgs.add(Long.toString(expectedVersion));
        }
        var frame = prepareOperation(
                List.of(entityKey, versionKey, tombstoneKey, streamKey,
                        compactionPayloadKey, compactionPendingKey, compactionStreamKey, compactionStatsKey),
                rawArgs, operation, true);
        AbstractPipeline pipeline = openPipelineQuietly();
        if (pipeline == null) {
            long version = toLong(call(config.deleteFunctionName(), frame.keys(), frame.args()));
            if (version < 0) throw new OptimisticWriteConflictException(operation.metadata().entityName(), operation.id(), expectedVersion, -(version + 1));
            return new SingleDeleteWithPrefetch(version, null, null, false);
        }
        Response<Object> deleteResp;
        Response<String> ownerResp;
        Response<java.util.Map<String, String>> metaResp;
        try (pipeline) {
            deleteResp = pipeline.fcall(config.deleteFunctionName(), frame.keys(), frame.args());
            ownerResp = pipeline.get(hotOwnerKey);
            metaResp = pipeline.hgetAll(indexMetaKey);
            if (deleteResp == null || ownerResp == null || metaResp == null) {
                long version = toLong(call(config.deleteFunctionName(), frame.keys(), frame.args()));
                if (version < 0) throw new OptimisticWriteConflictException(operation.metadata().entityName(), operation.id(), expectedVersion, -(version + 1));
                return new SingleDeleteWithPrefetch(version, null, null, false);
            }
            pipeline.sync();
        } catch (UnsupportedOperationException unsupported) {
            long version = toLong(call(config.deleteFunctionName(), frame.keys(), frame.args()));
            if (version < 0) throw new OptimisticWriteConflictException(operation.metadata().entityName(), operation.id(), expectedVersion, -(version + 1));
            return new SingleDeleteWithPrefetch(version, null, null, false);
        } catch (RuntimeException failure) {
            RedisTenantProducer.transportFailure(failure);
            throw failure;
        }
        Object result;
        try {
            result = deleteResp.get();
        } catch (redis.clients.jedis.exceptions.JedisDataException failure) {
            checkTenantDataException(failure, "atomic write");
            if (!missingFunction(failure) || !config.autoLoadLibrary()) throw failure;
            result = call(config.deleteFunctionName(), frame.keys(), frame.args());
        }
        long version = toLong(result);
        if (version < 0) throw new OptimisticWriteConflictException(operation.metadata().entityName(), operation.id(), expectedVersion, -(version + 1));
        return new SingleDeleteWithPrefetch(version, ownerResp.get(), metaResp.get(), true);
    }

    record DeleteRequest(List<String> keys, WriteOperation<?, ?> operation, CachePolicy policy,
            long expectedVersion, String hotOwnerKey, String hotOwner, List<List<String>> maintenance) {
        DeleteRequest {
            keys = List.copyOf(keys);
            maintenance = List.copyOf(maintenance);
        }
    }

    record PreparedDeleteBatch(List<String> keys, List<String> args, int size) {}
    boolean supportsBulkDelete() {
        return enabled() && "/functions/cachedb-functions.lua".equals(config.templateResourcePath())
                && (config.sourceOverride() == null || config.sourceOverride().isBlank());
    }

    /** Pure framing/validation, completed before the caller enters the uncertain network boundary. */
    PreparedDeleteBatch prepareDeleteBatch(List<DeleteRequest> requests) {
        if (requests.isEmpty() || requests.size() > 128) throw new IllegalArgumentException("Delete chunks contain 1..128 rows");
        var keys = new ArrayList<String>(); var args = new ArrayList<String>();
        args.add(Integer.toString(requests.size()));
        for (var request : requests) {
            RedisEncryptedBulkDeleteChecks.requireIdentityOnly(request.operation(), request.expectedVersion());
            var rawArgs = new ArrayList<>(argsMapper.deleteArgs(request.operation(), guardrailConfig, writeBehindConfig, request.policy()));
            while (rawArgs.size() < 20) rawArgs.add("");
            rawArgs.add(Long.toString(request.expectedVersion()));
            var row = prepareOperation(request.keys(), rawArgs, request.operation(), true);
            var routed = row.keys(); var rowArgs = row.args();
            args.add(Integer.toString(routed.size())); args.add(Integer.toString(rowArgs.size()));
            args.add(Integer.toString(request.maintenance().size()));
            keys.addAll(routed); args.addAll(rowArgs);
            keys.add(request.hotOwnerKey()); args.add(request.hotOwner() == null ? "" : request.hotOwner());
            for (var command : request.maintenance()) {
                keys.add(command.get(1)); args.add(command.get(0)); args.add(Integer.toString(command.size()));
                args.addAll(command.subList(2, command.size()));
            }
        }
        if (requests.stream().anyMatch(request -> request.operation().metadata().tenantPurgeEnabled())) {
            long bytes = 0;
            for (String key : keys) bytes += com.reactor.cachedb.core.codec.Utf8Length.of(key);
            for (String arg : args) bytes += com.reactor.cachedb.core.codec.Utf8Length.of(arg);
            if (bytes > 8L * 1024 * 1024) throw new IllegalArgumentException("Protected delete chunk exceeds 8 MiB");
        }
        RedisBulkDeleteExecutor.validateWire(keys, args);
        jedis.requireSameSlot(keys);
        return new PreparedDeleteBatch(List.copyOf(keys), List.copyOf(args), requests.size());
    }

    /** Same delete body/mapper as a single write; per-row outcomes, never whole-call atomicity. */
    List<List<String>> deleteBatch(PreparedDeleteBatch prepared) {
        Object raw = call(config.deleteFunctionName() + "_bulk", prepared.keys(), prepared.args());
        if (!(raw instanceof List<?> rows) || rows.size() != prepared.size())
            throw new IllegalStateException("Malformed bounded delete result");
        var result = new ArrayList<List<String>>(rows.size());
        for (Object row : rows) {
            if (!(row instanceof List<?> values) || values.size() != 3)
                throw new IllegalStateException("Malformed bounded delete outcome");
            result.add(values.stream().map(v -> v instanceof byte[] b
                    ? new String(b, java.nio.charset.StandardCharsets.UTF_8) : String.valueOf(v)).toList());
        }
        return List.copyOf(result);
    }

    public List<Long> upsertBatch(List<UpsertRequest> requests) {
        return upsertBatchWithMeta(requests, null).versions();
    }

    BatchUpsertWithMeta upsertBatchWithMeta(List<UpsertRequest> requests, List<String> indexMetaKeys) {
        return upsertBatchWithMeta(requests, indexMetaKeys, null);
    }

    BatchUpsertWithMeta upsertBatchWithMeta(
            List<UpsertRequest> requests, List<String> indexMetaKeys, HotSetFusion hotSetFusion) {
        return upsertBatchWithMeta(requests, indexMetaKeys, hotSetFusion, null);
    }

    BatchUpsertWithMeta upsertBatchWithMeta(
            List<UpsertRequest> requests,
            List<String> indexMetaKeys,
            HotSetFusion hotSetFusion,
            List<String> extraMetaKeys) {
        if (requests == null || requests.isEmpty()) {
            return new BatchUpsertWithMeta(List.of(), List.of(), indexMetaKeys != null);
        }
        if (requests.size() > 128) throw new IllegalArgumentException("Upsert chunks contain at most 128 rows");
        var prepared = new ArrayList<RedisProtectedFunctionCall.Frame>(requests.size());
        boolean protectedBatch = requests.stream().anyMatch(request -> request.operation().metadata().tenantPurgeEnabled());
        boolean fuseHotSet = hotSetFusion != null && !protectedBatch && supportsInLuaHotSet();
        boolean anyHotSetFused = false;
        long preparedBytes = 0;
        for (UpsertRequest request : requests) {
            List<String> reqKeys = request.keys();
            List<String> reqArgs = argsMapper.upsertArgs(request.operation(), request.cachePolicy(),
                    guardrailConfig, writeBehindConfig, request.cacheEntity(), -1L);
            if (fuseHotSet && request.cacheEntity()) {
                int hotKeyIndex = reqKeys.size() + 1;
                reqKeys = appendHotSetKeyString(reqKeys, hotSetFusion);
                reqArgs = appendHotSetArgsString(reqArgs, hotKeyIndex, hotSetFusion);
                anyHotSetFused = true;
            }
            var framed = prepareOperation(reqKeys, reqArgs, request.operation(), false);
            if (protectedBatch) {
                for (String key : framed.keys()) preparedBytes += com.reactor.cachedb.core.codec.Utf8Length.of(key);
                for (String arg : framed.args()) preparedBytes += com.reactor.cachedb.core.codec.Utf8Length.of(arg);
                if (preparedBytes > 8L * 1024 * 1024)
                    throw new IllegalArgumentException("Protected write chunk exceeds 8 MiB");
            }
            prepared.add(framed);
        }
        boolean wantMeta = jedis.supportsBatchUpsertPipeline()
                && indexMetaKeys != null && indexMetaKeys.size() == requests.size();
        boolean wantExtra = jedis.supportsBatchUpsertPipeline()
                && extraMetaKeys != null && !extraMetaKeys.isEmpty();
        boolean useSingleBatch = canUseSingleBatchFcallStrings(prepared);
        ArrayList<Response<java.util.Map<String, String>>> metaResps = wantMeta ? new ArrayList<>(requests.size()) : null;
        ArrayList<Response<java.util.Map<String, String>>> extraResps =
                wantExtra ? new ArrayList<>(extraMetaKeys.size()) : null;
        if (useSingleBatch) {
            int n = prepared.size();
            ArrayList<String> flatKeys = new ArrayList<>(n * 9);
            ArrayList<String> flatArgs = new ArrayList<>(1 + n * 32);
            flatArgs.add(Integer.toString(n));
            for (int i = 0; i < n; i++) {
                var frame = prepared.get(i);
                flatKeys.addAll(frame.keys());
                flatArgs.add(Integer.toString(frame.keys().size()));
                flatArgs.add(Integer.toString(frame.args().size()));
                flatArgs.addAll(frame.args());
            }
            long epoch = reloadEpoch;
            Object raw = null;
            boolean metaCaptured = false;
            boolean extraCaptured = false;
            boolean fallbackPerRow = false;
            if (!wantMeta && !wantExtra) {
                try {
                    raw = send(upsertBatchFunctionName, flatKeys, flatArgs);
                } catch (redis.clients.jedis.exceptions.JedisDataException failure) {
                    if (failure.getMessage() != null && failure.getMessage().contains("CacheDB tenant access denied"))
                        throw new com.reactor.cachedb.core.exception.CacheTenantAccessDeniedException("atomic batch write");
                    if (!missingFunction(failure)) throw failure;
                    if (config.autoLoadLibrary()) {
                        reload(epoch);
                        try {
                            raw = send(upsertBatchFunctionName, flatKeys, flatArgs);
                        } catch (redis.clients.jedis.exceptions.JedisDataException stillMissing) {
                            if (!missingFunction(stillMissing)) throw stillMissing;
                            fallbackPerRow = true;
                        }
                    } else {
                        fallbackPerRow = true;
                    }
                }
            } else {
                Response<Object> batchResp;
                try (AbstractPipeline pipeline = jedis.pipeline()) {
                    batchResp = pipeline.fcall(upsertBatchFunctionName, flatKeys, flatArgs);
                    if (wantMeta) {
                        for (int i = 0; i < n; i++) {
                            String mk = indexMetaKeys.get(i);
                            metaResps.add(mk == null ? null : pipeline.hgetAll(mk));
                        }
                        metaCaptured = true;
                    }
                    if (wantExtra) {
                        for (int i = 0; i < extraMetaKeys.size(); i++) {
                            String ek = extraMetaKeys.get(i);
                            extraResps.add(ek == null ? null : pipeline.hgetAll(ek));
                        }
                        extraCaptured = true;
                    }
                    pipeline.sync();
                }
                try {
                    raw = batchResp.get();
                } catch (redis.clients.jedis.exceptions.JedisDataException failure) {
                    if (failure.getMessage() != null && failure.getMessage().contains("CacheDB tenant access denied"))
                        throw new com.reactor.cachedb.core.exception.CacheTenantAccessDeniedException("atomic batch write");
                    if (!missingFunction(failure)) throw failure;
                    if (config.autoLoadLibrary()) {
                        reload(epoch);
                        try {
                            raw = send(upsertBatchFunctionName, flatKeys, flatArgs);
                        } catch (redis.clients.jedis.exceptions.JedisDataException stillMissing) {
                            if (!missingFunction(stillMissing)) throw stillMissing;
                            fallbackPerRow = true;
                        }
                    } else {
                        fallbackPerRow = true;
                    }
                }
            }
            if (!fallbackPerRow) {
                ParsedBatchUpsert parsed = parseBatchUpsertResult(raw, n);
                List<java.util.Map<String, String>> metas = extractMetas(metaResps, metaCaptured);
                List<java.util.Map<String, String>> extras = extractMetas(extraResps, extraCaptured);
                return new BatchUpsertWithMeta(
                        parsed.versions(), metas, metaCaptured, anyHotSetFused, parsed.evicted(), extras, extraCaptured);
            }
            if (metaResps != null) metaResps.clear();
            if (extraResps != null) extraResps.clear();
        }

        ArrayList<Response<Object>> responses = new ArrayList<>(requests.size());
        try (AbstractPipeline pipeline = jedis.pipeline()) {
            for (var request : prepared)
                responses.add(pipeline.fcall(config.upsertFunctionName(), request.keys(), request.args()));
            if (wantMeta) {
                for (int i = 0; i < requests.size(); i++) {
                    String mk = indexMetaKeys.get(i);
                    metaResps.add(mk == null ? null : pipeline.hgetAll(mk));
                }
            }
            if (wantExtra) {
                for (int i = 0; i < extraMetaKeys.size(); i++) {
                    String ek = extraMetaKeys.get(i);
                    extraResps.add(ek == null ? null : pipeline.hgetAll(ek));
                }
            }
            pipeline.sync();
        }
        ArrayList<Long> versions = new ArrayList<>(responses.size());
        ArrayList<String> evictedAll = null;
        for (int i = 0; i < responses.size(); i++) {
            Object result;
            try {
                result = responses.get(i).get();
            } catch (redis.clients.jedis.exceptions.JedisDataException failure) {
                if (failure.getMessage() != null && failure.getMessage().contains("CacheDB tenant access denied"))
                    throw new com.reactor.cachedb.core.exception.CacheTenantAccessDeniedException("atomic batch write");
                if (!missingFunction(failure) || !config.autoLoadLibrary()) throw failure;
                var request = prepared.get(i);
                result = call(config.upsertFunctionName(), request.keys(), request.args());
            }
            ParsedSingleUpsert parsed = parseSingleUpsertResult(result);
            long version = parsed.version();
            if (version <= 0) {
                throw new IllegalStateException(
                        "Bulk upsert returned a non-positive Redis version: " + version);
            }
            versions.add(version);
            if (!parsed.evicted().isEmpty()) {
                if (evictedAll == null) evictedAll = new ArrayList<>();
                evictedAll.addAll(parsed.evicted());
            }
        }
        return new BatchUpsertWithMeta(
                List.copyOf(versions),
                extractMetas(metaResps, wantMeta),
                wantMeta,
                anyHotSetFused,
                evictedAll == null ? List.of() : evictedAll,
                extractMetas(extraResps, wantExtra),
                wantExtra);
    }

    private List<Long> parseBatchVersions(Object raw, int expectedSize) {
        if (!(raw instanceof List<?> list) || list.size() != expectedSize) {
            throw new IllegalStateException("Malformed batched upsert version reply");
        }
        ArrayList<Long> versions = new ArrayList<>(expectedSize);
        for (int i = 0; i < expectedSize; i++) {
            long version = toLong(list.get(i));
            if (version <= 0L) {
                throw new IllegalStateException("Bulk upsert returned a non-positive Redis version: " + version);
            }
            versions.add(version);
        }
        return List.copyOf(versions);
    }

    private static List<java.util.Map<String, String>> extractMetas(
            ArrayList<Response<java.util.Map<String, String>>> resps, boolean captured) {
        if (!captured || resps == null) {
            return List.of();
        }
        ArrayList<java.util.Map<String, String>> metas = new ArrayList<>(resps.size());
        for (int i = 0; i < resps.size(); i++) {
            Response<java.util.Map<String, String>> r = resps.get(i);
            metas.add(r == null ? null : r.get());
        }
        return metas;
    }

    public <T, ID> long upsertBinary(
            List<byte[]> keys,
            byte[] rawPayload,
            WriteOperation<T, ID> operation,
            CachePolicy cachePolicy,
            boolean cacheEntity,
            long expectedVersion) {
        List<byte[]> routedKeys = keys;
        if (RedisTenantWriteGuard.tenant(operation) != null) {
            ArrayList<byte[]> withTenant = new ArrayList<>(keys.size() + 1);
            withTenant.addAll(keys);
            byte[] verKey = keys.get(1);
            byte[] tenantKey = new byte[verKey.length + RedisBinaryKeyPrefixes.TENANT_SUFFIX_BYTES.length];
            System.arraycopy(verKey, 0, tenantKey, 0, verKey.length);
            System.arraycopy(RedisBinaryKeyPrefixes.TENANT_SUFFIX_BYTES, 0, tenantKey, verKey.length,
                    RedisBinaryKeyPrefixes.TENANT_SUFFIX_BYTES.length);
            withTenant.add(tenantKey);
            routedKeys = withTenant;
        }
        List<byte[]> args = argsMapper.upsertBinaryArgs(
                rawPayload,
                operation,
                cachePolicy,
                guardrailConfig,
                writeBehindConfig,
                cacheEntity,
                expectedVersion);
        Object result = callBinary(upsertFunctionNameBytes, routedKeys, args);
        long version = toLong(result);
        if (version < 0L) {
            throw new OptimisticWriteConflictException(
                    operation.metadata().entityName(),
                    operation.id(),
                    expectedVersion,
                    -(version + 1L));
        }
        return version;
    }

    <T, ID> SingleUpsertWithMeta upsertBinaryWithMeta(
            List<byte[]> keys,
            byte[] rawPayload,
            WriteOperation<T, ID> operation,
            CachePolicy cachePolicy,
            boolean cacheEntity,
            long expectedVersion,
            String indexMetaKey) {
        return upsertBinaryWithMeta(keys, rawPayload, operation, cachePolicy, cacheEntity, expectedVersion, indexMetaKey, null);
    }

    <T, ID> SingleUpsertWithMeta upsertBinaryWithMeta(
            List<byte[]> keys,
            byte[] rawPayload,
            WriteOperation<T, ID> operation,
            CachePolicy cachePolicy,
            boolean cacheEntity,
            long expectedVersion,
            String indexMetaKey,
            HotSetFusion hotSetFusion) {
        return upsertBinaryWithMeta(
                keys, rawPayload, operation, cachePolicy, cacheEntity, expectedVersion, indexMetaKey, hotSetFusion, null);
    }

    <T, ID> SingleUpsertWithMeta upsertBinaryWithMeta(
            List<byte[]> keys,
            byte[] rawPayload,
            WriteOperation<T, ID> operation,
            CachePolicy cachePolicy,
            boolean cacheEntity,
            long expectedVersion,
            String indexMetaKey,
            HotSetFusion hotSetFusion,
            List<String> extraMetaKeys) {
        boolean fuseHotSet = hotSetFusion != null && cacheEntity && supportsInLuaHotSet()
                && !operation.metadata().tenantPurgeEnabled();
        List<byte[]> routedKeys = keys;
        List<byte[]> args = argsMapper.upsertBinaryArgs(
                rawPayload, operation, cachePolicy, guardrailConfig, writeBehindConfig, cacheEntity, expectedVersion);
        if (fuseHotSet) {
            int hotKeyIndex = routedKeys.size() + 1;
            routedKeys = appendHotSetKeyBytes(routedKeys, hotSetFusion);
            args = appendHotSetArgsBytes(args, hotKeyIndex, hotSetFusion);
        }
        if (RedisTenantWriteGuard.tenant(operation) != null) {
            ArrayList<byte[]> withTenant = new ArrayList<>(routedKeys.size() + 1);
            withTenant.addAll(routedKeys);
            byte[] verKey = keys.get(1);
            byte[] tenantKey = new byte[verKey.length + RedisBinaryKeyPrefixes.TENANT_SUFFIX_BYTES.length];
            System.arraycopy(verKey, 0, tenantKey, 0, verKey.length);
            System.arraycopy(RedisBinaryKeyPrefixes.TENANT_SUFFIX_BYTES, 0, tenantKey, verKey.length,
                    RedisBinaryKeyPrefixes.TENANT_SUFFIX_BYTES.length);
            withTenant.add(tenantKey);
            routedKeys = withTenant;
        }
        boolean wantExtra = extraMetaKeys != null && !extraMetaKeys.isEmpty();
        if ((indexMetaKey == null && !wantExtra) || !jedis.supportsBatchUpsertPipeline()) {
            ParsedSingleUpsert parsed = parseSingleUpsertResult(
                    callBinary(upsertFunctionNameBytes, routedKeys, args));
            long version = parsed.version();
            if (version < 0L) {
                throw new OptimisticWriteConflictException(
                        operation.metadata().entityName(), operation.id(), expectedVersion, -(version + 1L));
            }
            return new SingleUpsertWithMeta(version, null, false, fuseHotSet, parsed.evicted());
        }
        AbstractPipeline pipeline = openPipelineQuietly();
        if (pipeline == null) {
            ParsedSingleUpsert parsed = parseSingleUpsertResult(
                    callBinary(upsertFunctionNameBytes, routedKeys, args));
            long version = parsed.version();
            if (version < 0L) {
                throw new OptimisticWriteConflictException(
                        operation.metadata().entityName(), operation.id(), expectedVersion, -(version + 1L));
            }
            return new SingleUpsertWithMeta(version, null, false, fuseHotSet, parsed.evicted());
        }
        Response<Object> upsertResp;
        Response<java.util.Map<String, String>> metaResp = null;
        ArrayList<Response<java.util.Map<String, String>>> extraResps =
                wantExtra ? new ArrayList<>(extraMetaKeys.size()) : null;
        try (pipeline) {
            upsertResp = pipeline.fcall(upsertFunctionNameBytes, routedKeys, args);
            if (indexMetaKey != null) {
                metaResp = pipeline.hgetAll(indexMetaKey);
            }
            if (wantExtra) {
                for (int i = 0; i < extraMetaKeys.size(); i++) {
                    String ek = extraMetaKeys.get(i);
                    extraResps.add(ek == null ? null : pipeline.hgetAll(ek));
                }
            }
            if (upsertResp == null || (indexMetaKey != null && metaResp == null)) {
                ParsedSingleUpsert parsed = parseSingleUpsertResult(
                        callBinary(upsertFunctionNameBytes, routedKeys, args));
                long version = parsed.version();
                if (version < 0L) {
                    throw new OptimisticWriteConflictException(
                            operation.metadata().entityName(), operation.id(), expectedVersion, -(version + 1L));
                }
                return new SingleUpsertWithMeta(version, null, false, fuseHotSet, parsed.evicted());
            }
            pipeline.sync();
        } catch (UnsupportedOperationException unsupported) {
            ParsedSingleUpsert parsed = parseSingleUpsertResult(
                    callBinary(upsertFunctionNameBytes, routedKeys, args));
            long version = parsed.version();
            if (version < 0L) {
                throw new OptimisticWriteConflictException(
                        operation.metadata().entityName(), operation.id(), expectedVersion, -(version + 1L));
            }
            return new SingleUpsertWithMeta(version, null, false, fuseHotSet, parsed.evicted());
        } catch (RuntimeException failure) {
            RedisTenantProducer.transportFailure(failure);
            throw failure;
        }
        Object result;
        try {
            result = upsertResp.get();
        } catch (redis.clients.jedis.exceptions.JedisDataException failure) {
            if (failure.getMessage() != null && failure.getMessage().contains("CacheDB tenant access denied")) {
                throw new com.reactor.cachedb.core.exception.CacheTenantAccessDeniedException("atomic write");
            }
            if (!missingFunction(failure) || !config.autoLoadLibrary()) throw failure;
            result = callBinary(upsertFunctionNameBytes, routedKeys, args);
        }
        ParsedSingleUpsert parsed = parseSingleUpsertResult(result);
        long version = parsed.version();
        if (version < 0L) {
            throw new OptimisticWriteConflictException(
                    operation.metadata().entityName(), operation.id(), expectedVersion, -(version + 1L));
        }
        return new SingleUpsertWithMeta(
                version,
                metaResp == null ? null : metaResp.get(),
                metaResp != null,
                fuseHotSet,
                parsed.evicted(),
                extractMetas(extraResps, wantExtra),
                wantExtra);
    }

    public record BinaryUpsertRequest(
            List<byte[]> keys,
            byte[] rawPayload,
            WriteOperation<?, ?> operation,
            CachePolicy cachePolicy,
            boolean cacheEntity) {}

    public List<Long> upsertBatchBinary(List<BinaryUpsertRequest> requests) {
        return upsertBatchBinaryWithMeta(requests, null).versions();
    }

    BatchUpsertWithMeta upsertBatchBinaryWithMeta(
            List<BinaryUpsertRequest> requests, List<String> indexMetaKeys) {
        return upsertBatchBinaryWithMeta(requests, indexMetaKeys, null);
    }

    BatchUpsertWithMeta upsertBatchBinaryWithMeta(
            List<BinaryUpsertRequest> requests, List<String> indexMetaKeys, HotSetFusion hotSetFusion) {
        return upsertBatchBinaryWithMeta(requests, indexMetaKeys, hotSetFusion, null);
    }

    BatchUpsertWithMeta upsertBatchBinaryWithMeta(
            List<BinaryUpsertRequest> requests,
            List<String> indexMetaKeys,
            HotSetFusion hotSetFusion,
            List<String> extraMetaKeys) {
        if (requests == null || requests.isEmpty()) {
            return new BatchUpsertWithMeta(List.of(), List.of(), indexMetaKeys != null);
        }
        if (requests.size() > 128) {
            throw new IllegalArgumentException("Upsert chunks contain at most 128 rows");
        }
        boolean fuseHotSet = hotSetFusion != null && supportsInLuaHotSet();
        boolean anyHotSetFused = false;
        ArrayList<List<byte[]>> framedKeys = new ArrayList<>(requests.size());
        ArrayList<List<byte[]>> framedArgs = new ArrayList<>(requests.size());
        for (BinaryUpsertRequest request : requests) {
            List<byte[]> routedKeys = request.keys();
            List<byte[]> args = argsMapper.upsertBinaryArgs(
                    request.rawPayload(),
                    request.operation(),
                    request.cachePolicy(),
                    guardrailConfig,
                    writeBehindConfig,
                    request.cacheEntity(),
                    -1L);
            if (fuseHotSet && request.cacheEntity() && !request.operation().metadata().tenantPurgeEnabled()) {
                int hotKeyIndex = routedKeys.size() + 1;
                routedKeys = appendHotSetKeyBytes(routedKeys, hotSetFusion);
                args = appendHotSetArgsBytes(args, hotKeyIndex, hotSetFusion);
                anyHotSetFused = true;
            }
            if (RedisTenantWriteGuard.tenant(request.operation()) != null) {
                ArrayList<byte[]> withTenant = new ArrayList<>(routedKeys.size() + 1);
                withTenant.addAll(routedKeys);
                byte[] verKey = request.keys().get(1);
                byte[] tenantKey = new byte[verKey.length + RedisBinaryKeyPrefixes.TENANT_SUFFIX_BYTES.length];
                System.arraycopy(verKey, 0, tenantKey, 0, verKey.length);
                System.arraycopy(RedisBinaryKeyPrefixes.TENANT_SUFFIX_BYTES, 0, tenantKey, verKey.length,
                        RedisBinaryKeyPrefixes.TENANT_SUFFIX_BYTES.length);
                withTenant.add(tenantKey);
                routedKeys = withTenant;
            }
            framedKeys.add(routedKeys);
            framedArgs.add(args);
        }
        boolean wantMeta = jedis.supportsBatchUpsertPipeline()
                && indexMetaKeys != null && indexMetaKeys.size() == requests.size();
        boolean wantExtra = jedis.supportsBatchUpsertPipeline()
                && extraMetaKeys != null && !extraMetaKeys.isEmpty();
        boolean useSingleBatch = canUseSingleBatchFcallBytes(framedKeys, framedArgs);
        ArrayList<Response<java.util.Map<String, String>>> metaResps = wantMeta ? new ArrayList<>(requests.size()) : null;
        ArrayList<Response<java.util.Map<String, String>>> extraResps =
                wantExtra ? new ArrayList<>(extraMetaKeys.size()) : null;
        if (useSingleBatch) {
            int n = framedKeys.size();
            ArrayList<byte[]> flatKeys = new ArrayList<>(n * 9);
            ArrayList<byte[]> flatArgs = new ArrayList<>(1 + n * 32);
            flatArgs.add(RedisBinaryKeyPrefixes.encodeLongAscii(n));
            for (int i = 0; i < n; i++) {
                List<byte[]> rk = framedKeys.get(i);
                List<byte[]> ra = framedArgs.get(i);
                flatKeys.addAll(rk);
                flatArgs.add(RedisBinaryKeyPrefixes.encodeLongAscii(rk.size()));
                flatArgs.add(RedisBinaryKeyPrefixes.encodeLongAscii(ra.size()));
                flatArgs.addAll(ra);
            }
            long epoch = reloadEpoch;
            Object raw = null;
            boolean metaCaptured = false;
            boolean extraCaptured = false;
            boolean fallbackPerRow = false;
            if (!wantMeta && !wantExtra) {
                try {
                    raw = sendBinary(upsertBatchFunctionNameBytes, flatKeys, flatArgs);
                } catch (redis.clients.jedis.exceptions.JedisDataException failure) {
                    if (failure.getMessage() != null && failure.getMessage().contains("CacheDB tenant access denied")) {
                        throw new com.reactor.cachedb.core.exception.CacheTenantAccessDeniedException("atomic batch write");
                    }
                    if (!missingFunction(failure)) throw failure;
                    if (config.autoLoadLibrary()) {
                        reload(epoch);
                        try {
                            raw = sendBinary(upsertBatchFunctionNameBytes, flatKeys, flatArgs);
                        } catch (redis.clients.jedis.exceptions.JedisDataException stillMissing) {
                            if (!missingFunction(stillMissing)) throw stillMissing;
                            fallbackPerRow = true;
                        }
                    } else {
                        fallbackPerRow = true;
                    }
                }
            } else {
                Response<Object> batchResp;
                try (AbstractPipeline pipeline = jedis.pipeline()) {
                    batchResp = pipeline.fcall(upsertBatchFunctionNameBytes, flatKeys, flatArgs);
                    if (wantMeta) {
                        for (int i = 0; i < n; i++) {
                            String mk = indexMetaKeys.get(i);
                            metaResps.add(mk == null ? null : pipeline.hgetAll(mk));
                        }
                        metaCaptured = true;
                    }
                    if (wantExtra) {
                        for (int i = 0; i < extraMetaKeys.size(); i++) {
                            String ek = extraMetaKeys.get(i);
                            extraResps.add(ek == null ? null : pipeline.hgetAll(ek));
                        }
                        extraCaptured = true;
                    }
                    pipeline.sync();
                }
                try {
                    raw = batchResp.get();
                } catch (redis.clients.jedis.exceptions.JedisDataException failure) {
                    if (failure.getMessage() != null && failure.getMessage().contains("CacheDB tenant access denied")) {
                        throw new com.reactor.cachedb.core.exception.CacheTenantAccessDeniedException("atomic batch write");
                    }
                    if (!missingFunction(failure)) throw failure;
                    if (config.autoLoadLibrary()) {
                        reload(epoch);
                        try {
                            raw = sendBinary(upsertBatchFunctionNameBytes, flatKeys, flatArgs);
                        } catch (redis.clients.jedis.exceptions.JedisDataException stillMissing) {
                            if (!missingFunction(stillMissing)) throw stillMissing;
                            fallbackPerRow = true;
                        }
                    } else {
                        fallbackPerRow = true;
                    }
                }
            }
            if (!fallbackPerRow) {
                ParsedBatchUpsert parsed = parseBatchUpsertResult(raw, n);
                List<java.util.Map<String, String>> metas = extractMetas(metaResps, metaCaptured);
                List<java.util.Map<String, String>> extras = extractMetas(extraResps, extraCaptured);
                return new BatchUpsertWithMeta(
                        parsed.versions(), metas, metaCaptured, anyHotSetFused, parsed.evicted(), extras, extraCaptured);
            }
            if (metaResps != null) metaResps.clear();
            if (extraResps != null) extraResps.clear();
        }

        ArrayList<Response<Object>> responses = new ArrayList<>(requests.size());
        try (AbstractPipeline pipeline = jedis.pipeline()) {
            for (int i = 0; i < requests.size(); i++) {
                responses.add(pipeline.fcall(upsertFunctionNameBytes, framedKeys.get(i), framedArgs.get(i)));
            }
            if (wantMeta) {
                for (int i = 0; i < requests.size(); i++) {
                    String mk = indexMetaKeys.get(i);
                    metaResps.add(mk == null ? null : pipeline.hgetAll(mk));
                }
            }
            if (wantExtra) {
                for (int i = 0; i < extraMetaKeys.size(); i++) {
                    String ek = extraMetaKeys.get(i);
                    extraResps.add(ek == null ? null : pipeline.hgetAll(ek));
                }
            }
            pipeline.sync();
        }
        ArrayList<Long> versions = new ArrayList<>(responses.size());
        ArrayList<String> evictedAll = null;
        for (int i = 0; i < responses.size(); i++) {
            Object result;
            try {
                result = responses.get(i).get();
            } catch (redis.clients.jedis.exceptions.JedisDataException failure) {
                if (failure.getMessage() != null && failure.getMessage().contains("CacheDB tenant access denied")) {
                    throw new com.reactor.cachedb.core.exception.CacheTenantAccessDeniedException("atomic batch write");
                }
                if (!missingFunction(failure) || !config.autoLoadLibrary()) throw failure;
                result = callBinary(upsertFunctionNameBytes, framedKeys.get(i), framedArgs.get(i));
            }
            ParsedSingleUpsert parsed = parseSingleUpsertResult(result);
            long version = parsed.version();
            if (version <= 0) {
                throw new IllegalStateException("Bulk binary upsert returned a non-positive Redis version: " + version);
            }
            versions.add(version);
            if (!parsed.evicted().isEmpty()) {
                if (evictedAll == null) evictedAll = new ArrayList<>();
                evictedAll.addAll(parsed.evicted());
            }
        }
        return new BatchUpsertWithMeta(
                List.copyOf(versions),
                extractMetas(metaResps, wantMeta),
                wantMeta,
                anyHotSetFused,
                evictedAll == null ? List.of() : evictedAll,
                extractMetas(extraResps, wantExtra),
                wantExtra);
    }

    public <T, ID> long patch(List<String> keys, WriteOperation<T, ID> operation,
            CachePolicy policy, boolean cacheEntity, long expectedVersion) {
        return patchWithMeta(keys, operation, policy, cacheEntity, expectedVersion, null).version();
    }

    <T, ID> SingleUpsertWithMeta patchWithMeta(List<String> keys, WriteOperation<T, ID> operation,
            CachePolicy policy, boolean cacheEntity, long expectedVersion, String indexMetaKey) {
        return patchWithMeta(keys, operation, policy, cacheEntity, expectedVersion, indexMetaKey, null);
    }

    <T, ID> SingleUpsertWithMeta patchWithMeta(List<String> keys, WriteOperation<T, ID> operation,
            CachePolicy policy, boolean cacheEntity, long expectedVersion, String indexMetaKey,
            HotSetFusion hotSetFusion) {
        if (keys.size() != 9 || operation.type() != com.reactor.cachedb.core.model.OperationType.PATCH)
            throw new IllegalArgumentException("Invalid PATCH function request");
        // Deltas cannot replace the compaction payload, but must reach its consumers.
        List<String> routedKeys = keys;
        if (writeBehindConfig.compactionActive()) {
            routedKeys = new ArrayList<>(keys);
            routedKeys.set(3, keys.get(6));
        }
        var rawArgs = argsMapper.upsertArgs(operation, policy, guardrailConfig, writeBehindConfig, cacheEntity, expectedVersion);
        boolean fuseHotSet = hotSetFusion != null && cacheEntity && supportsInLuaHotSet()
                && !operation.metadata().tenantPurgeEnabled();
        if (fuseHotSet) {
            int hotKeyIndex = routedKeys.size() + 1;
            routedKeys = appendHotSetKeyString(routedKeys, hotSetFusion);
            rawArgs = appendHotSetArgsString(rawArgs, hotKeyIndex, hotSetFusion);
        }
        if (indexMetaKey == null || !jedis.supportsBatchUpsertPipeline()) {
            ParsedSingleUpsert parsed = parseSingleUpsertResult(
                    callOperation(config.upsertFunctionName(), routedKeys, rawArgs, operation, false));
            long version = parsed.version();
            if (version < 0) throw new OptimisticWriteConflictException(operation.metadata().entityName(), operation.id(),
                    expectedVersion, -(version + 1));
            return new SingleUpsertWithMeta(version, null, false, fuseHotSet, parsed.evicted());
        }
        var frame = prepareOperation(routedKeys, rawArgs, operation, false);
        AbstractPipeline pipeline = openPipelineQuietly();
        if (pipeline == null) {
            ParsedSingleUpsert parsed = parseSingleUpsertResult(
                    call(config.upsertFunctionName(), frame.keys(), frame.args()));
            long version = parsed.version();
            if (version < 0) throw new OptimisticWriteConflictException(operation.metadata().entityName(), operation.id(),
                    expectedVersion, -(version + 1));
            return new SingleUpsertWithMeta(version, null, false, fuseHotSet, parsed.evicted());
        }
        Response<Object> patchResp;
        Response<java.util.Map<String, String>> metaResp;
        try (pipeline) {
            patchResp = pipeline.fcall(config.upsertFunctionName(), frame.keys(), frame.args());
            metaResp = pipeline.hgetAll(indexMetaKey);
            if (patchResp == null || metaResp == null) {
                ParsedSingleUpsert parsed = parseSingleUpsertResult(
                        call(config.upsertFunctionName(), frame.keys(), frame.args()));
                long version = parsed.version();
                if (version < 0) throw new OptimisticWriteConflictException(operation.metadata().entityName(), operation.id(),
                        expectedVersion, -(version + 1));
                return new SingleUpsertWithMeta(version, null, false, fuseHotSet, parsed.evicted());
            }
            pipeline.sync();
        } catch (UnsupportedOperationException unsupported) {
            ParsedSingleUpsert parsed = parseSingleUpsertResult(
                    call(config.upsertFunctionName(), frame.keys(), frame.args()));
            long version = parsed.version();
            if (version < 0) throw new OptimisticWriteConflictException(operation.metadata().entityName(), operation.id(),
                    expectedVersion, -(version + 1));
            return new SingleUpsertWithMeta(version, null, false, fuseHotSet, parsed.evicted());
        } catch (RuntimeException failure) {
            RedisTenantProducer.transportFailure(failure);
            throw failure;
        }
        Object result;
        try {
            result = patchResp.get();
        } catch (redis.clients.jedis.exceptions.JedisDataException failure) {
            checkTenantDataException(failure, "atomic write");
            if (!missingFunction(failure) || !config.autoLoadLibrary()) throw failure;
            result = call(config.upsertFunctionName(), frame.keys(), frame.args());
        }
        ParsedSingleUpsert parsed = parseSingleUpsertResult(result);
        long version = parsed.version();
        if (version < 0) throw new OptimisticWriteConflictException(operation.metadata().entityName(), operation.id(),
                expectedVersion, -(version + 1));
        return new SingleUpsertWithMeta(version, metaResp.get(), true, fuseHotSet, parsed.evicted());
    }

    <T, ID> SingleUpsertWithMeta patchBinaryWithMeta(
            List<byte[]> keys,
            byte[] rawPayload,
            WriteOperation<T, ID> operation,
            CachePolicy policy,
            boolean cacheEntity,
            long expectedVersion,
            String indexMetaKey) {
        return patchBinaryWithMeta(keys, rawPayload, operation, policy, cacheEntity, expectedVersion, indexMetaKey, null);
    }

    <T, ID> SingleUpsertWithMeta patchBinaryWithMeta(
            List<byte[]> keys,
            byte[] rawPayload,
            WriteOperation<T, ID> operation,
            CachePolicy policy,
            boolean cacheEntity,
            long expectedVersion,
            String indexMetaKey,
            HotSetFusion hotSetFusion) {
        if (keys.size() != 9 || operation.type() != com.reactor.cachedb.core.model.OperationType.PATCH)
            throw new IllegalArgumentException("Invalid binary PATCH function request");
        List<byte[]> routedKeys = keys;
        if (writeBehindConfig.compactionActive()) {
            routedKeys = new ArrayList<>(keys);
            routedKeys.set(3, keys.get(6));
        }
        return upsertBinaryWithMeta(
                routedKeys, rawPayload, operation, policy, cacheEntity, expectedVersion, indexMetaKey, hotSetFusion);
    }

    String compactionCompleteFunctionName() {
        return config == null ? null : config.compactionCompleteFunctionName();
    }

    String compactionCompleteBatchFunctionName() {
        String base = compactionCompleteFunctionName();
        return base == null ? null : base + "_batch";
    }

    String flushFinalizeFunctionName() {
        String base = compactionCompleteFunctionName();
        return base == null ? null : base + "_finalize";
    }

    boolean supportsBatchCompactionComplete() {
        return enabled()
                && "/functions/cachedb-functions.lua".equals(config.templateResourcePath())
                && (config.sourceOverride() == null || config.sourceOverride().isBlank());
    }

    record FinalizeSlice(List<String> keys, List<String> args) {}

    boolean flushFinalizeBatch(List<String> keys, List<String> args) {
        if (!supportsBatchCompactionComplete()) {
            return false;
        }
        try {
            call(flushFinalizeFunctionName(), keys, args);
            return true;
        } catch (redis.clients.jedis.exceptions.JedisDataException failure) {
            if (missingFunction(failure)) {
                return false;
            }
            throw failure;
        } catch (UnsupportedOperationException unsupported) {
            return false;
        }
    }

    /**
     * Executes multiple same-slot/same-statsKey finalize slices (and optional cross-slot stream
     * XACK+XDEL pairs) in a single pipelined RTT, unlocking 1-RTT finalization for HIGH (256),
     * CRITICAL (512), multi-namespace, and multi-slot Redis Cluster batches.
     */
    boolean flushFinalizePipelined(
            List<FinalizeSlice> slices,
            java.util.Map<String, java.util.List<redis.clients.jedis.StreamEntryID>> extraAcks,
            String consumerGroup) {
        if (!supportsBatchCompactionComplete() || slices == null || slices.isEmpty()) {
            return false;
        }
        boolean hasExtra = extraAcks != null && !extraAcks.isEmpty();
        if (slices.size() == 1 && !hasExtra) {
            FinalizeSlice only = slices.get(0);
            return flushFinalizeBatch(only.keys(), only.args());
        }
        String fnName = flushFinalizeFunctionName();
        long epoch = reloadEpoch;
        try {
            return executeFinalizePipeline(fnName, slices, extraAcks, consumerGroup);
        } catch (redis.clients.jedis.exceptions.JedisDataException failure) {
            if (missingFunction(failure)) {
                if (config.autoLoadLibrary()) {
                    reload(epoch);
                    try {
                        return executeFinalizePipeline(fnName, slices, extraAcks, consumerGroup);
                    } catch (redis.clients.jedis.exceptions.JedisDataException retryFailure) {
                        if (missingFunction(retryFailure)) {
                            return false;
                        }
                        throw retryFailure;
                    } catch (UnsupportedOperationException ignored) {
                        return false;
                    }
                }
                return false;
            }
            throw failure;
        } catch (UnsupportedOperationException unsupported) {
            return false;
        }
    }

    private boolean executeFinalizePipeline(
            String fnName,
            List<FinalizeSlice> slices,
            java.util.Map<String, java.util.List<redis.clients.jedis.StreamEntryID>> extraAcks,
            String consumerGroup) {
        ArrayList<Response<Object>> fcallResponses = new ArrayList<>(slices.size());
        try (AbstractPipeline pipeline = jedis.pipeline()) {
            for (int i = 0; i < slices.size(); i++) {
                FinalizeSlice slice = slices.get(i);
                Response<Object> resp = pipeline.fcall(fnName, slice.keys(), slice.args());
                if (resp == null) {
                    return false;
                }
                fcallResponses.add(resp);
            }
            if (extraAcks != null && !extraAcks.isEmpty()) {
                for (var entry : extraAcks.entrySet()) {
                    var idList = entry.getValue();
                    if (idList == null || idList.isEmpty()) continue;
                    redis.clients.jedis.StreamEntryID[] ids =
                            idList.toArray(redis.clients.jedis.StreamEntryID[]::new);
                    pipeline.xack(entry.getKey(), consumerGroup, ids);
                    pipeline.xdel(entry.getKey(), ids);
                }
            }
            pipeline.sync();
        }
        for (int i = 0; i < fcallResponses.size(); i++) {
            fcallResponses.get(i).get();
        }
        return true;
    }

    record CompactionCompletion(
            String pendingKey,
            String payloadKey,
            String streamKey,
            String namespace,
            String id,
            long flushedVersion) {}

    List<String> compactionCompleteBatch(String compactionStatsKey, List<CompactionCompletion> items) {
        if (items == null || items.isEmpty()) {
            return List.of();
        }
        if (items.size() > 128) {
            throw new IllegalArgumentException("Batched compaction completion supports at most 128 items");
        }
        ArrayList<String> keys = new ArrayList<>(1 + (items.size() * 3));
        ArrayList<String> args = new ArrayList<>(1 + (items.size() * 3));
        keys.add(compactionStatsKey);
        args.add(Integer.toString(items.size()));
        for (CompactionCompletion item : items) {
            keys.add(item.pendingKey());
            keys.add(item.payloadKey());
            keys.add(item.streamKey());
            args.add(item.namespace());
            args.add(item.id());
            args.add(Long.toString(item.flushedVersion()));
        }
        Object raw = call(compactionCompleteBatchFunctionName(), keys, args);
        if (!(raw instanceof List<?> list) || list.size() != items.size()) {
            throw new IllegalStateException("Malformed batched compaction completion response");
        }
        ArrayList<String> outcomes = new ArrayList<>(list.size());
        for (Object value : list) {
            outcomes.add(value instanceof byte[] b
                    ? new String(b, java.nio.charset.StandardCharsets.UTF_8)
                    : String.valueOf(value));
        }
        return outcomes;
    }

    public String compactionComplete(
            String compactionPendingKey,
            String compactionPayloadKey,
            String compactionStreamKey,
            String compactionStatsKey,
            String namespace,
            String id,
            long flushedVersion) {
        Object result =
                call(
                        config.compactionCompleteFunctionName(),
                        List.of(
                                compactionPendingKey,
                                compactionPayloadKey,
                                compactionStreamKey,
                                compactionStatsKey),
                        List.of(namespace, id, String.valueOf(flushedVersion)));
        return String.valueOf(result);
    }

    private long toLong(Object result) {
        if (result instanceof Number number) {
            return number.longValue();
        }
        return Long.parseLong(String.valueOf(result));
    }

    public record UpsertRequest(
            List<String> keys,
            WriteOperation<?, ?> operation,
            CachePolicy cachePolicy,
            boolean cacheEntity) {
        public UpsertRequest {
            keys = List.copyOf(keys);
        }
    }
}
