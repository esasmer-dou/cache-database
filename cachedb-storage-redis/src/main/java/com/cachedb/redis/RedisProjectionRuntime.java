package com.reactor.cachedb.redis;

import com.reactor.cachedb.core.cache.CachePolicy;
import com.reactor.cachedb.core.model.EntityCodec;
import com.reactor.cachedb.core.model.EntityMetadata;
import com.reactor.cachedb.core.projection.EntityProjectionBinding;

import redis.clients.jedis.AbstractPipeline;
import redis.clients.jedis.JedisPooled;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.concurrent.locks.ReentrantLock;

final class RedisProjectionRuntime<P, ID> {

    private final RedisClientOperations jedis;
    private final EntityMetadata<P, ID> metadata;
    private final EntityCodec<P> codec;
    private final RedisKeyStrategy keyStrategy;
    private final CachePolicy cachePolicy;
    private final RedisQueryIndexManager<P, ID> queryIndexManager;
    private final EntityProjectionBinding<?, P, ID> binding;
    private final RedisBinaryKeyPrefixes binaryKeys;
    private final ReentrantLock invalidatorLock = new ReentrantLock();
    private volatile Runnable queryCacheInvalidator;
    private volatile boolean purgeQueryCacheOwnershipAmbiguous;
    private RedisProjectionRefreshQueue asyncQueue;

    RedisProjectionRuntime<P,ID> withAsyncQueue(RedisProjectionRefreshQueue queue) { asyncQueue=queue;return this; }

    private boolean enqueueAsync(Collection<P> projections) {
        if (!binding.projection().refreshMode().isAsync()) return false;
        if (asyncQueue==null) throw new IllegalStateException("Async projection requires its durable refresh queue");
        if (projections.size()>10_000) throw new IllegalArgumentException("Async projection warm limit exceeds 10000 rows");
        var ids=new ArrayList<ID>();
        for (P projection:projections) if (projection!=null) ids.add(metadata.idAccessor().apply(projection));
        var checked=RedisBulkDeleteExecutor.copyIds(ids);
        for (int start=0;start<checked.size();start+=128)
            asyncQueue.enqueueUpsertBatch(binding.entityName(),java.util.List.of(binding.projection().name()),
                    checked.subList(start,Math.min(checked.size(),start+128)));
        return true;
    }

    RedisProjectionRuntime(
            JedisPooled jedis,
            EntityMetadata<P, ID> metadata,
            EntityCodec<P> codec,
            RedisKeyStrategy keyStrategy,
            CachePolicy cachePolicy,
            RedisQueryIndexManager<P, ID> queryIndexManager,
            EntityProjectionBinding<?, P, ID> binding) {
        this(
                JedisPooledOperations.of(jedis),
                metadata,
                codec,
                keyStrategy,
                cachePolicy,
                queryIndexManager,
                binding);
    }

    RedisProjectionRuntime(
            RedisClientOperations jedis,
            EntityMetadata<P, ID> metadata,
            EntityCodec<P> codec,
            RedisKeyStrategy keyStrategy,
            CachePolicy cachePolicy,
            RedisQueryIndexManager<P, ID> queryIndexManager,
            EntityProjectionBinding<?, P, ID> binding) {
        this.jedis = jedis;
        com.reactor.cachedb.core.protection.TenantProtectionGate.requireLegacy(metadata);
        this.metadata = metadata;
        this.codec = codec;
        this.keyStrategy = keyStrategy;
        this.cachePolicy = cachePolicy;
        this.queryIndexManager = queryIndexManager;
        this.binding = binding;
        this.binaryKeys = RedisBinaryKeyPrefixes.forStandardLayout(keyStrategy, metadata.redisNamespace());
    }

    /** Caller must attest the complete schema and a same-source-ID, single-owner projection contract. */
    RedisPurgeTarget purgeTarget(boolean reviewedIdentityPreserving, boolean mixedOwnership) {
        if (mixedOwnership || !reviewedIdentityPreserving || purgeQueryCacheOwnershipAmbiguous) throw RedisIdentityPurgeParticipant.incomplete();
        return new RedisPurgeTarget(queryIndexManager.purgeLayout(), java.util.List.of(), null, true, true,
                id -> {
                    if (purgeQueryCacheOwnershipAmbiguous) throw RedisIdentityPurgeParticipant.incomplete();
                    queryIndexManager.purgeInvalidateLocalStatistics();
                    Runnable invalidator = queryCacheInvalidator;
                    if (invalidator != null) invalidator.run();
                });
    }

    EntityMetadata<P, ID> metadata() {
        return metadata;
    }

    RedisClientOperations jedis() {
        return jedis;
    }

    EntityCodec<P> codec() {
        return codec;
    }

    RedisQueryIndexManager<P, ID> queryIndexManager() {
        return queryIndexManager;
    }

    EntityProjectionBinding<?, P, ID> binding() {
        return binding;
    }

    String sortedIndexKey(String column) {
        return keyStrategy.indexSortKey(metadata.redisNamespace(), column);
    }

    String payloadKey(ID id) {
        return keyStrategy.entityKey(metadata.redisNamespace(), id);
    }

    String payloadKey(String rawId) {
        return keyStrategy.entityKey(metadata.redisNamespace(), rawId);
    }

    String tombstoneKey(ID id) {
        return keyStrategy.tombstoneKey(metadata.redisNamespace(), id);
    }

    String tombstoneKey(String rawId) {
        return keyStrategy.tombstoneKey(metadata.redisNamespace(), rawId);
    }

    String payloadKeyPrefix() {
        return keyStrategy.entityKey(metadata.redisNamespace(), "");
    }

    String tombstoneKeyPrefix() {
        return keyStrategy.tombstoneKey(metadata.redisNamespace(), "");
    }

    byte[] payloadKeyBytes(Object id) {
        return binaryKeys != null
                ? binaryKeys.entityKey(id)
                : RedisBinaryKeyPrefixes.encodeAsciiOrUtf8(keyStrategy.entityKey(metadata.redisNamespace(), id));
    }

    byte[] tombstoneKeyBytes(Object id) {
        return binaryKeys != null
                ? binaryKeys.tombstoneKey(id)
                : RedisBinaryKeyPrefixes.encodeAsciiOrUtf8(keyStrategy.tombstoneKey(metadata.redisNamespace(), id));
    }

    boolean useBinaryWire() {
        return codec.binaryWireCodec() && jedis.supportsBinaryTransport();
    }

    boolean canFuseSyncWrite() {
        return !binding.projection().refreshMode().isAsync()
                && jedis.supportsBatchUpsertPipeline()
                && !queryIndexManager.hasCompositeSortIndexes()
                && queryIndexManager.canPrefetchPriorMeta();
    }

    String indexMetaKey(ID id) {
        return keyStrategy.indexMetaKey(metadata.redisNamespace(), id);
    }

    void appendFusedSyncWrite(
            AbstractPipeline pipeline,
            java.util.List<ID> ids,
            java.util.List<P> projectionsOrNulls,
            java.util.List<java.util.Map<String, String>> priorMetas) {
        if (ids == null || ids.isEmpty()) return;
        long ttlSeconds = cachePolicy.entityTtlSeconds();
        int effectiveTtlSeconds =
                ttlSeconds > 0 ? Math.toIntExact(Math.min(Integer.MAX_VALUE, ttlSeconds)) : 0;
        boolean binary = useBinaryWire();
        java.util.LinkedHashMap<ID, P> upsertEntities = null;
        java.util.LinkedHashMap<ID, java.util.Map<String, Object>> upsertCols = null;
        java.util.LinkedHashMap<ID, java.util.Map<String, String>> upsertPriors = null;
        ArrayList<String> deleteIds = null;
        ArrayList<java.util.Map<String, String>> deletePriors = null;
        for (int i = 0, n = ids.size(); i < n; i++) {
            ID id = ids.get(i);
            P projection = projectionsOrNulls.get(i);
            java.util.Map<String, String> prior = priorMetas != null && i < priorMetas.size() ? priorMetas.get(i) : null;
            if (projection == null) {
                if (binary) {
                    pipeline.del(payloadKeyBytes(id), tombstoneKeyBytes(id));
                } else {
                    pipeline.del(payloadKey(id), tombstoneKey(id));
                }
                if (deleteIds == null) {
                    deleteIds = new ArrayList<>();
                    deletePriors = new ArrayList<>();
                }
                deleteIds.add(String.valueOf(id));
                deletePriors.add(prior);
            } else {
                if (binary) {
                    byte[] keyBytes = payloadKeyBytes(id);
                    byte[] wireBytes = codec.toWireBytes(projection);
                    if (effectiveTtlSeconds > 0) {
                        pipeline.setex(keyBytes, effectiveTtlSeconds, wireBytes);
                    } else {
                        pipeline.set(keyBytes, wireBytes);
                    }
                    pipeline.del(tombstoneKeyBytes(id));
                } else {
                    String encoded = codec.toRedisValue(projection);
                    String pKey = payloadKey(id);
                    if (effectiveTtlSeconds > 0) {
                        pipeline.setex(pKey, effectiveTtlSeconds, encoded);
                    } else {
                        pipeline.set(pKey, encoded);
                    }
                    pipeline.del(tombstoneKey(id));
                }
                if (upsertEntities == null) {
                    upsertEntities = java.util.LinkedHashMap.newLinkedHashMap(n);
                    upsertCols = java.util.LinkedHashMap.newLinkedHashMap(n);
                    upsertPriors = java.util.LinkedHashMap.newLinkedHashMap(n);
                }
                upsertEntities.put(id, projection);
                upsertCols.put(id, com.reactor.cachedb.core.model.DirectEntityColumnMap.viewOrColumns(projection, metadata, codec));
                upsertPriors.put(id, prior);
            }
        }
        if (upsertEntities != null) {
            queryIndexManager.appendBatchMutationsWithPriorMeta(pipeline, upsertEntities, upsertCols, upsertPriors);
        }
        if (deleteIds != null) {
            queryIndexManager.appendRemoveByIdsWithPriorMeta(pipeline, deleteIds, deletePriors);
        }
    }

    void completeFusedSyncWrite() {
        invalidateQueryCache();
    }

    void upsert(P projection) {
        if (enqueueAsync(java.util.List.of(projection))) return;
        ID id = metadata.idAccessor().apply(projection);
        String payloadKey = payloadKey(id);
        String tombstoneKey = tombstoneKey(id);
        long ttlSeconds = cachePolicy.entityTtlSeconds();
        int effectiveTtlSeconds =
                ttlSeconds > 0 ? Math.toIntExact(Math.min(Integer.MAX_VALUE, ttlSeconds)) : 0;
        boolean prefetchMeta = queryIndexManager.canPrefetchPriorMeta() && jedis.supportsBatchUpsertPipeline();
        redis.clients.jedis.Response<java.util.Map<String, String>> metaResp = null;
        if (useBinaryWire()) {
            byte[] keyBytes = payloadKeyBytes(id);
            byte[] wireBytes = codec.toWireBytes(projection);
            byte[] tombstoneBytes = tombstoneKeyBytes(id);
            try (AbstractPipeline pipeline = jedis.pipeline()) {
                if (effectiveTtlSeconds > 0) {
                    pipeline.setex(keyBytes, effectiveTtlSeconds, wireBytes);
                } else {
                    pipeline.set(keyBytes, wireBytes);
                }
                pipeline.del(tombstoneBytes);
                if (prefetchMeta) {
                    metaResp = pipeline.hgetAll(keyStrategy.indexMetaKey(metadata.redisNamespace(), id));
                }
                pipeline.sync();
            }
        } else {
            String encoded = codec.toRedisValue(projection);
            try (AbstractPipeline pipeline = jedis.pipeline()) {
                if (effectiveTtlSeconds > 0) {
                    pipeline.setex(payloadKey, effectiveTtlSeconds, encoded);
                } else {
                    pipeline.set(payloadKey, encoded);
                }
                pipeline.del(tombstoneKey);
                if (prefetchMeta) {
                    metaResp = pipeline.hgetAll(keyStrategy.indexMetaKey(metadata.redisNamespace(), id));
                }
                pipeline.sync();
            }
        }
        if (metaResp != null) {
            java.util.Map<String, Object> cols =
                    com.reactor.cachedb.core.model.DirectEntityColumnMap.viewOrColumns(projection, metadata, codec);
            java.util.HashMap<ID, java.util.Map<String, String>> prior = new java.util.HashMap<>(2);
            prior.put(id, metaResp.get());
            queryIndexManager.withCompositeMutation(() -> {
                queryIndexManager.reindexBatchWithPriorMeta(
                        java.util.Map.of(id, projection), java.util.Map.of(id, cols), prior, null);
                return null;
            });
        } else {
            queryIndexManager.reindex(projection);
        }
        invalidateQueryCache();
    }

    void upsertBatch(Collection<P> projections) {
        if (projections == null || projections.isEmpty()) {
            return;
        }
        if (enqueueAsync(projections)) return;
        ArrayList<P> candidates = new ArrayList<>(projections.size());
        for (P projection : projections) {
            if (projection != null) {
                candidates.add(projection);
            }
        }
        if (candidates.isEmpty()) {
            return;
        }
        long ttlSeconds = cachePolicy.entityTtlSeconds();
        int effectiveTtlSeconds =
                ttlSeconds > 0 ? Math.toIntExact(Math.min(Integer.MAX_VALUE, ttlSeconds)) : 0;
        boolean binary = useBinaryWire();
        boolean prefetchMeta = queryIndexManager.canPrefetchPriorMeta()
                && jedis.supportsBatchUpsertPipeline()
                && candidates.size() <= 10_000;
        java.util.LinkedHashMap<ID, P> unique = prefetchMeta ? java.util.LinkedHashMap.newLinkedHashMap(candidates.size()) : null;
        java.util.LinkedHashMap<ID, java.util.Map<String, Object>> colsById =
                prefetchMeta ? java.util.LinkedHashMap.newLinkedHashMap(candidates.size()) : null;
        java.util.LinkedHashMap<ID, redis.clients.jedis.Response<java.util.Map<String, String>>> metaResps =
                prefetchMeta ? java.util.LinkedHashMap.newLinkedHashMap(candidates.size()) : null;
        String ns = metadata.redisNamespace();
        try (AbstractPipeline pipeline = jedis.pipeline()) {
            for (P projection : candidates) {
                ID id = metadata.idAccessor().apply(projection);
                String payloadKey = payloadKey(id);
                if (binary) {
                    byte[] keyBytes = payloadKeyBytes(id);
                    byte[] wireBytes = codec.toWireBytes(projection);
                    if (effectiveTtlSeconds > 0) {
                        pipeline.setex(keyBytes, effectiveTtlSeconds, wireBytes);
                    } else {
                        pipeline.set(keyBytes, wireBytes);
                    }
                    pipeline.del(tombstoneKeyBytes(id));
                } else {
                    String encoded = codec.toRedisValue(projection);
                    if (effectiveTtlSeconds > 0) {
                        pipeline.setex(payloadKey, effectiveTtlSeconds, encoded);
                    } else {
                        pipeline.set(payloadKey, encoded);
                    }
                    pipeline.del(tombstoneKey(id));
                }
                if (prefetchMeta) {
                    unique.put(id, projection);
                    colsById.put(id, com.reactor.cachedb.core.model.DirectEntityColumnMap.viewOrColumns(projection, metadata, codec));
                    metaResps.computeIfAbsent(id, k -> pipeline.hgetAll(keyStrategy.indexMetaKey(ns, k)));
                }
            }
            pipeline.sync();
        }
        if (prefetchMeta) {
            java.util.HashMap<ID, java.util.Map<String, String>> priorMap = java.util.HashMap.newHashMap(unique.size());
            for (var entry : metaResps.entrySet()) {
                priorMap.put(entry.getKey(), entry.getValue().get());
            }
            queryIndexManager.withCompositeMutation(() -> {
                queryIndexManager.reindexBatchWithPriorMeta(unique, colsById, priorMap, null);
                return null;
            });
        } else {
            queryIndexManager.reindexBatch(candidates);
        }
        invalidateQueryCache();
    }

    void upsertWarmBatch(Collection<P> projections) {
        if (projections == null || projections.isEmpty()) {
            return;
        }
        if (enqueueAsync(projections)) return;
        ArrayList<P> candidates = new ArrayList<>(projections.size());
        for (P projection : projections) {
            if (projection != null) {
                candidates.add(projection);
            }
        }
        if (candidates.isEmpty()) {
            return;
        }
        long ttlSeconds = cachePolicy.entityTtlSeconds();
        int effectiveTtlSeconds =
                ttlSeconds > 0 ? Math.toIntExact(Math.min(Integer.MAX_VALUE, ttlSeconds)) : 0;
        boolean binary = useBinaryWire();
        boolean prefetchMeta = queryIndexManager.canPrefetchPriorMeta() && jedis.supportsBatchUpsertPipeline();
        ArrayList<redis.clients.jedis.Response<java.util.Map<String, String>>> metaResps =
                prefetchMeta ? new ArrayList<>(candidates.size()) : null;
        String ns = metadata.redisNamespace();
        try (AbstractPipeline pipeline = jedis.pipeline()) {
            for (P projection : candidates) {
                ID id = metadata.idAccessor().apply(projection);
                String payloadKey = payloadKey(id);
                if (binary) {
                    byte[] keyBytes = payloadKeyBytes(id);
                    byte[] wireBytes = codec.toWireBytes(projection);
                    if (effectiveTtlSeconds > 0) {
                        pipeline.setex(keyBytes, effectiveTtlSeconds, wireBytes);
                    } else {
                        pipeline.set(keyBytes, wireBytes);
                    }
                    pipeline.del(tombstoneKeyBytes(id));
                } else {
                    String encoded = codec.toRedisValue(projection);
                    if (effectiveTtlSeconds > 0) {
                        pipeline.setex(payloadKey, effectiveTtlSeconds, encoded);
                    } else {
                        pipeline.set(payloadKey, encoded);
                    }
                    pipeline.del(tombstoneKey(id));
                }
                if (prefetchMeta) {
                    metaResps.add(pipeline.hgetAll(keyStrategy.indexMetaKey(ns, id)));
                }
            }
            pipeline.sync();
        }
        if (prefetchMeta) {
            ArrayList<java.util.Map<String, String>> priors = new ArrayList<>(candidates.size());
            for (int i = 0; i < metaResps.size(); i++) {
                priors.add(metaResps.get(i).get());
            }
            queryIndexManager.withCompositeMutation(() -> {
                queryIndexManager.reindexProjectionWarmBatchWithPriorMeta(candidates, priors);
                return null;
            });
        } else {
            queryIndexManager.reindexProjectionWarmBatch(candidates);
        }
        invalidateQueryCache();
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    boolean reconcile(String rawId, EntityMetadata<?,?> parentMetadata,
            RedisProjectionMutationFence.Parent parent, P projection) {
        com.reactor.cachedb.core.protection.TenantProtectionGate.requireLegacy(parentMetadata);
        if (projection != null && !rawId.equals(String.valueOf(metadata.idAccessor().apply(projection))))
            throw new IllegalArgumentException("Async projection must preserve the parent identity");
        return queryIndexManager.withCompositeMutation(() -> {
            long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
            java.util.Map<String, String> prior = jedis.commands().hgetAll(
                    keyStrategy.indexMetaKey(metadata.redisNamespace(), rawId));
            if (prior == null) prior = java.util.Map.of();
            var commands=new ArrayList<java.util.List<String>>();
            if (projection == null) {
                commands.addAll(queryIndexManager.bulkDeleteCommands(rawId,prior));
                commands.add(java.util.List.of("DEL",payloadKey(rawId)));
                commands.add(java.util.List.of("DEL",tombstoneKey(rawId)));
            } else {
                try (var buffer=new RedisProjectionCommandBuffer()) {
                    String encoded=java.util.Objects.requireNonNull(codec.toRedisValue(projection),"projection payload");
                    if (com.reactor.cachedb.core.codec.Utf8Length.of(encoded)>RedisProjectionCommandBuffer.MAX_BYTES)
                        throw new IllegalArgumentException("Projection payload exceeds 16 MiB before transport encoding");
                    long ttl=cachePolicy.entityTtlSeconds();
                    if (ttl>0) buffer.setex(payloadKey(rawId),Math.toIntExact(Math.min(Integer.MAX_VALUE,ttl)),encoded);
                    else buffer.set(payloadKey(rawId),encoded);
                    buffer.del(tombstoneKey(rawId));
                    commands.addAll(buffer.commands());
                }
                commands.addAll(queryIndexManager.projectionUpsertCommands(projection,prior,parent.owner()));
            }
            RedisBulkDeleteExecutor.checkDeadline(deadline);
            boolean applied=RedisProjectionMutationFence.commit(jedis,keyStrategy,parentMetadata,rawId,parent,commands);
            if (applied) { queryIndexManager.bulkDeleteObserved();invalidateQueryCache(); }
            return applied;
        });
    }

    record ReconcileItem<P>(
            String rawId,
            RedisProjectionMutationFence.Parent parent,
            java.util.Map<String, String> priorMeta,
            P projection) {}

    /**
     * Batched reconciliation for async projection refresh bursts: builds commands for all items in
     * a single composite mutation scope and commits them in 1 pipelined RTT.
     */
    java.util.List<RedisProjectionMutationFence.CommitOutcome> reconcileBatch(
            EntityMetadata<?, ?> parentMetadata, java.util.List<ReconcileItem<P>> items) {
        com.reactor.cachedb.core.protection.TenantProtectionGate.requireLegacy(parentMetadata);
        int n = items.size();
        if (n == 0) return java.util.List.of();
        return queryIndexManager.withCompositeMutation(() -> {
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
            RedisProjectionMutationFence.CommitOutcome[] results = new RedisProjectionMutationFence.CommitOutcome[n];
            ArrayList<Integer> commitIndices = new ArrayList<>(n);
            ArrayList<RedisProjectionMutationFence.CommitItem> commitItems = new ArrayList<>(n);
            long ttl = cachePolicy.entityTtlSeconds();
            for (int i = 0; i < n; i++) {
                ReconcileItem<P> item = items.get(i);
                String rawId = item.rawId();
                P projection = item.projection();
                try {
                    if (projection != null && !rawId.equals(String.valueOf(metadata.idAccessor().apply(projection)))) {
                        throw new IllegalArgumentException("Async projection must preserve the parent identity");
                    }
                    java.util.Map<String, String> prior = item.priorMeta() == null ? java.util.Map.of() : item.priorMeta();
                    var commands = new ArrayList<java.util.List<String>>();
                    if (projection == null) {
                        commands.addAll(queryIndexManager.bulkDeleteCommands(rawId, prior));
                        commands.add(java.util.List.of("DEL", payloadKey(rawId)));
                        commands.add(java.util.List.of("DEL", tombstoneKey(rawId)));
                    } else {
                        try (var buffer = new RedisProjectionCommandBuffer()) {
                            String encoded = java.util.Objects.requireNonNull(codec.toRedisValue(projection), "projection payload");
                            if (com.reactor.cachedb.core.codec.Utf8Length.of(encoded) > RedisProjectionCommandBuffer.MAX_BYTES) {
                                throw new IllegalArgumentException("Projection payload exceeds 16 MiB before transport encoding");
                            }
                            if (ttl > 0) buffer.setex(payloadKey(rawId), Math.toIntExact(Math.min(Integer.MAX_VALUE, ttl)), encoded);
                            else buffer.set(payloadKey(rawId), encoded);
                            buffer.del(tombstoneKey(rawId));
                            commands.addAll(buffer.commands());
                        }
                        commands.addAll(queryIndexManager.projectionUpsertCommands(projection, prior, item.parent().owner()));
                    }
                    commitIndices.add(i);
                    commitItems.add(new RedisProjectionMutationFence.CommitItem(rawId, item.parent(), commands));
                } catch (RuntimeException failure) {
                    results[i] = new RedisProjectionMutationFence.CommitOutcome(false, failure);
                }
            }
            RedisBulkDeleteExecutor.checkDeadline(deadline);
            boolean anyApplied = false;
            if (!commitItems.isEmpty()) {
                var committed = RedisProjectionMutationFence.commitBatch(jedis, keyStrategy, parentMetadata, commitItems);
                for (int k = 0; k < commitIndices.size(); k++) {
                    var outcome = committed.get(k);
                    results[commitIndices.get(k)] = outcome;
                    if (outcome.applied()) anyApplied = true;
                }
            }
            if (anyApplied) {
                queryIndexManager.bulkDeleteObserved();
                invalidateQueryCache();
            }
            return java.util.Arrays.asList(results);
        });
    }

    void deleteBatch(java.util.Map<ID,Long> versions, String parentNamespace, long deadline) {
        if (versions.isEmpty()) return;
        RedisBulkDeleteExecutor.removeProjection(jedis, metadata, keyStrategy, queryIndexManager,
                versions, parentNamespace, deadline);
        invalidateQueryCache();
    }

    void delete(ID id) {
        if (binding.projection().refreshMode().isAsync()) {
            if (asyncQueue==null) throw new IllegalStateException("Async projection requires its durable refresh queue");
            asyncQueue.enqueueDelete(binding.entityName(),binding.projection().name(),id);return;
        }
        if (jedis.supportsBatchUpsertPipeline()) {
            String idVal = String.valueOf(id);
            redis.clients.jedis.Response<java.util.Map<String, String>> metaResp;
            try (AbstractPipeline pipeline = jedis.pipeline()) {
                pipeline.del(payloadKey(idVal), tombstoneKey(idVal));
                metaResp = pipeline.hgetAll(keyStrategy.indexMetaKey(metadata.redisNamespace(), idVal));
                pipeline.sync();
            }
            queryIndexManager.removeByIdsWithPriorMeta(java.util.List.of(idVal), java.util.List.of(metaResp.get()));
        } else {
            jedis.commands().del(payloadKey(id), tombstoneKey(id));
            queryIndexManager.removeById(id);
        }
        invalidateQueryCache();
    }

    void deleteBatch(Collection<ID> ids) {
        if (ids == null || ids.isEmpty()) {
            return;
        }
        if (binding.projection().refreshMode().isAsync()) {
            if (asyncQueue == null) throw new IllegalStateException("Async projection requires its durable refresh queue");
            ArrayList<ID> nonNullIds = new ArrayList<>(ids.size());
            for (ID id : ids) {
                if (id != null) nonNullIds.add(id);
            }
            if (!nonNullIds.isEmpty()) {
                asyncQueue.enqueueDeleteBatch(
                        binding.entityName(), java.util.List.of(binding.projection().name()), nonNullIds);
            }
            return;
        }
        ArrayList<String> idVals = new ArrayList<>(ids.size());
        for (ID id : ids) {
            if (id != null) idVals.add(String.valueOf(id));
        }
        if (idVals.isEmpty()) {
            return;
        }
        if (idVals.size() == 1) {
            delete(ids.iterator().next());
            return;
        }
        String ns = metadata.redisNamespace();
        ArrayList<redis.clients.jedis.Response<java.util.Map<String, String>>> metaResps =
                new ArrayList<>(idVals.size());
        try (AbstractPipeline pipeline = jedis.pipeline()) {
            for (int i = 0; i < idVals.size(); i++) {
                String idVal = idVals.get(i);
                pipeline.del(payloadKey(idVal), tombstoneKey(idVal));
                metaResps.add(pipeline.hgetAll(keyStrategy.indexMetaKey(ns, idVal)));
            }
            pipeline.sync();
        }
        ArrayList<java.util.Map<String, String>> priors = new ArrayList<>(idVals.size());
        for (int i = 0; i < metaResps.size(); i++) {
            priors.add(metaResps.get(i).get());
        }
        queryIndexManager.removeByIdsWithPriorMeta(idVals, priors);
        invalidateQueryCache();
    }

    void attachQueryCacheInvalidator(Runnable invalidator) {
        invalidatorLock.lock();
        try {
            if (queryCacheInvalidator != null && queryCacheInvalidator != invalidator)
                purgeQueryCacheOwnershipAmbiguous = true;
            this.queryCacheInvalidator = invalidator;
        } finally {
            invalidatorLock.unlock();
        }
    }

    private void invalidateQueryCache() {
        Runnable invalidator = queryCacheInvalidator;
        if (invalidator == null) {
            return;
        }
        try {
            invalidator.run();
        } catch (RuntimeException ignored) {
        }
    }
}
