package com.reactor.cachedb.redis;

import redis.clients.jedis.AbstractPipeline;
import redis.clients.jedis.JedisPooled;
import redis.clients.jedis.Response;

import java.util.ArrayList;
import java.util.List;

final class RedisVersionedHydrator {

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
        if (operations.isEmpty()) {
            return List.of();
        }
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
            results.add(accepted(raw));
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
            String payload,
            long version,
            long ttlSeconds) {}
}
