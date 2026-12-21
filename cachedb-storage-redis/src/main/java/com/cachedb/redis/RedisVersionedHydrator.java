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
            local readKeys = {}
            local rLen = 0
            for i = 1, n do
                local kBase = (i - 1) * stride
                rLen = rLen + 1; readKeys[rLen] = KEYS[kBase + 2]
                rLen = rLen + 1; readKeys[rLen] = KEYS[kBase + 3]
                if withDur then
                    rLen = rLen + 1; readKeys[rLen] = KEYS[kBase + 4]
                end
            end
            local snap = redis.call('MGET', unpack(readKeys))
            local readStride = withDur and 3 or 2
            local out = {}
            local msetArgs = {}
            local mLen = 0
            local delTombstones = {}
            local dLen = 0
            local seenVer = {}
            local seenTombCleared = {}
            local seenDur = {}
            for i = 1, n do
                local kBase = (i - 1) * stride
                local rBase = (i - 1) * readStride
                local aBase = 2 + (i - 1) * 3
                local incoming = tonumber(ARGV[aBase + 1])
                if not incoming or incoming <= 0 then
                    return redis.error_reply('incoming version must be greater than zero')
                end
                local verKey = KEYS[kBase + 2]
                local tombKey = KEYS[kBase + 3]
                local currentVersion = seenVer[verKey]
                if currentVersion == nil then
                    currentVersion = tonumber(snap[rBase + 1] or '0') or 0
                end
                local tombRaw = snap[rBase + 2]
                local tombstoneVersion = seenTombCleared[tombKey] and 0 or (tonumber(tombRaw or '0') or 0)
                if tombstoneVersion >= incoming or currentVersion > incoming then
                    out[i] = '0'
                else
                    local ttl = tonumber(ARGV[aBase + 3])
                    if ttl > 0 then
                        redis.call('SET', KEYS[kBase + 1], ARGV[aBase + 2], 'EX', ARGV[aBase + 3])
                    else
                        mLen = mLen + 1; msetArgs[mLen] = KEYS[kBase + 1]
                        mLen = mLen + 1; msetArgs[mLen] = ARGV[aBase + 2]
                    end
                    mLen = mLen + 1; msetArgs[mLen] = verKey
                    mLen = mLen + 1; msetArgs[mLen] = ARGV[aBase + 1]
                    seenVer[verKey] = incoming
                    if tombRaw and not seenTombCleared[tombKey] then
                        dLen = dLen + 1; delTombstones[dLen] = tombKey
                    end
                    seenTombCleared[tombKey] = true
                    if withDur then
                        local durKey = KEYS[kBase + 4]
                        local curDur = seenDur[durKey]
                        if curDur == nil then
                            curDur = tonumber(snap[rBase + 3] or '0') or 0
                        end
                        if incoming > curDur then
                            mLen = mLen + 1; msetArgs[mLen] = durKey
                            mLen = mLen + 1; msetArgs[mLen] = ARGV[aBase + 1]
                            seenDur[durKey] = incoming
                        end
                    end
                    out[i] = '1'
                end
            end
            if mLen > 0 then
                redis.call('MSET', unpack(msetArgs))
            end
            if dLen > 0 then
                redis.call('DEL', unpack(delTombstones))
            end
            return table.concat(out)
            """;

    private static final String UPSERT_BATCH_SHA1 = RedisScriptCache.sha1Hex(UPSERT_BATCH_SCRIPT);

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

    /**
     * Single-entity hydration fusing version-guarded upsert and monotonic durability advancement
     * into 1 RTT when keys share a Redis slot (falling back cleanly to 2 RTTs on cross-slot).
     */
    boolean upsertSingleWithDurability(
            String entityKey,
            String versionKey,
            String tombstoneKey,
            String durabilityKey,
            String payload,
            long version,
            long ttlSeconds) {
        boolean sameSlot = durabilityKey != null;
        if (sameSlot && jedis.clustered()) {
            int slot = redis.clients.jedis.util.JedisClusterCRC16.getSlot(entityKey);
            sameSlot = redis.clients.jedis.util.JedisClusterCRC16.getSlot(versionKey) == slot
                    && redis.clients.jedis.util.JedisClusterCRC16.getSlot(tombstoneKey) == slot
                    && redis.clients.jedis.util.JedisClusterCRC16.getSlot(durabilityKey) == slot;
        }
        Upsert op = new Upsert(entityKey, versionKey, tombstoneKey, durabilityKey, payload, version, ttlSeconds);
        boolean ok = upsertSingle(op, sameSlot);
        if (ok && durabilityKey != null) {
            if (!sameSlot) {
                new RedisDurabilityTracker(jedis, new RedisKeyStrategy()).advanceBatchKeys(
                        List.of(durabilityKey), List.of(version));
            }
            LocalDurabilitySignals.advance(jedis.commands(), durabilityKey, version);
        }
        return ok;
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

    private record ChunkCall(
            List<Upsert> chunk,
            int[] originalIndices,
            ArrayList<String> keys,
            ArrayList<String> args) {}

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
        // Cluster mode: group rows whose keys all land on the same slot into pipelined batched EVALSHAs.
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
        ArrayList<ChunkCall> calls = new ArrayList<>(bySlot.size());
        for (ArrayList<Integer> indices : bySlot.values()) {
            int slotSize = indices.size();
            for (int start = 0; start < slotSize; start += BATCH_CHUNK_SIZE) {
                int end = Math.min(slotSize, start + BATCH_CHUNK_SIZE);
                int n = end - start;
                ArrayList<Upsert> chunk = new ArrayList<>(n);
                int[] origIdx = new int[n];
                for (int j = 0; j < n; j++) {
                    int oi = indices.get(start + j);
                    origIdx[j] = oi;
                    chunk.add(operations.get(oi));
                }
                calls.add(buildChunkCall(chunk, origIdx, hasDurKeys));
            }
        }
        executeChunkCalls(calls, hasDurKeys, out);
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

    private ChunkCall buildChunkCall(List<Upsert> chunk, int[] originalIndices, boolean hasDurKeys) {
        int n = chunk.size();
        int stride = hasDurKeys ? 4 : 3;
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
        return new ChunkCall(chunk, originalIndices, keys, args);
    }

    private List<Boolean> executeSameSlotChunks(List<Upsert> operations, boolean hasDurKeys) {
        int total = operations.size();
        Boolean[] out = new Boolean[total];
        int chunkCount = (total + BATCH_CHUNK_SIZE - 1) / BATCH_CHUNK_SIZE;
        ArrayList<ChunkCall> calls = new ArrayList<>(chunkCount);
        for (int start = 0; start < total; start += BATCH_CHUNK_SIZE) {
            int end = Math.min(total, start + BATCH_CHUNK_SIZE);
            List<Upsert> chunk = operations.subList(start, end);
            int[] origIdx = new int[end - start];
            for (int i = 0; i < origIdx.length; i++) origIdx[i] = start + i;
            calls.add(buildChunkCall(chunk, origIdx, hasDurKeys));
        }
        executeChunkCalls(calls, hasDurKeys, out);
        return java.util.Arrays.asList(out);
    }

    private void executeChunkCalls(List<ChunkCall> calls, boolean hasDurKeys, Boolean[] out) {
        if (calls.isEmpty()) {
            return;
        }
        if (calls.size() == 1) {
            ChunkCall c = calls.get(0);
            Object raw = null;
            try {
                raw = jedis.eval(UPSERT_BATCH_SCRIPT, c.keys(), c.args());
            } catch (RuntimeException fallback) {
                raw = null;
            }
            applyChunkResult(c, raw, hasDurKeys, out);
            return;
        }
        boolean useEvalsha = RedisScriptCache.supportsEvalsha(jedis.commands());
        AbstractPipeline pipe = null;
        try {
            pipe = jedis.pipeline();
        } catch (RuntimeException ignored) {
            pipe = null;
        }
        if (pipe == null) {
            for (int i = 0; i < calls.size(); i++) {
                ChunkCall c = calls.get(i);
                Object raw = null;
                try {
                    raw = jedis.eval(UPSERT_BATCH_SCRIPT, c.keys(), c.args());
                } catch (RuntimeException fallback) {
                    raw = null;
                }
                applyChunkResult(c, raw, hasDurKeys, out);
            }
            return;
        }
        ArrayList<Response<Object>> responses = new ArrayList<>(calls.size());
        boolean synced = false;
        try (AbstractPipeline activePipe = pipe) {
            for (int i = 0; i < calls.size(); i++) {
                ChunkCall c = calls.get(i);
                responses.add(useEvalsha
                        ? activePipe.evalsha(UPSERT_BATCH_SHA1, c.keys(), c.args())
                        : activePipe.eval(UPSERT_BATCH_SCRIPT, c.keys(), c.args()));
            }
            activePipe.sync();
            synced = true;
        } catch (UnsupportedOperationException unsupported) {
            synced = false;
        }
        if (!synced) {
            for (int i = 0; i < calls.size(); i++) {
                ChunkCall c = calls.get(i);
                Object raw = null;
                try {
                    raw = jedis.eval(UPSERT_BATCH_SCRIPT, c.keys(), c.args());
                } catch (RuntimeException fallback) {
                    raw = null;
                }
                applyChunkResult(c, raw, hasDurKeys, out);
            }
            return;
        }
        for (int i = 0; i < calls.size(); i++) {
            ChunkCall c = calls.get(i);
            Object raw;
            try {
                raw = responses.get(i).get();
            } catch (redis.clients.jedis.exceptions.JedisNoScriptException
                    | redis.clients.jedis.exceptions.JedisAccessControlException missing) {
                try {
                    raw = jedis.eval(UPSERT_BATCH_SCRIPT, c.keys(), c.args());
                } catch (RuntimeException fallback) {
                    raw = null;
                }
            } catch (RuntimeException fallback) {
                raw = null;
            }
            applyChunkResult(c, raw, hasDurKeys, out);
        }
    }

    private void applyChunkResult(ChunkCall call, Object raw, boolean hasDurKeys, Boolean[] out) {
        List<Upsert> chunk = call.chunk();
        int[] origIdx = call.originalIndices();
        int n = chunk.size();
        if (raw instanceof String bits && bits.length() == n) {
            for (int i = 0; i < n; i++) {
                boolean accepted = bits.charAt(i) == '1';
                out[origIdx[i]] = accepted;
                if (accepted && hasDurKeys) {
                    Upsert op = chunk.get(i);
                    LocalDurabilitySignals.advance(jedis.commands(), op.durabilityKey(), op.version());
                }
            }
            return;
        }
        List<Boolean> fallbackRes = upsertBatchFallbackPipeline(chunk, hasDurKeys);
        for (int i = 0; i < n; i++) {
            out[origIdx[i]] = fallbackRes.get(i);
        }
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
