package com.reactor.cachedb.redis;

import redis.clients.jedis.AbstractPipeline;
import redis.clients.jedis.JedisPooled;
import redis.clients.jedis.Response;

import java.util.ArrayList;
import java.util.List;

final class RedisVersionedHydrator {

    private static final int BATCH_CHUNK_SIZE = 128;

    private static final String UPSERT_BATCH_SCRIPT =
            """
            local n = tonumber(ARGV[1])
            local withDur = ARGV[2] == '1'
            local stride = withDur and 4 or 3
            local out = {}
            for i = 1, n do
                local kBase = (i - 1) * stride
                local aBase = 2 + (i - 1) * 3
                local incoming = tonumber(ARGV[aBase + 1])
                if not incoming or incoming <= 0 then
                    return redis.error_reply('incoming version must be greater than zero')
                end
                local currentVersion = tonumber(redis.call('GET', KEYS[kBase + 2]) or '0')
                local tombstoneVersion = tonumber(redis.call('GET', KEYS[kBase + 3]) or '0')
                if tombstoneVersion >= incoming or currentVersion > incoming then
                    out[i] = '0'
                else
                    local ttl = tonumber(ARGV[aBase + 3])
                    if ttl > 0 then
                        redis.call('SET', KEYS[kBase + 1], ARGV[aBase + 2], 'EX', ARGV[aBase + 3])
                    else
                        redis.call('SET', KEYS[kBase + 1], ARGV[aBase + 2])
                    end
                    redis.call('SET', KEYS[kBase + 2], ARGV[aBase + 1])
                    redis.call('DEL', KEYS[kBase + 3])
                    if withDur then
                        local durKey = KEYS[kBase + 4]
                        local curDur = tonumber(redis.call('GET', durKey) or '0')
                        if incoming > curDur then
                            redis.call('SET', durKey, ARGV[aBase + 1])
                        end
                    end
                    out[i] = '1'
                end
            end
            return table.concat(out)
            """;

    private static final String UPSERT_SCRIPT =
            """
            local incoming = tonumber(ARGV[1])
            if not incoming or incoming <= 0 then
                return redis.error_reply('incoming version must be greater than zero')
            end
            local currentVersion = tonumber(redis.call('GET', KEYS[2]) or '0')
            local tombstoneVersion = tonumber(redis.call('GET', KEYS[3]) or '0')
            if tombstoneVersion >= incoming then
                return 0
            end
            if currentVersion > incoming then
                return 0
            end
            if tonumber(ARGV[3]) > 0 then
                redis.call('SET', KEYS[1], ARGV[2], 'EX', ARGV[3])
            else
                redis.call('SET', KEYS[1], ARGV[2])
            end
            redis.call('SET', KEYS[2], ARGV[1])
            redis.call('DEL', KEYS[3])
            return 1
            """;

    private static final String DELETE_SCRIPT =
            """
            local incoming = tonumber(ARGV[1])
            if not incoming or incoming <= 0 then
                return redis.error_reply('incoming version must be greater than zero')
            end
            local currentVersion = tonumber(redis.call('GET', KEYS[2]) or '0')
            local tombstoneVersion = tonumber(redis.call('GET', KEYS[3]) or '0')
            if math.max(currentVersion, tombstoneVersion) >= incoming then
                return 0
            end
            redis.call('DEL', KEYS[1])
            redis.call('SET', KEYS[2], ARGV[1])
            if tonumber(ARGV[2]) > 0 then
                redis.call('SET', KEYS[3], ARGV[1], 'EX', ARGV[2])
            else
                redis.call('SET', KEYS[3], ARGV[1])
            end
            return 1
            """;

    private final RedisClientOperations jedis;

    RedisVersionedHydrator(JedisPooled jedis) {
        this(JedisPooledOperations.of(jedis));
    }

    RedisVersionedHydrator(RedisClientOperations jedis) {
        this.jedis = jedis;
    }

    boolean upsert(
            String entityKey,
            String versionKey,
            String tombstoneKey,
            String payload,
            long version,
            long ttlSeconds) {
        Object result =
                jedis.eval(
                        UPSERT_SCRIPT,
                        List.of(entityKey, versionKey, tombstoneKey),
                        List.of(
                                String.valueOf(version),
                                payload,
                                String.valueOf(Math.max(0, ttlSeconds))));
        return accepted(result);
    }

    List<Boolean> upsertBatch(List<Upsert> operations) {
        return upsertBatchInternal(operations, false);
    }

    /**
     * Batched hydration fusing version-guarded entity/version/tombstone upsert AND monotonic durability
     * advancement into a single chunked Lua EVALSHA (128 rows/call), eliminating N separate EVALSHAs
     * and the 2nd durability advance RTT.
     */
    List<Boolean> upsertBatchWithDurability(List<Upsert> operations) {
        return upsertBatchInternal(operations, true);
    }

    private List<Boolean> upsertBatchInternal(List<Upsert> operations, boolean advanceDurability) {
        if (operations.isEmpty()) {
            return List.of();
        }
        int total = operations.size();
        boolean hasDurKeys = advanceDurability;
        if (hasDurKeys) {
            for (int i = 0; i < total; i++) {
                if (operations.get(i).durabilityKey() == null) {
                    hasDurKeys = false;
                    break;
                }
            }
        }
        if (total == 1) {
            Upsert op = operations.get(0);
            boolean ok = upsertSingle(op, hasDurKeys);
            if (ok && hasDurKeys) {
                LocalDurabilitySignals.advance(jedis.commands(), op.durabilityKey(), op.version());
            }
            return List.of(ok);
        }
        if (!jedis.clustered()) {
            return executeSameSlotChunks(operations, hasDurKeys);
        }
        // Cluster mode: group rows whose keys all land on the same slot into batched EVALSHAs.
        java.util.LinkedHashMap<Integer, ArrayList<Integer>> bySlot = new java.util.LinkedHashMap<>(4);
        ArrayList<Integer> crossSlotIndices = null;
        for (int i = 0; i < total; i++) {
            Upsert op = operations.get(i);
            int slot = redis.clients.jedis.util.JedisClusterCRC16.getSlot(op.entityKey());
            boolean sameSlot = redis.clients.jedis.util.JedisClusterCRC16.getSlot(op.versionKey()) == slot
                    && redis.clients.jedis.util.JedisClusterCRC16.getSlot(op.tombstoneKey()) == slot
                    && (!hasDurKeys || redis.clients.jedis.util.JedisClusterCRC16.getSlot(op.durabilityKey()) == slot);
            if (sameSlot) {
                bySlot.computeIfAbsent(slot, ignored -> new ArrayList<>()).add(i);
            } else {
                if (crossSlotIndices == null) crossSlotIndices = new ArrayList<>();
                crossSlotIndices.add(i);
            }
        }
        if (bySlot.size() == 1 && crossSlotIndices == null) {
            return executeSameSlotChunks(operations, hasDurKeys);
        }
        Boolean[] out = new Boolean[total];
        for (ArrayList<Integer> indices : bySlot.values()) {
            ArrayList<Upsert> slotOps = new ArrayList<>(indices.size());
            for (int idx : indices) slotOps.add(operations.get(idx));
            List<Boolean> slotRes = executeSameSlotChunks(slotOps, hasDurKeys);
            for (int j = 0; j < indices.size(); j++) {
                out[indices.get(j)] = slotRes.get(j);
            }
        }
        if (crossSlotIndices != null) {
            ArrayList<Upsert> crossOps = new ArrayList<>(crossSlotIndices.size());
            for (int idx : crossSlotIndices) crossOps.add(operations.get(idx));
            List<Boolean> crossRes = upsertBatchFallbackPipeline(crossOps, hasDurKeys);
            for (int j = 0; j < crossSlotIndices.size(); j++) {
                out[crossSlotIndices.get(j)] = crossRes.get(j);
            }
        }
        return java.util.Arrays.asList(out);
    }

    private List<Boolean> executeSameSlotChunks(List<Upsert> operations, boolean hasDurKeys) {
        int total = operations.size();
        ArrayList<Boolean> results = new ArrayList<>(total);
        int stride = hasDurKeys ? 4 : 3;
        for (int start = 0; start < total; start += BATCH_CHUNK_SIZE) {
            int end = Math.min(total, start + BATCH_CHUNK_SIZE);
            List<Upsert> chunk = operations.subList(start, end);
            int n = chunk.size();
            ArrayList<String> keys = new ArrayList<>(n * stride);
            ArrayList<String> args = new ArrayList<>(2 + n * 3);
            args.add(Integer.toString(n));
            args.add(hasDurKeys ? "1" : "0");
            for (int i = 0; i < n; i++) {
                Upsert op = chunk.get(i);
                keys.add(op.entityKey());
                keys.add(op.versionKey());
                keys.add(op.tombstoneKey());
                if (hasDurKeys) keys.add(op.durabilityKey());
                args.add(Long.toString(op.version()));
                args.add(op.payload());
                args.add(Long.toString(Math.max(0L, op.ttlSeconds())));
            }
            Object raw;
            try {
                raw = jedis.eval(UPSERT_BATCH_SCRIPT, keys, args);
            } catch (RuntimeException fallback) {
                results.addAll(upsertBatchFallbackPipeline(chunk, hasDurKeys));
                continue;
            }
            if (raw instanceof String bits && bits.length() == n) {
                for (int i = 0; i < n; i++) {
                    boolean accepted = bits.charAt(i) == '1';
                    results.add(accepted);
                    if (accepted && hasDurKeys) {
                        Upsert op = chunk.get(i);
                        LocalDurabilitySignals.advance(jedis.commands(), op.durabilityKey(), op.version());
                    }
                }
            } else {
                results.addAll(upsertBatchFallbackPipeline(chunk, hasDurKeys));
            }
        }
        return List.copyOf(results);
    }

    private boolean upsertSingle(Upsert op, boolean hasDurKeys) {
        if (hasDurKeys) {
            List<String> keys = List.of(op.entityKey(), op.versionKey(), op.tombstoneKey(), op.durabilityKey());
            List<String> args = List.of("1", "1", Long.toString(op.version()), op.payload(),
                    Long.toString(Math.max(0L, op.ttlSeconds())));
            try {
                Object raw = jedis.eval(UPSERT_BATCH_SCRIPT, keys, args);
                if (raw instanceof String bits && bits.length() == 1) {
                    return bits.charAt(0) == '1';
                }
            } catch (RuntimeException ignored) {
                // Fall back to standard upsert + separate durability advance below.
            }
        }
        boolean ok = upsert(op.entityKey(), op.versionKey(), op.tombstoneKey(),
                op.payload(), op.version(), op.ttlSeconds());
        if (ok && hasDurKeys) {
            new RedisDurabilityTracker(jedis, new RedisKeyStrategy()).advanceBatchKeys(
                    List.of(op.durabilityKey()), List.of(op.version()));
        }
        return ok;
    }

    private List<Boolean> upsertBatchFallbackPipeline(List<Upsert> operations, boolean advanceDurability) {
        boolean useEvalsha = RedisScriptCache.supportsEvalsha(jedis.commands());
        String sha1 = useEvalsha ? RedisScriptCache.sha1Hex(UPSERT_SCRIPT) : null;
        ArrayList<Response<Object>> responses = new ArrayList<>(operations.size());
        try (AbstractPipeline pipeline = jedis.pipeline()) {
            for (Upsert operation : operations) {
                List<String> keys = List.of(
                        operation.entityKey(),
                        operation.versionKey(),
                        operation.tombstoneKey());
                List<String> args = List.of(
                        String.valueOf(operation.version()),
                        operation.payload(),
                        String.valueOf(Math.max(0, operation.ttlSeconds())));
                responses.add(
                        useEvalsha
                                ? pipeline.evalsha(sha1, keys, args)
                                : pipeline.eval(UPSERT_SCRIPT, keys, args));
            }
            pipeline.sync();
        }
        ArrayList<Boolean> results = new ArrayList<>(responses.size());
        ArrayList<String> durKeys = advanceDurability ? new ArrayList<>(operations.size()) : null;
        ArrayList<Long> durVersions = advanceDurability ? new ArrayList<>(operations.size()) : null;
        for (int i = 0; i < responses.size(); i++) {
            Object raw;
            try {
                raw = responses.get(i).get();
            } catch (redis.clients.jedis.exceptions.JedisNoScriptException
                    | redis.clients.jedis.exceptions.JedisAccessControlException fallback) {
                Upsert op = operations.get(i);
                raw = jedis.eval(
                        UPSERT_SCRIPT,
                        List.of(op.entityKey(), op.versionKey(), op.tombstoneKey()),
                        List.of(
                                String.valueOf(op.version()),
                                op.payload(),
                                String.valueOf(Math.max(0, op.ttlSeconds()))));
            }
            boolean ok = accepted(raw);
            results.add(ok);
            if (ok && advanceDurability && operations.get(i).durabilityKey() != null) {
                durKeys.add(operations.get(i).durabilityKey());
                durVersions.add(operations.get(i).version());
            }
        }
        if (durKeys != null && !durKeys.isEmpty()) {
            new RedisDurabilityTracker(jedis, new RedisKeyStrategy()).advanceBatchKeys(durKeys, durVersions);
        }
        return List.copyOf(results);
    }

    boolean delete(
            String entityKey,
            String versionKey,
            String tombstoneKey,
            long version,
            int tombstoneTtlSeconds) {
        Object result =
                jedis.eval(
                        DELETE_SCRIPT,
                        List.of(entityKey, versionKey, tombstoneKey),
                        List.of(
                                String.valueOf(version),
                                String.valueOf(Math.max(0, tombstoneTtlSeconds))));
        return accepted(result);
    }

    private static boolean accepted(Object result) {
        return result instanceof Number number && number.longValue() == 1L;
    }

    record Upsert(
            String entityKey,
            String versionKey,
            String tombstoneKey,
            String durabilityKey,
            String payload,
            long version,
            long ttlSeconds) {
        Upsert(
                String entityKey,
                String versionKey,
                String tombstoneKey,
                String payload,
                long version,
                long ttlSeconds) {
            this(entityKey, versionKey, tombstoneKey, null, payload, version, ttlSeconds);
        }
    }
}
