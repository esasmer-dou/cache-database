package com.reactor.cachedb.redis;

import com.reactor.cachedb.core.config.RedisGuardrailConfig;
import com.reactor.cachedb.core.config.WriteBehindConfig;
import com.reactor.cachedb.core.model.WriteOperation;
import com.reactor.cachedb.core.queue.WriteBehindQueue;

import redis.clients.jedis.JedisPooled;
import redis.clients.jedis.params.XAddParams;

import java.util.Map;

public final class RedisWriteBehindQueue implements WriteBehindQueue {

    private static final String ENQUEUE_COMPACTED_SCRIPT =
            """
            local versionNum = tonumber(ARGV[1])
            local checkLimits = ARGV[5] == '1'
            local payloadExists = redis.call('EXISTS', KEYS[1]) == 1
            local currentPending = redis.call('GET', KEYS[2])
            local pendingExists = currentPending ~= false
            if checkLimits then
                local backlogLimit = tonumber(ARGV[6])
                local payloadLimit = tonumber(ARGV[7])
                local pendingLimit = tonumber(ARGV[8])
                if backlogLimit > 0 then
                    local backlog = tonumber(ARGV[9])
                    if backlog < 0 and KEYS[5] then
                        backlog = redis.call('XLEN', KEYS[5])
                    end
                    if backlog >= backlogLimit then
                        redis.call('HINCRBY', KEYS[4], 'hardRejectedWriteCount', 1)
                        return {'ERR', 'write-behind backlog hard limit exceeded: ' .. tostring(backlog)}
                    end
                end
                if (payloadLimit > 0 and not payloadExists) or (pendingLimit > 0 and not pendingExists) then
                    local counts = redis.call('HMGET', KEYS[4], 'payloadCount', 'pendingCount')
                    local payloadCount = tonumber(counts[1] or '0') or 0
                    local pendingCount = tonumber(counts[2] or '0') or 0
                    if payloadLimit > 0 and not payloadExists and payloadCount >= payloadLimit then
                        redis.call('HINCRBY', KEYS[4], 'hardRejectedWriteCount', 1)
                        return {'ERR', 'compaction payload hard limit exceeded: ' .. tostring(payloadCount)}
                    end
                    if pendingLimit > 0 and not pendingExists and pendingCount >= pendingLimit then
                        redis.call('HINCRBY', KEYS[4], 'hardRejectedWriteCount', 1)
                        return {'ERR', 'compaction pending hard limit exceeded: ' .. tostring(pendingCount)}
                    end
                end
            end
            local argCount = #ARGV
            if argCount >= 11 then
                local pos = 10
                while pos <= argCount do
                    local stop = pos + 511
                    if stop > argCount then stop = argCount end
                    redis.call('HSET', KEYS[1], unpack(ARGV, pos, stop))
                    pos = stop + 1
                end
            end
            if not payloadExists then
                redis.call('HINCRBY', KEYS[4], 'payloadCount', 1)
            end
            if not pendingExists then
                redis.call('SET', KEYS[2], ARGV[1])
                redis.call('HINCRBY', KEYS[4], 'pendingCount', 1)
                redis.call('XADD', KEYS[3], '*', 'namespace', ARGV[2], 'id', ARGV[3], 'version', ARGV[1], 'entity', ARGV[4])
            else
                local existingNum = tonumber(currentPending) or 0
                if versionNum > existingNum then
                    redis.call('SET', KEYS[2], ARGV[1])
                end
            end
            return {'OK'}
            """;

    private final RedisClientOperations jedis;
    private final String streamKey;
    private final String compactionStreamKey;
    private final RedisWriteOperationMapper mapper;
    private final int maxColumnsPerOperation;
    private final WriteBehindConfig config;
    private final RedisGuardrailConfig guardrailConfig;
    private final RedisKeyStrategy keyStrategy;

    public RedisWriteBehindQueue(
            JedisPooled jedis,
            String streamKey,
            String compactionStreamKey,
            RedisWriteOperationMapper mapper,
            int maxColumnsPerOperation,
            WriteBehindConfig config,
            RedisGuardrailConfig guardrailConfig,
            RedisKeyStrategy keyStrategy) {
        this(
                JedisPooledOperations.of(jedis),
                streamKey,
                compactionStreamKey,
                mapper,
                maxColumnsPerOperation,
                config,
                guardrailConfig,
                keyStrategy);
    }

    public RedisWriteBehindQueue(
            RedisClientOperations jedis,
            String streamKey,
            String compactionStreamKey,
            RedisWriteOperationMapper mapper,
            int maxColumnsPerOperation,
            WriteBehindConfig config,
            RedisGuardrailConfig guardrailConfig,
            RedisKeyStrategy keyStrategy) {
        this.jedis = jedis;
        this.streamKey = streamKey;
        this.compactionStreamKey = compactionStreamKey;
        this.mapper = mapper;
        this.maxColumnsPerOperation = maxColumnsPerOperation;
        this.config = config;
        this.guardrailConfig = guardrailConfig;
        this.keyStrategy = keyStrategy;
    }

    public RedisWriteBehindQueue(
            JedisPooled jedis,
            String streamKey,
            RedisWriteOperationMapper mapper,
            int maxColumnsPerOperation) {
        this(JedisPooledOperations.of(jedis), streamKey, mapper, maxColumnsPerOperation);
    }

    public RedisWriteBehindQueue(
            RedisClientOperations jedis,
            String streamKey,
            RedisWriteOperationMapper mapper,
            int maxColumnsPerOperation) {
        this(
                jedis,
                streamKey,
                streamKey + ":compaction",
                mapper,
                maxColumnsPerOperation,
                WriteBehindConfig.builder()
                        .streamKey(streamKey)
                        .compactionStreamKey(streamKey + ":compaction")
                        .build(),
                RedisGuardrailConfig.defaults(),
                new RedisKeyStrategy());
    }

    @Override
    public <T, ID> void enqueue(WriteOperation<T, ID> operation) {
        com.reactor.cachedb.core.protection.TenantProtectionGate.requireLegacy(operation.metadata());
        int wireLimit = maxColumnsPerOperation + (com.reactor.cachedb.core.crypto.EncryptedStorageChecks.protectedEntity(operation.metadata()) ? 2 : 0);
        if (operation.type() != com.reactor.cachedb.core.model.OperationType.DELETE)
            com.reactor.cachedb.core.crypto.EncryptedStorageChecks.validateQueuedColumns(operation.metadata(), operation.columns());
        if (operation.columns().size() > wireLimit) {
            throw new IllegalArgumentException(
                    "Operation column count "
                            + operation.columns().size()
                            + " exceeds configured limit "
                            + maxColumnsPerOperation);
        }
        var body = mapper.toBody(operation);
        if (!config.compactionActive()) {
            enforceHardLimits(operation);
            jedis.commands().xadd(keyStrategy.writeStreamKey(streamKey, operation.metadata().redisNamespace()), XAddParams.xAddParams(), body);
            return;
        }
        String targetCompactionStreamKey =
                keyStrategy.compactionStreamKey(
                        compactionStreamKey,
                        operation.metadata().redisNamespace(),
                        operation.id(),
                        config.compactionShardCount());
        String payloadKey =
                keyStrategy.compactionPayloadKey(
                        operation.metadata().redisNamespace(), operation.id());
        String pendingKey =
                keyStrategy.compactionPendingKey(
                        operation.metadata().redisNamespace(), operation.id());
        String statsKey = keyStrategy.compactionStatsKey(operation.metadata().redisNamespace());
        String versionStr = String.valueOf(operation.version());

        if (tryAtomicCompactedEnqueue(
                operation, body, payloadKey, pendingKey, targetCompactionStreamKey, statsKey, versionStr)) {
            return;
        }
        enforceHardLimits(operation);
        redis.clients.jedis.AbstractPipeline pipe = null;
        try {
            pipe = jedis.pipeline();
        } catch (UnsupportedOperationException ignored) {
            pipe = null;
        }
        if (pipe != null) {
            redis.clients.jedis.Response<Boolean> existsResp;
            redis.clients.jedis.Response<Long> setnxResp;
            try (redis.clients.jedis.AbstractPipeline active = pipe) {
                existsResp = active.exists(payloadKey);
                active.hset(payloadKey, body);
                setnxResp = active.setnx(pendingKey, versionStr);
                active.sync();
            }
            boolean payloadExisted = Boolean.TRUE.equals(existsResp.get());
            boolean newlyPending = Long.valueOf(1L).equals(setnxResp.get());
            try (redis.clients.jedis.AbstractPipeline follow = jedis.pipeline()) {
                if (!payloadExisted) {
                    follow.hincrBy(statsKey, "payloadCount", 1L);
                }
                if (newlyPending) {
                    follow.hincrBy(statsKey, "pendingCount", 1L);
                    follow.xadd(
                            targetCompactionStreamKey,
                            XAddParams.xAddParams(),
                            Map.of(
                                    "namespace", operation.metadata().redisNamespace(),
                                    "id", String.valueOf(operation.id()),
                                    "version", versionStr,
                                    "entity", operation.metadata().entityName()));
                } else {
                    follow.set(pendingKey, versionStr);
                }
                follow.sync();
            }
            return;
        }
        boolean payloadExists = jedis.commands().exists(payloadKey);
        jedis.commands().hset(payloadKey, body);
        if (!payloadExists) {
            jedis.commands().hincrBy(statsKey, "payloadCount", 1L);
        }
        if (jedis.commands().setnx(pendingKey, versionStr) == 1L) {
            jedis.commands().hincrBy(statsKey, "pendingCount", 1L);
            jedis.commands()
                    .xadd(
                            targetCompactionStreamKey,
                            XAddParams.xAddParams(),
                            Map.of(
                                    "namespace", operation.metadata().redisNamespace(),
                                    "id", String.valueOf(operation.id()),
                                    "version", versionStr,
                                    "entity", operation.metadata().entityName()));
        } else {
            jedis.commands().set(pendingKey, versionStr);
        }
    }

    private <T, ID> boolean tryAtomicCompactedEnqueue(
            WriteOperation<T, ID> operation,
            Map<String, String> body,
            String payloadKey,
            String pendingKey,
            String targetCompactionStreamKey,
            String statsKey,
            String versionStr) {
        if (jedis.clustered()) {
            int slot = redis.clients.jedis.util.JedisClusterCRC16.getSlot(payloadKey);
            if (redis.clients.jedis.util.JedisClusterCRC16.getSlot(pendingKey) != slot
                    || redis.clients.jedis.util.JedisClusterCRC16.getSlot(targetCompactionStreamKey) != slot
                    || redis.clients.jedis.util.JedisClusterCRC16.getSlot(statsKey) != slot) {
                return false;
            }
        }
        boolean checkLimits = guardrailConfig.enabled() && guardrailConfig.rejectWritesOnHardLimit();
        long backlogLimit = checkLimits ? guardrailConfig.writeBehindBacklogHardLimit() : 0L;
        long payloadLimit = checkLimits ? guardrailConfig.compactionPayloadHardLimit() : 0L;
        long pendingLimit = checkLimits ? guardrailConfig.compactionPendingHardLimit() : 0L;
        String inlineBacklogStreamKey = null;
        long precomputedBacklog = -1L;
        if (backlogLimit > 0L) {
            java.util.List<String> activeKeys = keyStrategy instanceof ClusterHashTagKeyStrategy clusterKeys
                    ? clusterKeys.activeStreamKeys(config)
                    : config.activeStreamKeys();
            if (activeKeys.size() == 1
                    && (!jedis.clustered()
                            || redis.clients.jedis.util.JedisClusterCRC16.getSlot(activeKeys.get(0))
                                    == redis.clients.jedis.util.JedisClusterCRC16.getSlot(payloadKey))) {
                inlineBacklogStreamKey = activeKeys.get(0);
            } else {
                precomputedBacklog = backlogLength();
            }
        }
        java.util.ArrayList<String> keys = new java.util.ArrayList<>(inlineBacklogStreamKey != null ? 5 : 4);
        keys.add(payloadKey);
        keys.add(pendingKey);
        keys.add(targetCompactionStreamKey);
        keys.add(statsKey);
        if (inlineBacklogStreamKey != null) {
            keys.add(inlineBacklogStreamKey);
        }
        java.util.ArrayList<String> args = new java.util.ArrayList<>(9 + body.size() * 2);
        args.add(versionStr);
        args.add(operation.metadata().redisNamespace());
        args.add(String.valueOf(operation.id()));
        args.add(operation.metadata().entityName());
        args.add(checkLimits ? "1" : "0");
        args.add(Long.toString(backlogLimit));
        args.add(Long.toString(payloadLimit));
        args.add(Long.toString(pendingLimit));
        args.add(Long.toString(precomputedBacklog));
        for (Map.Entry<String, String> entry : body.entrySet()) {
            args.add(entry.getKey());
            args.add(entry.getValue() == null ? "" : entry.getValue());
        }
        Object raw;
        try {
            raw = jedis.eval(ENQUEUE_COMPACTED_SCRIPT, keys, args);
        } catch (UnsupportedOperationException
                | redis.clients.jedis.exceptions.JedisAccessControlException fallback) {
            return false;
        }
        if (raw instanceof java.util.List<?> list && !list.isEmpty()) {
            String status = String.valueOf(list.get(0));
            if ("OK".equals(status)) {
                return true;
            }
            if ("ERR".equals(status)) {
                String msg = list.size() > 1 ? String.valueOf(list.get(1)) : "write-behind hard limit exceeded";
                throw new IllegalStateException(msg);
            }
        }
        return false;
    }

    private <T, ID> void enforceHardLimits(WriteOperation<T, ID> operation) {
        if (!guardrailConfig.enabled() || !guardrailConfig.rejectWritesOnHardLimit()) {
            return;
        }
        String statsKey = keyStrategy.compactionStatsKey(operation.metadata().redisNamespace());
        if (guardrailConfig.writeBehindBacklogHardLimit() > 0) {
            long backlog = backlogLength();
            if (backlog >= guardrailConfig.writeBehindBacklogHardLimit()) {
                reject(statsKey, "write-behind backlog hard limit exceeded: " + backlog);
            }
        }
        boolean checkPayload = guardrailConfig.compactionPayloadHardLimit() > 0;
        boolean checkPending = guardrailConfig.compactionPendingHardLimit() > 0;
        if (!checkPayload && !checkPending) {
            return;
        }
        Map<String, String> stats = jedis.commands().hgetAll(statsKey);
        long pendingCount = parseLong(stats.get("pendingCount"));
        long payloadCount = parseLong(stats.get("payloadCount"));
        if (checkPayload && payloadCount >= guardrailConfig.compactionPayloadHardLimit()) {
            String payloadKey = keyStrategy.compactionPayloadKey(
                    operation.metadata().redisNamespace(), operation.id());
            if (!jedis.commands().exists(payloadKey)) {
                reject(statsKey, "compaction payload hard limit exceeded: " + payloadCount);
            }
        }
        if (checkPending && pendingCount >= guardrailConfig.compactionPendingHardLimit()) {
            String pendingKey = keyStrategy.compactionPendingKey(
                    operation.metadata().redisNamespace(), operation.id());
            if (!jedis.commands().exists(pendingKey)) {
                reject(statsKey, "compaction pending hard limit exceeded: " + pendingCount);
            }
        }
    }

    private void reject(String statsKey, String message) {
        jedis.commands().hincrBy(statsKey, "hardRejectedWriteCount", 1L);
        throw new IllegalStateException(message);
    }

    private long backlogLength() {
        return RedisBacklogEstimator.estimateWriteBehindBacklog(jedis, keyStrategy, config);
    }

    private long parseLong(String value) {
        if (value == null || value.isBlank()) {
            return 0L;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException exception) {
            return 0L;
        }
    }
}
