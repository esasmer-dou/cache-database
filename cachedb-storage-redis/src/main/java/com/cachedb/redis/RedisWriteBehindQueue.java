package com.reactor.cachedb.redis;

import com.reactor.cachedb.core.config.RedisGuardrailConfig;
import com.reactor.cachedb.core.config.WriteBehindConfig;
import com.reactor.cachedb.core.model.WriteOperation;
import com.reactor.cachedb.core.queue.WriteBehindQueue;

import redis.clients.jedis.JedisPooled;
import redis.clients.jedis.params.XAddParams;

import java.util.Map;

public final class RedisWriteBehindQueue implements WriteBehindQueue {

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
        enforceHardLimits(operation);
        var body = mapper.toBody(operation);
        if (!config.compactionActive()) {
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

    private <T, ID> void enforceHardLimits(WriteOperation<T, ID> operation) {
        if (!guardrailConfig.enabled() || !guardrailConfig.rejectWritesOnHardLimit()) {
            return;
        }
        String statsKey = keyStrategy.compactionStatsKey(operation.metadata().redisNamespace());
        Map<String, String> stats = jedis.commands().hgetAll(statsKey);
        long pendingCount = parseLong(stats.get("pendingCount"));
        long payloadCount = parseLong(stats.get("payloadCount"));
        long backlog = backlogLength();
        String payloadKey =
                keyStrategy.compactionPayloadKey(
                        operation.metadata().redisNamespace(), operation.id());
        String pendingKey =
                keyStrategy.compactionPendingKey(
                        operation.metadata().redisNamespace(), operation.id());
        boolean newPayload = !jedis.commands().exists(payloadKey);
        boolean newPending = !jedis.commands().exists(pendingKey);

        if (guardrailConfig.writeBehindBacklogHardLimit() > 0
                && backlog >= guardrailConfig.writeBehindBacklogHardLimit()) {
            reject(statsKey, "write-behind backlog hard limit exceeded: " + backlog);
        }
        if (guardrailConfig.compactionPayloadHardLimit() > 0
                && newPayload
                && payloadCount >= guardrailConfig.compactionPayloadHardLimit()) {
            reject(statsKey, "compaction payload hard limit exceeded: " + payloadCount);
        }
        if (guardrailConfig.compactionPendingHardLimit() > 0
                && newPending
                && pendingCount >= guardrailConfig.compactionPendingHardLimit()) {
            reject(statsKey, "compaction pending hard limit exceeded: " + pendingCount);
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
