package com.reactor.cachedb.redis;

import com.reactor.cachedb.core.api.EntityRepository;
import com.reactor.cachedb.core.observe.*;
import com.reactor.cachedb.core.api.ProjectionRepository;
import com.reactor.cachedb.core.api.RepositoryCapabilities;
import com.reactor.cachedb.core.api.RepositoryCapability;
import com.reactor.cachedb.core.cache.CacheAdmissionSource;
import com.reactor.cachedb.core.cache.CachePolicy;
import com.reactor.cachedb.core.cache.PageWindow;
import com.reactor.cachedb.core.change.ExternalChangeHydrationRepository;
import com.reactor.cachedb.core.config.PageCacheConfig;
import com.reactor.cachedb.core.config.QueryIndexConfig;
import com.reactor.cachedb.core.config.ReadShapeGuardrailConfig;
import com.reactor.cachedb.core.config.ReadThroughConfig;
import com.reactor.cachedb.core.config.RedisGuardrailConfig;
import com.reactor.cachedb.core.config.RelationConfig;
import com.reactor.cachedb.core.guardrail.ReadShapeGuardrails;
import com.reactor.cachedb.core.model.EntityCodec;
import com.reactor.cachedb.core.model.EntityMetadata;
import com.reactor.cachedb.core.model.OperationType;
import com.reactor.cachedb.core.model.WriteDependency;
import com.reactor.cachedb.core.model.WriteOperation;
import com.reactor.cachedb.core.model.WriteReceipt;
import com.reactor.cachedb.core.page.EntityByIdLoader;
import com.reactor.cachedb.core.page.EntityPageLoader;
import com.reactor.cachedb.core.page.EntityQueryLoader;
import com.reactor.cachedb.core.page.NoOpEntityByIdLoader;
import com.reactor.cachedb.core.page.NoOpEntityPageLoader;
import com.reactor.cachedb.core.page.NoOpEntityQueryLoader;
import com.reactor.cachedb.core.page.VersionedEntity;
import com.reactor.cachedb.core.page.VersionedEntitySourceLoader;
import com.reactor.cachedb.core.plan.FetchPlan;
import com.reactor.cachedb.core.projection.EntityProjection;
import com.reactor.cachedb.core.projection.EntityProjectionBinding;
import com.reactor.cachedb.core.projection.ProjectionEntityCodec;
import com.reactor.cachedb.core.projection.ProjectionEntityMetadata;
import com.reactor.cachedb.core.query.PartitionedQuerySpec;
import com.reactor.cachedb.core.query.QueryEvaluator;
import com.reactor.cachedb.core.query.QueryExplainPlan;
import com.reactor.cachedb.core.query.QueryFilter;
import com.reactor.cachedb.core.query.QuerySort;
import com.reactor.cachedb.core.query.QuerySpec;
import com.reactor.cachedb.core.queue.PerformanceObservationContext;
import com.reactor.cachedb.core.queue.StoragePerformanceCollector;
import com.reactor.cachedb.core.queue.WriteBehindQueue;
import com.reactor.cachedb.core.registry.EntityBinding;
import com.reactor.cachedb.core.registry.EntityRegistry;
import com.reactor.cachedb.core.relation.NoOpRelationBatchLoader;
import com.reactor.cachedb.core.relation.RelationBatchContext;
import com.reactor.cachedb.core.relation.RelationBatchLoader;
import com.reactor.cachedb.core.repository.HotLookup;
import com.reactor.cachedb.core.route.RouteCacheContext;
import com.reactor.cachedb.core.route.RouteCacheContract;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import redis.clients.jedis.JedisPooled;
import redis.clients.jedis.params.ScanParams;
import redis.clients.jedis.resps.ScanResult;
import redis.clients.jedis.resps.Tuple;

public final class RedisEntityRepository<T, ID>
        implements EntityRepository<T, ID>, ExternalChangeHydrationRepository<T, ID>,
                com.reactor.cachedb.core.api.RedisLexicalWindowRepository<T> {
    private final java.util.concurrent.locks.ReentrantLock watcherRegistrationLock = new java.util.concurrent.locks.ReentrantLock();
    private static final RepositoryCapabilities CAPABILITIES = RepositoryCapabilities.all();
    private static final RepositoryCapabilities LEGACY_CAPABILITIES = RepositoryCapabilities.of(
            java.util.Arrays.stream(RepositoryCapability.values())
                    .filter(capability -> capability != RepositoryCapability.BULK_DELETE)
                    .toArray(RepositoryCapability[]::new));

    private CacheObservationRecorder observationRecorder = NoOpCacheObservationRecorder.INSTANCE;
    private boolean observationEnabled;
    private Object observationOwner;
    private com.reactor.cachedb.core.trace.TraceContextPropagator observationWriteTrace;

    /** Configure once, before publication. Concrete maintenance capabilities remain intact. */
    public RedisEntityRepository<T, ID> withObservationRecorder(CacheObservationRecorder recorder) {
        java.util.Objects.requireNonNull(recorder, "recorder");
        if (observationRecorder != NoOpCacheObservationRecorder.INSTANCE && observationRecorder != recorder)
            throw new IllegalStateException("Observation recorder is already assigned");
        if (observationRecorder != recorder) {
            observationEnabled = recorder.enabled();
            observationOwner = observationEnabled ? new Object() : null;
            observationRecorder = recorder;
        }
        return this;
    }
    public RedisEntityRepository<T, ID> withObservationRecorder(CacheObservationRecorder recorder,
            com.reactor.cachedb.core.trace.TraceContextPropagator nativeWriteTrace) {
        withObservationRecorder(recorder);
        observationWriteTrace = observationEnabled ? nativeWriteTrace : null; return this;
    }
    private <V> V observeWrite(CacheOperation operation, java.util.function.Supplier<V> action) {
        return CacheObservations.call(observationRecorder, operation, metadata.entityName(), observationOwner, () -> {
            if (observationWriteTrace == null) return action.get();
            try (var trace = com.reactor.cachedb.core.trace.TraceContexts.withMetadata(observationWriteTrace.capture())) {
                return action.get();
            }
        });
    }
    private RedisEntityRepository<T, ID> withObservationState(RedisEntityRepository<T, ID> source) {
        observationRecorder = source.observationRecorder;
        observationWriteTrace = source.observationWriteTrace;
        observationEnabled = source.observationEnabled; observationOwner = source.observationOwner;
        return this;
    }
    private void observationTier(Tier tier) {
        if (observationEnabled) try {
            CacheObservationContext.tier(tier);
            if (tier == Tier.SOURCE) CacheObservationContext.current().databaseSystem("other");
        } catch (RuntimeException ignored) { }
    }
    private void observationOutcome(Outcome outcome) {
        if (observationEnabled) try { CacheObservationContext.outcome(outcome); } catch (RuntimeException ignored) { }
    }
    @Override public com.reactor.cachedb.core.api.AsyncEntityRepository<T, ID> async() {
        return async(asyncExecutor());
    }
    @Override public long count(QuerySpec spec) {
        if (observationEnabled && !CacheObservationContext.isOwnedBy(observationOwner))
            return CacheObservations.call(observationRecorder, CacheOperation.COUNT, metadata.entityName(),
                    observationOwner, () -> count(spec));
        return EntityRepository.super.count(spec);
    }

    private final RedisClientOperations jedis;
    private final RedisClientOperations backgroundJedis;
    private final EntityMetadata<T, ID> metadata;
    private final EntityCodec<T> codec;
    private final WriteBehindQueue writeBehindQueue;
    private final RedisKeyStrategy keyStrategy;
    private final boolean standardKeyLayout;
    private final String entityKeyPrefix;
    private final String tombstoneKeyPrefix;
    private final String versionKeyPrefix;
    private final RedisBinaryKeyPrefixes binaryKeyPrefixes;
    private final byte[] streamKeyBytes;
    private final byte[] singleCompactionStreamKeyBytes;
    private volatile boolean binaryWireTransport;
    private final FetchPlan fetchPlan;
    private final CachePolicy cachePolicy;
    private final RedisFunctionExecutor functionExecutor;
    private final RedisProducerGuard producerGuard;
    private final RedisGuardrailConfig guardrailConfig;
    private final String streamKey;
    private final String compactionStreamKey;
    private final int compactionShardCount;
    private final EntityRegistry entityRegistry;
    private final RelationBatchLoader<T> relationBatchLoader;
    private final RelationConfig relationConfig;
    private final QueryIndexConfig queryIndexConfig;
    private final EntityPageLoader<T> pageLoader;
    private final EntityByIdLoader<T, ID> byIdLoader;
    private final EntityQueryLoader<T> queryLoader;
    private final PageCacheConfig pageCacheConfig;
    private final ReadThroughConfig readThroughConfig;
    private com.reactor.cachedb.core.cache.SingleFlightLoader<Object, Object> readFlights;
    private RedisEntityRepository<T, ID> withReadFlights(com.reactor.cachedb.core.cache.SingleFlightLoader<Object, Object> flights) {
        readFlights = flights; return this;
    }
    private final ReadShapeGuardrailConfig readShapeGuardrailConfig;
    private final RedisPageCacheManager<T, ID> pageCacheManager;
    private final QueryEvaluator queryEvaluator;
    private final RedisQueryIndexManager<T, ID> queryIndexManager;
    private final StoragePerformanceCollector performanceCollector;
    private final ProjectionRefreshDispatcher projectionRefreshDispatcher;
    private final RedisProjectionRefreshQueue projectionRefreshQueue;
    private final RedisVersionedHydrator versionedHydrator;
    private final RedisDurabilityTracker durabilityTracker;
    private RedisNearCacheCoordinator nearCacheCoordinator;
    private RedisNearCacheCoordinator.Store nearCache;
    private RedisProtectedPointReads<T, ID> tenantReadBridge;
    private RedisTenantProducer tenantProducer;

    /** Attach before repository publication; the owning runtime closes the producer. */
    public RedisEntityRepository<T, ID> withTenantProducer(RedisTenantProducer producer) {
        if (!metadata.tenantPurgeEnabled() || producer == null
                || !metadata.redisNamespace().equals(producer.namespace())
                || !producer.belongsToRuntime(jedis, keyStrategy)
                || tenantProducer != null && tenantProducer != producer)
            throw new com.reactor.cachedb.core.protection.ProtectionException(
                    com.reactor.cachedb.core.protection.ProtectionException.Code.INVALID_REQUEST);
        if (readThroughConfig.mode().byIdEnabled()
                && readThroughConfig.hydrateLoadedEntities())
            throw new com.reactor.cachedb.core.protection.ProtectionException(
                    com.reactor.cachedb.core.protection.ProtectionException.Code.UNWIRED_PROTOCOL);
        RedisProtectedPointReads.Source<T, ID> source = null;
        if (readThroughConfig.mode().byIdEnabled()) {
            var versioned = versionedSourceLoader(currentByIdLoader());
            if (versioned == null) throw new com.reactor.cachedb.core.protection.ProtectionException(
                    com.reactor.cachedb.core.protection.ProtectionException.Code.UNWIRED_PROTOCOL);
            source = (original, id) -> versioned.loadVersionedById(id);
        }
        if (functionExecutor == null) throw new com.reactor.cachedb.core.protection.ProtectionException(
                com.reactor.cachedb.core.protection.ProtectionException.Code.UNWIRED_PROTOCOL);
        functionExecutor.withProtectedRuntime(keyStrategy);
        var localReads = producer.bindPointReads(cachePolicy, nearCache);
        withTenantReadFence(localReads, source, null, java.util.Set.of());
        tenantProducer = producer;
        return this;
    }

    /** Actual manager descriptor, not a guessed layout or an approval of the supplied complete page inventory. */
    public RedisPurgeTarget tenantPurgeTarget(List<RedisPurgeTarget.Page> completePages) {
        if (!metadata.tenantPurgeEnabled() || tenantProducer == null)
            throw new com.reactor.cachedb.core.protection.ProtectionException(
                    com.reactor.cachedb.core.protection.ProtectionException.Code.UNWIRED_PROTOCOL);
        return pageCacheManager.purgeTarget(completePages);
    }

    /** Lends these ACTUAL managers and the registered codec; no second index manager or transport is created. */
    public RedisInitialSourceHydrator<T,ID> initialSourceHydrator(
            com.reactor.cachedb.core.protection.InitialSourceHotWindow<T,ID> window,RedisTenantRuntimeControl control) {
        if(tenantProducer==null || window.metadata()!=metadata || window.codec()!=codec)
            throw new com.reactor.cachedb.core.protection.ProtectionException(
                    com.reactor.cachedb.core.protection.ProtectionException.Code.UNWIRED_PROTOCOL);
        return new RedisInitialSourceHydrator<>(jedis,keyStrategy,metadata,codec,cachePolicy,queryIndexManager,
                pageCacheManager,nearCache,tenantProducer,control,window);
    }

    /** Borrowed actual namespace store. Null means near cache was disabled for this runtime. */
    public RedisNearCacheCoordinator.Store tenantNearCache() { return nearCache; }

    private void requireProtectedRuntime(String tenant) {
        if (tenantProducer == null || tenant == null || functionExecutor == null || !functionExecutor.enabled()
                || !tenantProducer.belongsToRuntime(jedis, keyStrategy)
                || watching() || !fetchPlan.includes().isEmpty()
                || entityRegistry != null && !entityRegistry.projections(metadata.entityName()).isEmpty())
            throw new com.reactor.cachedb.core.protection.ProtectionException(
                    com.reactor.cachedb.core.protection.ProtectionException.Code.UNWIRED_PROTOCOL);
    }

    private boolean ownedProtectedMutation(String tenant) {
        // Also validate cloned views and changed projection/watcher state when a ticket already exists.
        requireProtectedRuntime(tenant);
        return tenantProducer.ownsCurrent(tenant);
    }

    private <R> R protectedMutation(String tenant, java.util.function.Supplier<R> action) {
        requireProtectedRuntime(tenant);
        return tenantProducer.execute(tenant, () -> {
            try (var scope = com.reactor.cachedb.core.tenant.CacheTenantContext.withTenant(tenant)) {
                return action.get();
            }
        });
    }

    private void requireProtectedMutation() {
        if (metadata.tenantPurgeEnabled()) {
            String tenant = activeTenant();
            requireProtectedRuntime(tenant);
            tenantProducer.requireCurrent(tenant);
        }
    }


    /** Bind once, after L1 setup, using the same facade-owned generation barrier. */
    public RedisEntityRepository<T, ID> withTenantReadFence(RedisTenantReadFence fence,
            RedisProtectedPointReads.Source<T, ID> source, RedisProtectedPointReads.Fill<T> fill,
            java.util.Set<String> reviewedIdentityProjections) {
        if (tenantReadBridge != null)
            throw RedisTenantReadFence.failure(com.reactor.cachedb.core.protection.ProtectionException.Code.INVALID_REQUEST);
        tenantReadBridge = new RedisProtectedPointReads<>(fence, metadata, codec, keyStrategy,
                nearCache, pageCacheManager::shouldServeCachedEntity, source, fill, reviewedIdentityProjections);
        return this;
    }

    public <P> int refreshProtectedProjection(EntityProjection<T, P, ID> projection,
            Collection<ID> ids, RedisProtectedPointReads.ProjectionFill<P> planner) {
        return protectedPointReads().refreshProjection(activeTenant(), projection, ids, planner);
    }

    private RedisEntityRepository<T, ID> withTenantReadBridgeState(RedisEntityRepository<T, ID> original) {
        tenantReadBridge = original.tenantReadBridge;
        tenantProducer = original.tenantProducer;
        return this;
    }

    private RedisProtectedPointReads<T, ID> protectedPointReads() {
        if (pointReads != null) pointReads.ensureOpen();
        if (tenantReadBridge == null || !fetchPlan.includes().isEmpty())
            throw RedisTenantReadFence.failure(com.reactor.cachedb.core.protection.ProtectionException.Code.UNWIRED_PROTOCOL);
        return tenantReadBridge;
    }

    private void rejectUncertifiedProtectedRead() {
        if (metadata.tenantPurgeEnabled())
            throw RedisTenantReadFence.failure(com.reactor.cachedb.core.protection.ProtectionException.Code.INCOMPLETE_INVENTORY);
    }
    private RedisRepositoryReadState pointReads;
    public RedisEntityRepository<T, ID> withReadRuntime(RedisRepositoryReadState state) {
        if (pointReads != null && pointReads != state) throw new IllegalStateException("Repository read runtime is already assigned");
        pointReads = state; return this;
    }
    /** Null only for legacy standalone repositories without an injected runtime owner. */
    public RedisReadRuntime redisReadRuntime() { return pointReads == null ? null : pointReads.runtime(); }
    private VerifiedOwners verifiedOwners = new VerifiedOwners();
    private RedisEntityRepository<T, ID> withVerifiedOwners(VerifiedOwners owners) { verifiedOwners = owners; return this; }
    private static final class VerifiedOwners {
        private static final long ENTRY_OVERHEAD_BYTES = 128L;
        private final java.util.concurrent.ConcurrentHashMap<String, String> owners =
                new java.util.concurrent.ConcurrentHashMap<>(256);
        private final java.util.concurrent.atomic.AtomicLong approxBytes =
                new java.util.concurrent.atomic.AtomicLong();
        private final java.util.concurrent.atomic.AtomicBoolean evicting =
                new java.util.concurrent.atomic.AtomicBoolean();
        String get(Object id) { return owners.get(String.valueOf(id)); }
        int size() { return owners.size(); }
        long approxBytes() { return approxBytes.get(); }
        void put(Object id, String owner) {
            String key = String.valueOf(id);
            if (key.length() > 4096) return;
            if ((owners.size() >= 16_384 || approxBytes.get() >= 4L * 1024 * 1024)
                    && !owners.containsKey(key)
                    && evicting.compareAndSet(false, true)) {
                try {
                    // Partial 25% eviction prevents a cold-cache thundering herd on :tenant GETs.
                    int toRemove = Math.max(1, owners.size() >>> 2);
                    var it = owners.entrySet().iterator();
                    long freedBytes = 0L;
                    while (toRemove-- > 0 && it.hasNext()) {
                        var entry = it.next();
                        String evictKey = entry.getKey();
                        String evictVal = entry.getValue();
                        if (owners.remove(evictKey, evictVal)) {
                            freedBytes += ENTRY_OVERHEAD_BYTES + 2L * (evictKey.length() + evictVal.length());
                        }
                    }
                    if (freedBytes > 0L) {
                        long remaining = approxBytes.addAndGet(-freedBytes);
                        if (remaining < 0L || owners.isEmpty()) approxBytes.set(0L);
                    }
                } finally {
                    evicting.set(false);
                }
            }
            String previous = owners.put(key, owner);
            long delta = ENTRY_OVERHEAD_BYTES + 2L * (key.length() + owner.length());
            if (previous != null) {
                delta -= ENTRY_OVERHEAD_BYTES + 2L * (key.length() + previous.length());
            }
            if (delta != 0L) {
                approxBytes.addAndGet(delta);
            }
        }
    }
    private static final class WatchState<T, ID> {
        private final java.util.concurrent.locks.ReentrantLock registrationLock = new java.util.concurrent.locks.ReentrantLock();
        volatile RedisWatchRegistry<T, ID> registry;
        int limit = 64;
    }
    private WatchState<T, ID> watchState = new WatchState<>();
    private RedisEntityRepository<T, ID> withWatchState(WatchState<T, ID> state) { watchState = state; return this; }

    public RedisEntityRepository<T, ID> withWatcherLimit(int limit) {
        if (limit < 1 || limit > 64 || watchState.registry != null) throw new IllegalArgumentException("Invalid watcher limit or late configuration");
        watchState.limit = limit; return this;
    }
    @Override public com.reactor.cachedb.core.watch.CacheWatcherRegistration registerWatcher(QuerySpec spec,
            com.reactor.cachedb.core.watch.CacheWatcherListener<T, ID> listener) {
        rejectUncertifiedProtectedRead();
        watcherRegistrationLock.lock();
        try {
            if (metadata.tenantFieldName() != null && activeTenant() == null)
                throw new IllegalStateException("Tenant watcher requires an explicit tenant context");
            watchState.registrationLock.lock();
            try {
                if (watchState.registry == null) watchState.registry = new RedisWatchRegistry<>(metadata, codec, queryEvaluator, watchState.limit);
                return watchState.registry.register(tenantQuery(spec), listener);
            } finally {
                watchState.registrationLock.unlock();
            }
        } finally {
            watcherRegistrationLock.unlock();
        }
    }
    public long droppedWatcherNotifications() { var registry = watchState.registry; return registry == null ? 0 : registry.dropped(); }
    private boolean watching() { var registry = watchState.registry; return registry != null && registry.active(); }
    private record WatchBefore(String payload, long version) {}
    private WatchBefore watchBefore(ID id) {
        if (!watching()) return null;
        var values = jedis.mget(keyStrategy.entityKey(metadata.redisNamespace(), id),
                keyStrategy.versionKey(metadata.redisNamespace(), id), keyStrategy.tombstoneKey(metadata.redisNamespace(), id));
        long version = values.get(1) == null ? 0 : Long.parseLong(values.get(1));
        if (values.get(0) == null && values.get(2) == null && version > 0)
            throw new com.reactor.cachedb.core.repository.HotUpdateUnavailableException(
                    com.reactor.cachedb.core.crypto.EncryptedStorageChecks.protectedEntity(metadata) ? null : id);
        return new WatchBefore(values.get(2) == null ? values.get(0) : null, version);
    }
    private void notifyWatchers(ID id, String before, String after) {
        var registry = watchState.registry;
        if (registry != null) try { registry.changed(id, before, after); }
        catch (RuntimeException failure) { System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING, "Watcher notification failed after write acceptance", failure); }
    }

    public RedisEntityRepository<T, ID> withNearCache(RedisNearCacheCoordinator coordinator) {
        var policy = cachePolicy.nearCachePolicy();
        if (!policy.enabled()) return this;
        if (coordinator == null || !functionExecutor.enabled())
            throw new IllegalStateException("Near cache requires a runtime coordinator and atomic Redis Functions");
        nearCacheCoordinator = coordinator;
        nearCache = coordinator.register(metadata.redisNamespace(), policy);
        return this;
    }

    private com.reactor.cachedb.core.async.CacheAsyncExecutor asyncGate;

    public RedisEntityRepository<T, ID> withAsyncExecutor(com.reactor.cachedb.core.async.CacheAsyncExecutor gate) {
        if (asyncGate != null && asyncGate != gate) throw new IllegalStateException("Async gate is already attached");
        asyncGate = gate;
        return this;
    }

    @Override public com.reactor.cachedb.core.async.CacheAsyncExecutor asyncExecutor() {
        if (asyncGate == null) throw new UnsupportedOperationException("Attach a runtime-owned CacheAsyncExecutor");
        return asyncGate;
    }

    @Override public com.reactor.cachedb.core.api.AsyncEntityRepository<T, ID> async(
            com.reactor.cachedb.core.async.CacheAsyncExecutor gate) {
        java.util.Objects.requireNonNull(gate, "executor");
        com.reactor.cachedb.core.api.AsyncEntityRepository<T, ID> delegate = pointReads == null || metadata.tenantPurgeEnabled()
                ? new com.reactor.cachedb.core.async.OffloadingAsyncEntityRepository<>(this, gate)
                : new NativeAsyncRepository(gate);
        return observationEnabled
                ? ObservingAsyncEntityRepository.wrap(delegate, metadata.entityName(), observationRecorder, observationOwner, observationWriteTrace)
                : delegate;
    }

    private HotLookup<T> decodeAsyncPoint(ID id, String entityKey, RedisPointRead read,
            boolean local, RedisNearCacheCoordinator.Store.Stamp stamp, boolean touch) {
        if (read.tombstone() != null) {
            if (touch) observationOutcome(Outcome.TOMBSTONE);
            return HotLookup.tombstoned();
        }
        String payload = read.payload();
        if (payload == null) return HotLookup.notCached();
        T entity = codec.fromRedisValue(payload);
        verifyTenant(entity);
        if (!pageCacheManager.shouldServeCachedEntity(entity)) {
            if (effectiveCachePolicy().hotPolicy().evictWhenRejected()) pageCacheManager.removeEntity(id);
            return HotLookup.outsidePolicy();
        }
        if (touch) pageCacheManager.recordEntityAccessAsync(id);
        if (local && stamp != null && nearCacheActive()) {
            putNear(String.valueOf(id), payload, entity, pointReadTtl(read, entityKey), stamp, 0);
        }
        return HotLookup.hit(entity);
    }

    private HotLookup<T> decodeAsyncPointRaw(ID id, String entityKey, RedisBoundedPointRead.RawRead read,
            boolean local, RedisNearCacheCoordinator.Store.Stamp stamp, boolean touch) {
        if (read.tombstone() != null) {
            if (touch) observationOutcome(Outcome.TOMBSTONE);
            return HotLookup.tombstoned();
        }
        byte[] payload = read.payload();
        if (payload == null) return HotLookup.notCached();
        T entity = codec.fromWireBytes(payload);
        verifyTenant(entity);
        if (!pageCacheManager.shouldServeCachedEntity(entity)) {
            if (effectiveCachePolicy().hotPolicy().evictWhenRejected()) pageCacheManager.removeEntity(id);
            return HotLookup.outsidePolicy();
        }
        if (touch) pageCacheManager.recordEntityAccessAsync(id);
        if (local && stamp != null && nearCacheActive()) {
            putNearBinary(String.valueOf(id), payload, entity, rawPointReadTtl(read, entityKey), stamp, 0L);
        }
        return HotLookup.hit(entity);
    }

    private long rawPointReadTtl(RedisBoundedPointRead.RawRead read, String entityKey) {
        if (read == null) return jedis.commands().pttl(entityKey);
        long ttl = read.ttlMillis();
        if (ttl == RedisPointRead.TTL_NOT_REQUESTED) return 0;
        if (ttl > 0) ttl = Math.max(0, ttl - (System.nanoTime() - read.observedAtNanos() + 999_999L) / 1_000_000L);
        return ttl;
    }

    private RedisAsyncReadWindow.Row<T> nearAsyncRow(ID id, RedisAsyncReadDelivery<?> delivery, boolean duplicateMutable) {
        return nearAsyncRow(id, delivery, System.nanoTime(), duplicateMutable);
    }

    private RedisAsyncReadWindow.Row<T> nearAsyncRow(ID id, RedisAsyncReadDelivery<?> delivery, long now, boolean duplicateMutable) {
        return nearAsyncRow(id, delivery, now, duplicateMutable, false, true);
    }

    private RedisAsyncReadWindow.Row<T> nearAsyncRow(
            ID id,
            RedisAsyncReadDelivery<?> delivery,
            long now,
            boolean duplicateMutable,
            boolean knownActive,
            boolean checkCausal) {
        return nearAsyncRow(id, delivery, now, duplicateMutable, knownActive, checkCausal, pageCacheManager.effectiveCachePolicy());
    }

    private RedisAsyncReadWindow.Row<T> nearAsyncRow(
            ID id,
            RedisAsyncReadDelivery<?> delivery,
            long now,
            boolean duplicateMutable,
            boolean knownActive,
            boolean checkCausal,
            CachePolicy servePolicy) {
        if (!knownActive && !nearCacheActive(now)) return null;
        String identity = String.valueOf(id);
        long minVersion = checkCausal ? requiredVersion(id) : 0L;
        if (nearCache.hasHeapEntries()) {
            var entry = nearCache.lookup(identity, minVersion, now);
            if (entry != null) {
                if (!nearCacheCoordinator.connected(now)) return null;
                int utf8Bytes = entry.payloadUtf8Bytes();
                delivery.charge(utf8Bytes);
                @SuppressWarnings("unchecked") T entity =
                        entry.decoded() != null && (entry.payload() == null || canShareNear(entry.payload()))
                                ? (T) entry.decoded()
                                : codec.fromRedisValue(entry.payload());
                verifyTenant(entity);
                if (!pageCacheManager.shouldServeCachedEntity(entity, servePolicy)) { invalidateNear(id); return null; }
                if (entry.softExpired(now)) {
                    Runnable refresh = com.reactor.cachedb.core.tenant.CacheTenantContext.wrap(() -> refreshNear(id));
                    nearCacheCoordinator.refresh(nearCache, identity, refresh);
                }
                observationTier(Tier.L1);
                return new RedisAsyncReadWindow.Row<>(entity, utf8Bytes, false, entry.payload());
            }
        }
        OffHeapNearCacheSlab offHeap = nearCache.offHeapSlab();
        if (offHeap != null) {
            RedisAsyncReadWindow.Row<T> row = offHeap.lookupDecoded(identity, minVersion, now,
                    (buf, off, len, version, softExpired) -> {
                        if (!nearCacheCoordinator.connected(now)) return null;
                        delivery.charge(len);
                        T entity = codec.fromWireBytes(buf, off, len);
                        verifyTenant(entity);
                        if (!pageCacheManager.shouldServeCachedEntity(entity, servePolicy)) {
                            invalidateNear(id);
                            return null;
                        }
                        if (softExpired) {
                            Runnable refresh = com.reactor.cachedb.core.tenant.CacheTenantContext.wrap(() -> refreshNear(id));
                            nearCacheCoordinator.refresh(nearCache, identity, refresh);
                        }
                        byte[] dupCopy = duplicateMutable ? java.util.Arrays.copyOfRange(buf, off, off + len) : null;
                        return new RedisAsyncReadWindow.Row<>(entity, len, false, null, dupCopy);
                    });
            if (row != null) {
                observationTier(Tier.L1);
                return row;
            }
        }
        return null;
    }

    private final class NativeAsyncRepository implements com.reactor.cachedb.core.api.AsyncEntityRepository<T, ID> {
        private final com.reactor.cachedb.core.async.CacheAsyncExecutor gate;
        private final com.reactor.cachedb.core.async.OffloadingAsyncEntityRepository<T, ID> fallback;
        NativeAsyncRepository(com.reactor.cachedb.core.async.CacheAsyncExecutor gate) {
            this.gate = gate;
            fallback = new com.reactor.cachedb.core.async.OffloadingAsyncEntityRepository<>(RedisEntityRepository.this, gate);
        }

        private <R> java.util.concurrent.CompletableFuture<R> guarded(
                java.util.function.Supplier<java.util.concurrent.CompletableFuture<R>> call) {
            try {
                if (pointReads != null) pointReads.ensureOpen();
                if (com.reactor.cachedb.core.api.CacheUnitOfWork.active())
                    throw new IllegalStateException("Async CacheDB operations are unavailable inside a synchronous unit of work");
                if (!gate.accepting()) throw new com.reactor.cachedb.core.async.CacheAsyncRejectedException(
                        com.reactor.cachedb.core.async.CacheAsyncRejectedException.Reason.CLOSED);
                activeTenant();
                return call.get();
            } catch (RuntimeException failure) { return java.util.concurrent.CompletableFuture.failedFuture(failure); }
        }

        private RedisAsyncReadBudget readBudget() {
            if (pointReads == null) throw new UnsupportedOperationException("Bounded native reads require runtime read state");
            return pointReads.asyncReadBudget();
        }

        private <R> java.util.concurrent.CompletableFuture<R> worker(java.util.concurrent.Callable<R> call) {
            var delivery = new RedisAsyncReadDelivery<R>(readBudget().reserveWorker());
            try {
                delivery.checkActive();
                var operation = gate.submitTracked(() -> {
                    delivery.checkActive();
                    return call.call();
                });
                delivery.bind(operation.result(), operation.physical());
            } catch (Throwable failure) { delivery.failSetup(failure); }
            finally { delivery.finishSetup(); }
            return delivery.future();
        }

        private boolean nativePoint(ID id) {
            java.util.Objects.requireNonNull(id, "id");
            return pointReads != null && fetchPlan.includes().isEmpty()
                    && pointReads.useAsyncTransport(requiredVersion(id));
        }

        private java.util.concurrent.CompletableFuture<HotLookup<T>> hot(ID id) {
            long started = System.nanoTime();
            boolean local = nearCacheActive(started);
            if (local) {
                T cached = nearValue(id, started, true);
                if (cached != null) {
                    recordRedisRead(started);
                    return java.util.concurrent.CompletableFuture.completedFuture(HotLookup.hit(cached));
                }
            }
            var stamp = local ? nearCache.capture(String.valueOf(id)) : null;
            String entityKey = fastEntityKey(id);
            String tombstone = fastTombstoneKey(id);
            var delivery = new RedisAsyncReadDelivery<HotLookup<T>>(readBudget().reservePoint());
            try {
                delivery.checkActive();
                if (useBinaryWire()) {
                    var result = gate.submitExternal(() -> {
                        delivery.checkActive();
                        observationTier(Tier.REDIS);
                        var raw = pointReads.runtime().readAsyncRaw(entityKey, tombstone, local);
                        return new com.reactor.cachedb.core.async.CacheAsyncExecutor.ExternalOperation<>(
                                raw, pointReads.runtime().physicalCompletion(raw));
                    }, read -> {
                        delivery.checkActive();
                        return decodeAsyncPointRaw(id, entityKey, read, local, stamp, true);
                    });
                    delivery.bind(gate, result);
                } else {
                    var result = gate.submitExternal(() -> {
                        delivery.checkActive();
                        observationTier(Tier.REDIS);
                        var raw = pointReads.runtime().readAsync(entityKey, tombstone, local);
                        return new com.reactor.cachedb.core.async.CacheAsyncExecutor.ExternalOperation<>(
                                raw, pointReads.runtime().physicalCompletion(raw));
                    }, read -> {
                        delivery.checkActive();
                        return decodeAsyncPoint(id, entityKey, read, local, stamp, true);
                    });
                    delivery.bind(gate, result);
                }
            } catch (Throwable failure) { delivery.failSetup(failure); }
            finally { delivery.finishSetup(); }
            delivery.future().whenComplete((ignored, failure) -> recordRedisRead(started));
            return delivery.future();
        }

        @Override public java.util.concurrent.CompletableFuture<HotLookup<T>> findHotByIdAsync(ID id) {
            return guarded(() -> nativePoint(id) ? hot(id) : worker(() -> RedisEntityRepository.this.findHotById(id)));
        }

        @Override public java.util.concurrent.CompletableFuture<Optional<T>> findByIdAsync(ID id) {
            return guarded(() -> {
                if (!nativePoint(id)) return worker(() -> RedisEntityRepository.this.findById(id));
                var hotFuture = hot(id);
                // Fast path: already-completed L1 hit/tombstone skips Relay/Step/context-capture composition.
                if (hotFuture.isDone() && !hotFuture.isCompletedExceptionally()) {
                    HotLookup<T> lookup = hotFuture.join();
                    if (!lookup.isNotCached()) {
                        return java.util.concurrent.CompletableFuture.completedFuture(lookup.optional());
                    }
                }
                return RedisAsyncContinuation.compose(gate, hotFuture, lookup -> {
                    if (!lookup.isNotCached()) return java.util.concurrent.CompletableFuture.completedFuture(lookup.optional());
                    // These two outcomes require no source, fetch-plan, extra Redis read or worker.
                    if (!readThroughConfig.mode().byIdEnabled()) {
                        recordReadThroughEvent("by-id-disabled", false);
                        return java.util.concurrent.CompletableFuture.completedFuture(Optional.empty());
                    }
                    if (currentByIdLoader() instanceof NoOpEntityByIdLoader) {
                        if (readThroughConfig.failOnMissingLoader()) return java.util.concurrent.CompletableFuture.failedFuture(
                                new IllegalStateException("Redis miss for " + metadata.entityName() + " id=" + id
                                        + " but no EntityByIdLoader is registered"));
                        recordReadThroughEvent("by-id-loader-missing", false);
                        return java.util.concurrent.CompletableFuture.completedFuture(Optional.empty());
                    }
                    // hot's physical/contextual permit was released before this continuation; maxConcurrent=1 is safe.
                    return worker(() -> {
                        var loaded = loadByIdFromSource(id);
                        loaded.ifPresent(RedisEntityRepository.this::verifyTenant);
                        return loaded;
                    });
                });
            });
        }

        private com.reactor.cachedb.core.async.CacheAsyncExecutor.ExternalOperation<RedisAsyncReadWindow.Row<T>> row(
                ID id, RedisAsyncReadDelivery<?> delivery, boolean duplicateMutable) {
            boolean local = nearCacheActive();
            delivery.checkActive();
            if (local) {
                var cached = nearAsyncRow(id, delivery, duplicateMutable);
                if (cached != null) return new com.reactor.cachedb.core.async.CacheAsyncExecutor.ExternalOperation<>(
                        java.util.concurrent.CompletableFuture.completedFuture(cached),
                        java.util.concurrent.CompletableFuture.completedFuture(null));
            }
            var stamp = local ? nearCache.capture(String.valueOf(id)) : null;
            String entityKey = fastEntityKey(id);
            String tombstoneKey = fastTombstoneKey(id);
            observationTier(Tier.REDIS);
            if (useBinaryWire()) {
                var raw = pointReads.runtime().readAsyncRaw(entityKey, tombstoneKey, local);
                return gate.mapExternal(new com.reactor.cachedb.core.async.CacheAsyncExecutor.ExternalOperation<>(
                        raw, pointReads.runtime().physicalCompletion(raw)), read -> {
                    int byteLen = read.payload() != null && read.tombstone() == null ? read.payload().length : 0;
                    if (byteLen > 0) delivery.charge(byteLen);
                    else delivery.checkActive();
                    var lookup = decodeAsyncPointRaw(id, entityKey, read, local, stamp, false);
                    return new RedisAsyncReadWindow.Row<>(
                            lookup.value(),
                            lookup.isHit() ? byteLen : 0,
                            lookup.isHit(),
                            null,
                            lookup.isHit() && duplicateMutable ? read.payload() : null);
                });
            }
            var raw = pointReads.runtime().readAsync(entityKey, tombstoneKey, local);
            return gate.mapExternal(new com.reactor.cachedb.core.async.CacheAsyncExecutor.ExternalOperation<>(
                    raw, pointReads.runtime().physicalCompletion(raw)), read -> {
                if (read.payload() != null && read.tombstone() == null)
                    delivery.charge(com.reactor.cachedb.core.codec.Utf8Length.of(read.payload()));
                else delivery.checkActive();
                var lookup = decodeAsyncPoint(id, entityKey, read, local, stamp, false);
                return new RedisAsyncReadWindow.Row<>(lookup.value(), lookup.isHit()
                        ? com.reactor.cachedb.core.codec.Utf8Length.of(read.payload()) : 0, lookup.isHit(),
                        lookup.isHit() ? read.payload() : null);
            });
        }

        private List<T> finishBulk(List<ID> ids, List<ID> unique, Map<ID, Integer> indexes,
                List<RedisAsyncReadWindow.Row<T>> rows, RedisAsyncReadDelivery<?> delivery) {
            long emittedBytes = 0;
            for (ID id : ids) {
                var row = rows.get(indexes.get(id));
                if (row.value() != null) {
                    if (row.bytes() > RedisAsyncReadBudget.CONTENT_BYTES - emittedBytes)
                        throw new IllegalArgumentException("Async bulk output including duplicate IDs exceeds 16 MiB");
                    emittedBytes += row.bytes();
                }
            }
            var entities = new ArrayList<T>();
            var accessed = new ArrayList<ID>();
            for (int i = 0; i < unique.size(); i++) if (rows.get(i).accessed()) accessed.add(unique.get(i));
            var emitted = new java.util.HashSet<ID>();
            for (ID id : ids) {
                delivery.checkActive();
                var row = rows.get(indexes.get(id));
                if (row.value() == null) continue;
                T value = row.value();
                if (!emitted.add(id) && !metadata.deeplyImmutable()) {
                    if (row.encodedBytes() != null) {
                        delivery.chargeDuplicate(row.bytes());
                        value = codec.fromWireBytes(row.encodedBytes());
                    } else if (row.encoded() != null) {
                        delivery.chargeDuplicate(row.bytes());
                        value = codec.fromRedisValue(row.encoded());
                    } else {
                        throw new IllegalStateException("Missing bounded duplicate payload");
                    }
                    verifyTenant(value);
                }
                entities.add(value);
            }
            if (!accessed.isEmpty()) pageCacheManager.recordEntityAccessBatchAsync(accessed);
            return List.copyOf(entities);
        }

        private List<RedisAsyncReadWindow.Row<T>> causalBulk(
                List<ID> unique, RedisAsyncReadDelivery<?> delivery) {
            var rows = new ArrayList<RedisAsyncReadWindow.Row<T>>(unique.size());
            for (int start = 0; start < unique.size(); start += 128) {
                delivery.checkActive();
                var batch = unique.subList(start, Math.min(start + 128, unique.size()));
                var versions = RedisAsyncBoundedValues.read(jedis, batch.stream()
                        .map(id -> keyStrategy.versionKey(metadata.redisNamespace(), id)).toList(), 4096);
                for (int i = 0; i < batch.size(); i++) verifyCausalVersion(batch.get(i), versions.get(i));
                var keys = new ArrayList<RedisBoundedPointRead.KeyPair>(batch.size());
                for (ID id : batch) keys.add(new RedisBoundedPointRead.KeyPair(
                        keyStrategy.entityKey(metadata.redisNamespace(), id),
                        keyStrategy.tombstoneKey(metadata.redisNamespace(), id), false));
                RedisPointRead[] values;
                try { values = RedisBoundedPointRead.read(jedis, keys, RedisAsyncReadBudget.CONTENT_BYTES); }
                catch (redis.clients.jedis.exceptions.JedisDataException budget) {
                    if (keys.size() == 1 || !("CACHEDB_READ_BUDGET".equals(budget.getMessage())
                            || "ERR CACHEDB_READ_BUDGET".equals(budget.getMessage()))) throw budget;
                    for (int i = 0; i < batch.size(); i++) {
                        delivery.checkActive();
                        var read = RedisBoundedPointRead.read(jedis, List.of(keys.get(i)),
                                RedisAsyncReadBudget.CONTENT_BYTES)[0];
                        rows.add(causalRow(batch.get(i), keys.get(i).entity(), read, delivery));
                    }
                    continue;
                }
                for (int i = 0; i < batch.size(); i++) {
                    RedisPointRead read = values[i];
                    values[i] = null;
                    rows.add(causalRow(batch.get(i), keys.get(i).entity(), read, delivery));
                }
            }
            return rows;
        }

        private RedisAsyncReadWindow.Row<T> causalRow(
                ID id, String key, RedisPointRead read, RedisAsyncReadDelivery<?> delivery) {
            delivery.checkActive();
            if (requiredVersion(id) > 0 && read.payload() == null && read.tombstone() == null)
                throw new IllegalStateException("Causal bulk entity payload unavailable; source cannot certify it");
            if (read.payload() != null && read.tombstone() == null)
                delivery.charge(com.reactor.cachedb.core.codec.Utf8Length.of(read.payload()));
            var lookup = decodeAsyncPoint(id, key, read, false, null, false);
            return new RedisAsyncReadWindow.Row<>(lookup.value(), lookup.isHit()
                    ? com.reactor.cachedb.core.codec.Utf8Length.of(read.payload()) : 0, lookup.isHit(),
                    lookup.isHit() ? read.payload() : null);
        }

        private com.reactor.cachedb.core.async.CacheAsyncExecutor.ExternalOperation<List<RedisAsyncReadWindow.Row<T>>>
                batchRows(List<ID> batch, RedisAsyncReadDelivery<?> delivery, boolean duplicateMutable) {
            delivery.checkActive();
            int size = batch.size();
            long now = nearCache != null ? System.nanoTime() : 0L;
            boolean local = nearCache != null && nearCacheActive(now);
            boolean hasCausal = local && com.reactor.cachedb.core.causal.CacheCausalContext.hasRequirements(metadata.redisNamespace());
            CachePolicy servePolicy = local ? pageCacheManager.effectiveCachePolicy() : null;
            @SuppressWarnings("unchecked")
            RedisAsyncReadWindow.Row<T>[] resolved = new RedisAsyncReadWindow.Row[size];
            ArrayList<Integer> missPositions = null;
            ArrayList<RedisBoundedPointRead.KeyPair> missKeys = null;
            ArrayList<RedisNearCacheCoordinator.Store.Stamp> missStamps = null;
            for (int i = 0; i < size; i++) {
                ID id = batch.get(i);
                if (local) {
                    var cached = nearAsyncRow(id, delivery, now, duplicateMutable, true, hasCausal, servePolicy);
                    if (cached != null) {
                        resolved[i] = cached;
                        continue;
                    }
                }
                if (missPositions == null) {
                    missPositions = new ArrayList<>(size - i);
                    missKeys = new ArrayList<>(size - i);
                    if (local) missStamps = new ArrayList<>(size - i);
                }
                missPositions.add(i);
                missKeys.add(new RedisBoundedPointRead.KeyPair(
                        fastEntityKey(id), fastTombstoneKey(id), local));
                if (local) missStamps.add(nearCache.capture(String.valueOf(id)));
            }
            if (missPositions == null) {
                return new com.reactor.cachedb.core.async.CacheAsyncExecutor.ExternalOperation<>(
                        java.util.concurrent.CompletableFuture.completedFuture(java.util.Arrays.asList(resolved)),
                        java.util.concurrent.CompletableFuture.completedFuture(null));
            }
            observationTier(Tier.REDIS);
            final ArrayList<Integer> finalMissPos = missPositions;
            final ArrayList<RedisBoundedPointRead.KeyPair> finalMissKeys = missKeys;
            final ArrayList<RedisNearCacheCoordinator.Store.Stamp> finalMissStamps = missStamps;
            if (finalMissPos.size() == 1) {
                int pos = finalMissPos.get(0);
                ID id = batch.get(pos);
                RedisBoundedPointRead.KeyPair kp = finalMissKeys.get(0);
                RedisNearCacheCoordinator.Store.Stamp st = finalMissStamps == null ? null : finalMissStamps.get(0);
                if (useBinaryWire()) {
                    var future = pointReads.runtime().readAsyncRaw(kp.entity(), kp.tombstone(), local);
                    var physical = pointReads.runtime().physicalCompletion(future);
                    return gate.mapExternal(
                            new com.reactor.cachedb.core.async.CacheAsyncExecutor.ExternalOperation<>(future, physical),
                            read -> {
                                int byteLen = read.payload() != null && read.tombstone() == null ? read.payload().length : 0;
                                if (byteLen > 0) delivery.charge(byteLen); else delivery.checkActive();
                                var lookup = decodeAsyncPointRaw(id, kp.entity(), read, local, st, false);
                                resolved[pos] = new RedisAsyncReadWindow.Row<>(
                                        lookup.value(), lookup.isHit() ? byteLen : 0, lookup.isHit(), null,
                                        lookup.isHit() && duplicateMutable ? read.payload() : null);
                                return java.util.Arrays.asList(resolved);
                            });
                }
                var future = pointReads.runtime().readAsync(kp.entity(), kp.tombstone(), local);
                var physical = pointReads.runtime().physicalCompletion(future);
                return gate.mapExternal(
                        new com.reactor.cachedb.core.async.CacheAsyncExecutor.ExternalOperation<>(future, physical),
                        read -> {
                            if (read.payload() != null && read.tombstone() == null) {
                                delivery.charge(com.reactor.cachedb.core.codec.Utf8Length.of(read.payload()));
                            } else {
                                delivery.checkActive();
                            }
                            var lookup = decodeAsyncPoint(id, kp.entity(), read, local, st, false);
                            long byteLen = lookup.isHit() ? com.reactor.cachedb.core.codec.Utf8Length.of(read.payload()) : 0L;
                            resolved[pos] = new RedisAsyncReadWindow.Row<>(
                                    lookup.value(), byteLen, lookup.isHit(),
                                    lookup.isHit() && duplicateMutable ? read.payload() : null, null);
                            return java.util.Arrays.asList(resolved);
                        });
            }
            if (useBinaryWire()) {
                var batchRead = pointReads.runtime().tryReadBatchAsyncRaw(missKeys);
                if (batchRead == null) {
                    // Never discard already-charged L1 hits on saturation: resolve only the misses individually.
                    int missCount = finalMissPos.size();
                    @SuppressWarnings("unchecked")
                    java.util.concurrent.CompletableFuture<RedisBoundedPointRead.RawRead>[] futures =
                            new java.util.concurrent.CompletableFuture[missCount];
                    java.util.concurrent.CompletableFuture<?>[] physicals = new java.util.concurrent.CompletableFuture[missCount];
                    for (int m = 0; m < missCount; m++) {
                        RedisBoundedPointRead.KeyPair kp = finalMissKeys.get(m);
                        var f = pointReads.runtime().readAsyncRaw(kp.entity(), kp.tombstone(), local);
                        futures[m] = f;
                        physicals[m] = pointReads.runtime().physicalCompletion(f);
                    }
                    var allDone = java.util.concurrent.CompletableFuture.allOf(futures);
                    allDone.whenComplete((ignoredVal, err) -> {
                        if (allDone.isCancelled()) {
                            for (var f : futures) f.cancel(false);
                        }
                    });
                    var allPhys = java.util.concurrent.CompletableFuture.allOf(physicals);
                    return gate.mapExternal(
                            new com.reactor.cachedb.core.async.CacheAsyncExecutor.ExternalOperation<>(allDone, allPhys),
                            ignored -> {
                                for (int m = 0; m < missCount; m++) {
                                    int pos = finalMissPos.get(m);
                                    ID id = batch.get(pos);
                                    RedisBoundedPointRead.RawRead read = futures[m].join();
                                    int byteLen = read.payload() != null && read.tombstone() == null ? read.payload().length : 0;
                                    if (byteLen > 0) delivery.charge(byteLen); else delivery.checkActive();
                                    var lookup = decodeAsyncPointRaw(
                                            id, finalMissKeys.get(m).entity(), read, local,
                                            finalMissStamps == null ? null : finalMissStamps.get(m), false);
                                    resolved[pos] = new RedisAsyncReadWindow.Row<>(
                                            lookup.value(), lookup.isHit() ? byteLen : 0, lookup.isHit(), null,
                                            lookup.isHit() && duplicateMutable ? read.payload() : null);
                                }
                                return java.util.Arrays.asList(resolved);
                            });
                }
                return gate.mapExternal(
                        new com.reactor.cachedb.core.async.CacheAsyncExecutor.ExternalOperation<>(
                                batchRead.result(), batchRead.physical()),
                        reads -> {
                            for (int m = 0; m < finalMissPos.size(); m++) {
                                int pos = finalMissPos.get(m);
                                ID id = batch.get(pos);
                                RedisBoundedPointRead.RawRead read = reads[m];
                                int byteLen = read.payload() != null && read.tombstone() == null ? read.payload().length : 0;
                                if (byteLen > 0) {
                                    delivery.charge(byteLen);
                                } else {
                                    delivery.checkActive();
                                }
                                var lookup = decodeAsyncPointRaw(
                                        id,
                                        finalMissKeys.get(m).entity(),
                                        read,
                                        local,
                                        finalMissStamps == null ? null : finalMissStamps.get(m),
                                        false);
                                resolved[pos] = new RedisAsyncReadWindow.Row<>(
                                        lookup.value(),
                                        lookup.isHit() ? byteLen : 0,
                                        lookup.isHit(),
                                        null,
                                        lookup.isHit() && duplicateMutable ? read.payload() : null);
                            }
                            return java.util.Arrays.asList(resolved);
                        });
            }
            var batchRead = pointReads.runtime().tryReadBatchAsync(missKeys);
            if (batchRead == null) {
                // Never discard already-charged L1 hits on saturation: resolve only the misses individually.
                int missCount = finalMissPos.size();
                @SuppressWarnings("unchecked")
                java.util.concurrent.CompletableFuture<RedisPointRead>[] futures =
                        new java.util.concurrent.CompletableFuture[missCount];
                java.util.concurrent.CompletableFuture<?>[] physicals = new java.util.concurrent.CompletableFuture[missCount];
                for (int m = 0; m < missCount; m++) {
                    RedisBoundedPointRead.KeyPair kp = finalMissKeys.get(m);
                    var f = pointReads.runtime().readAsync(kp.entity(), kp.tombstone(), local);
                    futures[m] = f;
                    physicals[m] = pointReads.runtime().physicalCompletion(f);
                }
                var allDone = java.util.concurrent.CompletableFuture.allOf(futures);
                allDone.whenComplete((ignoredVal, err) -> {
                    if (allDone.isCancelled()) {
                        for (var f : futures) f.cancel(false);
                    }
                });
                var allPhys = java.util.concurrent.CompletableFuture.allOf(physicals);
                return gate.mapExternal(
                        new com.reactor.cachedb.core.async.CacheAsyncExecutor.ExternalOperation<>(allDone, allPhys),
                        ignored -> {
                            for (int m = 0; m < missCount; m++) {
                                int pos = finalMissPos.get(m);
                                ID id = batch.get(pos);
                                RedisPointRead read = futures[m].join();
                                if (read.payload() != null && read.tombstone() == null) {
                                    delivery.charge(com.reactor.cachedb.core.codec.Utf8Length.of(read.payload()));
                                } else {
                                    delivery.checkActive();
                                }
                                var lookup = decodeAsyncPoint(
                                        id, finalMissKeys.get(m).entity(), read, local,
                                        finalMissStamps == null ? null : finalMissStamps.get(m), false);
                                resolved[pos] = new RedisAsyncReadWindow.Row<>(
                                        lookup.value(),
                                        lookup.isHit() ? com.reactor.cachedb.core.codec.Utf8Length.of(read.payload()) : 0,
                                        lookup.isHit(),
                                        lookup.isHit() && duplicateMutable ? read.payload() : null);
                            }
                            return java.util.Arrays.asList(resolved);
                        });
            }
            return gate.mapExternal(
                    new com.reactor.cachedb.core.async.CacheAsyncExecutor.ExternalOperation<>(
                            batchRead.result(), batchRead.physical()),
                    reads -> {
                        for (int m = 0; m < finalMissPos.size(); m++) {
                            int pos = finalMissPos.get(m);
                            ID id = batch.get(pos);
                            RedisPointRead read = reads[m];
                            if (read.payload() != null && read.tombstone() == null) {
                                delivery.charge(com.reactor.cachedb.core.codec.Utf8Length.of(read.payload()));
                            } else {
                                delivery.checkActive();
                            }
                            var lookup = decodeAsyncPoint(
                                    id,
                                    finalMissKeys.get(m).entity(),
                                    read,
                                    local,
                                    finalMissStamps == null ? null : finalMissStamps.get(m),
                                    false);
                            resolved[pos] = new RedisAsyncReadWindow.Row<>(
                                    lookup.value(),
                                    lookup.isHit() ? com.reactor.cachedb.core.codec.Utf8Length.of(read.payload()) : 0,
                                    lookup.isHit(),
                                    lookup.isHit() ? read.payload() : null);
                        }
                        return java.util.Arrays.asList(resolved);
                    });
        }

        @Override public java.util.concurrent.CompletableFuture<List<T>> findAllAsync(Collection<ID> input) {
            return guarded(() -> {
                java.util.Objects.requireNonNull(input, "ids");
                if (!fetchPlan.includes().isEmpty()) throw new UnsupportedOperationException(
                        "Bounded async bulk fetch plans require a relation-result size contract");
                var delivery = new RedisAsyncReadDelivery<List<T>>(readBudget().reserveBulk());
                try {
                    // Reserve globally BEFORE even iterating or copying the caller collection.
                    var ids = new ArrayList<ID>(Math.min(input.size(), QuerySpec.MAX_LIMIT));
                    for (ID id : input) {
                        delivery.checkActive();
                        if (ids.size() == QuerySpec.MAX_LIMIT)
                            throw new IllegalArgumentException("Async bulk input exceeds 100000 IDs");
                        ids.add(java.util.Objects.requireNonNull(id, "id"));
                    }
                    if (ids.isEmpty()) {
                        delivery.bind(java.util.concurrent.CompletableFuture.completedFuture(List.of()),
                                java.util.concurrent.CompletableFuture.completedFuture(null));
                        return delivery.future();
                    }
                    validateEntityRouteContract("Entity bulk read", ids.size());
                    var indexes = LinkedHashMap.<ID, Integer>newLinkedHashMap(ids.size());
                    for (ID id : ids) if (!indexes.containsKey(id)) indexes.put(id, indexes.size());
                    var unique = List.copyOf(indexes.keySet());
                    boolean hasCausal = com.reactor.cachedb.core.causal.CacheCausalContext.hasRequirements(metadata.redisNamespace());
                    if (hasCausal && hasAnyCausalVersion(unique)) {
                        var operation = gate.submitTracked(() ->
                                finishBulk(ids, unique, indexes, causalBulk(unique, delivery), delivery));
                        delivery.bind(operation.result(), operation.physical());
                    } else {
                        if (!pointReads.useAsyncTransport(0)) throw new IllegalStateException("Native transport unavailable");
                        boolean duplicateMutable = !metadata.deeplyImmutable() && ids.size() > unique.size();
                        var window = new RedisAsyncReadWindow<T, ID>(
                                unique, gate, id -> row(id, delivery, duplicateMutable), batch -> batchRows(batch, delivery, duplicateMutable));
                        var prepared = window.prepare();
                        var result = gate.submitExternal(() -> prepared,
                                rows -> finishBulk(ids, unique, indexes, rows, delivery));
                        var producer = java.util.concurrent.CompletableFuture.allOf(
                                window.deliveryCompletion(), gate.deliveryCompletion(result));
                        delivery.bind(result, producer);
                        if (result.isCompletedExceptionally() || delivery.future().isDone()) prepared.result().cancel(false);
                        window.activate();
                    }
                } catch (Throwable failure) { delivery.failSetup(failure); }
                finally { delivery.finishSetup(); }
                return delivery.future();
            });
        }

        @Override public java.util.concurrent.CompletableFuture<T> saveAsync(T entity) {
            return guarded(() -> fallback.saveAsync(entity));
        }
        @Override public java.util.concurrent.CompletableFuture<Void> deleteAsync(ID id) {
            return guarded(() -> fallback.deleteAsync(id));
        }
        @Override public java.util.concurrent.CompletableFuture<List<T>> queryAsync(QuerySpec query) {
            return guarded(() -> fallback.queryAsync(query));
        }
        @Override public java.util.concurrent.CompletableFuture<com.reactor.cachedb.core.query.AggregateResult> aggregateAsync(
                com.reactor.cachedb.core.query.AggregateSpec spec) {
            return guarded(() -> fallback.aggregateAsync(spec));
        }
        @Override public java.util.concurrent.CompletableFuture<Map<String, com.reactor.cachedb.core.query.AggregateResult>> aggregateByAsync(
                String field, com.reactor.cachedb.core.query.AggregateSpec spec) {
            return guarded(() -> fallback.aggregateByAsync(field, spec));
        }
    }

    private boolean nearCacheActive() {
        var route = RouteCacheContext.currentContract();
        return nearCache != null && nearCacheCoordinator.connected()
                && (route == null || !route.tenantQuota().bounded());
    }

    private boolean nearCacheActive(long nowNanos) {
        var route = RouteCacheContext.currentContract();
        return nearCache != null && nearCacheCoordinator.connected(nowNanos)
                && (route == null || !route.tenantQuota().bounded());
    }

    private void invalidateNear(ID id) { if (nearCache != null) nearCache.invalidate(String.valueOf(id)); }
    private T nearValue(ID id) {
        return nearValue(id, System.nanoTime(), false);
    }
    private T nearValue(ID id, long nowNanos) {
        return nearValue(id, nowNanos, false);
    }
    private T nearValue(ID id, long nowNanos, boolean knownActive) {
        return nearValue(id, nowNanos, knownActive, true, pageCacheManager.effectiveCachePolicy());
    }

    private T nearValue(ID id, long nowNanos, boolean knownActive, boolean checkCausal) {
        return nearValue(id, nowNanos, knownActive, checkCausal, pageCacheManager.effectiveCachePolicy());
    }

    private T nearValue(ID id, long nowNanos, boolean knownActive, boolean checkCausal, CachePolicy servePolicy) {
        if (!knownActive && !nearCacheActive(nowNanos)) return null;
        String identity = String.valueOf(id);
        long minVersion = checkCausal ? requiredVersion(id) : 0L;
        if (nearCache.hasHeapEntries()) {
            var entry = nearCache.lookup(identity, minVersion, nowNanos);
            if (entry != null) {
                if (!nearCacheCoordinator.connected(nowNanos)) return null;
                @SuppressWarnings("unchecked") T entity =
                        entry.decoded() != null && (entry.payload() == null || canShareNear(entry.payload()))
                                ? (T) entry.decoded()
                                : codec.fromRedisValue(entry.payload());
                verifyTenant(entity);
                if (!pageCacheManager.shouldServeCachedEntity(entity, servePolicy)) { invalidateNear(id); return null; }
                if (entry.softExpired(nowNanos)) {
                    Runnable refresh = com.reactor.cachedb.core.tenant.CacheTenantContext.wrap(() -> refreshNear(id));
                    nearCacheCoordinator.refresh(nearCache, identity, refresh);
                }
                observationTier(Tier.L1);
                return entity;
            }
        }
        OffHeapNearCacheSlab offHeap = nearCache.offHeapSlab();
        if (offHeap != null) {
            T entity = offHeap.lookupDecoded(identity, minVersion, nowNanos, (buf, off, len, version, softExpired) -> {
                if (!nearCacheCoordinator.connected(nowNanos)) return null;
                T decoded = codec.fromWireBytes(buf, off, len);
                verifyTenant(decoded);
                if (!pageCacheManager.shouldServeCachedEntity(decoded, servePolicy)) {
                    invalidateNear(id);
                    return null;
                }
                if (softExpired) {
                    Runnable refresh = com.reactor.cachedb.core.tenant.CacheTenantContext.wrap(() -> refreshNear(id));
                    nearCacheCoordinator.refresh(nearCache, identity, refresh);
                }
                return decoded;
            });
            if (entity != null) {
                observationTier(Tier.L1);
                return entity;
            }
        }
        return null;
    }

    private T nearValueByRawId(String identity, long nowNanos, boolean checkCausal) {
        return nearValueByRawId(identity, nowNanos, checkCausal, pageCacheManager.effectiveCachePolicy());
    }

    private T nearValueByRawId(String identity, long nowNanos, boolean checkCausal, CachePolicy servePolicy) {
        long minVersion = checkCausal
                ? com.reactor.cachedb.core.causal.CacheCausalContext.requiredVersion(metadata.redisNamespace(), identity)
                : 0L;
        if (nearCache.hasHeapEntries()) {
            var entry = nearCache.lookup(identity, minVersion, nowNanos);
            if (entry != null) {
                if (!nearCacheCoordinator.connected(nowNanos)) return null;
                @SuppressWarnings("unchecked") T entity =
                        entry.decoded() != null && (entry.payload() == null || canShareNear(entry.payload()))
                                ? (T) entry.decoded()
                                : codec.fromRedisValue(entry.payload());
                verifyTenant(entity);
                if (!pageCacheManager.shouldServeCachedEntity(entity, servePolicy)) {
                    nearCache.invalidate(identity);
                    return null;
                }
                observationTier(Tier.L1);
                return entity;
            }
        }
        OffHeapNearCacheSlab offHeap = nearCache.offHeapSlab();
        if (offHeap != null) {
            T entity = offHeap.lookupDecoded(identity, minVersion, nowNanos, (buf, off, len, version, softExpired) -> {
                if (!nearCacheCoordinator.connected(nowNanos)) return null;
                T decoded = codec.fromWireBytes(buf, off, len);
                verifyTenant(decoded);
                if (!pageCacheManager.shouldServeCachedEntity(decoded, servePolicy)) {
                    nearCache.invalidate(identity);
                    return null;
                }
                return decoded;
            });
            if (entity != null) {
                observationTier(Tier.L1);
                return entity;
            }
        }
        return null;
    }

    private void putNear(String id, String payload, T entity, long ttl,
            RedisNearCacheCoordinator.Store.Stamp stamp, long version) {
        if (nearCache.offHeapSlab() != null) {
            byte[] wire = codec.binaryWireCodec() && !codec.encryptedMapping() && entity != null
                    ? codec.toWireBytes(entity)
                    : payload.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            if (nearCache.putOffHeap(id, wire, ttl, stamp, version)) {
                return;
            }
        }
        if (canShareNear(payload)) {
            nearCache.putDecoded(id, entity, (int) Math.min(Integer.MAX_VALUE,
                    com.reactor.cachedb.core.codec.Utf8Length.of(payload)), ttl, stamp, version);
        } else {
            nearCache.put(id, payload, null, ttl, stamp, version);
        }
    }

    private void putNear(String id, String payload, T entity, long ttl, long epoch, long version) {
        if (nearCache.offHeapSlab() != null) {
            byte[] wire = codec.binaryWireCodec() && !codec.encryptedMapping() && entity != null
                    ? codec.toWireBytes(entity)
                    : payload.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            if (nearCache.putOffHeap(id, wire, ttl, epoch, version)) {
                return;
            }
        }
        if (canShareNear(payload)) {
            nearCache.putDecoded(id, entity, (int) Math.min(Integer.MAX_VALUE,
                    com.reactor.cachedb.core.codec.Utf8Length.of(payload)), ttl, epoch, version);
        } else {
            nearCache.put(id, payload, null, ttl, epoch, version);
        }
    }

    private boolean canShareNearBinary(byte[] rawPayload) {
        if (rawPayload == null || rawPayload.length == 0) return false;
        if (!metadata.deeplyImmutable() || metadata.schemaVersion() != 1 || !fetchPlan.includes().isEmpty()) {
            return false;
        }
        // Raw compressed or schema-versioned frames cannot skip decompression/upcast policies.
        if (rawPayload.length >= 2 && rawPayload[0] == com.reactor.cachedb.core.codec.BinaryPayloadCodec.MAGIC_0
                && rawPayload[1] != com.reactor.cachedb.core.codec.BinaryPayloadCodec.VERSION_2
                && rawPayload[1] != com.reactor.cachedb.core.codec.BinaryPayloadCodec.VERSION_4_TYPED) {
            return false;
        }
        if (rawPayload.length >= 3 && rawPayload[0] == '~' && (rawPayload[1] == 'Z' || rawPayload[1] == 'v')) {
            return false;
        }
        return true;
    }

    private void putNearBinary(String id, byte[] rawPayload, T entity, long ttl,
            RedisNearCacheCoordinator.Store.Stamp stamp, long version) {
        if (nearCache.offHeapSlab() != null && nearCache.putOffHeap(id, rawPayload, ttl, stamp, version)) {
            return;
        }
        if (canShareNearBinary(rawPayload)) {
            nearCache.putDecoded(id, entity, rawPayload.length, ttl, stamp, version);
        } else if (com.reactor.cachedb.core.codec.BinaryPayloadCodec.isBinaryFrame(rawPayload)) {
            // Raw binary payload on mutable entity: populate decoded L1 only if immutable, otherwise
            // store via UTF-8-clean binary envelope fallback when heap near-cache expects String.
            nearCache.put(id, codec.toBinaryRedisValue(entity), null, ttl, stamp, version);
        } else {
            nearCache.put(id, new String(rawPayload, java.nio.charset.StandardCharsets.UTF_8), null, ttl, stamp, version);
        }
    }

    private record BinaryPointReadBundle(
            byte[] payload, byte[] tombstone, byte[] version, long ttlMillis, long observedAtNanos) {}

    private BinaryPointReadBundle pointValuesBinaryWithTtl(
            byte[] entityKey, byte[] tombstoneKey, byte[] versionKey, boolean versioned) {
        if (versioned && jedis.clustered()) {
            return null;
        }
        redis.clients.jedis.AbstractPipeline pipeline;
        try {
            pipeline = jedis.pipeline();
        } catch (RuntimeException unsupported) {
            return null;
        }
        if (pipeline == null) {
            return null;
        }
        try (pipeline) {
            redis.clients.jedis.Response<byte[]> entityResp = pipeline.get(entityKey);
            redis.clients.jedis.Response<byte[]> tombstoneResp = pipeline.get(tombstoneKey);
            redis.clients.jedis.Response<byte[]> versionResp = versioned ? pipeline.get(versionKey) : null;
            redis.clients.jedis.Response<Long> ttlResp = pipeline.pttl(entityKey);
            if (entityResp == null || tombstoneResp == null || ttlResp == null || (versioned && versionResp == null)) {
                return null;
            }
            long observedAt = System.nanoTime();
            pipeline.sync();
            Long ttlObj = ttlResp.get();
            long ttl = ttlObj == null ? -2L : ttlObj.longValue();
            return new BinaryPointReadBundle(
                    entityResp.get(),
                    tombstoneResp.get(),
                    versionResp == null ? null : versionResp.get(),
                    ttl,
                    observedAt);
        } catch (UnsupportedOperationException unsupported) {
            return null;
        }
    }

    private Optional<T> findByIdBinary(
            ID id,
            boolean local,
            String localId,
            RedisNearCacheCoordinator.Store.Stamp stamp,
            long minimumVersion) {
        observationTier(Tier.REDIS);
        boolean coalesced = pointReads != null && pointReads.coalesce(minimumVersion);
        RedisBoundedPointRead.RawRead rawCoalesced = null;
        BinaryPointReadBundle bundle = null;
        List<byte[]> values = null;
        byte[] entityKey = null;
        if (coalesced) {
            rawCoalesced = pointReads.runtime().readSyncRaw(fastEntityKey(id), fastTombstoneKey(id), local);
        } else {
            entityKey = binaryKeyPrefixes.entityKey(id);
            byte[] tombstoneKey = binaryKeyPrefixes.tombstoneKey(id);
            byte[] versionKey = minimumVersion > 0 ? binaryKeyPrefixes.versionKey(id) : null;
            if (local) {
                bundle = pointValuesBinaryWithTtl(entityKey, tombstoneKey, versionKey, minimumVersion > 0);
            }
            if (bundle == null) {
                if (minimumVersion > 0 && jedis.clustered()) {
                    // Clustered causal reads preserve RedisCausalReads verification semantics.
                    List<String> strVals = pointValues(id, true);
                    verifyCausalVersion(id, strVals.get(2));
                    if (strVals.get(1) != null) {
                        observationOutcome(Outcome.TOMBSTONE);
                        return Optional.empty();
                    }
                    String encoded = strVals.get(0);
                    if (encoded == null) {
                        throw new IllegalStateException("Causal entity payload is unavailable; SQL fallback cannot certify this version");
                    }
                    T entity = codec.fromRedisValue(encoded);
                    verifyTenant(entity);
                    if (!pageCacheManager.shouldServeCachedEntity(entity)) {
                        if (effectiveCachePolicy().hotPolicy().evictWhenRejected()) pageCacheManager.removeEntity(id);
                        return Optional.empty();
                    }
                    pageCacheManager.recordEntityAccessAsync(id);
                    if (local && nearCacheActive()) {
                        long nearTtl = jedis.commands().pttl(fastEntityKey(id));
                        putNear(localId, encoded, entity, nearTtl, stamp,
                                strVals.get(2) == null ? 0L : Long.parseLong(strVals.get(2)));
                    }
                    if (!fetchPlan.includes().isEmpty()) applyFetchPlan(List.of(entity));
                    return Optional.of(entity);
                }
                values = minimumVersion > 0
                        ? jedis.mgetBytes(entityKey, tombstoneKey, versionKey)
                        : jedis.mgetBytes(entityKey, tombstoneKey);
            }
        }

        byte[] versionBytes = bundle != null ? bundle.version()
                : (values != null && minimumVersion > 0 ? values.get(2) : null);
        long observedVersion = 0L;
        if (minimumVersion > 0) {
            if (versionBytes == null || (observedVersion = RedisBinaryKeyPrefixes.parseAsciiLong(versionBytes)) < minimumVersion) {
                throw new IllegalStateException("Causal version is not available for " + metadata.entityName());
            }
        }
        byte[] tombstoneBytes = rawCoalesced != null ? rawCoalesced.tombstone()
                : (bundle != null ? bundle.tombstone() : values.get(1));
        if (tombstoneBytes != null) {
            observationOutcome(Outcome.TOMBSTONE);
            return Optional.empty();
        }
        byte[] payloadBytes = rawCoalesced != null ? rawCoalesced.payload()
                : (bundle != null ? bundle.payload() : values.get(0));
        if (payloadBytes == null) {
            if (minimumVersion > 0) {
                throw new IllegalStateException("Causal entity payload is unavailable; SQL fallback cannot certify this version");
            }
            Optional<T> loaded = loadByIdFromSource(id);
            loaded.ifPresent(this::verifyTenant);
            loaded.ifPresent(entity -> applyFetchPlan(List.of(entity)));
            return loaded;
        }
        T entity = codec.fromWireBytes(payloadBytes);
        verifyTenant(entity);
        if (!pageCacheManager.shouldServeCachedEntity(entity)) {
            if (effectiveCachePolicy().hotPolicy().evictWhenRejected()) {
                pageCacheManager.removeEntity(id);
            }
            return Optional.empty();
        }
        pageCacheManager.recordEntityAccessAsync(id);
        if (local && nearCacheActive()) {
            long nearTtl = rawCoalesced != null
                    ? rawPointReadTtl(rawCoalesced, fastEntityKey(id))
                    : (bundle != null
                            ? adjustedTtl(bundle.ttlMillis(), bundle.observedAtNanos())
                            : jedis.commands().pttl(entityKey));
            putNearBinary(localId, payloadBytes, entity, nearTtl, stamp, observedVersion);
        }
        if (!fetchPlan.includes().isEmpty()) {
            applyFetchPlan(List.of(entity));
        }
        return Optional.of(entity);
    }

    private redis.clients.jedis.AbstractPipeline openPipelineQuietly() {
        try {
            return jedis.pipeline();
        } catch (RuntimeException unsupported) {
            return null;
        }
    }

    private void findAllBatchBinary(
            List<ID> batch,
            Map<ID, T> found,
            List<ID> accessed,
            boolean local,
            RedisNearCacheCoordinator.Store.Stamp[] stamps,
            long fetched,
            boolean causal) {
        int size = batch.size();
        byte[][] rawKeys = new byte[size * (causal ? 3 : 2)][];
        for (int i = 0; i < size; i++) {
            ID id = batch.get(i);
            rawKeys[i] = binaryKeyPrefixes.entityKey(id);
            rawKeys[size + i] = binaryKeyPrefixes.tombstoneKey(id);
            if (causal) {
                rawKeys[size * 2 + i] = binaryKeyPrefixes.versionKey(id);
            }
        }
        observationTier(Tier.REDIS);
        List<byte[]> values = null;
        List<redis.clients.jedis.Response<Long>> ttls = local ? new ArrayList<>(size) : List.of();
        long[] ttlValues = null;
        if (local) {
            var pipeline = openPipelineQuietly();
            if (pipeline != null && (!jedis.clustered() || keyStrategy.sameSlotPerNamespace())) {
                try (pipeline) {
                    var mgetResp = pipeline.mget(rawKeys);
                    for (int i = 0; i < size; i++) ttls.add(pipeline.pttl(rawKeys[i]));
                    pipeline.sync();
                    values = mgetResp.get();
                } catch (UnsupportedOperationException unsupported) {
                    values = null;
                    ttls.clear();
                }
            } else if (pipeline != null && !causal) {
                try (pipeline) {
                    var entityResps = new ArrayList<redis.clients.jedis.Response<byte[]>>(size);
                    var tombResps = new ArrayList<redis.clients.jedis.Response<byte[]>>(size);
                    for (int i = 0; i < size; i++) {
                        entityResps.add(pipeline.get(rawKeys[i]));
                        tombResps.add(pipeline.get(rawKeys[size + i]));
                        ttls.add(pipeline.pttl(rawKeys[i]));
                    }
                    pipeline.sync();
                    values = new ArrayList<>(size * 2);
                    for (int i = 0; i < size; i++) values.add(entityResps.get(i).get());
                    for (int i = 0; i < size; i++) values.add(tombResps.get(i).get());
                } catch (UnsupportedOperationException unsupported) {
                    values = null;
                    ttls.clear();
                }
            }
        }
        if (values == null) {
            values = jedis.mgetBytes(rawKeys);
            if (local) {
                try (var pipeline = jedis.pipeline()) {
                    for (int i = 0; i < size; i++) {
                        ttls.add(pipeline.pttl(rawKeys[i]));
                    }
                    pipeline.sync();
                }
            }
        }
        long elapsedMillis = local ? (System.nanoTime() - fetched + 999_999L) / 1_000_000L : 0L;
        CachePolicy servePolicy = effectiveCachePolicy();
        boolean evictRejected = servePolicy.hotPolicy().evictWhenRejected();
        for (int i = 0; i < size; i++) {
            ID id = batch.get(i);
            byte[] versionBytes = causal ? values.get(size * 2 + i) : null;
            long version = 0L;
            if (causal) {
                long required = requiredVersion(id);
                if (versionBytes != null) {
                    version = RedisBinaryKeyPrefixes.parseAsciiLong(versionBytes);
                }
                if (required > 0 && (versionBytes == null || version < required)) {
                    throw new IllegalStateException("Causal version is not available for " + metadata.entityName());
                }
            }
            byte[] payloadBytes = values.get(i);
            if (payloadBytes == null || values.get(size + i) != null) continue;
            T entity = codec.fromWireBytes(payloadBytes);
            verifyTenant(entity);
            if (pageCacheManager.shouldServeCachedEntity(entity, servePolicy)) {
                found.put(id, entity);
                accessed.add(id);
                if (local && nearCacheActive()) {
                    long ttl = ttls.get(i).get();
                    if (ttl > 0) ttl = Math.max(0, ttl - elapsedMillis);
                    putNearBinary(String.valueOf(id), payloadBytes, entity, ttl, stamps[i], version);
                }
            } else if (evictRejected) {
                pageCacheManager.removeEntity(id);
            }
        }
    }

    private volatile String cachedHotSetKey;
    private volatile byte[] cachedHotSetKeyBytes;

    private RedisFunctionExecutor.HotSetFusion buildInLuaHotSetFusion(CachePolicy policy, boolean cacheEntity) {
        if (!cacheEntity
                || metadata.tenantPurgeEnabled()
                || functionExecutor == null
                || !functionExecutor.supportsInLuaHotSet()
                || !pageCacheManager.canFuseGlobalHotSet(policy)
                || policy.hotEntityLimit() == CachePolicy.DISABLED
                || (jedis.clustered() && !keyStrategy.sameSlotPerNamespace())) {
            return null;
        }
        String hk = cachedHotSetKey;
        byte[] hkb = cachedHotSetKeyBytes;
        if (hk == null || hkb == null) {
            hk = keyStrategy.hotSetKey(metadata.redisNamespace());
            hkb = RedisBinaryKeyPrefixes.encodeAsciiOrUtf8(hk);
            cachedHotSetKey = hk;
            cachedHotSetKeyBytes = hkb;
        }
        int limit = policy.hotEntityLimit();
        boolean lru = policy.lruEvictionEnabled() && limit > 0;
        return new RedisFunctionExecutor.HotSetFusion(hk, hkb, System.currentTimeMillis(), limit, lru);
    }

    private byte[] compactionStreamKeyBytes(Object id) {
        if (singleCompactionStreamKeyBytes != null) {
            return singleCompactionStreamKeyBytes;
        }
        return RedisBinaryKeyPrefixes.encodeAsciiOrUtf8(
                keyStrategy.compactionStreamKey(compactionStreamKey, metadata.redisNamespace(), id, compactionShardCount));
    }

    private long requiredVersion(ID id) {
        return com.reactor.cachedb.core.causal.CacheCausalContext.requiredVersion(metadata.redisNamespace(), id);
    }

    private boolean hasAnyCausalVersion(List<ID> ids) {
        for (int i = 0, n = ids.size(); i < n; i++) {
            if (requiredVersion(ids.get(i)) > 0L) return true;
        }
        return false;
    }

    private void requireUnversionedReadAllowed() {
        rejectUncertifiedProtectedRead();
        if (com.reactor.cachedb.core.causal.CacheCausalContext.hasRequirements(metadata.redisNamespace()))
            throw new com.reactor.cachedb.core.exception.CacheCausalReadUnsupportedException();
    }

    private void verifyCausalVersion(ID id, String version) {
        long required = requiredVersion(id);
        if (required > 0 && (version == null || Long.parseLong(version) < required))
            throw new IllegalStateException("Causal version is not available for " + metadata.entityName());
    }

    private String fastEntityKey(Object id) {
        return standardKeyLayout ? entityKeyPrefix.concat(String.valueOf(id))
                : keyStrategy.entityKey(metadata.redisNamespace(), id);
    }

    private String fastTombstoneKey(Object id) {
        return standardKeyLayout ? tombstoneKeyPrefix.concat(String.valueOf(id))
                : keyStrategy.tombstoneKey(metadata.redisNamespace(), id);
    }

    private String fastVersionKey(Object id) {
        return standardKeyLayout ? versionKeyPrefix.concat(String.valueOf(id))
                : keyStrategy.versionKey(metadata.redisNamespace(), id);
    }

    record PointReadBundle(String payload, String tombstone, String version, long ttlMillis, long observedAtNanos) {}

    PointReadBundle pointValuesWithTtl(
            String entityKey, String tombstoneKey, String versionKey, boolean versioned) {
        if (versioned && jedis.clustered()) {
            return null;
        }
        redis.clients.jedis.AbstractPipeline pipeline;
        try {
            pipeline = jedis.pipeline();
        } catch (RuntimeException unsupported) {
            return null;
        }
        if (pipeline == null) {
            return null;
        }
        try (pipeline) {
            redis.clients.jedis.Response<String> entityResp = pipeline.get(entityKey);
            redis.clients.jedis.Response<String> tombstoneResp = pipeline.get(tombstoneKey);
            redis.clients.jedis.Response<String> versionResp = versioned ? pipeline.get(versionKey) : null;
            redis.clients.jedis.Response<Long> ttlResp = pipeline.pttl(entityKey);
            if (entityResp == null || tombstoneResp == null || ttlResp == null || (versioned && versionResp == null)) {
                return null;
            }
            long observedAt = System.nanoTime();
            pipeline.sync();
            Long ttlObj = ttlResp.get();
            long ttl = ttlObj == null ? -2L : ttlObj.longValue();
            return new PointReadBundle(
                    entityResp.get(),
                    tombstoneResp.get(),
                    versionResp == null ? null : versionResp.get(),
                    ttl,
                    observedAt);
        } catch (UnsupportedOperationException unsupported) {
            return null;
        }
    }

    private List<String> pointValues(ID id, boolean versioned) {
        String entity = fastEntityKey(id);
        String deleted = fastTombstoneKey(id);
        if (!versioned) return jedis.mget(entity, deleted);
        String version = fastVersionKey(id);
        if (!jedis.clustered()) return jedis.mget(entity, deleted, version);
        return RedisCausalReads.read(jedis, List.of(entity), List.of(deleted), List.of(version),
                (index, observed) -> verifyCausalVersion(id, observed));
    }

    private long pointReadTtl(RedisPointRead read, String entityKey) {
        if (read == null) return jedis.commands().pttl(entityKey); // Unchanged legacy bypass path.
        long ttl = read.ttlMillis();
        if (ttl == RedisPointRead.TTL_NOT_REQUESTED) return 0; // Never cache an unqualified TTL.
        if (ttl > 0) ttl = Math.max(0, ttl - (System.nanoTime() - read.observedAtNanos() + 999_999L) / 1_000_000L);
        return ttl;
    }

    private static long adjustedTtl(long ttl, long observedAtNanos) {
        if (ttl > 0) {
            return Math.max(0, ttl - (System.nanoTime() - observedAtNanos + 999_999L) / 1_000_000L);
        }
        return ttl;
    }

    private void refreshNear(ID id) {
        if (!nearCacheActive()) return;
        String localId = String.valueOf(id);
        var stamp = nearCache.capture(localId);
        String entityKey = fastEntityKey(id);
        String tombstoneKey = fastTombstoneKey(id);
        String versionKey = fastVersionKey(id);
        PointReadBundle bundle = pointValuesWithTtl(entityKey, tombstoneKey, versionKey, true);
        String encoded;
        String tombstone;
        String versionStr;
        long ttl;
        if (bundle != null) {
            encoded = bundle.payload();
            tombstone = bundle.tombstone();
            versionStr = bundle.version();
            ttl = adjustedTtl(bundle.ttlMillis(), bundle.observedAtNanos());
        } else {
            long started = System.nanoTime();
            var values = pointValues(id, true);
            encoded = values.get(0);
            tombstone = values.get(1);
            versionStr = values.get(2);
            if (encoded == null || tombstone != null) { invalidateNear(id); return; }
            ttl = adjustedTtl(jedis.commands().pttl(entityKey), started);
        }
        if (encoded == null || tombstone != null) { invalidateNear(id); return; }
        T entity = codec.fromRedisValue(encoded); verifyTenant(entity);
        if (!pageCacheManager.shouldServeCachedEntity(entity)) { invalidateNear(id); return; }
        if (nearCacheActive()) putNear(localId, encoded, entity,
                ttl, stamp, versionStr == null ? 0 : Long.parseLong(versionStr));
    }

    private Object shareableNearEntity(T entity, String payload) {
        return canShareNear(payload) ? entity : null;
    }
    private boolean canShareNear(String payload) {
        return metadata.deeplyImmutable() && metadata.schemaVersion() == 1 && fetchPlan.includes().isEmpty()
                && !payload.startsWith("~Z:") && !payload.startsWith("~v");
    }

    private String activeTenant() {
        return com.reactor.cachedb.core.tenant.TenantAccess.active(metadata);
    }

    private void requireTenantMaintenanceScope() {
        com.reactor.cachedb.core.protection.TenantProtectionGate.requireLegacy(metadata);
        if (metadata.tenantFieldName() != null
                && !com.reactor.cachedb.core.tenant.CacheTenantContext.isAdministrative())
            throw new com.reactor.cachedb.core.exception.CacheTenantAccessDeniedException(metadata.entityName());
    }

    private void verifyTenant(T entity) {
        requireProtectedMutation();
        com.reactor.cachedb.core.tenant.TenantAccess.verify(metadata, entity);
    }

    private QuerySpec tenantQuery(QuerySpec query) {
        com.reactor.cachedb.core.crypto.EncryptedStorageChecks.validateQuery(metadata, query);
        return com.reactor.cachedb.core.tenant.TenantAccess.scoped(metadata, query);
    }

    private void ensureTenantOwner(ID id, boolean create) {
        requireProtectedMutation();
        if (metadata.tenantPurgeEnabled()) {
            String tenant = activeTenant();
            if (!tenant.equals(jedis.commands().get(keyStrategy.versionKey(metadata.redisNamespace(), id) + ":tenant")))
                throw new com.reactor.cachedb.core.protection.ProtectionException(
                        com.reactor.cachedb.core.protection.ProtectionException.Code.MIGRATION_REQUIRED);
            return;
        }
        verifyTenantOwner(id, create, true);
    }

    private boolean verifyTenantOwner(ID id, boolean create, boolean initialize) {
        String tenant = activeTenant();
        if (tenant == null) return true;
        if (!functionExecutor.enabled()) throw new IllegalStateException("Tenant writes require atomic Redis Functions");
        String known = verifiedOwners.get(id);
        if (known != null) {
            if (!known.equals(tenant)) throw new com.reactor.cachedb.core.exception.CacheTenantAccessDeniedException(metadata.entityName());
            return true;
        }
        String ownerKey = keyStrategy.versionKey(metadata.redisNamespace(), id) + ":tenant";
        String owner = jedis.commands().get(ownerKey);
        return verifyObservedOwner(id, tenant, create, initialize, owner);
    }

    private boolean verifyObservedOwner(ID id, String tenant, boolean create, boolean initialize, String owner) {
        String ownerKey = keyStrategy.versionKey(metadata.redisNamespace(), id) + ":tenant";
        if (owner == null) {
            var owners = loadSourceOwners(List.of(id));
            String sourceOwner = owners.get(id);
            if (sourceOwner != null && !tenant.equals(sourceOwner) || !create && sourceOwner == null)
                throw new com.reactor.cachedb.core.exception.CacheTenantAccessDeniedException(metadata.entityName());
            if (!initialize) return false;
            jedis.commands().setnx(ownerKey, tenant);
            owner = jedis.commands().get(ownerKey);
        }
        if (!tenant.equals(owner)) throw new com.reactor.cachedb.core.exception.CacheTenantAccessDeniedException(metadata.entityName());
        verifiedOwners.put(id, owner);
        return true;
    }

    @SuppressWarnings("unchecked")
    private Map<ID, String> loadSourceOwners(Collection<ID> ids) {
        var loader = currentByIdLoader();
        if (!(loader instanceof com.reactor.cachedb.core.page.EntityOwnershipLoader<?>))
            throw new IllegalStateException("Tenant ownership bootstrap requires a trusted EntityOwnershipLoader; registerJdbcBacked supplies one");
        Map<ID, String> result;
        try (var admin = com.reactor.cachedb.core.tenant.CacheTenantContext.administrative()) {
            result = ((com.reactor.cachedb.core.page.EntityOwnershipLoader<ID>) loader).loadTenantOwners(ids);
        }
        if (result == null || result.size() > ids.size() || !new java.util.HashSet<>(ids).containsAll(result.keySet()))
            throw new IllegalStateException("Invalid complete ownership source result");
        for (String owner : result.values()) if (owner == null || owner.isBlank() || owner.length() > 256)
            throw new IllegalStateException("Invalid source tenant identity");
        return result;
    }

    private void verifyProtectedWriteOwner(ID id, String tenant) {
        requireProtectedMutation();
        if (metadata.tenantPurgeEnabled()) { ensureTenantOwner(id, false); return; }
        if (tenant == null || !com.reactor.cachedb.core.crypto.EncryptedStorageChecks.protectedEntity(metadata)) return;
        String known = verifiedOwners.get(id);
        if (known == null) known = jedis.commands().get(keyStrategy.versionKey(metadata.redisNamespace(), id) + ":tenant");
        if (!tenant.equals(known)) throw new com.reactor.cachedb.core.exception.CacheTenantAccessDeniedException(metadata.entityName());
        verifiedOwners.put(id, known);
    }

    private void prepareEntityTenantOwner(T entity) {
        if (metadata.tenantPurgeEnabled()) {
            // Protected writes verify the :tenant owner key atomically inside FCALL before any mutation.
            requireProtectedMutation();
            return;
        }
        if (com.reactor.cachedb.core.crypto.EncryptedStorageChecks.protectedEntity(metadata) && metadata.tenantFieldName() != null) {
            verifyProtectedWriteOwner(metadata.idAccessor().apply(entity), metadata.extractTenantId(entity));
            return;
        }
        if (metadata.tenantFieldName() != null && com.reactor.cachedb.core.tenant.CacheTenantContext.isAdministrative()) {
            try (var tenant = com.reactor.cachedb.core.tenant.CacheTenantContext.withTenant(metadata.extractTenantId(entity))) {
                ensureTenantOwner(metadata.idAccessor().apply(entity), true);
            }
        } else ensureTenantOwner(metadata.idAccessor().apply(entity), true);
    }

    private void claimVerifiedTenantOwner(ID id) {
        String tenant = activeTenant();
        if (tenant == null) return;
        String key = keyStrategy.versionKey(metadata.redisNamespace(), id) + ":tenant";
        jedis.commands().setnx(key, tenant);
        if (!tenant.equals(jedis.commands().get(key)))
            throw new com.reactor.cachedb.core.exception.CacheTenantAccessDeniedException(metadata.entityName());
        verifiedOwners.put(id, tenant);
    }

    private void prepareTenantOwners(List<T> entities) {
        if (metadata.tenantPurgeEnabled()) {
            requireProtectedMutation();
            String tenant = activeTenant();
            for (int start = 0; start < entities.size(); start += 128) {
                var replies = new ArrayList<redis.clients.jedis.Response<String>>();
                int end = Math.min(entities.size(), start + 128);
                try (var pipeline = jedis.pipeline()) {
                    for (int i = start; i < end; i++) replies.add(pipeline.get(
                            keyStrategy.versionKey(metadata.redisNamespace(), metadata.idAccessor().apply(entities.get(i))) + ":tenant"));
                    pipeline.sync();
                    for (var reply : replies) if (!tenant.equals(reply.get()))
                        throw new com.reactor.cachedb.core.protection.ProtectionException(
                                com.reactor.cachedb.core.protection.ProtectionException.Code.MIGRATION_REQUIRED);
                }
            }
            return;
        }
        if (metadata.tenantFieldName() != null && com.reactor.cachedb.core.tenant.CacheTenantContext.isAdministrative()) {
            var groups = new LinkedHashMap<String, List<T>>();
            for (T row : entities) groups.computeIfAbsent(java.util.Objects.requireNonNull(metadata.extractTenantId(row)), ignored -> new ArrayList<>()).add(row);
            for (var group : groups.entrySet()) try (var scope = com.reactor.cachedb.core.tenant.CacheTenantContext.withTenant(group.getKey())) {
                prepareTenantOwners(group.getValue());
            }
            return;
        }
        String tenant = activeTenant();
        if (tenant == null) return;
        if (!functionExecutor.enabled()) throw new IllegalStateException("Tenant writes require atomic Redis Functions");
        var uncachedIds = new ArrayList<ID>();
        for (int i = 0; i < entities.size(); i++) {
            ID id = metadata.idAccessor().apply(entities.get(i));
            String known = verifiedOwners.get(id);
            if (known != null) {
                if (!tenant.equals(known)) {
                    throw new com.reactor.cachedb.core.exception.CacheTenantAccessDeniedException(metadata.entityName());
                }
            } else {
                uncachedIds.add(id);
            }
        }
        if (uncachedIds.isEmpty()) {
            return;
        }
        var unknown = new ArrayList<ID>();
        for (int start = 0; start < uncachedIds.size(); start += 128) {
            var responses = new ArrayList<redis.clients.jedis.Response<String>>();
            int end = Math.min(uncachedIds.size(), start + 128);
            try (var pipeline = jedis.pipeline()) {
                for (int i = start; i < end; i++) responses.add(pipeline.get(
                        keyStrategy.versionKey(metadata.redisNamespace(), uncachedIds.get(i)) + ":tenant"));
                pipeline.sync();
                for (int i = start; i < end; i++) {
                    ID id = uncachedIds.get(i);
                    String owner = responses.get(i - start).get();
                    if (owner == null) unknown.add(id);
                    else if (!tenant.equals(owner)) throw new com.reactor.cachedb.core.exception.CacheTenantAccessDeniedException(metadata.entityName());
                    else verifiedOwners.put(id, owner);
                }
            }
        }
        if (!unknown.isEmpty() && com.reactor.cachedb.core.crypto.EncryptedStorageChecks.protectedEntity(metadata))
            throw new com.reactor.cachedb.core.exception.CacheTenantAccessDeniedException(metadata.entityName());
        for (int start = 0; start < unknown.size(); start += 500) {
            var ids = unknown.subList(start, Math.min(unknown.size(), start + 500));
            var existing = loadSourceOwners(ids);
            for (String owner : existing.values()) if (!tenant.equals(owner))
                throw new com.reactor.cachedb.core.exception.CacheTenantAccessDeniedException(metadata.entityName());
        }
        for (int start = 0; start < unknown.size(); start += 128) {
            var confirmations = new ArrayList<redis.clients.jedis.Response<String>>();
            var chunk = unknown.subList(start, Math.min(unknown.size(), start + 128));
            try (var pipeline = jedis.pipeline()) {
                for (ID id : chunk) {
                    String key = keyStrategy.versionKey(metadata.redisNamespace(), id) + ":tenant";
                    pipeline.setnx(key, tenant); confirmations.add(pipeline.get(key));
                }
                pipeline.sync();
                for (int i = 0; i < chunk.size(); i++) {
                    if (!tenant.equals(confirmations.get(i).get()))
                        throw new com.reactor.cachedb.core.exception.CacheTenantAccessDeniedException(metadata.entityName());
                    verifiedOwners.put(chunk.get(i), tenant);
                }
            }
        }
    }
    private volatile com.reactor.cachedb.core.config.MutationConfig mutationConfig = com.reactor.cachedb.core.config.MutationConfig.defaults();
    private volatile RedisWriteCoalescer<T, ID> writeCoalescer;

    public RedisEntityRepository<T, ID> withMutationConfig(com.reactor.cachedb.core.config.MutationConfig config) {
        mutationConfig = java.util.Objects.requireNonNull(config);
        return this;
    }

    /** Opt-in adaptive write micro-batching folding concurrent single-row saves into {@code saveBatch()}. */
    public RedisEntityRepository<T, ID> withWriteCoalescing(
            com.reactor.cachedb.core.config.RedisWriteCoalescingConfig config) {
        java.util.Objects.requireNonNull(config, "config");
        this.writeCoalescer = config.enabled()
                ? new RedisWriteCoalescer<>(config, metadata.idAccessor(), this::saveCoalescedBatch)
                : null;
        return this;
    }

    public RedisWriteCoalescer<T, ID> writeCoalescer() {
        return writeCoalescer;
    }

    private RedisEntityRepository<T, ID> withWriteCoalescerState(RedisEntityRepository<T, ID> source) {
        this.writeCoalescer = source.writeCoalescer;
        this.binaryWireTransport = source.binaryWireTransport;
        return this;
    }

    /**
     * Opt-in end-to-end raw {@code byte[]} binary Redis wire transport.
     *
     * <p>When enabled with a {@code BINARY_V2}-capable codec and a binary-capable Redis client,
     * reads and writes bypass {@code ~B2:} 6-bit ASCII expansion and UTF-16 {@code String}
     * conversion while transparently decoding legacy {@code ~B2:} and JSON payloads.
     */
    public RedisEntityRepository<T, ID> withBinaryWireTransport(boolean enabled) {
        this.binaryWireTransport = enabled;
        return this;
    }

    public boolean binaryWireTransportEnabled() {
        return binaryWireTransport;
    }

    private boolean useBinaryWire() {
        return binaryWireTransport
                && binaryKeyPrefixes != null
                && codec.binaryWireCodec()
                && jedis.supportsBinaryTransport()
                && !com.reactor.cachedb.core.crypto.EncryptedStorageChecks.protectedEntity(metadata);
    }

    private List<WriteReceipt<T, ID>> saveCoalescedBatch(List<T> batch) {
        prepareTenantOwners(batch);
        return saveBatch(batch);
    }
    private final Map<String, ProjectionSupport<T, ID, ?>> projectionSupportCache =
            new ConcurrentHashMap<>();

    @Override
    public RepositoryCapabilities capabilities() {
        return pointReads != null && functionExecutor != null && functionExecutor.supportsBulkDelete()
                ? CAPABILITIES : LEGACY_CAPABILITIES;
    }

    @Override public com.reactor.cachedb.core.api.EntityQueryCapacity entityQueryCapacity() {
        CachePolicy policy = producerGuard == null ? cachePolicy : producerGuard.cachedEffectiveCachePolicy(cachePolicy);
        return ReadShapeGuardrails.entityQueryCapacity(policy, readShapeGuardrailConfig);
    }

    public RedisEntityRepository(
            JedisPooled jedis,
            EntityMetadata<T, ID> metadata,
            EntityCodec<T> codec,
            WriteBehindQueue writeBehindQueue,
            RedisKeyStrategy keyStrategy,
            FetchPlan fetchPlan,
            CachePolicy cachePolicy,
            RedisFunctionExecutor functionExecutor,
            RedisProducerGuard producerGuard,
            RedisGuardrailConfig guardrailConfig,
            String streamKey,
            String compactionStreamKey,
            int compactionShardCount,
            EntityRegistry entityRegistry,
            RelationBatchLoader<T> relationBatchLoader,
            RelationConfig relationConfig,
            QueryIndexConfig queryIndexConfig,
            EntityPageLoader<T> pageLoader,
            PageCacheConfig pageCacheConfig,
            ReadShapeGuardrailConfig readShapeGuardrailConfig,
            RedisPageCacheManager<T, ID> pageCacheManager,
            QueryEvaluator queryEvaluator,
            RedisQueryIndexManager<T, ID> queryIndexManager,
            StoragePerformanceCollector performanceCollector,
            JedisPooled backgroundJedis,
            ProjectionRefreshDispatcher projectionRefreshDispatcher,
            RedisProjectionRefreshQueue projectionRefreshQueue) {
        this(
                JedisPooledOperations.of(jedis),
                metadata,
                codec,
                writeBehindQueue,
                keyStrategy,
                fetchPlan,
                cachePolicy,
                functionExecutor,
                producerGuard,
                guardrailConfig,
                streamKey,
                compactionStreamKey,
                compactionShardCount,
                entityRegistry,
                relationBatchLoader,
                relationConfig,
                queryIndexConfig,
                pageLoader,
                pageCacheConfig,
                readShapeGuardrailConfig,
                pageCacheManager,
                queryEvaluator,
                queryIndexManager,
                performanceCollector,
                JedisPooledOperations.of(backgroundJedis),
                projectionRefreshDispatcher,
                projectionRefreshQueue);
    }

    public RedisEntityRepository(
            RedisClientOperations jedis,
            EntityMetadata<T, ID> metadata,
            EntityCodec<T> codec,
            WriteBehindQueue writeBehindQueue,
            RedisKeyStrategy keyStrategy,
            FetchPlan fetchPlan,
            CachePolicy cachePolicy,
            RedisFunctionExecutor functionExecutor,
            RedisProducerGuard producerGuard,
            RedisGuardrailConfig guardrailConfig,
            String streamKey,
            String compactionStreamKey,
            int compactionShardCount,
            EntityRegistry entityRegistry,
            RelationBatchLoader<T> relationBatchLoader,
            RelationConfig relationConfig,
            QueryIndexConfig queryIndexConfig,
            EntityPageLoader<T> pageLoader,
            PageCacheConfig pageCacheConfig,
            ReadShapeGuardrailConfig readShapeGuardrailConfig,
            RedisPageCacheManager<T, ID> pageCacheManager,
            QueryEvaluator queryEvaluator,
            RedisQueryIndexManager<T, ID> queryIndexManager,
            StoragePerformanceCollector performanceCollector,
            RedisClientOperations backgroundJedis,
            ProjectionRefreshDispatcher projectionRefreshDispatcher,
            RedisProjectionRefreshQueue projectionRefreshQueue) {
        this(
                jedis,
                metadata,
                codec,
                writeBehindQueue,
                keyStrategy,
                fetchPlan,
                cachePolicy,
                functionExecutor,
                producerGuard,
                guardrailConfig,
                streamKey,
                compactionStreamKey,
                compactionShardCount,
                entityRegistry,
                relationBatchLoader,
                relationConfig,
                queryIndexConfig,
                pageLoader,
                new NoOpEntityByIdLoader<>(),
                new NoOpEntityQueryLoader<>(),
                pageCacheConfig,
                ReadThroughConfig.defaults(),
                readShapeGuardrailConfig,
                pageCacheManager,
                queryEvaluator,
                queryIndexManager,
                performanceCollector,
                backgroundJedis,
                projectionRefreshDispatcher,
                projectionRefreshQueue);
    }

    public RedisEntityRepository(
            JedisPooled jedis,
            EntityMetadata<T, ID> metadata,
            EntityCodec<T> codec,
            WriteBehindQueue writeBehindQueue,
            RedisKeyStrategy keyStrategy,
            FetchPlan fetchPlan,
            CachePolicy cachePolicy,
            RedisFunctionExecutor functionExecutor,
            RedisProducerGuard producerGuard,
            RedisGuardrailConfig guardrailConfig,
            String streamKey,
            String compactionStreamKey,
            int compactionShardCount,
            EntityRegistry entityRegistry,
            RelationBatchLoader<T> relationBatchLoader,
            RelationConfig relationConfig,
            QueryIndexConfig queryIndexConfig,
            EntityPageLoader<T> pageLoader,
            EntityByIdLoader<T, ID> byIdLoader,
            EntityQueryLoader<T> queryLoader,
            PageCacheConfig pageCacheConfig,
            ReadThroughConfig readThroughConfig,
            ReadShapeGuardrailConfig readShapeGuardrailConfig,
            RedisPageCacheManager<T, ID> pageCacheManager,
            QueryEvaluator queryEvaluator,
            RedisQueryIndexManager<T, ID> queryIndexManager,
            StoragePerformanceCollector performanceCollector,
            JedisPooled backgroundJedis,
            ProjectionRefreshDispatcher projectionRefreshDispatcher,
            RedisProjectionRefreshQueue projectionRefreshQueue) {
        this(
                JedisPooledOperations.of(jedis),
                metadata,
                codec,
                writeBehindQueue,
                keyStrategy,
                fetchPlan,
                cachePolicy,
                functionExecutor,
                producerGuard,
                guardrailConfig,
                streamKey,
                compactionStreamKey,
                compactionShardCount,
                entityRegistry,
                relationBatchLoader,
                relationConfig,
                queryIndexConfig,
                pageLoader,
                byIdLoader,
                queryLoader,
                pageCacheConfig,
                readThroughConfig,
                readShapeGuardrailConfig,
                pageCacheManager,
                queryEvaluator,
                queryIndexManager,
                performanceCollector,
                JedisPooledOperations.of(backgroundJedis),
                projectionRefreshDispatcher,
                projectionRefreshQueue);
    }

    public RedisEntityRepository(
            RedisClientOperations jedis,
            EntityMetadata<T, ID> metadata,
            EntityCodec<T> codec,
            WriteBehindQueue writeBehindQueue,
            RedisKeyStrategy keyStrategy,
            FetchPlan fetchPlan,
            CachePolicy cachePolicy,
            RedisFunctionExecutor functionExecutor,
            RedisProducerGuard producerGuard,
            RedisGuardrailConfig guardrailConfig,
            String streamKey,
            String compactionStreamKey,
            int compactionShardCount,
            EntityRegistry entityRegistry,
            RelationBatchLoader<T> relationBatchLoader,
            RelationConfig relationConfig,
            QueryIndexConfig queryIndexConfig,
            EntityPageLoader<T> pageLoader,
            EntityByIdLoader<T, ID> byIdLoader,
            EntityQueryLoader<T> queryLoader,
            PageCacheConfig pageCacheConfig,
            ReadThroughConfig readThroughConfig,
            ReadShapeGuardrailConfig readShapeGuardrailConfig,
            RedisPageCacheManager<T, ID> pageCacheManager,
            QueryEvaluator queryEvaluator,
            RedisQueryIndexManager<T, ID> queryIndexManager,
            StoragePerformanceCollector performanceCollector,
            RedisClientOperations backgroundJedis,
            ProjectionRefreshDispatcher projectionRefreshDispatcher,
            RedisProjectionRefreshQueue projectionRefreshQueue) {
        this.jedis = jedis;
        this.backgroundJedis = backgroundJedis == null ? jedis : backgroundJedis;
        this.metadata = metadata;
        com.reactor.cachedb.core.crypto.EncryptedStorageChecks.requireBound(metadata, codec);
        this.codec = com.reactor.cachedb.core.codec.PayloadEntityCodec.wrap(codec, metadata,
                Math.max(metadata.compressionThresholdBytes(), cachePolicy.compressionThresholdBytes()));
        this.writeBehindQueue = writeBehindQueue;
        this.keyStrategy = keyStrategy;
        this.standardKeyLayout = keyStrategy != null
                && (keyStrategy.getClass() == RedisKeyStrategy.class
                        || keyStrategy.getClass() == ClusterHashTagKeyStrategy.class);
        this.entityKeyPrefix = this.standardKeyLayout ? keyStrategy.entityKey(metadata.redisNamespace(), "") : null;
        this.tombstoneKeyPrefix = this.standardKeyLayout ? keyStrategy.tombstoneKey(metadata.redisNamespace(), "") : null;
        this.versionKeyPrefix = this.standardKeyLayout ? keyStrategy.versionKey(metadata.redisNamespace(), "") : null;
        this.binaryKeyPrefixes = this.standardKeyLayout
                ? RedisBinaryKeyPrefixes.forStandardLayout(keyStrategy, metadata.redisNamespace())
                : null;
        this.streamKeyBytes = streamKey == null ? null : RedisBinaryKeyPrefixes.encodeAsciiOrUtf8(streamKey);
        this.singleCompactionStreamKeyBytes = (compactionShardCount <= 1 && compactionStreamKey != null)
                ? RedisBinaryKeyPrefixes.encodeAsciiOrUtf8(compactionStreamKey)
                : null;
        this.fetchPlan = fetchPlan;
        this.cachePolicy = !cachePolicy.nearCachePolicy().enabled() && metadata.nearCachePolicy().enabled()
                ? cachePolicy.withNearCachePolicy(metadata.nearCachePolicy()) : cachePolicy;
        this.functionExecutor = functionExecutor;
        this.producerGuard = producerGuard;
        this.guardrailConfig = guardrailConfig;
        this.streamKey = streamKey;
        this.compactionStreamKey = compactionStreamKey;
        this.compactionShardCount = compactionShardCount;
        this.entityRegistry = entityRegistry;
        this.relationBatchLoader = relationBatchLoader;
        this.relationConfig = relationConfig;
        this.queryIndexConfig = queryIndexConfig;
        this.pageLoader = pageLoader == null ? new NoOpEntityPageLoader<>() : pageLoader;
        this.byIdLoader = byIdLoader == null ? new NoOpEntityByIdLoader<>() : byIdLoader;
        this.queryLoader = queryLoader == null ? new NoOpEntityQueryLoader<>() : queryLoader;
        this.pageCacheConfig =
                pageCacheConfig == null ? PageCacheConfig.defaults() : pageCacheConfig;
        this.readThroughConfig =
                readThroughConfig == null ? ReadThroughConfig.defaults() : readThroughConfig;
        this.readFlights = new com.reactor.cachedb.core.cache.SingleFlightLoader<>(this.readThroughConfig.singleFlight());
        this.readShapeGuardrailConfig = readShapeGuardrailConfig;
        this.pageCacheManager = pageCacheManager;
        this.queryEvaluator = queryEvaluator;
        this.queryIndexManager = queryIndexManager;
        this.performanceCollector = performanceCollector;
        this.projectionRefreshDispatcher = projectionRefreshDispatcher;
        this.projectionRefreshQueue = projectionRefreshQueue;
        this.versionedHydrator = new RedisVersionedHydrator(jedis);
        this.durabilityTracker = new RedisDurabilityTracker(this.backgroundJedis, keyStrategy);
    }

    @Override
    public Optional<T> findById(ID id) {
        if (observationEnabled && !CacheObservationContext.isOwnedBy(observationOwner))
            return CacheObservations.call(observationRecorder, CacheOperation.FIND_BY_ID, metadata.entityName(),
                    observationOwner, () -> findById(id));
        if (metadata.tenantPurgeEnabled()) return protectedPointReads().findById(activeTenant(), id, requiredVersion(id));
        activeTenant();
        if (pointReads != null) pointReads.ensureOpen();
        long startedAt = performanceCollector != null || nearCache != null ? System.nanoTime() : 0L;
        boolean local = nearCache != null && nearCacheActive(startedAt);
        try {
            if (local) {
                T cached = nearValue(id, startedAt, true);
                if (cached != null) {
                    if (!fetchPlan.includes().isEmpty()) {
                        applyFetchPlan(List.of(cached));
                    }
                    return Optional.of(cached);
                }
            }
            String localId = local ? String.valueOf(id) : null;
            var stamp = local ? nearCache.capture(localId) : null;
            long minimumVersion = requiredVersion(id);
            if (useBinaryWire()) {
                return findByIdBinary(id, local, localId, stamp, minimumVersion);
            }
            String entityKey = fastEntityKey(id);
            String tombstoneKey = fastTombstoneKey(id);
            RedisPointRead read = null;
            PointReadBundle bundle = null;
            List<String> values = null;
            observationTier(Tier.REDIS);
            if (pointReads != null && pointReads.coalesce(minimumVersion)) {
                read = pointReads.runtime().readSync(entityKey, tombstoneKey, local);
            } else if (local) {
                bundle = pointValuesWithTtl(
                        entityKey, tombstoneKey, minimumVersion > 0 ? fastVersionKey(id) : null, minimumVersion > 0);
                if (bundle == null) {
                    values = pointValues(id, minimumVersion > 0);
                }
            } else {
                values = pointValues(id, minimumVersion > 0);
            }
            if (minimumVersion > 0) {
                verifyCausalVersion(id, bundle != null ? bundle.version() : values.get(2));
            }
            String tombstone = read != null ? read.tombstone() : (bundle != null ? bundle.tombstone() : values.get(1));
            if (tombstone != null) {
                observationOutcome(Outcome.TOMBSTONE);
                return Optional.empty();
            }
            String encoded = read != null ? read.payload() : (bundle != null ? bundle.payload() : values.get(0));
            if (encoded == null) {
                if (minimumVersion > 0) throw new IllegalStateException("Causal entity payload is unavailable; SQL fallback cannot certify this version");
                Optional<T> loaded = loadByIdFromSource(id);
                loaded.ifPresent(this::verifyTenant);
                loaded.ifPresent(entity -> applyFetchPlan(List.of(entity)));
                return loaded;
            }
            T entity = codec.fromRedisValue(encoded);
            verifyTenant(entity);
            if (!pageCacheManager.shouldServeCachedEntity(entity)) {
                if (effectiveCachePolicy().hotPolicy().evictWhenRejected()) {
                    pageCacheManager.removeEntity(id);
                }
                return Optional.empty();
            }
            pageCacheManager.recordEntityAccessAsync(id);
            if (local && nearCacheActive()) {
                long nearTtl = bundle != null
                        ? adjustedTtl(bundle.ttlMillis(), bundle.observedAtNanos())
                        : pointReadTtl(read, entityKey);
                long nearVersion = bundle != null
                        ? (bundle.version() != null ? Long.parseLong(bundle.version()) : 0L)
                        : (values != null && values.size() > 2 && values.get(2) != null ? Long.parseLong(values.get(2)) : 0L);
                putNear(localId, encoded, entity, nearTtl, stamp, nearVersion);
            }
            if (!fetchPlan.includes().isEmpty()) {
                applyFetchPlan(List.of(entity));
            }
            return Optional.of(entity);
        } finally {
            recordRedisRead(startedAt);
        }
    }

    @Override
    public List<T> findAll(Collection<ID> ids) {
        if (observationEnabled && !CacheObservationContext.isOwnedBy(observationOwner))
            return CacheObservations.call(observationRecorder, CacheOperation.FIND_ALL, metadata.entityName(),
                    observationOwner, () -> findAll(ids));
        if (metadata.tenantPurgeEnabled()) {
            if (ids == null) throw RedisTenantReadFence.failure(com.reactor.cachedb.core.protection.ProtectionException.Code.INVALID_REQUEST);
            validateEntityRouteContract("Entity bulk read", ids.size());
            return protectedPointReads().findAll(activeTenant(), ids, this::requiredVersion);
        }
        activeTenant();
        long startedAt = System.nanoTime();
        try {
            if (ids.isEmpty()) {
                return List.of();
            }
            validateEntityRouteContract("Entity bulk read", ids.size());

            var found = LinkedHashMap.<ID, T>newLinkedHashMap(ids.size());
            for (ID id : ids) if (id != null) found.putIfAbsent(id, null);
            var missing = new ArrayList<ID>(found.size());
            boolean nearActive = nearCache != null && nearCacheActive(startedAt);
            boolean hasCausal = com.reactor.cachedb.core.causal.CacheCausalContext.hasRequirements(metadata.redisNamespace());
            CachePolicy servePolicy = nearActive ? pageCacheManager.effectiveCachePolicy() : null;
            for (ID id : found.keySet()) {
                T value = nearActive ? nearValue(id, startedAt, true, hasCausal, servePolicy) : null;
                if (value == null) missing.add(id); else found.put(id, value);
            }
            List<ID> accessed = new ArrayList<>(missing.size());
            for (int start = 0; start < missing.size(); start += 512) {
                var batch = missing.subList(start, Math.min(missing.size(), start + 512));
                boolean local = nearActive && nearCacheCoordinator.connected();
                var stamps = local ? new RedisNearCacheCoordinator.Store.Stamp[batch.size()] : null;
                if (local) for (int i = 0; i < batch.size(); i++)
                    stamps[i] = nearCache.capture(String.valueOf(batch.get(i)));
                long fetched = System.nanoTime();
                boolean causal = hasCausal && hasAnyCausalVersion(batch);
                if (useBinaryWire() && !(causal && jedis.clustered())) {
                    findAllBatchBinary(batch, found, accessed, local, stamps, fetched, causal);
                    continue;
                }
                var keys = new ArrayList<String>(batch.size() * (causal ? 3 : 2));
                for (ID id : batch) keys.add(fastEntityKey(id));
                for (ID id : batch) keys.add(fastTombstoneKey(id));
                if (causal) {
                    for (ID id : batch) keys.add(fastVersionKey(id));
                }
                observationTier(Tier.REDIS);
                List<String> values = null;
                var ttls = new ArrayList<redis.clients.jedis.Response<Long>>(local ? batch.size() : 0);
                if (local && !(causal && jedis.clustered())) {
                    var pipeline = openPipelineQuietly();
                    if (pipeline != null && (!jedis.clustered() || keyStrategy.sameSlotPerNamespace())) {
                        try (pipeline) {
                            var mgetResp = pipeline.mget(keys.toArray(String[]::new));
                            for (int i = 0; i < batch.size(); i++) ttls.add(pipeline.pttl(keys.get(i)));
                            pipeline.sync();
                            values = mgetResp.get();
                        } catch (UnsupportedOperationException unsupported) {
                            values = null;
                            ttls.clear();
                        }
                    } else if (pipeline != null && !causal) {
                        try (pipeline) {
                            var entResps = new ArrayList<redis.clients.jedis.Response<String>>(batch.size());
                            var tombResps = new ArrayList<redis.clients.jedis.Response<String>>(batch.size());
                            for (int i = 0; i < batch.size(); i++) {
                                entResps.add(pipeline.get(keys.get(i)));
                                tombResps.add(pipeline.get(keys.get(batch.size() + i)));
                                ttls.add(pipeline.pttl(keys.get(i)));
                            }
                            pipeline.sync();
                            values = new ArrayList<>(batch.size() * 2);
                            for (int i = 0; i < batch.size(); i++) values.add(entResps.get(i).get());
                            for (int i = 0; i < batch.size(); i++) values.add(tombResps.get(i).get());
                        } catch (UnsupportedOperationException unsupported) {
                            values = null;
                            ttls.clear();
                        }
                    }
                }
                if (values == null) {
                    values = causal && jedis.clustered() ? RedisCausalReads.read(jedis, keys.subList(0, batch.size()),
                            keys.subList(batch.size(), batch.size() * 2), keys.subList(batch.size() * 2, keys.size()),
                            (index, observed) -> verifyCausalVersion(batch.get(index), observed))
                            : jedis.mget(keys.toArray(String[]::new));
                    if (local) try (var pipeline = jedis.pipeline()) {
                        for (int i = 0; i < batch.size(); i++) ttls.add(pipeline.pttl(keys.get(i)));
                        pipeline.sync();
                    }
                }
                long elapsedMillis = local ? (System.nanoTime() - fetched + 999_999L) / 1_000_000L : 0L;
                CachePolicy batchServePolicy = servePolicy != null ? servePolicy : effectiveCachePolicy();
                boolean evictRejected = batchServePolicy.hotPolicy().evictWhenRejected();
                for (int i = 0; i < batch.size(); i++) {
                    ID id = batch.get(i);
                    String version = causal ? values.get(batch.size() * 2 + i) : null;
                    if (causal) verifyCausalVersion(id, version);
                    String encoded = values.get(i);
                    if (encoded == null || values.get(batch.size() + i) != null) continue;
                    T entity = codec.fromRedisValue(encoded); verifyTenant(entity);
                    if (pageCacheManager.shouldServeCachedEntity(entity, batchServePolicy)) {
                        found.put(id, entity); accessed.add(id);
                        if (local && nearCacheCoordinator.connected()) {
                            long ttl = ttls.get(i).get();
                            if (ttl > 0) ttl = Math.max(0, ttl - elapsedMillis);
                            putNear(String.valueOf(id), encoded, entity, ttl, stamps[i],
                                    version == null ? 0 : Long.parseLong(version));
                        }
                    } else if (evictRejected) pageCacheManager.removeEntity(id);
                }
            }
            List<T> entities = new ArrayList<>(ids.size());
            var emitted = new java.util.HashSet<ID>();
            for (ID id : ids) {
                T value = id == null ? null : found.get(id);
                if (value != null) entities.add(!emitted.add(id) && !metadata.deeplyImmutable()
                        ? codec.fromRedisValue(codec.toRedisValue(value)) : value);
            }
            pageCacheManager.recordEntityAccessBatchAsync(accessed);
            applyFetchPlan(entities);
            return entities;
        } finally {
            recordRedisRead(startedAt);
        }
    }

    @Override
    public List<T> findPage(PageWindow pageWindow) {
        if (observationEnabled && !CacheObservationContext.isOwnedBy(observationOwner))
            return CacheObservations.call(observationRecorder, CacheOperation.FIND_PAGE, metadata.entityName(),
                    observationOwner, () -> findPage(pageWindow));
        requireUnversionedReadAllowed();
        if (activeTenant() != null) return query(QuerySpec.where(QueryFilter.eq(metadata.tenantFieldName(), activeTenant()))
                .offsetBy(pageWindow.pageNumber() * pageWindow.pageSize()).limitTo(pageWindow.pageSize()));
        long startedAt = System.nanoTime();
        try {
            rejectProjectionOnlyEntityRoute("Entity page read");
            if (pageWindow != null) {
                validateEntityRouteContract("Entity page read", pageWindow.pageSize());
            }
            ReadShapeGuardrails.validatePageRequest(
                    metadata.entityName(),
                    pageWindow,
                    effectiveCachePolicy(),
                    readShapeGuardrailConfig);
            observationTier(Tier.REDIS);
            Optional<List<T>> cachedPage = pageCacheManager.getCachedPage(pageWindow);
            if (cachedPage.isPresent()) {
                List<T> entities = cachedPage.get();
                applyFetchPlan(entities);
                return entities;
            }

            List<T> loaded = loadPageCoalesced(pageWindow);
            applyFetchPlan(loaded);
            return loaded;
        } finally {
            recordRedisRead(startedAt);
        }
    }

    private List<T> loadPageCoalesced(PageWindow pageWindow) {
        if (!readThroughConfig.singleFlight().enabled()) return loadPageFromSource(pageWindow);
        @SuppressWarnings("unchecked")
        SingleFlightList<T> box = (SingleFlightList<T>) readFlights.load(
                new ReadFlightKey("page", pageWindow, RouteCacheContext.currentContract()),
                () -> new SingleFlightList<>(pageCacheManager.getCachedPage(pageWindow)
                        .orElseGet(() -> loadPageFromSource(pageWindow))));
        return unwrapFlightList(box);
    }

    private List<T> loadPageFromSource(PageWindow pageWindow) {
            EntityPageLoader<T> effectivePageLoader = currentPageLoader();
            if (shouldFailOnMissingPageLoader()
                    && effectivePageLoader instanceof NoOpEntityPageLoader) {
                throw new IllegalStateException(
                        "Page cache miss for "
                                + metadata.entityName()
                                + " but no EntityPageLoader is registered");
            }
            if (!pageCacheConfig.readThroughEnabled()) {
                return List.of();
            }
            if (!(effectivePageLoader instanceof NoOpEntityPageLoader)) observationTier(Tier.SOURCE);
            VersionedEntitySourceLoader<T, ID> versionedLoader =
                    versionedSourceLoader(effectivePageLoader);
            if (producerGuard != null
                    && producerGuard.shouldShedReadThroughCache(metadata.redisNamespace())) {
                List<T> loaded =
                        versionedLoader == null
                                ? effectivePageLoader.load(pageWindow)
                                : entities(versionedLoader.loadVersionedPage(pageWindow));
                ReadShapeGuardrails.validateLoadedPage(
                        metadata.entityName(),
                        loaded.size(),
                        effectiveCachePolicy(),
                        readShapeGuardrailConfig);
                return loaded;
            }

            List<VersionedEntity<T>> versioned =
                    versionedLoader == null
                            ? List.of()
                            : versionedLoader.loadVersionedPage(pageWindow);
            List<T> loaded =
                    versionedLoader == null
                            ? effectivePageLoader.load(pageWindow)
                            : entities(versioned);
            ReadShapeGuardrails.validateLoadedPage(
                    metadata.entityName(),
                    loaded.size(),
                    effectiveCachePolicy(),
                    readShapeGuardrailConfig);
            if (versionedLoader == null) {
                recordReadThroughEvent("page-version-unavailable", false);
            } else if (ReadShapeGuardrails.shouldCacheLoadedPage(
                    loaded.size(), effectiveCachePolicy(), readShapeGuardrailConfig)) {
                List<T> hydrated =
                        hydrateWarmBatchInternal(loaded, versions(versioned), true, true);
                if (hydrated.size() == loaded.size()) {
                    pageCacheManager.cachePageMembership(pageWindow, loaded);
                }
            }
            return loaded;
    }

    @Override
    public QueryExplainPlan explain(QuerySpec querySpec) {
        if (observationEnabled && !CacheObservationContext.isOwnedBy(observationOwner))
            return CacheObservations.call(observationRecorder, CacheOperation.EXPLAIN, metadata.entityName(),
                    observationOwner, () -> explain(querySpec));
        rejectUncertifiedProtectedRead();
        return queryIndexManager.explain(tenantQuery(querySpec));
    }

    @Override
    public Object aggregateFieldValue(T entity, String column) {
        com.reactor.cachedb.core.crypto.EncryptedStorageChecks.rejectProtectedRole(metadata, column);
        return codec.entityColumnValue(entity, column);
    }

    private List<String> lazyIndexMetadataKeys(List<String> ids) {
        // COUNT(*) needs alignment only; custom transports can still resolve the actual keys.
        return Collections.unmodifiableList(new java.util.AbstractList<String>() {
            @Override public String get(int index) {
                return keyStrategy.indexMetaKey(metadata.redisNamespace(), ids.get(index));
            }
            @Override public int size() { return ids.size(); }
        });
    }

    @Override
    public com.reactor.cachedb.core.query.AggregateResult aggregate(com.reactor.cachedb.core.query.AggregateSpec spec) {
        if (observationEnabled && !CacheObservationContext.isOwnedBy(observationOwner))
            return CacheObservations.call(observationRecorder, CacheOperation.AGGREGATE, metadata.entityName(),
                    observationOwner, () -> aggregate(spec));
        requireUnversionedReadAllowed();
        java.util.Objects.requireNonNull(spec, "spec");
        rejectProjectionOnlyEntityRoute("Entity aggregate");
        com.reactor.cachedb.core.crypto.EncryptedStorageChecks.rejectProtectedRole(metadata, spec.fieldName());
        boolean count = spec.function() == com.reactor.cachedb.core.query.AggregateFunction.COUNT;
        boolean countRows = count && (spec.fieldName() == null || spec.fieldName().isBlank() || spec.fieldName().equals("*"));
        if (!countRows && !metadata.columns().contains(spec.fieldName())) throw new IllegalArgumentException("Unknown aggregate column");
        var query = tenantQuery(QuerySpec.where(spec.filter()));
        observationTier(Tier.REDIS);
        var indexed = queryIndexManager.indexOnlyCandidates(query);
        var accumulator = new com.reactor.cachedb.core.query.AggregateResult.Accumulator();
        boolean indexValues = indexed.isPresent() && (countRows || queryIndexManager.hasIndexedColumn(spec.fieldName())) && !ambiguousNullFilter(query);
        boolean countOnlyPolicy = effectiveCachePolicy().hotPolicy().mode()
                == com.reactor.cachedb.core.cache.EntityHotPolicyMode.COUNT_WINDOW;
        String tenant = activeTenant();
        List<String> ids = indexed.orElseGet(() -> queryIndexManager.resolveCandidateIds(query));
        if (countRows && indexValues && countOnlyPolicy && ids.size() > 512
                && (tenant != null || jedis.supportsUnownedIndexCounts())) {
            var pipelined = RedisBinaryCountKeys.supports(jedis, keyStrategy)
                    ? ((JedisPooledOperations) jedis).binaryIndexCounts(
                            new RedisBinaryCountKeys(keyStrategy, metadata.redisNamespace(), ids, tenant), tenant)
                    : jedis.aggregateIndexCounts(ids.size(), start -> {
                var batch = ids.subList(start, Math.min(ids.size(), start + 512));
                return new RedisClientOperations.IndexReadKeys(
                        batch.stream().map(id -> keyStrategy.entityKey(metadata.redisNamespace(), id)).toList(),
                        batch.stream().map(id -> keyStrategy.tombstoneKey(metadata.redisNamespace(), id)).toList(),
                        lazyIndexMetadataKeys(batch),
                        tenant == null ? null : batch.stream()
                                .map(id -> keyStrategy.versionKey(metadata.redisNamespace(), id) + ":tenant").toList());
            }, tenant);
            if (pipelined.isPresent()) {
                accumulator.addCount(pipelined.getAsLong());
                return accumulator.result();
            }
        }
        if (!countRows && indexValues && countOnlyPolicy && ids.size() > 512) {
            var pipelinedBatches = jedis.aggregateIndexBatches(ids.size(), start -> {
                var batch = ids.subList(start, Math.min(ids.size(), start + 512));
                var entities = new ArrayList<String>(batch.size());
                var tombstones = new ArrayList<String>(batch.size());
                var indexMetadata = new ArrayList<String>(batch.size());
                var owners = tenant == null ? null : new ArrayList<String>(batch.size());
                String ns = metadata.redisNamespace();
                for (int i = 0; i < batch.size(); i++) {
                    String id = batch.get(i);
                    entities.add(keyStrategy.entityKey(ns, id));
                    tombstones.add(keyStrategy.tombstoneKey(ns, id));
                    indexMetadata.add(keyStrategy.indexMetaKey(ns, id));
                    if (owners != null) {
                        owners.add(keyStrategy.versionKey(ns, id) + ":tenant");
                    }
                }
                return new RedisClientOperations.IndexReadKeys(entities, tombstones, indexMetadata, owners);
            }, tenant, spec.fieldName(), count);
            if (pipelinedBatches.isPresent()) {
                var batches = pipelinedBatches.get();
                for (int b = 0; b < batches.size(); b++) {
                    var agg = batches.get(b);
                    if (count) accumulator.addCount(agg.count());
                    else for (String value : agg.values()) accumulator.add(indexNumber(value));
                    if (!count && agg.count() > agg.values().size())
                        accumulator.addCount(agg.count() - agg.values().size());
                    if (count && !agg.nullCandidates().isEmpty()) {
                        int batchStart = b * 512;
                        var batch = ids.subList(batchStart, Math.min(ids.size(), batchStart + 512));
                        var ambiguous = new ArrayList<String>(agg.nullCandidates().size());
                        for (int idx : agg.nullCandidates()) ambiguous.add(batch.get(idx));
                        for (String payload : aggregateLivePayloads(ambiguous, tenant)) {
                            if (payload == null) continue;
                            T row = codec.fromRedisValue(payload);
                            if (!pageCacheManager.shouldServeCachedEntity(row)
                                    || !queryEvaluator.matches(row, codec, query.rootGroup())) continue;
                            verifyTenant(row);
                            if (codec.entityColumnValue(row, spec.fieldName()) != null) accumulator.addCount(1);
                        }
                    }
                }
                return accumulator.result();
            }
        }
        for (int start = 0; start < ids.size(); start += 512) {
            var batch = ids.subList(start, Math.min(ids.size(), start + 512));
            if (indexValues && countOnlyPolicy) {
                var entities = batch.stream().map(id -> keyStrategy.entityKey(metadata.redisNamespace(), id)).toList();
                var tombstones = batch.stream().map(id -> keyStrategy.tombstoneKey(metadata.redisNamespace(), id)).toList();
                var indexMetadata = countRows ? lazyIndexMetadataKeys(batch)
                        : batch.stream().map(id -> keyStrategy.indexMetaKey(metadata.redisNamespace(), id)).toList();
                var aggregated = tenant == null
                        ? jedis.aggregateIndexBatch(entities, tombstones, indexMetadata, countRows ? null : spec.fieldName(), count)
                        : jedis.aggregateIndexBatch(entities, tombstones, indexMetadata,
                                batch.stream().map(id -> keyStrategy.versionKey(metadata.redisNamespace(), id) + ":tenant").toList(),
                                tenant, countRows ? null : spec.fieldName(), count);
                if (aggregated.isPresent()) {
                    if (count) accumulator.addCount(aggregated.get().count());
                    else for (String value : aggregated.get().values()) accumulator.add(indexNumber(value));
                    // SUM/MIN/MAX/AVG still report all live rows, including null numeric fields.
                    if (!count && aggregated.get().count() > aggregated.get().values().size())
                        accumulator.addCount(aggregated.get().count() - aggregated.get().values().size());
                    if (count && !aggregated.get().nullCandidates().isEmpty()) {
                        var ambiguous = aggregated.get().nullCandidates().stream().map(batch::get).toList();
                        for (String payload : aggregateLivePayloads(ambiguous, tenant)) {
                            if (payload == null) continue;
                            T row = codec.fromRedisValue(payload);
                            if (!pageCacheManager.shouldServeCachedEntity(row)
                                    || !queryEvaluator.matches(row, codec, query.rootGroup())) continue;
                            verifyTenant(row);
                            if (codec.entityColumnValue(row, spec.fieldName()) != null) accumulator.addCount(1);
                        }
                    }
                    continue;
                }
            }
            // A tenant fallback must inspect the payload, not trust injected index membership.
            boolean pipelineIndexValues = indexValues && tenant == null;
            var live = new ArrayList<redis.clients.jedis.Response<Boolean>>(batch.size());
            var deleted = new ArrayList<redis.clients.jedis.Response<Boolean>>(batch.size());
            var fields = new ArrayList<redis.clients.jedis.Response<String>>(batch.size());
            try (var pipeline = jedis.pipeline()) {
                for (String id : batch) {
                    live.add(pipeline.exists(keyStrategy.entityKey(metadata.redisNamespace(), id)));
                    deleted.add(pipeline.exists(keyStrategy.tombstoneKey(metadata.redisNamespace(), id)));
                    fields.add(countRows || !pipelineIndexValues ? null : pipeline.hget(keyStrategy.indexMetaKey(metadata.redisNamespace(), id), spec.fieldName()));
                }
                pipeline.sync();
            }
            // Release the pipeline lease before the guarded payload read borrows a connection.
            List<String> payloads = null;
            int[] payloadSlot = null;
            if (!countOnlyPolicy || !pipelineIndexValues || count && !countRows) {
                ArrayList<String> liveKeys = new ArrayList<>(batch.size());
                payloadSlot = new int[batch.size()];
                java.util.Arrays.fill(payloadSlot, -1);
                for (int i = 0; i < batch.size(); i++) {
                    if (Boolean.TRUE.equals(live.get(i).get()) && !Boolean.TRUE.equals(deleted.get(i).get())) {
                        payloadSlot[i] = liveKeys.size();
                        liveKeys.add(keyStrategy.entityKey(metadata.redisNamespace(), batch.get(i)));
                    }
                }
                payloads = liveKeys.isEmpty() ? List.of() : jedis.boundedMget(liveKeys, 16L * 1024 * 1024);
            }
            for (int i = 0; i < batch.size(); i++) {
                if (!Boolean.TRUE.equals(live.get(i).get()) || Boolean.TRUE.equals(deleted.get(i).get())) continue;
                String rawPayload = payloads == null || payloadSlot[i] < 0 ? null : payloads.get(payloadSlot[i]);
                T entity = rawPayload == null ? null : codec.fromRedisValue(rawPayload);
                if (payloads != null && (entity == null || !pageCacheManager.shouldServeCachedEntity(entity))) continue;
                if (entity != null && !queryEvaluator.matches(entity, codec, query.rootGroup())) continue;
                if (entity != null) verifyTenant(entity);
                Object value = null;
                if (!countRows) {
                    if (count && entity != null) value = codec.entityColumnValue(entity, spec.fieldName());
                    else if (pipelineIndexValues) {
                        String raw = fields.get(i).get();
                        if (raw == null) throw new IllegalStateException("Aggregate index metadata is incomplete; rebuild indexes");
                        if (!raw.equals("__NULL__")) value = count ? raw : indexNumber(raw);
                    } else value = codec.entityColumnValue(entity, spec.fieldName());
                }
                if (count && !countRows && value == null) continue;
                accumulator.add(count ? null : value);
            }
        }
        return accumulator.result();
    }

    @Override public Map<String, com.reactor.cachedb.core.query.AggregateResult> aggregateBy(String group,
            com.reactor.cachedb.core.query.AggregateSpec spec) {
        if (observationEnabled && !CacheObservationContext.isOwnedBy(observationOwner))
            return CacheObservations.call(observationRecorder, CacheOperation.AGGREGATE_BY, metadata.entityName(),
                    observationOwner, () -> aggregateBy(group, spec));
        try {
            return aggregateByScoped(group, spec);
        } catch (com.reactor.cachedb.core.exception.CacheTenantAccessDeniedException denied) {
            throw new IllegalStateException("Tenant facet access denied", denied);
        }
    }

    private Map<String, com.reactor.cachedb.core.query.AggregateResult> aggregateByScoped(String group,
            com.reactor.cachedb.core.query.AggregateSpec spec) {
        requireUnversionedReadAllowed();
        com.reactor.cachedb.core.crypto.EncryptedStorageChecks.rejectProtectedRole(metadata, group);
        if (spec != null) com.reactor.cachedb.core.crypto.EncryptedStorageChecks.rejectProtectedRole(metadata, spec.fieldName());
        if (group == null || group.isBlank() || !metadata.indexedColumns().contains(group))
            throw new IllegalArgumentException("Facet group must be an indexed column");
        java.util.Objects.requireNonNull(spec);
        boolean count = spec.function() == com.reactor.cachedb.core.query.AggregateFunction.COUNT;
        boolean field = spec.fieldName() != null && !spec.fieldName().isBlank() && !spec.fieldName().equals("*");
        if ((!count || field) && !metadata.columns().contains(spec.fieldName())) throw new IllegalArgumentException("Unknown aggregate column");
        QuerySpec query = tenantQuery(QuerySpec.where(spec.filter()));
        observationTier(Tier.REDIS);
        var indexed = queryIndexManager.indexOnlyCandidates(query);
        String tenant = activeTenant();
        boolean indexValues = indexed.isPresent() && queryIndexManager.hasIndexedColumn(group)
                && (!field || queryIndexManager.hasIndexedColumn(spec.fieldName()))
                && !ambiguousNullFilter(query)
                && effectiveCachePolicy().hotPolicy().mode() == com.reactor.cachedb.core.cache.EntityHotPolicyMode.COUNT_WINDOW;
        List<String> ids = indexed.orElseGet(() -> queryIndexManager.resolveCandidateIds(query));
        if (ids.size() > 100_000) throw new IllegalStateException("Facet candidate limit exceeded: max 100000");
        var result = new com.reactor.cachedb.core.query.FacetAccumulator();
        long bytes = 0;
        int batchSize = indexValues && field ? 256 : 512;
        var binaryKeys = indexValues && ids.size() > batchSize && RedisBinaryFacetKeys.supports(jedis, keyStrategy)
                ? new RedisBinaryFacetKeys(keyStrategy, metadata.redisNamespace(), ids, tenant) : null;
        java.util.function.IntFunction<RedisClientOperations.IndexReadKeys> windows = start -> {
            var batch = ids.subList(start, Math.min(ids.size(), start + batchSize));
            return new RedisClientOperations.IndexReadKeys(
                    batch.stream().map(id -> keyStrategy.entityKey(metadata.redisNamespace(), id)).toList(),
                    batch.stream().map(id -> keyStrategy.tombstoneKey(metadata.redisNamespace(), id)).toList(),
                    batch.stream().map(id -> keyStrategy.indexMetaKey(metadata.redisNamespace(), id)).toList(),
                    tenant == null ? null : batch.stream()
                            .map(id -> keyStrategy.versionKey(metadata.redisNamespace(), id) + ":tenant").toList());
        };
        var compactPhase = indexValues && count && !field && ids.size() > batchSize
                ? binaryKeys == null ? jedis.facetIndexCountsPhase(ids.size(), windows, tenant, group)
                        : ((JedisPooledOperations) jedis).binaryFacetIndexCountsPhase(binaryKeys, tenant, group)
                : RedisClientOperations.FacetPhaseResult.<RedisClientOperations.FacetIndexCounts>declined(
                        RedisClientOperations.FacetPhaseDecline.UNSUPPORTED);
        var compacted = compactPhase.batches();
        Optional<List<RedisClientOperations.FacetIndexBatch>> pipelined = compacted.isEmpty() && !compactPhase.skipRowsPhase()
                && indexValues && ids.size() > batchSize
                ? binaryKeys == null ? jedis.facetIndexBatches(ids.size(), windows, tenant, group, field ? spec.fieldName() : null)
                        : ((JedisPooledOperations) jedis).binaryFacetIndexBatches(binaryKeys, tenant, group, field ? spec.fieldName() : null)
                : Optional.empty();
        for (int start = 0; start < ids.size(); start += batchSize) {
            var batch = ids.subList(start, Math.min(ids.size(), start + batchSize));
            if (compacted.isPresent()) {
                var summary = compacted.get().get(start / batchSize);
                for (var entry : summary.counts().entrySet()) {
                    bytes += entry.getValue() * (2L * entry.getKey().length() + 16);
                    if (bytes > 16L * 1024 * 1024) throw new IllegalStateException("Facet byte budget exceeded");
                    result.addCount(entry.getKey(), entry.getValue());
                }
                if (!summary.nullCandidates().isEmpty()) {
                    var ambiguous = summary.nullCandidates().stream().map(batch::get).toList();
                    for (String payload : aggregateLivePayloads(ambiguous, tenant)) {
                        if (payload == null) continue;
                        bytes += 2L * payload.length();
                        if (bytes > 16L * 1024 * 1024) throw new IllegalStateException("Facet byte budget exceeded");
                        T entity = codec.fromRedisValue(payload);
                        if (!pageCacheManager.shouldServeCachedEntity(entity)
                                || !queryEvaluator.matches(entity, codec, query.rootGroup())) continue;
                        verifyTenant(entity);
                        result.add(codec.entityColumnValue(entity, group), null, false);
                    }
                }
                continue;
            }
            if (indexValues) {
                var faceted = pipelined.isPresent() ? Optional.of(pipelined.get().get(start / batchSize)) : jedis.facetIndexBatch(
                        batch.stream().map(id -> keyStrategy.entityKey(metadata.redisNamespace(), id)).toList(),
                        batch.stream().map(id -> keyStrategy.tombstoneKey(metadata.redisNamespace(), id)).toList(),
                        batch.stream().map(id -> keyStrategy.indexMetaKey(metadata.redisNamespace(), id)).toList(),
                        tenant == null ? null : batch.stream()
                                .map(id -> keyStrategy.versionKey(metadata.redisNamespace(), id) + ":tenant").toList(),
                        tenant, group, field ? spec.fieldName() : null);
                if (faceted.isPresent()) {
                    var ambiguous = new ArrayList<String>();
                    for (var row : faceted.get().rows())
                        if ("__NULL__".equals(row.groupRaw()) || count && field && "__NULL__".equals(row.valueRaw()))
                            ambiguous.add(batch.get(row.candidate()));
                    var payloads = ambiguous.isEmpty() ? List.<String>of() : aggregateLivePayloads(ambiguous, tenant);
                    int payloadIndex = 0;
                    for (var row : faceted.get().rows()) {
                        Object groupValue, value;
                        if ("__NULL__".equals(row.groupRaw()) || count && field && "__NULL__".equals(row.valueRaw())) {
                            String payload = payloads.get(payloadIndex++);
                            if (payload == null) continue;
                            bytes += 2L * payload.length();
                            if (bytes > 16L * 1024 * 1024) throw new IllegalStateException("Facet byte budget exceeded");
                            T entity = codec.fromRedisValue(payload);
                            if (!pageCacheManager.shouldServeCachedEntity(entity)
                                    || !queryEvaluator.matches(entity, codec, query.rootGroup())) continue;
                            verifyTenant(entity);
                            groupValue = codec.entityColumnValue(entity, group);
                            value = field ? codec.entityColumnValue(entity, spec.fieldName()) : null;
                        } else {
                            bytes += 2L * row.groupRaw().length() + (field ? 2L * row.valueRaw().length() : 16);
                            groupValue = row.groupRaw();
                            value = !field || "__NULL__".equals(row.valueRaw()) ? null
                                    : count ? row.valueRaw() : indexNumber(row.valueRaw());
                        }
                        if (bytes > 16L * 1024 * 1024) throw new IllegalStateException("Facet byte budget exceeded");
                        result.add(groupValue, value, count && field);
                    }
                    continue;
                }
            }
            boolean pipelineIndexValues = indexValues && tenant == null;
            var live = new ArrayList<redis.clients.jedis.Response<Boolean>>(batch.size());
            var deleted = new ArrayList<redis.clients.jedis.Response<Boolean>>(batch.size());
            var groups = pipelineIndexValues ? new ArrayList<redis.clients.jedis.Response<String>>(batch.size()) : List.<redis.clients.jedis.Response<String>>of();
            var values = (pipelineIndexValues && field) ? new ArrayList<redis.clients.jedis.Response<String>>(batch.size()) : List.<redis.clients.jedis.Response<String>>of();
            try (var pipeline = jedis.pipeline()) {
                for (String id : batch) {
                    live.add(pipeline.exists(keyStrategy.entityKey(metadata.redisNamespace(), id)));
                    deleted.add(pipeline.exists(keyStrategy.tombstoneKey(metadata.redisNamespace(), id)));
                    if (pipelineIndexValues) {
                        String key = keyStrategy.indexMetaKey(metadata.redisNamespace(), id);
                        groups.add(pipeline.hget(key, group));
                        if (field) values.add(pipeline.hget(key, spec.fieldName()));
                    }
                }
                pipeline.sync();
            }
            // Pipeline connection is now released before borrowing a connection for boundedMget.
            var boundedPayloadsByIdx = !pipelineIndexValues ? java.util.HashMap.<Integer, String>newHashMap(batch.size()) : Map.<Integer, String>of();
            if (!pipelineIndexValues) {
                var livePositions = new ArrayList<Integer>(batch.size());
                var liveKeys = new ArrayList<String>(batch.size());
                for (int i = 0; i < batch.size(); i++) {
                    if (Boolean.TRUE.equals(live.get(i).get()) && !Boolean.TRUE.equals(deleted.get(i).get())) {
                        livePositions.add(i);
                        liveKeys.add(keyStrategy.entityKey(metadata.redisNamespace(), batch.get(i)));
                    }
                }
                if (!liveKeys.isEmpty()) {
                    List<String> fetched = jedis.boundedMget(liveKeys, 16L * 1024 * 1024);
                    for (int k = 0; k < livePositions.size(); k++) {
                        boundedPayloadsByIdx.put(livePositions.get(k), fetched.get(k));
                    }
                }
            }
            var ambiguous = new LinkedHashMap<Integer, String>();
            if (pipelineIndexValues) {
                var positions = new ArrayList<Integer>();
                var ambKeys = new ArrayList<String>();
                for (int i = 0; i < batch.size(); i++) {
                    if (Boolean.TRUE.equals(live.get(i).get()) && !Boolean.TRUE.equals(deleted.get(i).get())
                            && ("__NULL__".equals(groups.get(i).get())
                            || count && field && "__NULL__".equals(values.get(i).get()))) {
                        positions.add(i);
                        ambKeys.add(keyStrategy.entityKey(metadata.redisNamespace(), batch.get(i)));
                    }
                }
                if (!positions.isEmpty()) {
                    var raw = jedis.boundedMget(ambKeys, 16L * 1024 * 1024);
                    for (int i = 0; i < positions.size(); i++) ambiguous.put(positions.get(i), raw.get(i));
                }
            }
            for (int i = 0; i < batch.size(); i++) {
                if (!Boolean.TRUE.equals(live.get(i).get()) || Boolean.TRUE.equals(deleted.get(i).get())) continue;
                Object groupValue, value;
                if (pipelineIndexValues && !ambiguous.containsKey(i)) {
                    String raw = groups.get(i).get(), numeric = field ? values.get(i).get() : "__NULL__";
                    if (raw == null || numeric == null) throw new IllegalStateException("Facet index metadata is incomplete; rebuild indexes");
                    bytes += 2L * (raw.length() + numeric.length());
                    groupValue = raw.equals("__NULL__") ? null : raw;
                    value = numeric.equals("__NULL__") ? null : count ? numeric : indexNumber(numeric);
                } else {
                    String raw = pipelineIndexValues ? ambiguous.get(i) : boundedPayloadsByIdx.get(i);
                    if (raw == null) continue;
                    bytes += 2L * raw.length();
                    if (bytes > 16L * 1024 * 1024) throw new IllegalStateException("Facet byte budget exceeded");
                    T row = codec.fromRedisValue(raw);
                    if (!pageCacheManager.shouldServeCachedEntity(row) || !queryEvaluator.matches(row, codec, query.rootGroup())) continue;
                    verifyTenant(row);
                    groupValue = codec.entityColumnValue(row, group);
                    value = field ? codec.entityColumnValue(row, spec.fieldName()) : null;
                }
                if (bytes > 16L * 1024 * 1024) throw new IllegalStateException("Facet byte budget exceeded");
                result.add(groupValue, value, count && field);
            }
        }
        return result.result();
    }

    private List<String> aggregateLivePayloads(List<String> ids, String tenant) {
        return jedis.liveIndexPayloadBatch(
                ids.stream().map(id -> keyStrategy.entityKey(metadata.redisNamespace(), id)).toList(),
                ids.stream().map(id -> keyStrategy.tombstoneKey(metadata.redisNamespace(), id)).toList(),
                tenant == null ? null : ids.stream()
                        .map(id -> keyStrategy.versionKey(metadata.redisNamespace(), id) + ":tenant").toList(),
                tenant).orElseThrow(() -> new IllegalStateException("Aggregate sentinel re-read requires a common Redis slot"));
    }

    private static java.math.BigDecimal indexNumber(String value) {
        if (value.length() > 4096) throw new IllegalArgumentException("Aggregate numeric text exceeds 4096 characters");
        return com.reactor.cachedb.core.model.NumericValues.boundedDecimal(new java.math.BigDecimal(value));
    }
    private static boolean ambiguousNullFilter(QuerySpec query) {
        return query.filters().stream().anyMatch(filter -> "__NULL__".equals(filter.value()) || filter.values().contains("__NULL__"));
    }

    @Override
    public List<T> query(QuerySpec requestedQuery) {
        if (observationEnabled && !CacheObservationContext.isOwnedBy(observationOwner))
            return CacheObservations.call(observationRecorder, CacheOperation.QUERY, metadata.entityName(),
                    observationOwner, () -> query(requestedQuery));
        requireUnversionedReadAllowed();
        final QuerySpec querySpec = tenantQuery(requestedQuery);
        long startedAt = System.nanoTime();
        try {
            rejectProjectionOnlyEntityRoute("Entity query");
            if (querySpec != null) {
                validateEntityRouteContract("Entity query", querySpec.limit());
            }
            ReadShapeGuardrails.validateEntityQuery(
                    metadata.entityName(),
                    querySpec,
                    effectiveCachePolicy(),
                    readShapeGuardrailConfig);
            observationTier(Tier.REDIS);
            try (var indexScope = queryIndexManager.openQueryScope()) {
            if (queryIndexManager.hasCompositeSortIndexes() && !readThroughConfig.mode().queryEnabled()) {
                var rejected = new java.util.LinkedHashSet<ID>();
                java.util.Optional<RedisQueryIndexManager.CompositeWindow<T>> compositeWindow;
                try {
                    compositeWindow = queryIndexManager.resolveCompositeQueryWindow(querySpec, entity -> {
                        verifyTenant(entity);
                        if (pageCacheManager.shouldServeCachedEntity(entity)) return true;
                        rejected.add(metadata.idAccessor().apply(entity)); return false;
                    });
                } catch (RedisQueryIndexManager.CompositePayloadDivergenceException divergence) {
                    compositeWindow = java.util.Optional.empty();
                }
                compositeReadDeadline(querySpec, startedAt);
                if (compositeWindow.isPresent()) {
                    if (effectiveCachePolicy().hotPolicy().evictWhenRejected())
                        for (ID id : rejected) pageCacheManager.removeEntity(id);
                    var rows = compositeWindow.get().rows().stream().map(RedisQueryIndexManager.CompositeRow::entity).toList();
                    pageCacheManager.recordEntityAccessBatchAsync(rows.stream().map(metadata.idAccessor()).toList());
                    queryIndexManager.observe(querySpec, rows.size());
                    applyFetchPlan(rows, querySpec.fetchPlan());
                    compositeReadDeadline(querySpec, startedAt);
                    return rows;
                }
            }
            var compositeCandidates = queryIndexManager.resolveCompositeRangeCandidates(querySpec);
            if (compositeCandidates.isEmpty() && effectiveCachePolicy().hotPolicy().mode() == com.reactor.cachedb.core.cache.EntityHotPolicyMode.COUNT_WINDOW
                    && !readThroughConfig.mode().queryEnabled()) {
                boolean local = nearCacheActive();
                RedisNearCacheCoordinator.Store.Snapshot nearSnapshot = local ? nearCache.captureAll() : null;
                long fetchStarted = System.nanoTime();
                if (useBinaryWire()) {
                    var orderedBin = queryIndexManager.resolveOrderedBinaryPayloadWindow(querySpec, local);
                    if (orderedBin.isPresent()) {
                        var rows = orderedBin.get();
                        var entities = new ArrayList<T>(rows.size());
                        ArrayList<ID> ids = new ArrayList<>(rows.size());
                        boolean stillLocal = local && nearSnapshot != null && nearCacheActive();
                        for (int i = 0; i < rows.size(); i++) {
                            var value = rows.get(i);
                            byte[] rawPayload = value.payload();
                            T entity = codec.fromWireBytes(rawPayload);
                            verifyTenant(entity);
                            entities.add(entity);
                            ID entityId = metadata.idAccessor().apply(entity);
                            ids.add(entityId);
                            if (stillLocal) {
                                long ttl = value.ttlMillis();
                                if (ttl > 0) ttl = Math.max(0, ttl - (System.nanoTime() - fetchStarted + 999_999L) / 1_000_000L);
                                String idStr = String.valueOf(entityId);
                                putNearBinary(idStr, rawPayload, entity, ttl, nearSnapshot.stampFor(idStr), 0);
                            }
                        }
                        pageCacheManager.recordEntityAccessBatchAsync(ids);
                        applyFetchPlan(entities, querySpec.fetchPlan());
                        return List.copyOf(entities);
                    }
                } else {
                    var ordered = queryIndexManager.resolveOrderedPayloadWindow(querySpec, local);
                    if (ordered.isPresent()) {
                        var rows = ordered.get();
                        var entities = new ArrayList<T>(rows.size());
                        ArrayList<ID> ids = new ArrayList<>(rows.size());
                        boolean stillLocal = local && nearSnapshot != null && nearCacheActive();
                        for (int i = 0; i < rows.size(); i++) {
                            var value = rows.get(i);
                            String payload = value.payload();
                            T entity = codec.fromRedisValue(payload);
                            verifyTenant(entity);
                            entities.add(entity);
                            ID entityId = metadata.idAccessor().apply(entity);
                            ids.add(entityId);
                            if (stillLocal) {
                                long ttl = value.ttlMillis();
                                if (ttl > 0) ttl = Math.max(0, ttl - (System.nanoTime() - fetchStarted + 999_999L) / 1_000_000L);
                                String idStr = String.valueOf(entityId);
                                putNear(idStr, payload, entity, ttl, nearSnapshot.stampFor(idStr), 0);
                            }
                        }
                        pageCacheManager.recordEntityAccessBatchAsync(ids);
                        applyFetchPlan(entities, querySpec.fetchPlan());
                        return List.copyOf(entities);
                    }
                }
            }
            boolean sortedIndexScan;
            boolean primarySortedScan;
            List<String> candidateIds;
            boolean completeSortOrderResolved;
            boolean requiresResidualEvaluation;
            boolean requiresInMemorySort;
            Map<String, T> preloadedResidual;
            if (compositeCandidates.isEmpty() && queryIndexManager.needsSynchronousWarm(querySpec)) {
                queryIndexManager.warm(querySpec);
            }
            sortedIndexScan = compositeCandidates.isEmpty() && queryIndexManager.supportsSortedIndexScan(querySpec);
            primarySortedScan =
                    compositeCandidates.isEmpty() && !sortedIndexScan && queryIndexManager.shouldUsePrimarySortedScan(querySpec);
            candidateIds = compositeCandidates.isPresent() ? compositeCandidates.get() :
                    sortedIndexScan
                            ? queryIndexManager.resolveSortedIds(querySpec)
                            : (primarySortedScan
                                    ? queryIndexManager.resolvePrimarySortedIds(querySpec)
                                    : queryIndexManager.resolveCandidateIds(querySpec));
            completeSortOrderResolved =
                    primarySortedScan
                            && queryIndexManager.resolvesCompleteSortOrder(
                                    querySpec, candidateIds.size());
            requiresResidualEvaluation =
                    compositeCandidates.isPresent() || !queryIndexManager.fullyIndexed(querySpec.rootGroup());
            requiresInMemorySort =
                    !querySpec.sorts().isEmpty() && !sortedIndexScan && !completeSortOrderResolved;
            preloadedResidual = compositeCandidates.isEmpty() ? queryIndexManager.consumePreloadedEntities() : null;
            if (candidateIds.isEmpty()) {
                List<T> loaded = loadQueryFromSource(querySpec);
                queryIndexManager.observe(querySpec, loaded.size());
                if (!loaded.isEmpty()) {
                    applyFetchPlan(loaded, querySpec.fetchPlan());
                }
                return loaded;
            }

            List<String> payloadIds =
                    windowResolvedCandidateIds(
                            querySpec,
                            candidateIds,
                            sortedIndexScan,
                            completeSortOrderResolved,
                            requiresResidualEvaluation);

            int initialCap = Math.min(payloadIds.size(),
                    Math.max(16, (int) Math.min(Integer.MAX_VALUE, (long) querySpec.offset() + querySpec.limit())));
            List<T> entities = new ArrayList<>(initialCap);
            List<String> staleIndexIds = new ArrayList<>();
            Map<T, Map<String, Object>> resolvedColumns = codec.directColumnAccess()
                    ? null : new IdentityHashMap<>(Math.max(16, initialCap));
            boolean canReusePreloaded = preloadedResidual != null && !preloadedResidual.isEmpty();
            if (canReusePreloaded) {
                for (String id : payloadIds) {
                    if (!preloadedResidual.containsKey(id)) {
                        canReusePreloaded = false;
                        break;
                    }
                }
            }
            if (canReusePreloaded) {
                for (String id : payloadIds) {
                    T entity = preloadedResidual.get(id);
                    verifyTenant(entity);
                    if (!pageCacheManager.shouldServeCachedEntity(entity)) {
                        if (effectiveCachePolicy().hotPolicy().evictWhenRejected()) {
                            pageCacheManager.removeEntity((ID) id);
                        }
                        continue;
                    }
                    entities.add(entity);
                }
            } else {
                int count = payloadIds.size();
                int earlyStopTarget = (!requiresInMemorySort && !sortedIndexScan && compositeCandidates.isEmpty())
                        ? (int) Math.min((long) count, (long) querySpec.offset() + querySpec.limit())
                        : Integer.MAX_VALUE;
                // Cap MGET chunks at 512 IDs (1024 keys) to eliminate 20K-key Redis stalls and G1 humongous arrays.
                int chunkSize = (earlyStopTarget < count && count > 64)
                        ? Math.min(512, Math.max(64, earlyStopTarget * 2))
                        : Math.min(512, count);
                boolean useNearInQuery = compositeCandidates.isEmpty() && nearCacheActive();
                boolean hasCausalForQuery = useNearInQuery
                        && com.reactor.cachedb.core.causal.CacheCausalContext.hasRequirements(metadata.redisNamespace());
                CachePolicy queryServePolicy = pageCacheManager.effectiveCachePolicy();
                if (useBinaryWire() && compositeCandidates.isEmpty()) {
                    for (int chunkStart = 0; chunkStart < count; chunkStart += chunkSize) {
                        int chunkEnd = Math.min(count, chunkStart + chunkSize);
                        int chunkLen = chunkEnd - chunkStart;
                        @SuppressWarnings("unchecked")
                        T[] nearHitsArr = null;
                        int[] missIndices = null;
                        int missCount = chunkLen;
                        if (useNearInQuery) {
                            long nearNow = System.nanoTime();
                            int hitsFound = 0;
                            for (int i = 0; i < chunkLen; i++) {
                                T hit = nearValueByRawId(payloadIds.get(chunkStart + i), nearNow, hasCausalForQuery, queryServePolicy);
                                if (hit != null) {
                                    if (nearHitsArr == null) {
                                        @SuppressWarnings("unchecked")
                                        T[] tmp = (T[]) new Object[chunkLen];
                                        nearHitsArr = tmp;
                                    }
                                    nearHitsArr[i] = hit;
                                    hitsFound++;
                                }
                            }
                            if (hitsFound > 0) {
                                missCount = chunkLen - hitsFound;
                                if (missCount > 0) {
                                    missIndices = new int[missCount];
                                    int m = 0;
                                    for (int i = 0; i < chunkLen; i++) {
                                        if (nearHitsArr[i] == null) missIndices[m++] = i;
                                    }
                                }
                            }
                        }
                        List<byte[]> rawValues = null;
                        RedisNearCacheCoordinator.Store.Snapshot chunkSnap = null;
                        if (missCount > 0) {
                            if (useNearInQuery) chunkSnap = nearCache.captureAll();
                            byte[][] rawKeys = new byte[missCount * 2][];
                            for (int m = 0; m < missCount; m++) {
                                int i = missIndices == null ? m : missIndices[m];
                                String pid = payloadIds.get(chunkStart + i);
                                rawKeys[m] = binaryKeyPrefixes.entityKey(pid);
                                rawKeys[missCount + m] = binaryKeyPrefixes.tombstoneKey(pid);
                            }
                            rawValues = jedis.mgetBytes(rawKeys);
                        }
                        int missPos = 0;
                        for (int index = 0; index < chunkLen; index++) {
                            String pid = payloadIds.get(chunkStart + index);
                            T entity = nearHitsArr != null ? nearHitsArr[index] : null;
                            if (entity == null) {
                                int m = missPos++;
                                byte[] payloadBytes = rawValues.get(m);
                                if (payloadBytes == null || rawValues.get(missCount + m) != null) {
                                    staleIndexIds.add(pid);
                                    continue;
                                }
                                entity = codec.fromWireBytes(payloadBytes);
                                verifyTenant(entity);
                                if (!pageCacheManager.shouldServeCachedEntity(entity, queryServePolicy)) {
                                    if (queryServePolicy.hotPolicy().evictWhenRejected()) {
                                        pageCacheManager.removeEntity((ID) pid);
                                    }
                                    continue;
                                }
                                if (chunkSnap != null && nearCacheActive()) {
                                    putNearBinary(pid, payloadBytes, entity, -1L, chunkSnap.stampFor(pid), 0);
                                }
                            }
                            boolean matches = true;
                            if (requiresResidualEvaluation) {
                                if (codec.directColumnAccess()) {
                                    matches = queryEvaluator.matches(entity, codec, querySpec.rootGroup());
                                } else {
                                    Map<String, Object> columns = codec.toColumns(entity);
                                    resolvedColumns.put(entity, columns);
                                    matches = queryEvaluator.matches(columns, querySpec.rootGroup());
                                }
                            }
                            if (matches) {
                                entities.add(entity);
                                if (entities.size() >= earlyStopTarget && staleIndexIds.isEmpty()) {
                                    break;
                                }
                            }
                        }
                        if (entities.size() >= earlyStopTarget && staleIndexIds.isEmpty()) {
                            break;
                        }
                    }
                } else {
                    for (int chunkStart = 0; chunkStart < count; chunkStart += chunkSize) {
                        int chunkEnd = Math.min(count, chunkStart + chunkSize);
                        int chunkLen = chunkEnd - chunkStart;
                        List<String> chunkIds = chunkLen == count ? payloadIds : payloadIds.subList(chunkStart, chunkEnd);
                        @SuppressWarnings("unchecked")
                        T[] nearHitsArr = null;
                        int[] missIndices = null;
                        int missCount = chunkLen;
                        if (useNearInQuery) {
                            long nearNow = System.nanoTime();
                            int hitsFound = 0;
                            for (int i = 0; i < chunkLen; i++) {
                                T hit = nearValueByRawId(chunkIds.get(i), nearNow, hasCausalForQuery);
                                if (hit != null) {
                                    if (nearHitsArr == null) {
                                        @SuppressWarnings("unchecked")
                                        T[] tmp = (T[]) new Object[chunkLen];
                                        nearHitsArr = tmp;
                                    }
                                    nearHitsArr[i] = hit;
                                    hitsFound++;
                                }
                            }
                            if (hitsFound > 0) {
                                missCount = chunkLen - hitsFound;
                                if (missCount > 0) {
                                    missIndices = new int[missCount];
                                    int m = 0;
                                    for (int i = 0; i < chunkLen; i++) {
                                        if (nearHitsArr[i] == null) missIndices[m++] = i;
                                    }
                                }
                            }
                        }
                        List<String> values = null;
                        CompositeCandidatePayloads compositePayloads = null;
                        RedisNearCacheCoordinator.Store.Snapshot chunkSnap = null;
                        if (missCount > 0) {
                            if (useNearInQuery) chunkSnap = nearCache.captureAll();
                            List<String> keys = new ArrayList<>(missCount);
                            List<String> tombstoneKeys = new ArrayList<>(missCount);
                            List<String> missIds = missIndices == null ? chunkIds : new ArrayList<>(missCount);
                            for (int m = 0; m < missCount; m++) {
                                int i = missIndices == null ? m : missIndices[m];
                                String pid = chunkIds.get(i);
                                if (missIndices != null) missIds.add(pid);
                                keys.add(fastEntityKey(pid));
                                tombstoneKeys.add(fastTombstoneKey(pid));
                            }
                            compositePayloads = compositeCandidates.isPresent()
                                    ? compositeCandidatePayloads(missIds, querySpec, startedAt) : null;
                            values = compositePayloads == null
                                    ? mgetEntityAndTombstones(keys, tombstoneKeys) : compositePayloads.values();
                        }
                        int missPos = 0;
                        for (int index = 0; index < chunkLen; index++) {
                            String pid = chunkIds.get(index);
                            T entity = nearHitsArr != null ? nearHitsArr[index] : null;
                            if (entity == null) {
                                int m = missPos++;
                                if (compositePayloads != null && compositePayloads.denied().contains(pid)) continue;
                                String payload = values.get(m);
                                if (payload == null || values.get(missCount + m) != null) {
                                    staleIndexIds.add(pid);
                                    continue;
                                }
                                entity = codec.fromRedisValue(payload);
                                verifyTenant(entity);
                                if (!pageCacheManager.shouldServeCachedEntity(entity)) {
                                    if (effectiveCachePolicy().hotPolicy().evictWhenRejected()) {
                                        pageCacheManager.removeEntity((ID) pid);
                                    }
                                    continue;
                                }
                                if (chunkSnap != null && nearCacheActive()) {
                                    putNear(pid, payload, entity, -1L, chunkSnap.stampFor(pid), 0);
                                }
                            }
                            boolean matches = true;
                            if (requiresResidualEvaluation) {
                                if (codec.directColumnAccess()) {
                                    matches = queryEvaluator.matches(entity, codec, querySpec.rootGroup());
                                } else {
                                    Map<String, Object> columns = codec.toColumns(entity);
                                    resolvedColumns.put(entity, columns);
                                    matches = queryEvaluator.matches(columns, querySpec.rootGroup());
                                }
                            }
                            if (matches) {
                                entities.add(entity);
                                if (entities.size() >= earlyStopTarget && staleIndexIds.isEmpty()) {
                                    break;
                                }
                            }
                        }
                        if (entities.size() >= earlyStopTarget && staleIndexIds.isEmpty()) {
                            break;
                        }
                    }
                }
            }

            if (!staleIndexIds.isEmpty()) {
                queryIndexManager.removeBatch(staleIndexIds);
                if (readThroughConfig.mode().queryEnabled()) {
                    List<T> loaded = loadQueryFromSource(querySpec);
                    queryIndexManager.observe(querySpec, loaded.size());
                    applyFetchPlan(loaded, querySpec.fetchPlan());
                    return loaded;
                }
                throw new IllegalStateException(
                        "Redis query index/payload divergence detected for "
                                + metadata.entityName()
                                + "; removed "
                                + staleIndexIds.size()
                                + " stale index entries, but query read-through is disabled");
            }

            queryIndexManager.observe(querySpec, entities.size());

            if (requiresInMemorySort) {
                if (codec.directColumnAccess()) {
                    queryEvaluator.sortEntities(entities, metadata, codec, querySpec.sorts());
                } else {
                Map<T, Map<String, Object>> sortColumns =
                        new IdentityHashMap<>(Math.max(entities.size(), resolvedColumns.size()));
                sortColumns.putAll(resolvedColumns);
                for (T entity : entities) {
                    sortColumns.computeIfAbsent(entity, codec::toColumns);
                }
                entities.sort(
                        (left, right) ->
                                compareBySorts(
                                        sortColumns.get(left),
                                        sortColumns.get(right),
                                        querySpec.sorts()));
                }
            }

            List<T> sliced;
            if (sortedIndexScan) {
                sliced = new ArrayList<>(entities);
            } else {
                int fromIndex = Math.min(querySpec.offset(), entities.size());
                int toIndex = Math.min(fromIndex + querySpec.limit(), entities.size());
                sliced = new ArrayList<>(entities.subList(fromIndex, toIndex));
            }
            if (compositeCandidates.isPresent())
                pageCacheManager.recordEntityAccessBatchAsync(sliced.stream().map(metadata.idAccessor()).toList());
            applyFetchPlan(sliced, querySpec.fetchPlan());
            return sliced;
            } catch (RuntimeException exception) {
                throw exception;
            } catch (Exception impossible) {
                throw new IllegalStateException(impossible);
            }
        } finally {
            recordRedisRead(startedAt);
        }
    }

    private static void compositeReadDeadline(QuerySpec query, long startedAt) {
        if (query.queryTimeoutSeconds() > 0 && System.nanoTime() - startedAt
                >= java.util.concurrent.TimeUnit.SECONDS.toNanos(query.queryTimeoutSeconds()))
            throw new IllegalStateException("Composite query deadline exceeded");
    }

    private record CompositeCandidatePayloads(List<String> values, java.util.Set<String> denied) {}

    @SuppressWarnings("unchecked")
    private CompositeCandidatePayloads compositeCandidatePayloads(List<String> ids, QuerySpec query, long startedAt) {
        if (com.reactor.cachedb.core.causal.CacheCausalContext.hasRequirements(metadata.redisNamespace()))
            throw new IllegalStateException("Sorted composite materialization cannot certify minimum versions; use point/findAll");
        if (ids.size() > queryIndexManager.compositeMaterializationLimit())
            throw new IllegalStateException("Composite candidate limit exceeded");
        var values = new ArrayList<String>(Collections.nCopies(ids.size() * 2, null));
        var denied = new java.util.HashSet<String>();
        String tenant = activeTenant();
        long bytes = 0;
        for (String id : ids) {
            RedisCompositeIndexes.validateMember(id);
            bytes += com.reactor.cachedb.core.codec.Utf8Length.of(id);
        }
        for (int base = 0; base < ids.size(); base += 128) {
            compositeReadDeadline(query, startedAt);
            int end = Math.min(base + 128, ids.size());
            var keys = new ArrayList<String>((end - base) * (tenant == null ? 2 : 3));
            for (int i = base; i < end; i++) {
                String pid = ids.get(i);
                keys.add(fastEntityKey(pid));
                keys.add(fastTombstoneKey(pid));
                if (tenant != null) keys.add(fastVersionKey(pid) + ":tenant");
            }
            if (bytes >= 16L * 1024 * 1024) throw new IllegalStateException("Composite payload byte budget exceeded");
            var batch = jedis.boundedMget(keys, 16L * 1024 * 1024 - bytes);
            for (String value : batch) if (value != null) bytes += com.reactor.cachedb.core.codec.Utf8Length.of(value);
            int stride = tenant == null ? 2 : 3;
            for (int i = base; i < end; i++) {
                int offset = (i - base) * stride;
                String payload = batch.get(offset), tombstone = batch.get(offset + 1);
                if (tenant != null && !tenant.equals(batch.get(offset + 2))) denied.add(ids.get(i));
                values.set(i, payload); values.set(ids.size() + i, tombstone);
            }
        }
        compositeReadDeadline(query, startedAt);
        return new CompositeCandidatePayloads(values, java.util.Set.copyOf(denied));
    }

    @Override
    public com.reactor.cachedb.core.repository.CursorPage<T> queryRedisLongLexicalWindow(QuerySpec requested,
            com.reactor.cachedb.core.repository.WindowRequest request, String indexName,
            String route, String scope, Long afterValue, String afterId) {
        if (observationEnabled && !CacheObservationContext.isOwnedBy(observationOwner))
            return CacheObservations.call(observationRecorder, CacheOperation.QUERY, metadata.entityName(),
                    observationOwner, () -> queryRedisLongLexicalWindow(requested, request, indexName, route, scope, afterValue, afterId));
        rejectUncertifiedProtectedRead();
        long startedAt = System.nanoTime();
        var window = java.util.Objects.requireNonNull(request, "window");
        QuerySpec query = tenantQuery(java.util.Objects.requireNonNull(requested, "query")).limitTo(window.limit());
        rejectProjectionOnlyEntityRoute("Redis Long lexical window");
        validateEntityRouteContract("Redis Long lexical window", window.limit());
        ReadShapeGuardrails.validateEntityQuery(metadata.entityName(), query, effectiveCachePolicy(), readShapeGuardrailConfig);
        queryIndexManager.requireRedisLongLexicalContract(query, indexName);
        if (com.reactor.cachedb.core.causal.CacheCausalContext.hasRequirements(metadata.redisNamespace()))
            throw new IllegalStateException("Redis Long lexical cursor cannot certify a causal scope; use causal entity reads");
        String contract = queryIndexManager.redisLongLexicalCursorContract(query, indexName, route, scope);
        if ((afterValue == null) != (afterId == null))
            throw new IllegalArgumentException("Redis Long lexical score and ID must both be null or both supplied");
        if (window.after() != null && afterValue != null)
            throw new IllegalArgumentException("Choose an opaque cursor or explicit seek values, not both");
        RedisQueryIndexManager.CompositeLongPosition after = null;
        if (window.after() != null) {
            var position = com.reactor.cachedb.core.repository.WindowCursor.decodeRedisLongLexical(window.after(), contract);
            after = new RedisQueryIndexManager.CompositeLongPosition(position.sortValue(), position.id());
        } else if (afterValue != null) after = new RedisQueryIndexManager.CompositeLongPosition(afterValue, afterId);
        boolean sourceAllowed = readThroughConfig.mode().queryEnabled()
                && (RouteCacheContext.currentContract() == null || RouteCacheContext.currentContract().sourceFallbackAllowed());
        var rejected = new java.util.LinkedHashSet<ID>();
        java.util.function.Predicate<T> admission = entity -> {
            verifyTenant(entity);
            if (pageCacheManager.shouldServeCachedEntity(entity)) return true;
            if (rejected.size() >= 10_000) throw new IllegalStateException("Composite admission rejection budget exceeded");
            rejected.add(metadata.idAccessor().apply(entity)); return false;
        };
        try {
            RedisQueryIndexManager.CompositeLongWindow<T> result;
            try {
                observationTier(Tier.REDIS);
                var fast = queryIndexManager.resolveRedisLongLexicalWindow(query, after, admission, indexName, sourceAllowed);
                compositeReadDeadline(query, startedAt);
                if (fast.isPresent()) result = fast.get();
                else {
                    rejected.clear();
                    result = queryIndexManager.resolveRedisLongLexicalFallback(query, after, admission, indexName, sourceAllowed);
                    compositeReadDeadline(query, startedAt);
                }
                if (result.rows().isEmpty() && sourceAllowed)
                    result = loadRedisLongLexicalSource(query, after, indexName, startedAt);
            } catch (RedisQueryIndexManager.CompositePayloadDivergenceException divergence) {
                if (!sourceAllowed) throw divergence;
                result = loadRedisLongLexicalSource(query, after, indexName, startedAt);
            }
            compositeReadDeadline(query, startedAt);
            if (effectiveCachePolicy().hotPolicy().evictWhenRejected())
                for (ID id : rejected) pageCacheManager.removeEntity(id);
            var rows = result.rows().stream().map(RedisQueryIndexManager.CompositeLongRow::entity).toList();
            pageCacheManager.recordEntityAccessBatchAsync(rows.stream().map(metadata.idAccessor()).toList());
            queryIndexManager.observe(query, rows.size());
            applyFetchPlan(rows, query.fetchPlan());
            compositeReadDeadline(query, startedAt);
            String next = result.hasMore() && result.continuation() != null
                    ? com.reactor.cachedb.core.repository.WindowCursor.encodeRedisLongLexical(
                            result.continuation().sortValue(), result.continuation().id(), contract) : null;
            return new com.reactor.cachedb.core.repository.CursorPage<>(rows, next);
        } finally { recordRedisRead(startedAt); }
    }

    @Override
    public com.reactor.cachedb.core.repository.CursorPage<T> queryRedisLexicalWindow(QuerySpec requested,
            com.reactor.cachedb.core.repository.WindowRequest request, String indexName,
            String route, String scope, Double afterScore, String afterId) {
        if (observationEnabled && !CacheObservationContext.isOwnedBy(observationOwner))
            return CacheObservations.call(observationRecorder, CacheOperation.QUERY, metadata.entityName(),
                    observationOwner, () -> queryRedisLexicalWindow(requested, request, indexName, route, scope, afterScore, afterId));
        rejectUncertifiedProtectedRead();
        long startedAt = System.nanoTime();
        var window = java.util.Objects.requireNonNull(request, "window");
        QuerySpec query = tenantQuery(java.util.Objects.requireNonNull(requested, "query")).limitTo(window.limit());
        rejectProjectionOnlyEntityRoute("Redis lexical window");
        validateEntityRouteContract("Redis lexical window", window.limit());
        ReadShapeGuardrails.validateEntityQuery(metadata.entityName(), query, effectiveCachePolicy(), readShapeGuardrailConfig);
        queryIndexManager.requireRedisLexicalContract(query, indexName);
        if (com.reactor.cachedb.core.causal.CacheCausalContext.hasRequirements(metadata.redisNamespace()))
            throw new IllegalStateException("Redis lexical cursor cannot certify a causal scope; use causal entity reads");
        String contract = queryIndexManager.redisLexicalCursorContract(query, indexName, route, scope);
        if ((afterScore == null) != (afterId == null))
            throw new IllegalArgumentException("Redis lexical score and ID must both be null or both supplied");
        if (window.after() != null && afterScore != null)
            throw new IllegalArgumentException("Choose an opaque cursor or explicit seek values, not both");
        RedisQueryIndexManager.CompositePosition after = null;
        if (window.after() != null) {
            var position = com.reactor.cachedb.core.repository.WindowCursor.decodeRedisLexical(window.after(), contract);
            after = new RedisQueryIndexManager.CompositePosition(position.score(), position.id());
        } else if (afterScore != null) after = new RedisQueryIndexManager.CompositePosition(afterScore, afterId);
        boolean sourceAllowed = readThroughConfig.mode().queryEnabled()
                && (RouteCacheContext.currentContract() == null || RouteCacheContext.currentContract().sourceFallbackAllowed());
        var rejected = new java.util.LinkedHashSet<ID>();
        java.util.function.Predicate<T> admission = entity -> {
            verifyTenant(entity);
            if (pageCacheManager.shouldServeCachedEntity(entity)) return true;
            if (rejected.size() >= 10_000) throw new IllegalStateException("Composite admission rejection budget exceeded");
            rejected.add(metadata.idAccessor().apply(entity)); return false;
        };
        try {
            RedisQueryIndexManager.CompositeWindow<T> result;
            try {
                observationTier(Tier.REDIS);
                var fast = queryIndexManager.resolveCompositeWindowForIndex(query, after, admission, indexName, sourceAllowed);
                compositeReadDeadline(query, startedAt);
                if (fast.isPresent()) result = fast.get();
                else {
                    rejected.clear();
                    result = queryIndexManager.resolveRedisLexicalFallback(query, after, admission, indexName, sourceAllowed);
                    compositeReadDeadline(query, startedAt);
                }
                if (result.rows().isEmpty() && sourceAllowed)
                    result = loadRedisLexicalSource(query, after, indexName, startedAt);
            } catch (RedisQueryIndexManager.CompositePayloadDivergenceException divergence) {
                if (!sourceAllowed) throw divergence;
                result = loadRedisLexicalSource(query, after, indexName, startedAt);
            }
            compositeReadDeadline(query, startedAt);
            if (effectiveCachePolicy().hotPolicy().evictWhenRejected())
                for (ID id : rejected) pageCacheManager.removeEntity(id);
            var rows = result.rows().stream().map(RedisQueryIndexManager.CompositeRow::entity).toList();
            pageCacheManager.recordEntityAccessBatchAsync(rows.stream().map(metadata.idAccessor()).toList());
            queryIndexManager.observe(query, rows.size());
            applyFetchPlan(rows, query.fetchPlan());
            compositeReadDeadline(query, startedAt);
            String next = result.hasMore() && result.continuation() != null
                    ? com.reactor.cachedb.core.repository.WindowCursor.encodeRedisLexical(
                            result.continuation().score(), result.continuation().id(), contract) : null;
            return new com.reactor.cachedb.core.repository.CursorPage<>(rows, next);
        } finally { recordRedisRead(startedAt); }
    }

    private record CompositeSourceRows<E>(List<E> rows, long bytes) {}

    private RedisQueryIndexManager.CompositeWindow<T> loadRedisLexicalSource(QuerySpec query,
            RedisQueryIndexManager.CompositePosition after, String indexName, long startedAt) {
        var materialized = loadCompositeLexicalSource(query, startedAt);
        return queryIndexManager.redisLexicalWindowFromRows(query, after, materialized.rows(), entity -> true,
                indexName, materialized.bytes(), false);
    }

    private RedisQueryIndexManager.CompositeLongWindow<T> loadRedisLongLexicalSource(QuerySpec query,
            RedisQueryIndexManager.CompositeLongPosition after, String indexName, long startedAt) {
        var materialized = loadCompositeLexicalSource(query, startedAt);
        return queryIndexManager.redisLongLexicalWindowFromRows(query, after, materialized.rows(), entity -> true,
                indexName, materialized.bytes(), false);
    }

    private CompositeSourceRows<T> loadCompositeLexicalSource(QuerySpec query, long startedAt) {
        compositeReadDeadline(query, startedAt);
        int capacity = Math.min(queryIndexManager.compositeMaterializationLimit(), readThroughConfig.maxQueryLoadRows());
        if (capacity <= query.limit()) throw new IllegalStateException("Source lexical fallback needs a bounded completeness lookahead");
        QuerySpec source = QuerySpec.where(query.rootGroup()).limitTo(capacity)
                .withQueryTimeoutSeconds(query.queryTimeoutSeconds()).fetching(query.fetchPlan());
        List<T> loaded = loadQueryFromSource(source);
        compositeReadDeadline(query, startedAt);
        if (loaded.size() >= capacity)
            throw new IllegalStateException("Source lexical fallback cannot prove complete materialization within capacity");
        loaded.forEach(this::verifyTenant);
        var accepted = new ArrayList<T>(loaded.size());
        long bytes = 0;
        for (T entity : loaded) {
            String id = String.valueOf(metadata.idAccessor().apply(entity));
            RedisCompositeIndexes.validateMember(id);
            bytes += id.getBytes(java.nio.charset.StandardCharsets.UTF_8).length + 32L;
            bytes += codec.toRedisValue(entity).getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            if (bytes > 16L * 1024 * 1024) throw new IllegalStateException("Source lexical materialization byte budget exceeded");
        }
        for (int base = 0; base < loaded.size(); base += 128) {
            compositeReadDeadline(query, startedAt);
            int end = Math.min(base + 128, loaded.size());
            var keys = new ArrayList<String>((end - base) * 2);
            for (int i = base; i < end; i++) {
                ID id = metadata.idAccessor().apply(loaded.get(i));
                keys.add(keyStrategy.tombstoneKey(metadata.redisNamespace(), id));
                keys.add(keyStrategy.versionKey(metadata.redisNamespace(), id) + ":tenant");
            }
            if (bytes >= 16L * 1024 * 1024) throw new IllegalStateException("Source lexical ownership byte budget exceeded");
            var values = jedis.boundedMget(keys, 16L * 1024 * 1024 - bytes);
            for (String value : values) if (value != null) bytes += value.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            String tenant = activeTenant();
            for (int i = base; i < end; i++) {
                int offset = (i - base) * 2;
                if (values.get(offset) != null || tenant != null && values.get(offset + 1) != null
                        && !tenant.equals(values.get(offset + 1))) continue;
                accepted.add(loaded.get(i));
            }
        }
        return new CompositeSourceRows<>(accepted, bytes);
    }

    /** Every writer must use the cooperative composite protocol before this explicit migration. */
    public com.reactor.cachedb.core.queue.QueryIndexRebuildResult rebuildCompositeIndexesFenced(boolean automatic, String note) {
        if (observationEnabled && !CacheObservationContext.isOwnedBy(observationOwner))
            return CacheObservations.call(observationRecorder, CacheOperation.REBUILD_INDEXES, metadata.entityName(),
                    observationOwner, () -> rebuildCompositeIndexesFenced(automatic, note));
        rejectUncertifiedProtectedRead();
        observationTier(Tier.REDIS);
        return queryIndexManager.rebuildCompositeIndexesFenced(automatic, note);
    }

    @Override
    public HotLookup<T> findHotById(ID id) {
        if (observationEnabled && !CacheObservationContext.isOwnedBy(observationOwner))
            return CacheObservations.call(observationRecorder, CacheOperation.FIND_HOT_BY_ID, metadata.entityName(),
                    observationOwner, () -> findHotById(id));
        if (metadata.tenantPurgeEnabled()) return protectedPointReads().findHotById(activeTenant(), id, requiredVersion(id));
        activeTenant();
        if (pointReads != null) pointReads.ensureOpen();
        long startedAt = performanceCollector != null || nearCache != null ? System.nanoTime() : 0L;
        boolean local = nearCache != null && nearCacheActive(startedAt);
        try {
            if (local) {
                T cached = nearValue(id, startedAt, true);
                if (cached != null) {
                    if (!fetchPlan.includes().isEmpty()) applyFetchPlan(List.of(cached));
                    return HotLookup.hit(cached);
                }
            }
            String localId = local ? String.valueOf(id) : null;
            var stamp = local ? nearCache.capture(localId) : null;
            long minimumVersion = requiredVersion(id);
            if (useBinaryWire() && !(minimumVersion > 0 && jedis.clustered())) {
                return findHotByIdBinary(id, local, localId, stamp, minimumVersion);
            }
            String entityKey = fastEntityKey(id);
            String tombstoneKey = fastTombstoneKey(id);
            RedisPointRead read = null;
            PointReadBundle bundle = null;
            List<String> values = null;
            observationTier(Tier.REDIS);
            if (pointReads != null && pointReads.coalesce(minimumVersion)) {
                read = pointReads.runtime().readSync(entityKey, tombstoneKey, local);
            } else if (local) {
                bundle = pointValuesWithTtl(
                        entityKey, tombstoneKey, minimumVersion > 0 ? fastVersionKey(id) : null, minimumVersion > 0);
                if (bundle == null) {
                    values = pointValues(id, minimumVersion > 0);
                }
            } else {
                values = pointValues(id, minimumVersion > 0);
            }
            if (minimumVersion > 0) verifyCausalVersion(id, bundle != null ? bundle.version() : values.get(2));
            String tombstone = read != null ? read.tombstone() : (bundle != null ? bundle.tombstone() : values.get(1));
            if (tombstone != null) {
                observationOutcome(Outcome.TOMBSTONE);
                return HotLookup.tombstoned();
            }
            String encoded = read != null ? read.payload() : (bundle != null ? bundle.payload() : values.get(0));
            if (encoded == null) {
                return HotLookup.notCached();
            }
            T entity = codec.fromRedisValue(encoded);
            verifyTenant(entity);
            if (!pageCacheManager.shouldServeCachedEntity(entity)) {
                if (effectiveCachePolicy().hotPolicy().evictWhenRejected()) {
                    pageCacheManager.removeEntity(id);
                }
                return HotLookup.outsidePolicy();
            }
            pageCacheManager.recordEntityAccessAsync(id);
            if (local && nearCacheActive()) {
                long nearTtl = bundle != null
                        ? adjustedTtl(bundle.ttlMillis(), bundle.observedAtNanos())
                        : pointReadTtl(read, entityKey);
                long nearVersion = bundle != null
                        ? (bundle.version() != null ? Long.parseLong(bundle.version()) : 0L)
                        : (values != null && values.size() > 2 && values.get(2) != null ? Long.parseLong(values.get(2)) : 0L);
                putNear(localId, encoded, entity, nearTtl, stamp, nearVersion);
            }
            if (!fetchPlan.includes().isEmpty()) applyFetchPlan(List.of(entity));
            return HotLookup.hit(entity);
        } finally {
            recordRedisRead(startedAt);
        }
    }

    private HotLookup<T> findHotByIdBinary(
            ID id,
            boolean local,
            String localId,
            RedisNearCacheCoordinator.Store.Stamp stamp,
            long minimumVersion) {
        observationTier(Tier.REDIS);
        boolean coalesced = pointReads != null && pointReads.coalesce(minimumVersion);
        RedisBoundedPointRead.RawRead rawCoalesced = null;
        BinaryPointReadBundle bundle = null;
        List<byte[]> values = null;
        byte[] entityKey = null;
        if (coalesced) {
            rawCoalesced = pointReads.runtime().readSyncRaw(fastEntityKey(id), fastTombstoneKey(id), local);
        } else {
            entityKey = binaryKeyPrefixes.entityKey(id);
            byte[] tombstoneKey = binaryKeyPrefixes.tombstoneKey(id);
            byte[] versionKey = minimumVersion > 0 ? binaryKeyPrefixes.versionKey(id) : null;
            bundle = local
                    ? pointValuesBinaryWithTtl(entityKey, tombstoneKey, versionKey, minimumVersion > 0)
                    : null;
            values = bundle != null ? null
                    : (minimumVersion > 0
                            ? jedis.mgetBytes(entityKey, tombstoneKey, versionKey)
                            : jedis.mgetBytes(entityKey, tombstoneKey));
        }
        byte[] versionBytes = bundle != null ? bundle.version()
                : (values != null && minimumVersion > 0 ? values.get(2) : null);
        long observedVersion = 0L;
        if (minimumVersion > 0) {
            if (versionBytes == null || (observedVersion = RedisBinaryKeyPrefixes.parseAsciiLong(versionBytes)) < minimumVersion) {
                throw new IllegalStateException("Causal version is not available for " + metadata.entityName());
            }
        }
        byte[] tombstoneBytes = rawCoalesced != null ? rawCoalesced.tombstone()
                : (bundle != null ? bundle.tombstone() : values.get(1));
        if (tombstoneBytes != null) {
            observationOutcome(Outcome.TOMBSTONE);
            return HotLookup.tombstoned();
        }
        byte[] payloadBytes = rawCoalesced != null ? rawCoalesced.payload()
                : (bundle != null ? bundle.payload() : values.get(0));
        if (payloadBytes == null) {
            return HotLookup.notCached();
        }
        T entity = codec.fromWireBytes(payloadBytes);
        verifyTenant(entity);
        if (!pageCacheManager.shouldServeCachedEntity(entity)) {
            if (effectiveCachePolicy().hotPolicy().evictWhenRejected()) {
                pageCacheManager.removeEntity(id);
            }
            return HotLookup.outsidePolicy();
        }
        pageCacheManager.recordEntityAccessAsync(id);
        if (local && nearCacheActive()) {
            long nearTtl = rawCoalesced != null
                    ? rawPointReadTtl(rawCoalesced, fastEntityKey(id))
                    : (bundle != null
                            ? adjustedTtl(bundle.ttlMillis(), bundle.observedAtNanos())
                            : jedis.commands().pttl(entityKey));
            putNearBinary(localId, payloadBytes, entity, nearTtl, stamp, observedVersion);
        }
        if (!fetchPlan.includes().isEmpty()) applyFetchPlan(List.of(entity));
        return HotLookup.hit(entity);
    }

    @Override
    public <K> Map<K, List<T>> queryPartitions(PartitionedQuerySpec<K> partitionedQuery) {
        if (observationEnabled && !CacheObservationContext.isOwnedBy(observationOwner))
            return CacheObservations.call(observationRecorder, CacheOperation.QUERY_PARTITIONS, metadata.entityName(),
                    observationOwner, () -> queryPartitions(partitionedQuery));
        try {
            return queryPartitionsScoped(partitionedQuery);
        } catch (com.reactor.cachedb.core.exception.CacheTenantAccessDeniedException denied) {
            throw new IllegalStateException("Tenant partition access denied", denied);
        }
    }

    private <K> Map<K, List<T>> queryPartitionsScoped(PartitionedQuerySpec<K> partitionedQuery) {
        requireUnversionedReadAllowed();
        String tenant = activeTenant();
        if (tenant != null) {
            if (partitionedQuery == null || partitionedQuery.partitionValues().isEmpty()) return Map.of();
            if (partitionedQuery.requestedRowCount() > 10_000) throw new IllegalArgumentException("Partitioned entity query supports at most 10000 rows");
            validateEntityRouteContract("Tenant partitioned query", partitionedQuery.requestedRowCount());
            QuerySpec scoped = tenantQuery(QuerySpec.where(QueryFilter.in(partitionedQuery.partitionColumn(), partitionedQuery.partitionValues())));
            ReadShapeGuardrails.validateEntityQuery(metadata.entityName(), scoped.limitTo(partitionedQuery.limitPerPartition()),
                    effectiveCachePolicy(), readShapeGuardrailConfig);
            observationTier(Tier.REDIS);
            var ids = queryIndexManager.resolveCandidateIds(scoped);
            if (ids.size() > 10_000) throw new IllegalStateException("Tenant partition candidate limit exceeded; use a bounded tenant projection");
            var result = new LinkedHashMap<K, List<T>>();
            for (K partition : partitionedQuery.partitionValues()) result.put(partition, new ArrayList<>());
            long bytes = 0;
            for (int start = 0; start < ids.size(); start += 128) {
                var batch = ids.subList(start, Math.min(ids.size(), start + 128));
                var entityKeys = batch.stream().map(id -> keyStrategy.entityKey(metadata.redisNamespace(), id)).toList();
                var tombstones = batch.stream().map(id -> keyStrategy.tombstoneKey(metadata.redisNamespace(), id)).toList();
                var requestedKeys = new ArrayList<>(entityKeys); requestedKeys.addAll(tombstones);
                var values = jedis.boundedMget(requestedKeys, 16L * 1024 * 1024);
                for (int i = 0; i < batch.size(); i++) {
                    String payload = values.get(i);
                    if (payload == null || values.get(batch.size() + i) != null) continue;
                    bytes += 2L * payload.length();
                    if (bytes > 16L * 1024 * 1024) throw new IllegalStateException("Tenant partition byte budget exceeded");
                    T row = codec.fromRedisValue(payload);
                    if (!queryEvaluator.matches(row, codec, scoped.rootGroup()) || !pageCacheManager.shouldServeCachedEntity(row)) continue;
                    verifyTenant(row);
                    var partitionRows = result.get(codec.entityColumnValue(row, partitionedQuery.partitionColumn()));
                    if (partitionRows != null) partitionRows.add(row);
                }
            }
            ArrayList<T> allTenantRows = new ArrayList<>();
            for (var entry : result.entrySet()) {
                var rows = entry.getValue();
                rows.sort((left, right) -> {
                    for (var sort : partitionedQuery.sorts()) {
                        int order = queryEvaluator.compareColumns(left, right, codec, sort);
                        if (order != 0) return order;
                    }
                    return String.valueOf(metadata.idAccessor().apply(left)).compareTo(String.valueOf(metadata.idAccessor().apply(right)));
                });
                var window = List.copyOf(rows.subList(0, Math.min(rows.size(), partitionedQuery.limitPerPartition())));
                allTenantRows.addAll(window);
                entry.setValue(window);
            }
            if (!allTenantRows.isEmpty()) {
                applyFetchPlan(allTenantRows);
            }
            return Collections.unmodifiableMap(result);
        }
        long startedAt = System.nanoTime();
        try {
            if (partitionedQuery == null || partitionedQuery.partitionValues().isEmpty()) {
                return Map.of();
            }
            if (partitionedQuery.requestedRowCount() > 10_000) {
                throw new IllegalArgumentException(
                        "Partitioned entity query supports at most 10000 rows per call");
            }
            validateEntityRouteContract(
                    "Partitioned entity query", partitionedQuery.requestedRowCount());
            ReadShapeGuardrails.validateEntityQuery(
                    metadata.entityName(),
                    QuerySpec.where(
                                    QueryFilter.eq(
                                            partitionedQuery.partitionColumn(),
                                            partitionedQuery.partitionValues().get(0)))
                            .limitTo(partitionedQuery.limitPerPartition()),
                    effectiveCachePolicy(),
                    readShapeGuardrailConfig);
            observationTier(Tier.REDIS);
            Map<K, List<String>> idsByPartition =
                    queryIndexManager.resolvePartitionedIds(partitionedQuery);
            List<String> payloadIds =
                    idsByPartition.values().stream()
                            .flatMap(Collection::stream)
                            .distinct()
                            .toList();
            if (payloadIds.isEmpty()) {
                LinkedHashMap<K, List<T>> empty = new LinkedHashMap<>();
                partitionedQuery.partitionValues().forEach(value -> empty.put(value, List.of()));
                return Collections.unmodifiableMap(empty);
            }

            int payloadCount = payloadIds.size();
            LinkedHashMap<String, T> entitiesById = LinkedHashMap.newLinkedHashMap(payloadCount);
            ArrayList<String> staleIds = new ArrayList<>();
            CachePolicy partitionServePolicy = effectiveCachePolicy();
            if (useBinaryWire()) {
                for (int base = 0; base < payloadCount; base += 512) {
                    int end = Math.min(payloadCount, base + 512);
                    int slice = end - base;
                    byte[][] rawKeys = new byte[slice * 2][];
                    for (int i = 0; i < slice; i++) {
                        String pid = payloadIds.get(base + i);
                        rawKeys[i] = binaryKeyPrefixes.entityKey(pid);
                        rawKeys[slice + i] = binaryKeyPrefixes.tombstoneKey(pid);
                    }
                    List<byte[]> rawValues = jedis.mgetBytes(rawKeys);
                    for (int i = 0; i < slice; i++) {
                        byte[] payload = rawValues.get(i);
                        byte[] tombstone = rawValues.get(slice + i);
                        String pid = payloadIds.get(base + i);
                        if (payload == null || tombstone != null) {
                            staleIds.add(pid);
                            continue;
                        }
                        T entity = codec.fromWireBytes(payload);
                        if (pageCacheManager.shouldServeCachedEntity(entity, partitionServePolicy)) {
                            entitiesById.put(pid, entity);
                        }
                    }
                }
            } else {
                for (int base = 0; base < payloadCount; base += 512) {
                    int end = Math.min(payloadCount, base + 512);
                    int slice = end - base;
                    ArrayList<String> entityKeys = new ArrayList<>(slice);
                    ArrayList<String> tombstoneKeys = new ArrayList<>(slice);
                    for (int i = 0; i < slice; i++) {
                        String pid = payloadIds.get(base + i);
                        entityKeys.add(fastEntityKey(pid));
                        tombstoneKeys.add(fastTombstoneKey(pid));
                    }
                    List<String> values = mgetEntityAndTombstones(entityKeys, tombstoneKeys);
                    for (int i = 0; i < slice; i++) {
                        String payload = values.get(i);
                        String tombstone = values.get(slice + i);
                        String pid = payloadIds.get(base + i);
                        if (payload == null || tombstone != null) {
                            staleIds.add(pid);
                            continue;
                        }
                        T entity = codec.fromRedisValue(payload);
                        if (pageCacheManager.shouldServeCachedEntity(entity, partitionServePolicy)) {
                            entitiesById.put(pid, entity);
                        }
                    }
                }
            }
            if (!staleIds.isEmpty()) {
                queryIndexManager.removeBatch(staleIds);
            }

            LinkedHashMap<K, List<T>> result =
                    new LinkedHashMap<>(partitionedQuery.partitionValues().size());
            ArrayList<T> allPartitionRows = new ArrayList<>();
            for (K partitionValue : partitionedQuery.partitionValues()) {
                ArrayList<T> partition = new ArrayList<>();
                for (String id : idsByPartition.getOrDefault(partitionValue, List.of())) {
                    T entity = entitiesById.get(id);
                    if (entity != null) {
                        partition.add(entity);
                    }
                }
                if (codec.directColumnAccess()) {
                    partition.sort((left, right) -> compareEntitiesBySorts(left, right, partitionedQuery.sorts()));
                } else {
                Map<T, Map<String, Object>> sortColumns = new IdentityHashMap<>(partition.size());
                for (T entity : partition) {
                    sortColumns.put(entity, codec.toColumns(entity));
                }
                partition.sort(
                        (left, right) ->
                                compareBySorts(
                                        sortColumns.get(left),
                                        sortColumns.get(right),
                                        partitionedQuery.sorts()));
                }
                if (partition.size() > partitionedQuery.limitPerPartition()) {
                    partition
                            .subList(partitionedQuery.limitPerPartition(), partition.size())
                            .clear();
                }
                List<T> immutablePartition = List.copyOf(partition);
                allPartitionRows.addAll(immutablePartition);
                result.put(partitionValue, immutablePartition);
            }
            if (!allPartitionRows.isEmpty()) {
                applyFetchPlan(allPartitionRows);
            }
            return Collections.unmodifiableMap(result);
        } finally {
            recordRedisRead(startedAt);
        }
    }

    private List<String> windowResolvedCandidateIds(
            QuerySpec querySpec,
            List<String> candidateIds,
            boolean sortedIndexScan,
            boolean completeSortOrderResolved,
            boolean requiresResidualEvaluation) {
        if (candidateIds.isEmpty()) {
            return List.of();
        }
        if (sortedIndexScan || !completeSortOrderResolved || requiresResidualEvaluation) {
            return candidateIds;
        }
        int fromIndex = Math.min(querySpec.offset(), candidateIds.size());
        int toIndex = Math.min(fromIndex + querySpec.limit(), candidateIds.size());
        return candidateIds.subList(fromIndex, toIndex);
    }

    private void validateEntityRouteContract(String shape, int requestedRows) {
        RouteCacheContract contract = RouteCacheContext.currentContract();
        ReadShapeGuardrails.validateRouteContract(contract, "entity:" + metadata.entityName());
        ReadShapeGuardrails.validateRouteReadSize(contract, shape, requestedRows);
    }

    @Override
    public T save(T entity) {
        if (observationEnabled && !CacheObservationContext.isOwnedBy(observationOwner))
            return observeWrite(CacheOperation.SAVE, () -> save(entity));
        if (com.reactor.cachedb.core.api.CacheUnitOfWork.active()) {
            var work = com.reactor.cachedb.core.api.CacheUnitOfWork.current();
            work.requireOwner(entityRegistry); work.put(entity); return entity;
        }
        return saveInternal(entity, -1L, null).entity();
    }

    @Override
    public WriteReceipt<T, ID> saveWithReceipt(T entity) {
        if (observationEnabled && !CacheObservationContext.isOwnedBy(observationOwner))
            return observeWrite(CacheOperation.SAVE, () -> saveWithReceipt(entity));
        return saveInternal(entity, -1L, null);
    }

    @Override
    public WriteReceipt<T, ID> save(T entity, long expectedVersion) {
        if (observationEnabled && !CacheObservationContext.isOwnedBy(observationOwner))
            return observeWrite(CacheOperation.SAVE, () -> save(entity, expectedVersion));
        if (expectedVersion < 0) {
            throw new IllegalArgumentException("expectedVersion must not be negative");
        }
        return saveInternal(entity, expectedVersion, null);
    }

    @Override
    public WriteReceipt<T, ID> saveAfter(T entity, WriteDependency dependency) {
        if (observationEnabled && !CacheObservationContext.isOwnedBy(observationOwner))
            return observeWrite(CacheOperation.SAVE, () -> saveAfter(entity, dependency));
        if (dependency == null) {
            throw new IllegalArgumentException("dependency must not be null");
        }
        return saveInternal(entity, -1L, dependency);
    }

    @Override
    public List<WriteReceipt<T, ID>> saveAll(Collection<T> entities) {
        if (observationEnabled && !CacheObservationContext.isOwnedBy(observationOwner))
            return observeWrite(CacheOperation.SAVE_ALL, () -> saveAll(entities));
        com.reactor.cachedb.core.api.CacheUnitOfWork.rejectImmediateReceipt();
        if (entities == null || entities.isEmpty()) {
            return List.of();
        }
        if (entities.size() > 10_000) {
            throw new IllegalArgumentException(
                    "Bulk save supports at most 10000 entities per call");
        }
        if (metadata.tenantPurgeEnabled() && !ownedProtectedMutation(activeTenant()))
            return protectedMutation(activeTenant(), () -> saveAll(entities));
        List<T> input = List.copyOf(entities);
        java.util.HashSet<ID> uniqueIds = new java.util.HashSet<>(input.size());
        for (T entity : input) {
            verifyTenant(entity);
            ID id = entity == null ? null : metadata.idAccessor().apply(entity);
            if (id == null || !uniqueIds.add(id)) {
                throw new IllegalArgumentException(
                        "Bulk save requires non-null entities with unique ids");
            }
        }
        prepareTenantOwners(input);
        if (watching() || functionExecutor == null || !functionExecutor.enabled()) {
            return input.stream().map(this::saveWithReceipt).toList();
        }

        ArrayList<WriteReceipt<T, ID>> receipts = new ArrayList<>(input.size());
        for (int start = 0; start < input.size(); start += 128) {
            int end = Math.min(input.size(), start + 128);
            receipts.addAll(saveBatch(input.subList(start, end)));
        }
        return List.copyOf(receipts);
    }

    @Override
    public T patch(ID id, Map<String, Object> updates) {
        if (observationEnabled && !CacheObservationContext.isOwnedBy(observationOwner))
            return observeWrite(CacheOperation.PATCH, () -> patch(id, updates));
        return patchInternal(id, updates, true, false).entity();
    }

    @Override
    public WriteReceipt<T, ID> patchWithReceipt(ID id, Map<String, Object> updates) {
        if (observationEnabled && !CacheObservationContext.isOwnedBy(observationOwner))
            return observeWrite(CacheOperation.PATCH, () -> patchWithReceipt(id, updates));
        return patchInternal(id, updates, false, false);
    }

    @Override
    public boolean patchIfPresent(ID id, Map<String, Object> updates) {
        if (observationEnabled && !CacheObservationContext.isOwnedBy(observationOwner))
            return observeWrite(CacheOperation.PATCH, () -> patchIfPresent(id, updates));
        return patchInternal(id, updates, false, true) != null;
    }

    private WriteReceipt<T, ID> patchInternal(ID id, Map<String, Object> updates, boolean hotRequired, boolean nullOnHotUnavailable) {
        if (metadata.tenantPurgeEnabled() && !ownedProtectedMutation(activeTenant()))
            return protectedMutation(activeTenant(), () -> {
                try { return patchInternal(id, updates, hotRequired, nullOnHotUnavailable); }
                finally { invalidateNear(id); }
            });
        observationTier(Tier.REDIS);
        if (!queryIndexManager.hasCompositeSortIndexes()) return patchInternalUnfenced(id, updates, hotRequired, nullOnHotUnavailable);
        return queryIndexManager.withCompositeMutation(() -> patchInternalUnfenced(id, updates, hotRequired, nullOnHotUnavailable));
    }

    private WriteReceipt<T, ID> patchInternalUnfenced(ID id, Map<String, Object> updates, boolean hotRequired, boolean nullOnHotUnavailable) {
        com.reactor.cachedb.core.api.CacheUnitOfWork.rejectImmediateReceipt();
        com.reactor.cachedb.core.crypto.EncryptedStorageChecks.requireBound(metadata, codec);
        java.util.Objects.requireNonNull(id, "id");
        String patchTenant = activeTenant();
        String cachedOwner = patchTenant == null ? null : verifiedOwners.get(id);
        if (cachedOwner != null && !patchTenant.equals(cachedOwner))
            throw new com.reactor.cachedb.core.exception.CacheTenantAccessDeniedException(metadata.entityName());
        boolean tenantOwnerKnown = patchTenant == null || cachedOwner != null;
        invalidateNear(id);
        Map<String, String> columnTypes = metadata.columnTypes();
        if (updates == null || updates.isEmpty() || updates.size() > columnTypes.size())
            throw new IllegalArgumentException("PATCH requires a bounded nonempty column set");
        String idCol = metadata.idColumn();
        String verCol = metadata.versionColumn();
        String delCol = metadata.deletedColumn();
        String tenantCol = metadata.tenantFieldName();
        LinkedHashMap<String, Object> assignments = null;
        LinkedHashMap<String, com.reactor.cachedb.core.model.PatchDeltaSpec> deltas = null;
        for (Map.Entry<String, Object> entry : updates.entrySet()) {
            String column = entry.getKey();
            if (!columnTypes.containsKey(column) || column.equals(idCol)
                    || column.equals(verCol) || column.equals(delCol))
                throw new IllegalArgumentException("Invalid PATCH column");
            if (tenantCol != null && column.equals(tenantCol))
                throw new IllegalArgumentException("PATCH cannot change tenant ownership");
            Object value = entry.getValue();
            if (value instanceof com.reactor.cachedb.core.model.PatchDeltaSpec delta) {
                com.reactor.cachedb.core.crypto.EncryptedStorageChecks.rejectProtectedRole(metadata, column);
                if (!column.equals(delta.columnName())) throw new IllegalArgumentException("Delta column mismatch");
                if (deltas == null) deltas = LinkedHashMap.newLinkedHashMap(updates.size());
                deltas.put(column, delta);
            } else {
                if (assignments == null) assignments = LinkedHashMap.newLinkedHashMap(updates.size());
                assignments.put(column, value);
            }
        }
        Map<String, Object> normalizedAssignments;
        if (assignments == null) {
            normalizedAssignments = Map.of();
        } else {
            normalizedAssignments = codec.normalizePatchColumns(assignments);
            if (!normalizedAssignments.keySet().equals(assignments.keySet()))
                throw new IllegalArgumentException("Codec changed PATCH column membership");
        }
        boolean hasDeltas = deltas != null && !deltas.isEmpty();
        if (!functionExecutor.enabled()) throw new IllegalStateException("PATCH requires atomic Redis Functions");
        var settings = mutationConfig;
        producerGuard.applyBackpressure();
        String entityKey = keyStrategy.entityKey(metadata.redisNamespace(), id);
        String versionKey = keyStrategy.versionKey(metadata.redisNamespace(), id);
        String tombstoneKey = keyStrategy.tombstoneKey(metadata.redisNamespace(), id);
        boolean binaryPatch = useBinaryWire()
                && !metadata.tenantPurgeEnabled()
                && !com.reactor.cachedb.core.crypto.EncryptedStorageChecks.protectedEntity(metadata)
                && !watching();
        com.reactor.cachedb.core.model.OptimisticWriteConflictException conflict = null;
        for (int attempt = 0; attempt < settings.maxPatchAttempts(); attempt++) {
            String observedEntityText = null;
            byte[] observedEntityBytes = null;
            String observedVersion;
            boolean observedTombstone;
            String observedTenant = null;
            if (binaryPatch) {
                byte[] eKeyBytes = binaryKeyPrefixes.entityKey(id);
                byte[] vKeyBytes = binaryKeyPrefixes.versionKey(id);
                byte[] tKeyBytes = binaryKeyPrefixes.tombstoneKey(id);
                List<byte[]> rawVals;
                if (tenantOwnerKnown) {
                    rawVals = jedis.mgetBytes(eKeyBytes, vKeyBytes, tKeyBytes);
                } else {
                    byte[] tenKeyBytes = new byte[vKeyBytes.length + RedisBinaryKeyPrefixes.TENANT_SUFFIX_BYTES.length];
                    System.arraycopy(vKeyBytes, 0, tenKeyBytes, 0, vKeyBytes.length);
                    System.arraycopy(RedisBinaryKeyPrefixes.TENANT_SUFFIX_BYTES, 0, tenKeyBytes, vKeyBytes.length,
                            RedisBinaryKeyPrefixes.TENANT_SUFFIX_BYTES.length);
                    rawVals = jedis.mgetBytes(eKeyBytes, vKeyBytes, tKeyBytes, tenKeyBytes);
                    byte[] tenBytes = rawVals.get(3);
                    observedTenant = tenBytes == null ? null : new String(tenBytes, java.nio.charset.StandardCharsets.UTF_8);
                }
                observedEntityBytes = rawVals.get(0);
                byte[] verBytes = rawVals.get(1);
                observedVersion = verBytes == null ? null : new String(verBytes, java.nio.charset.StandardCharsets.UTF_8);
                observedTombstone = rawVals.get(2) != null;
            } else {
                var values = tenantOwnerKnown ? jedis.mget(entityKey, versionKey, tombstoneKey)
                        : jedis.mget(entityKey, versionKey, tombstoneKey, versionKey + ":tenant");
                observedEntityText = values.get(0);
                observedVersion = values.get(1);
                observedTombstone = values.get(2) != null;
                if (!tenantOwnerKnown) observedTenant = values.get(3);
            }
            if (!tenantOwnerKnown && (metadata.tenantPurgeEnabled()
                    || com.reactor.cachedb.core.crypto.EncryptedStorageChecks.protectedEntity(metadata))) {
                if (!patchTenant.equals(observedTenant)) throw new com.reactor.cachedb.core.exception.CacheTenantAccessDeniedException(metadata.entityName());
                verifiedOwners.put(id, patchTenant); tenantOwnerKnown = true;
            }
            if (!tenantOwnerKnown) tenantOwnerKnown = verifyObservedOwner(id, patchTenant, false, false, observedTenant);
            if (observedTombstone) throw new IllegalStateException("PATCH cannot recreate a deleted entity");
            boolean hot = binaryPatch ? observedEntityBytes != null : observedEntityText != null;
            if (!hot && watching()) {
                if (nullOnHotUnavailable) return null;
                throw new com.reactor.cachedb.core.repository.HotUpdateUnavailableException(
                        com.reactor.cachedb.core.crypto.EncryptedStorageChecks.protectedEntity(metadata) ? null : id);
            }
            if (!hot && hasDeltas) {
                if (nullOnHotUnavailable) return null;
                throw new com.reactor.cachedb.core.repository.HotUpdateUnavailableException(
                        com.reactor.cachedb.core.crypto.EncryptedStorageChecks.protectedEntity(metadata) ? null : id);
            }
            if (!hot && (hotRequired || !settings.coldPatchEnabled()))
                throw new IllegalStateException("PATCH entity return requires a complete hot entity");
            boolean hasProjections = entityRegistry != null && !entityRegistry.projections(metadata.entityName()).isEmpty();
            if (observedVersion == null) {
                if (metadata.tenantPurgeEnabled()) throw new com.reactor.cachedb.core.protection.ProtectionException(
                        com.reactor.cachedb.core.protection.ProtectionException.Code.MIGRATION_REQUIRED);
                if (com.reactor.cachedb.core.crypto.EncryptedStorageChecks.protectedEntity(metadata))
                    throw new IllegalStateException("Encrypted PATCH requires an established Redis version");
                var source = versionedSourceLoader(currentByIdLoader());
                if (source == null) throw new IllegalStateException("Cold PATCH requires a versioned source loader");
                var sourceVersion = source.loadVersionById(id);
                if (sourceVersion.isEmpty()) throw new IllegalArgumentException("PATCH target does not exist: " + id);
                long version = sourceVersion.getAsLong();
                jedis.eval("""
                        local current=tonumber(redis.call('GET',KEYS[1]) or '0')
                        if redis.call('EXISTS',KEYS[2]) == 0 and current < tonumber(ARGV[1]) then
                          redis.call('SET',KEYS[1],ARGV[1])
                        end
                        return 1
                        """, List.of(versionKey, tombstoneKey), List.of(Long.toString(version)));
                durabilityTracker.advance(metadata.redisNamespace(), id, version);
                if (binaryPatch) {
                    List<byte[]> rawVals = jedis.mgetBytes(
                            binaryKeyPrefixes.entityKey(id),
                            binaryKeyPrefixes.versionKey(id),
                            binaryKeyPrefixes.tombstoneKey(id));
                    observedEntityBytes = rawVals.get(0);
                    byte[] verBytes = rawVals.get(1);
                    observedVersion = verBytes == null ? null : new String(verBytes, java.nio.charset.StandardCharsets.UTF_8);
                    observedTombstone = rawVals.get(2) != null;
                } else {
                    var values = jedis.mget(entityKey, versionKey, tombstoneKey);
                    observedEntityText = values.get(0);
                    observedVersion = values.get(1);
                    observedTombstone = values.get(2) != null;
                }
                if (observedTombstone) throw new IllegalStateException("PATCH cannot recreate a deleted entity");
                if (observedVersion == null) throw new IllegalStateException("PATCH version initialization was lost");
                hot = binaryPatch ? observedEntityBytes != null : observedEntityText != null;
                if (!hot && (hotRequired || !settings.coldPatchEnabled()))
                    throw new IllegalStateException("PATCH entity return requires a complete hot entity");
            }
            if (!hot && hasProjections && (projectionRefreshQueue == null || currentByIdLoader() instanceof NoOpEntityByIdLoader))
                throw new IllegalStateException("Cold PATCH with projections requires the refresh queue and a source loader");
            long previous = Long.parseLong(observedVersion);
            T merged = null;
            Map<String, Object> fullColumns = null;
            String payload = "";
            byte[] rawPayload = null;
            long estimatedBytes = 0L;
            boolean admitted = false;
            CachePolicy policy = effectiveCachePolicy();
            Map<String, Object> delta = normalizedAssignments;
            if (hot) {
                T previousEntity = binaryPatch
                        ? codec.fromWireBytes(observedEntityBytes)
                        : codec.fromRedisValue(observedEntityText);
                verifyTenant(previousEntity);
                if (hasDeltas) {
                    var deltaInput = LinkedHashMap.<String, Object>newLinkedHashMap(deltas.size());
                    if (codec.directColumnAccess()) {
                        for (var entry : deltas.entrySet()) {
                            deltaInput.put(entry.getKey(), applyNumericDelta(id, entry.getValue(), codec.entityColumnValue(previousEntity, entry.getKey())));
                        }
                    } else {
                        Map<String, Object> prevCols = codec.toColumns(previousEntity);
                        for (var entry : deltas.entrySet()) {
                            deltaInput.put(entry.getKey(), applyNumericDelta(id, entry.getValue(), prevCols.get(entry.getKey())));
                        }
                    }
                    Map<String, Object> normalizedDeltas = codec.normalizePatchColumns(deltaInput);
                    if (normalizedAssignments.isEmpty()) {
                        delta = normalizedDeltas;
                    } else {
                        var combined = LinkedHashMap.<String, Object>newLinkedHashMap(
                                normalizedAssignments.size() + normalizedDeltas.size());
                        combined.putAll(normalizedAssignments);
                        combined.putAll(normalizedDeltas);
                        delta = combined;
                    }
                }
                merged = codec.applyPatch(previousEntity, delta);
                fullColumns = com.reactor.cachedb.core.model.DirectEntityColumnMap.viewOrColumns(merged, metadata, codec);
                queryIndexManager.validateCompositeValues(fullColumns);
                if (binaryPatch) {
                    rawPayload = codec.toWireBytes(merged);
                    estimatedBytes = (rawPayload == null ? 0L : rawPayload.length) + 128L;
                } else {
                    payload = codec.toRedisValue(merged);
                    estimatedBytes = estimatePayloadBytes(payload);
                }
                admitted = shouldCacheEntity(id, fullColumns, CacheAdmissionSource.WRITE, policy, estimatedBytes);
            }
            Map<String, Object> columns;
            if (com.reactor.cachedb.core.crypto.EncryptedStorageChecks.protectedEntity(metadata)) {
                columns = hot ? codec.toQueuedColumns(merged, delta)
                        : codec.toQueuedPatchColumns(String.valueOf(id), patchTenant, delta);
            } else {
                columns = LinkedHashMap.newLinkedHashMap(delta.size() + 1);
                columns.putAll(delta);
            }
            columns.put(idCol, id);
            if (com.reactor.cachedb.core.crypto.EncryptedStorageChecks.protectedEntity(metadata))
                com.reactor.cachedb.core.crypto.EncryptedStorageChecks.preparedBytes(0, payload, columns);
            if (!tenantOwnerKnown) { claimVerifiedTenantOwner(id); tenantOwnerKnown = true; }
            Instant created = Instant.now();
            var dependency = previous > 0 ? new WriteDependency(metadata.redisNamespace(), String.valueOf(id), previous) : null;
            var operation = new WriteOperation<>(OperationType.PATCH, metadata, id, columns, payload, 0, created, dependency);
            try {
                String indexMetaKey = admitted && queryIndexManager.canPrefetchPriorMeta()
                        ? keyStrategy.indexMetaKey(metadata.redisNamespace(), id) : null;
                RedisFunctionExecutor.SingleUpsertWithMeta patchResult;
                RedisFunctionExecutor.HotSetFusion hotSetFusion = buildInLuaHotSetFusion(policy, admitted);
                if (binaryPatch) {
                    byte[] payloadBytes = rawPayload != null ? rawPayload : new byte[0];
                    patchResult = functionExecutor.patchBinaryWithMeta(List.of(
                            binaryKeyPrefixes.entityKey(id),
                            binaryKeyPrefixes.versionKey(id),
                            binaryKeyPrefixes.tombstoneKey(id),
                            streamKeyBytes,
                            binaryKeyPrefixes.compactionPayloadKey(id),
                            binaryKeyPrefixes.compactionPendingKey(id),
                            compactionStreamKeyBytes(id),
                            binaryKeyPrefixes.compactionStatsKey(),
                            RedisBinaryKeyPrefixes.encodeAsciiOrUtf8(keyStrategy.indexDegradedKey(metadata.redisNamespace()))),
                            payloadBytes, operation, policy, admitted, previous, indexMetaKey, hotSetFusion);
                } else {
                    patchResult = functionExecutor.patchWithMeta(List.of(entityKey, versionKey, tombstoneKey, streamKey,
                            keyStrategy.compactionPayloadKey(metadata.redisNamespace(), id),
                            keyStrategy.compactionPendingKey(metadata.redisNamespace(), id),
                            keyStrategy.compactionStreamKey(compactionStreamKey, metadata.redisNamespace(), id, compactionShardCount),
                            keyStrategy.compactionStatsKey(metadata.redisNamespace()),
                            keyStrategy.indexDegradedKey(metadata.redisNamespace())), operation, policy, admitted, previous, indexMetaKey, hotSetFusion);
                }
                long version = patchResult.version();
                if (admitted) {
                    boolean hotSetDoneInLua = patchResult.hotSetApplied();
                    if (hotSetDoneInLua) {
                        pageCacheManager.completeInLuaHotSet(List.of(id), patchResult.hotSetEvicted(), policy);
                    }
                    if (patchResult.metaLoaded()) {
                        boolean canFuseHotSet = !hotSetDoneInLua && pageCacheManager.canFuseWriteAccess(policy);
                        List<ID> singleId = List.of(id);
                        java.util.HashMap<ID, Map<String, String>> priorMap = new java.util.HashMap<>(2);
                        priorMap.put(id, patchResult.priorMeta());
                        RedisHotSetManager.PipelinedAccessHandle[] handleBox = canFuseHotSet
                                ? new RedisHotSetManager.PipelinedAccessHandle[1] : null;
                        boolean hotSetFused = queryIndexManager.reindexBatchWithPriorMeta(
                                Map.of(id, merged),
                                Map.of(id, fullColumns),
                                priorMap,
                                canFuseHotSet
                                        ? pipe -> handleBox[0] = pageCacheManager.appendFusedWriteAccessHandle(pipe, singleId, policy)
                                        : null);
                        if (!hotSetDoneInLua
                                && (!hotSetFused || !pageCacheManager.completeFusedWriteAccess(handleBox[0], singleId, policy))) {
                            pageCacheManager.recordEntityAccess(id, fullColumns, estimatedBytes);
                        }
                    } else {
                        queryIndexManager.reindexBatchWithColumns(Map.of(id, merged), Map.of(id, fullColumns));
                        if (!hotSetDoneInLua) {
                            pageCacheManager.recordEntityAccess(id, fullColumns, estimatedBytes);
                        }
                    }
                } else pageCacheManager.removeEntity(id);
                if (merged != null) syncProjectionPayloads(merged, false);
                else {
                    deleteProjectionPayloads(id, true);
                    if (hasProjections) for (var binding : entityRegistry.projections(metadata.entityName()))
                        projectionRefreshQueue.enqueueSourceUpsert(metadata.entityName(), binding.projection().name(), id, version);
                }
                notifyWatchers(id, observedEntityText, merged == null ? null : payload);
                return new WriteReceipt<>(merged, id, metadata.redisNamespace(), OperationType.PATCH, version, created);
            } catch (com.reactor.cachedb.core.model.OptimisticWriteConflictException retry) { conflict = retry; }
        }
        if (conflict != null) throw conflict;
        throw new IllegalStateException("PATCH version initialization exceeded maxPatchAttempts");
    }

    private Object applyNumericDelta(ID id, com.reactor.cachedb.core.model.PatchDeltaSpec spec, Object current) {
        try {
            return com.reactor.cachedb.core.model.NumericDeltas.apply(metadata.entityName(), id,
                    metadata.columnTypes().get(spec.columnName()), spec, current);
        } catch (RuntimeException failure) {
            if (com.reactor.cachedb.core.crypto.EncryptedStorageChecks.protectedEntity(metadata))
                throw com.reactor.cachedb.core.crypto.EncryptedCodecSupport.invalidValue();
            throw failure;
        }
    }

    private List<WriteReceipt<T, ID>> saveBatch(List<T> entities) {
        observationTier(Tier.REDIS);
        com.reactor.cachedb.core.crypto.EncryptedStorageChecks.requireBound(metadata, codec);
        if (!queryIndexManager.hasCompositeSortIndexes()) return saveBatchUnfenced(entities);
        return queryIndexManager.withCompositeMutation(() -> saveBatchUnfenced(entities));
    }

    private List<WriteReceipt<T, ID>> saveBatchUnfenced(List<T> entities) {
        long startedAt = System.nanoTime();
        try {
            producerGuard.applyBackpressure();
            CachePolicy effectivePolicy = effectiveCachePolicy();
            boolean useBinaryBatch = useBinaryWire()
                    && !metadata.tenantPurgeEnabled()
                    && functionExecutor != null
                    && functionExecutor.enabled();
            if (useBinaryBatch) {
                return saveBatchBinaryUnfenced(entities, effectivePolicy);
            }
            int entityCount = entities.size();
            ArrayList<RedisFunctionExecutor.UpsertRequest> requests =
                    new ArrayList<>(entityCount);
            ArrayList<WriteOperation<T, ID>> operations = new ArrayList<>(entityCount);
            ArrayList<ID> ids = new ArrayList<>(entityCount);
            ArrayList<Map<String, Object>> columnsByEntity = new ArrayList<>(entityCount);
            ArrayList<Long> payloadBytes = new ArrayList<>(entityCount);
            ArrayList<String> encodedList = new ArrayList<>(entityCount);
            ArrayList<Map<String, Object>> queuedColumnsList = new ArrayList<>(entityCount);
            boolean[] policyAdmitted = new boolean[entityCount];
            long protectedPreparedBytes = 0;
            boolean protectedMapping = com.reactor.cachedb.core.crypto.EncryptedStorageChecks.protectedEntity(metadata);
            for (int i = 0; i < entityCount; i++) {
                T entity = entities.get(i);
                ID id = metadata.idAccessor().apply(entity);
                verifyTenant(entity);
                invalidateNear(id);
                Map<String, Object> columns =
                        com.reactor.cachedb.core.model.DirectEntityColumnMap.viewOrColumns(entity, metadata, codec);
                queryIndexManager.validateCompositeValues(columns);
                String encoded;
                Map<String, Object> queuedColumns;
                if (protectedMapping) {
                    var encodedWrite = codec.encodeWrite(entity);
                    encoded = encodedWrite.wireText();
                    queuedColumns = encodedWrite.queuedColumns();
                } else {
                    encoded = codec.toRedisValue(entity);
                    queuedColumns = columns;
                }
                long estimatedBytes = estimatePayloadBytes(encoded);
                if (protectedMapping)
                    protectedPreparedBytes = com.reactor.cachedb.core.crypto.EncryptedStorageChecks.preparedBytes(protectedPreparedBytes, encoded, queuedColumns);
                ids.add(id);
                columnsByEntity.add(columns);
                payloadBytes.add(estimatedBytes);
                encodedList.add(encoded);
                queuedColumnsList.add(queuedColumns);
                policyAdmitted[i] = effectivePolicy.shouldAdmit(columns, CacheAdmissionSource.WRITE);
            }
            int[] admitStatusArr = resolveBatchAdmissionDetailed(
                    ids, columnsByEntity, payloadBytes, policyAdmitted, CacheAdmissionSource.WRITE);
            boolean[] admittedArr = new boolean[entityCount];
            for (int i = 0; i < entityCount; i++) {
                admittedArr[i] = admitStatusArr[i] != RedisPageCacheManager.TENANT_DENIED;
            }
            Instant now = Instant.now();
            for (int i = 0; i < entityCount; i++) {
                ID id = ids.get(i);
                boolean cacheEntity = admittedArr[i];
                WriteOperation<T, ID> operation =
                        new WriteOperation<>(
                                OperationType.UPSERT,
                                metadata,
                                id,
                                queuedColumnsList.get(i),
                                encodedList.get(i),
                                0L,
                                now);
                String targetCompactionStreamKey =
                        keyStrategy.compactionStreamKey(
                                compactionStreamKey,
                                metadata.redisNamespace(),
                                id,
                                compactionShardCount);
                requests.add(
                        new RedisFunctionExecutor.UpsertRequest(
                                List.of(
                                        keyStrategy.entityKey(metadata.redisNamespace(), id),
                                        keyStrategy.versionKey(metadata.redisNamespace(), id),
                                        keyStrategy.tombstoneKey(metadata.redisNamespace(), id),
                                        streamKey,
                                        keyStrategy.compactionPayloadKey(
                                                metadata.redisNamespace(), id),
                                        keyStrategy.compactionPendingKey(
                                                metadata.redisNamespace(), id),
                                        targetCompactionStreamKey,
                                        keyStrategy.compactionStatsKey(metadata.redisNamespace())),
                                operation,
                                effectivePolicy,
                                cacheEntity));
                operations.add(operation);
            }

            boolean prefetchMeta = queryIndexManager.canPrefetchPriorMeta();
            ArrayList<String> metaKeys = prefetchMeta ? new ArrayList<>(entityCount) : null;
            if (prefetchMeta) {
                String ns = metadata.redisNamespace();
                for (int index = 0; index < entityCount; index++) {
                    metaKeys.add(admittedArr[index] ? keyStrategy.indexMetaKey(ns, ids.get(index)) : null);
                }
            }
            FusedProjectionPlan<ID> fusedProj = prepareFusedProjections(entities, ids);
            RedisFunctionExecutor.HotSetFusion hotSetFusion = buildInLuaHotSetFusion(effectivePolicy, true);
            var batchResult = functionExecutor.upsertBatchWithMeta(
                    requests, metaKeys, hotSetFusion, fusedProj == null ? null : fusedProj.metaKeys());
            List<Long> versions = batchResult.versions();
            Map<ID, T> indexedEntities = new LinkedHashMap<>();
            Map<ID, Map<String, Object>> indexedColumns = new LinkedHashMap<>();
            Map<ID, Long> indexedBytes = new LinkedHashMap<>();
            Map<ID, Map<String, Object>> tenantTouchCols = null;
            Map<ID, Long> tenantTouchBytes = null;
            Map<ID, Map<String, String>> priorMetas = batchResult.metaLoaded() ? new LinkedHashMap<>() : null;
            ArrayList<ID> rejectedToEvict = null;
            ArrayList<WriteReceipt<T, ID>> receipts = new ArrayList<>(entityCount);
            for (int index = 0; index < entityCount; index++) {
                ID id = ids.get(index);
                if (admittedArr[index]) {
                    indexedEntities.put(id, entities.get(index));
                    indexedColumns.put(id, columnsByEntity.get(index));
                    indexedBytes.put(id, payloadBytes.get(index));
                    if (admitStatusArr[index] == RedisPageCacheManager.TENANT_ADMITTED_NEEDS_TOUCH) {
                        if (tenantTouchCols == null) {
                            tenantTouchCols = new LinkedHashMap<>();
                            tenantTouchBytes = new LinkedHashMap<>();
                        }
                        tenantTouchCols.put(id, columnsByEntity.get(index));
                        tenantTouchBytes.put(id, payloadBytes.get(index));
                    }
                    if (priorMetas != null && index < batchResult.priorMetas().size()) {
                        priorMetas.put(id, batchResult.priorMetas().get(index));
                    }
                } else if (effectivePolicy.hotPolicy().evictWhenRejected()) {
                    if (rejectedToEvict == null) rejectedToEvict = new ArrayList<>();
                    rejectedToEvict.add(id);
                }
                receipts.add(
                        new WriteReceipt<>(
                                entities.get(index),
                                id,
                                metadata.redisNamespace(),
                                OperationType.UPSERT,
                                versions.get(index),
                                operations.get(index).createdAt()));
            }
            if (rejectedToEvict != null) {
                pageCacheManager.removeEntitiesBatch(rejectedToEvict);
            }
            boolean canFuseProj = fusedProj != null && (fusedProj.metaKeys().isEmpty() || batchResult.extraMetaLoaded());
            boolean projFused = false;
            if (!indexedEntities.isEmpty()) {
                boolean hotSetDoneInLua = batchResult.hotSetApplied();
                if (hotSetDoneInLua) {
                    pageCacheManager.completeInLuaHotSet(indexedColumns.keySet(), batchResult.hotSetEvicted(), effectivePolicy);
                }
                if (priorMetas != null) {
                    boolean canFuseHotSet = !hotSetDoneInLua && pageCacheManager.canFuseGlobalHotSet(effectivePolicy);
                    RedisHotSetManager.PipelinedAccessHandle[] handleBox = canFuseHotSet
                            ? new RedisHotSetManager.PipelinedAccessHandle[1] : null;
                    boolean hasTail = canFuseHotSet || canFuseProj;
                    boolean tailRan = queryIndexManager.reindexBatchWithPriorMeta(
                            indexedEntities,
                            indexedColumns,
                            priorMetas,
                            hasTail ? pipe -> {
                                if (canFuseHotSet) {
                                    handleBox[0] = pageCacheManager.appendFusedWriteAccessHandle(
                                            pipe, indexedColumns.keySet(), effectivePolicy);
                                }
                                if (canFuseProj) {
                                    fusedProj.appendToPipeline(pipe, batchResult.extraPriorMetas());
                                }
                            } : null,
                            canFuseProj);
                    boolean globalHotDone = hotSetDoneInLua
                            || (tailRan && canFuseHotSet
                                    && pageCacheManager.completeFusedWriteAccess(handleBox[0], indexedColumns.keySet(), effectivePolicy));
                    if (tailRan && canFuseProj) {
                        fusedProj.complete();
                        projFused = true;
                    }
                    if (!globalHotDone) {
                        pageCacheManager.recordEntityAccessBatch(indexedColumns, indexedBytes);
                    } else if (tenantTouchCols != null) {
                        pageCacheManager.recordTenantAccessBatchOnly(tenantTouchCols, tenantTouchBytes);
                    }
                } else {
                    queryIndexManager.reindexBatchWithColumns(indexedEntities, indexedColumns);
                    if (!hotSetDoneInLua) {
                        pageCacheManager.recordEntityAccessBatch(indexedColumns, indexedBytes);
                    } else if (tenantTouchCols != null) {
                        pageCacheManager.recordTenantAccessBatchOnly(tenantTouchCols, tenantTouchBytes);
                    }
                }
            }
            if (!projFused) {
                if (canFuseProj) {
                    flushFusedProjections(fusedProj, batchResult.extraPriorMetas());
                } else {
                    syncProjectionPayloadsBatch(entities, false);
                }
            }
            return List.copyOf(receipts);
        } finally {
            if (metadata.tenantPurgeEnabled())
                for (T entity : entities) invalidateNear(metadata.idAccessor().apply(entity));
            recordRedisWrite(startedAt);
        }
    }

    private List<WriteReceipt<T, ID>> saveBatchBinaryUnfenced(
            List<T> entities, CachePolicy effectivePolicy) {
        int entityCount = entities.size();
        ArrayList<RedisFunctionExecutor.BinaryUpsertRequest> requests = new ArrayList<>(entityCount);
        ArrayList<WriteOperation<T, ID>> operations = new ArrayList<>(entityCount);
        ArrayList<ID> ids = new ArrayList<>(entityCount);
        ArrayList<Map<String, Object>> columnsByEntity = new ArrayList<>(entityCount);
        ArrayList<Long> payloadBytes = new ArrayList<>(entityCount);
        ArrayList<byte[]> rawPayloads = new ArrayList<>(entityCount);
        boolean[] policyAdmitted = new boolean[entityCount];
        Instant now = Instant.now();
        for (int i = 0; i < entityCount; i++) {
            T entity = entities.get(i);
            ID id = metadata.idAccessor().apply(entity);
            verifyTenant(entity);
            invalidateNear(id);
            Map<String, Object> columns =
                    com.reactor.cachedb.core.model.DirectEntityColumnMap.viewOrColumns(entity, metadata, codec);
            queryIndexManager.validateCompositeValues(columns);
            byte[] rawPayload = codec.toWireBytes(entity);
            long estimatedBytes = (rawPayload == null ? 0L : rawPayload.length) + 128L;
            ids.add(id);
            columnsByEntity.add(columns);
            payloadBytes.add(estimatedBytes);
            rawPayloads.add(rawPayload);
            policyAdmitted[i] = effectivePolicy.shouldAdmit(columns, CacheAdmissionSource.WRITE);
        }
        int[] admitStatusArr = resolveBatchAdmissionDetailed(
                ids, columnsByEntity, payloadBytes, policyAdmitted, CacheAdmissionSource.WRITE);
        boolean[] admittedArr = new boolean[entityCount];
        for (int i = 0; i < entityCount; i++) {
            admittedArr[i] = admitStatusArr[i] != RedisPageCacheManager.TENANT_DENIED;
        }
        for (int i = 0; i < entityCount; i++) {
            ID id = ids.get(i);
            boolean cacheEntity = admittedArr[i];
            WriteOperation<T, ID> operation = new WriteOperation<>(
                    OperationType.UPSERT, metadata, id, columnsByEntity.get(i), "", 0L, now);
            List<byte[]> keys = List.of(
                    binaryKeyPrefixes.entityKey(id),
                    binaryKeyPrefixes.versionKey(id),
                    binaryKeyPrefixes.tombstoneKey(id),
                    streamKeyBytes,
                    binaryKeyPrefixes.compactionPayloadKey(id),
                    binaryKeyPrefixes.compactionPendingKey(id),
                    compactionStreamKeyBytes(id),
                    binaryKeyPrefixes.compactionStatsKey());
            requests.add(new RedisFunctionExecutor.BinaryUpsertRequest(
                    keys, rawPayloads.get(i), operation, effectivePolicy, cacheEntity));
            operations.add(operation);
        }
        boolean prefetchMeta = queryIndexManager.canPrefetchPriorMeta();
        ArrayList<String> metaKeys = prefetchMeta ? new ArrayList<>(entityCount) : null;
        if (prefetchMeta) {
            String ns = metadata.redisNamespace();
            for (int index = 0; index < entityCount; index++) {
                metaKeys.add(admittedArr[index] ? keyStrategy.indexMetaKey(ns, ids.get(index)) : null);
            }
        }
        FusedProjectionPlan<ID> fusedProj = prepareFusedProjections(entities, ids);
        RedisFunctionExecutor.HotSetFusion hotSetFusion = buildInLuaHotSetFusion(effectivePolicy, true);
        var batchResult = functionExecutor.upsertBatchBinaryWithMeta(
                requests, metaKeys, hotSetFusion, fusedProj == null ? null : fusedProj.metaKeys());
        List<Long> versions = batchResult.versions();
        Map<ID, T> indexedEntities = new LinkedHashMap<>();
        Map<ID, Map<String, Object>> indexedColumns = new LinkedHashMap<>();
        Map<ID, Long> indexedBytes = new LinkedHashMap<>();
        Map<ID, Map<String, Object>> tenantTouchCols = null;
        Map<ID, Long> tenantTouchBytes = null;
        Map<ID, Map<String, String>> priorMetas = batchResult.metaLoaded() ? new LinkedHashMap<>() : null;
        ArrayList<ID> rejectedToEvict = null;
        ArrayList<WriteReceipt<T, ID>> receipts = new ArrayList<>(entityCount);
        for (int index = 0; index < entityCount; index++) {
            ID id = ids.get(index);
            if (admittedArr[index]) {
                indexedEntities.put(id, entities.get(index));
                indexedColumns.put(id, columnsByEntity.get(index));
                indexedBytes.put(id, payloadBytes.get(index));
                if (admitStatusArr[index] == RedisPageCacheManager.TENANT_ADMITTED_NEEDS_TOUCH) {
                    if (tenantTouchCols == null) {
                        tenantTouchCols = new LinkedHashMap<>();
                        tenantTouchBytes = new LinkedHashMap<>();
                    }
                    tenantTouchCols.put(id, columnsByEntity.get(index));
                    tenantTouchBytes.put(id, payloadBytes.get(index));
                }
                if (priorMetas != null && index < batchResult.priorMetas().size()) {
                    priorMetas.put(id, batchResult.priorMetas().get(index));
                }
            } else if (effectivePolicy.hotPolicy().evictWhenRejected()) {
                if (rejectedToEvict == null) rejectedToEvict = new ArrayList<>();
                rejectedToEvict.add(id);
            }
            receipts.add(new WriteReceipt<>(
                    entities.get(index),
                    id,
                    metadata.redisNamespace(),
                    OperationType.UPSERT,
                    versions.get(index),
                    operations.get(index).createdAt()));
        }
        if (rejectedToEvict != null) {
            pageCacheManager.removeEntitiesBatch(rejectedToEvict);
        }
        boolean canFuseProj = fusedProj != null && (fusedProj.metaKeys().isEmpty() || batchResult.extraMetaLoaded());
        boolean projFused = false;
        if (!indexedEntities.isEmpty()) {
            boolean hotSetDoneInLua = batchResult.hotSetApplied();
            if (hotSetDoneInLua) {
                pageCacheManager.completeInLuaHotSet(indexedColumns.keySet(), batchResult.hotSetEvicted(), effectivePolicy);
            }
            if (priorMetas != null) {
                boolean canFuseHotSet = !hotSetDoneInLua && pageCacheManager.canFuseGlobalHotSet(effectivePolicy);
                RedisHotSetManager.PipelinedAccessHandle[] handleBox = canFuseHotSet
                        ? new RedisHotSetManager.PipelinedAccessHandle[1] : null;
                boolean hasTail = canFuseHotSet || canFuseProj;
                boolean tailRan = queryIndexManager.reindexBatchWithPriorMeta(
                        indexedEntities,
                        indexedColumns,
                        priorMetas,
                        hasTail ? pipe -> {
                            if (canFuseHotSet) {
                                handleBox[0] = pageCacheManager.appendFusedWriteAccessHandle(
                                        pipe, indexedColumns.keySet(), effectivePolicy);
                            }
                            if (canFuseProj) {
                                fusedProj.appendToPipeline(pipe, batchResult.extraPriorMetas());
                            }
                        } : null,
                        canFuseProj);
                boolean globalHotDone = hotSetDoneInLua
                        || (tailRan && canFuseHotSet
                                && pageCacheManager.completeFusedWriteAccess(handleBox[0], indexedColumns.keySet(), effectivePolicy));
                if (tailRan && canFuseProj) {
                    fusedProj.complete();
                    projFused = true;
                }
                if (!globalHotDone) {
                    pageCacheManager.recordEntityAccessBatch(indexedColumns, indexedBytes);
                } else if (tenantTouchCols != null) {
                    pageCacheManager.recordTenantAccessBatchOnly(tenantTouchCols, tenantTouchBytes);
                }
            } else {
                queryIndexManager.reindexBatchWithColumns(indexedEntities, indexedColumns);
                if (!hotSetDoneInLua) {
                    pageCacheManager.recordEntityAccessBatch(indexedColumns, indexedBytes);
                } else if (tenantTouchCols != null) {
                    pageCacheManager.recordTenantAccessBatchOnly(tenantTouchCols, tenantTouchBytes);
                }
            }
        }
        if (!projFused) {
            if (canFuseProj) {
                flushFusedProjections(fusedProj, batchResult.extraPriorMetas());
            } else {
                syncProjectionPayloadsBatch(entities, false);
            }
        }
        return List.copyOf(receipts);
    }

    private WriteReceipt<T, ID> saveInternalBinaryUnfenced(
            T entity,
            ID id,
            CachePolicy effectiveCachePolicy,
            long expectedVersion,
            WriteDependency dependency) {
        Map<String, Object> columns =
                com.reactor.cachedb.core.model.DirectEntityColumnMap.viewOrColumns(entity, metadata, codec);
        queryIndexManager.validateCompositeValues(columns);
        byte[] rawPayload = codec.toWireBytes(entity);
        long estimatedPayloadBytes = (rawPayload == null ? 0L : rawPayload.length) + 128L;
        int admitStatus = shouldCacheEntityDetailed(
                id, columns, CacheAdmissionSource.WRITE, effectiveCachePolicy, estimatedPayloadBytes);
        boolean cacheEntity = admitStatus != RedisPageCacheManager.TENANT_DENIED;
        Instant now = Instant.now();
        WriteOperation<T, ID> operation = new WriteOperation<>(
                OperationType.UPSERT, metadata, id, columns, "", 0L, now, dependency);
        List<byte[]> keys = List.of(
                binaryKeyPrefixes.entityKey(id),
                binaryKeyPrefixes.versionKey(id),
                binaryKeyPrefixes.tombstoneKey(id),
                streamKeyBytes,
                binaryKeyPrefixes.compactionPayloadKey(id),
                binaryKeyPrefixes.compactionPendingKey(id),
                compactionStreamKeyBytes(id),
                binaryKeyPrefixes.compactionStatsKey());
        String indexMetaKey = cacheEntity && queryIndexManager.canPrefetchPriorMeta()
                ? keyStrategy.indexMetaKey(metadata.redisNamespace(), id) : null;
        FusedProjectionPlan<ID> fusedProj = prepareFusedProjections(List.of(entity), List.of(id));
        RedisFunctionExecutor.HotSetFusion hotSetFusion = buildInLuaHotSetFusion(effectiveCachePolicy, cacheEntity);
        var upsertResult = functionExecutor.upsertBinaryWithMeta(
                keys, rawPayload, operation, effectiveCachePolicy, cacheEntity, expectedVersion, indexMetaKey,
                hotSetFusion, fusedProj == null ? null : fusedProj.metaKeys());
        long version = upsertResult.version();
        boolean canFuseProj = fusedProj != null && (fusedProj.metaKeys().isEmpty() || upsertResult.extraMetaLoaded());
        boolean projFused = false;
        if (cacheEntity) {
            boolean hotSetDoneInLua = upsertResult.hotSetApplied();
            if (hotSetDoneInLua) {
                pageCacheManager.completeInLuaHotSet(List.of(id), upsertResult.hotSetEvicted(), effectiveCachePolicy);
            }
            boolean needsTenantTouch = admitStatus == RedisPageCacheManager.TENANT_ADMITTED_NEEDS_TOUCH;
            if (upsertResult.metaLoaded()) {
                boolean canFuseHotSet = !hotSetDoneInLua && pageCacheManager.canFuseGlobalHotSet(effectiveCachePolicy);
                List<ID> singleId = List.of(id);
                Map<ID, Map<String, String>> priorMap = new java.util.HashMap<>(2);
                priorMap.put(id, upsertResult.priorMeta());
                RedisHotSetManager.PipelinedAccessHandle[] handleBox = canFuseHotSet
                        ? new RedisHotSetManager.PipelinedAccessHandle[1] : null;
                boolean hasTail = canFuseHotSet || canFuseProj;
                boolean tailRan = queryIndexManager.reindexBatchWithPriorMeta(
                        Map.of(id, entity),
                        Map.of(id, columns),
                        priorMap,
                        hasTail ? pipe -> {
                            if (canFuseHotSet) {
                                handleBox[0] = pageCacheManager.appendFusedWriteAccessHandle(pipe, singleId, effectiveCachePolicy);
                            }
                            if (canFuseProj) {
                                fusedProj.appendToPipeline(pipe, upsertResult.extraPriorMetas());
                            }
                        } : null,
                        canFuseProj);
                boolean globalHotDone = hotSetDoneInLua
                        || (tailRan && canFuseHotSet
                                && pageCacheManager.completeFusedWriteAccess(handleBox[0], singleId, effectiveCachePolicy));
                if (tailRan && canFuseProj) {
                    fusedProj.complete();
                    projFused = true;
                }
                if (!globalHotDone) {
                    pageCacheManager.recordEntityAccess(id, columns, estimatedPayloadBytes);
                } else if (needsTenantTouch) {
                    pageCacheManager.recordTenantAccessOnly(id, columns, estimatedPayloadBytes);
                }
            } else {
                queryIndexManager.reindexBatchWithColumns(Map.of(id, entity), Map.of(id, columns));
                if (!hotSetDoneInLua) {
                    pageCacheManager.recordEntityAccess(id, columns, estimatedPayloadBytes);
                } else if (needsTenantTouch) {
                    pageCacheManager.recordTenantAccessOnly(id, columns, estimatedPayloadBytes);
                }
            }
        } else if (effectiveCachePolicy.hotPolicy().evictWhenRejected()) {
            pageCacheManager.removeEntity(id);
        }
        if (!projFused) {
            if (canFuseProj) {
                flushFusedProjections(fusedProj, upsertResult.extraPriorMetas());
            } else {
                syncProjectionPayloads(entity, false);
            }
        }
        return new WriteReceipt<>(entity, id, metadata.redisNamespace(), OperationType.UPSERT, version, now);
    }

    private WriteReceipt<T, ID> saveInternal(
            T entity, long expectedVersion, WriteDependency dependency) {
        if (metadata.tenantPurgeEnabled() && !ownedProtectedMutation(metadata.extractTenantId(entity))) {
            com.reactor.cachedb.core.tenant.TenantAccess.verify(metadata, entity);
            return protectedMutation(metadata.extractTenantId(entity), () -> saveInternal(entity, expectedVersion, dependency));
        }
        RedisWriteCoalescer<T, ID> coalescer = this.writeCoalescer;
        if (coalescer != null
                && expectedVersion < 0L
                && dependency == null
                && !metadata.tenantPurgeEnabled()
                && !watching()
                && functionExecutor != null
                && functionExecutor.enabled()
                && !com.reactor.cachedb.core.api.CacheUnitOfWork.active()) {
            verifyTenant(entity);
            return coalescer.submit(entity, activeTenant());
        } else if (coalescer != null) {
            coalescer.recordBypass();
        }
        observationTier(Tier.REDIS);
        if (!queryIndexManager.hasCompositeSortIndexes()) return saveInternalUnfenced(entity, expectedVersion, dependency);
        return queryIndexManager.withCompositeMutation(() -> saveInternalUnfenced(entity, expectedVersion, dependency));
    }

    private WriteReceipt<T, ID> saveInternalUnfenced(
            T entity, long expectedVersion, WriteDependency dependency) {
        com.reactor.cachedb.core.api.CacheUnitOfWork.rejectImmediateReceipt();
        com.reactor.cachedb.core.crypto.EncryptedStorageChecks.requireBound(metadata, codec);
        verifyTenant(entity); prepareEntityTenantOwner(entity);
        WatchBefore watched = watchBefore(metadata.idAccessor().apply(entity));
        if (watched != null && expectedVersion < 0) expectedVersion = watched.version();
        invalidateNear(metadata.idAccessor().apply(entity));
        long startedAt = System.nanoTime();
        try {
            producerGuard.applyBackpressure();
            ID id = metadata.idAccessor().apply(entity);
            CachePolicy effectiveCachePolicy = effectiveCachePolicy();
            if (useBinaryWire()
                    && watched == null
                    && !metadata.tenantPurgeEnabled()
                    && functionExecutor != null
                    && functionExecutor.enabled()) {
                return saveInternalBinaryUnfenced(entity, id, effectiveCachePolicy, expectedVersion, dependency);
            }
            String redisKey = keyStrategy.entityKey(metadata.redisNamespace(), id);
            String versionKey = keyStrategy.versionKey(metadata.redisNamespace(), id);
            String tombstoneKey = keyStrategy.tombstoneKey(metadata.redisNamespace(), id);
            String compactionPayloadKey =
                    keyStrategy.compactionPayloadKey(metadata.redisNamespace(), id);
            String compactionPendingKey =
                    keyStrategy.compactionPendingKey(metadata.redisNamespace(), id);
            String compactionStatsKey = keyStrategy.compactionStatsKey(metadata.redisNamespace());
            String targetCompactionStreamKey =
                    keyStrategy.compactionStreamKey(
                            compactionStreamKey,
                            metadata.redisNamespace(),
                            id,
                            compactionShardCount);
            Map<String, Object> columns =
                    com.reactor.cachedb.core.model.DirectEntityColumnMap.viewOrColumns(entity, metadata, codec);
            queryIndexManager.validateCompositeValues(columns);
            boolean protectedMapping = com.reactor.cachedb.core.crypto.EncryptedStorageChecks.protectedEntity(metadata);
            String encoded;
            Map<String, Object> queuedColumns;
            if (protectedMapping) {
                var encodedWrite = codec.encodeWrite(entity);
                encoded = encodedWrite.wireText();
                queuedColumns = encodedWrite.queuedColumns();
            } else {
                encoded = codec.toRedisValue(entity);
                queuedColumns = columns;
            }
            long estimatedPayloadBytes = estimatePayloadBytes(encoded);
            int admitStatus =
                    shouldCacheEntityDetailed(
                            id,
                            columns,
                            CacheAdmissionSource.WRITE,
                            effectiveCachePolicy,
                            estimatedPayloadBytes);
            boolean cacheEntity = admitStatus != RedisPageCacheManager.TENANT_DENIED;
            if (protectedMapping)
                com.reactor.cachedb.core.crypto.EncryptedStorageChecks.preparedBytes(0, encoded, queuedColumns);
            WriteOperation<T, ID> operation =
                    new WriteOperation<>(
                            OperationType.UPSERT,
                            metadata,
                            id,
                            queuedColumns,
                            encoded,
                            0L,
                            Instant.now(),
                            dependency);

            long version;
            boolean projFused = false;

            if (functionExecutor != null && functionExecutor.enabled()) {
                String indexMetaKey = cacheEntity && queryIndexManager.canPrefetchPriorMeta()
                        ? keyStrategy.indexMetaKey(metadata.redisNamespace(), id) : null;
                FusedProjectionPlan<ID> fusedProj = prepareFusedProjections(List.of(entity), List.of(id));
                RedisFunctionExecutor.HotSetFusion hotSetFusion = buildInLuaHotSetFusion(effectiveCachePolicy, cacheEntity);
                var upsertResult =
                        functionExecutor.upsertWithMeta(
                                redisKey,
                                versionKey,
                                tombstoneKey,
                                streamKey,
                                compactionPayloadKey,
                                compactionPendingKey,
                                targetCompactionStreamKey,
                                compactionStatsKey,
                                operation,
                                effectiveCachePolicy,
                                cacheEntity,
                                expectedVersion,
                                indexMetaKey,
                                hotSetFusion,
                                fusedProj == null ? null : fusedProj.metaKeys());
                version = upsertResult.version();
                boolean canFuseProj = fusedProj != null && (fusedProj.metaKeys().isEmpty() || upsertResult.extraMetaLoaded());
                if (cacheEntity) {
                    boolean hotSetDoneInLua = upsertResult.hotSetApplied();
                    if (hotSetDoneInLua) {
                        pageCacheManager.completeInLuaHotSet(List.of(id), upsertResult.hotSetEvicted(), effectiveCachePolicy);
                    }
                    boolean needsTenantTouch = admitStatus == RedisPageCacheManager.TENANT_ADMITTED_NEEDS_TOUCH;
                    if (upsertResult.metaLoaded()) {
                        boolean canFuseHotSet = !hotSetDoneInLua && pageCacheManager.canFuseGlobalHotSet(effectiveCachePolicy);
                        List<ID> singleId = List.of(id);
                        Map<ID, Map<String, String>> priorMap = new java.util.HashMap<>(2);
                        priorMap.put(id, upsertResult.priorMeta());
                        RedisHotSetManager.PipelinedAccessHandle[] handleBox = canFuseHotSet
                                ? new RedisHotSetManager.PipelinedAccessHandle[1] : null;
                        boolean hasTail = canFuseHotSet || canFuseProj;
                        boolean tailRan = queryIndexManager.reindexBatchWithPriorMeta(
                                Map.of(id, entity),
                                Map.of(id, columns),
                                priorMap,
                                hasTail ? pipe -> {
                                    if (canFuseHotSet) {
                                        handleBox[0] = pageCacheManager.appendFusedWriteAccessHandle(
                                                pipe, singleId, effectiveCachePolicy);
                                    }
                                    if (canFuseProj) {
                                        fusedProj.appendToPipeline(pipe, upsertResult.extraPriorMetas());
                                    }
                                } : null,
                                canFuseProj);
                        boolean globalHotDone = hotSetDoneInLua
                                || (tailRan && canFuseHotSet
                                        && pageCacheManager.completeFusedWriteAccess(handleBox[0], singleId, effectiveCachePolicy));
                        if (tailRan && canFuseProj) {
                            fusedProj.complete();
                            projFused = true;
                        }
                        if (!globalHotDone) {
                            pageCacheManager.recordEntityAccess(id, columns, estimatedPayloadBytes);
                        } else if (needsTenantTouch) {
                            pageCacheManager.recordTenantAccessOnly(id, columns, estimatedPayloadBytes);
                        }
                    } else {
                        queryIndexManager.reindexBatchWithColumns(Map.of(id, entity), Map.of(id, columns));
                        if (!hotSetDoneInLua) {
                            pageCacheManager.recordEntityAccess(id, columns, estimatedPayloadBytes);
                        } else if (needsTenantTouch) {
                            pageCacheManager.recordTenantAccessOnly(id, columns, estimatedPayloadBytes);
                        }
                    }
                } else if (effectiveCachePolicy.hotPolicy().evictWhenRejected()) {
                    pageCacheManager.removeEntity(id);
                }
                if (!projFused && canFuseProj) {
                    flushFusedProjections(fusedProj, upsertResult.extraPriorMetas());
                    projFused = true;
                }
            } else {
                if (expectedVersion >= 0) {
                    throw new UnsupportedOperationException(
                            "Atomic optimistic writes require Redis Functions for "
                                    + metadata.entityName()
                                    + ". Enable the CacheDB Redis function executor instead of"
                                    + " using the legacy fallback.");
                }
                version = jedis.commands().incr(versionKey);
                jedis.commands().del(tombstoneKey);
                Map<String, Object> persistedColumns =
                        enrichColumnsForPersistence(operation.columns(), version, false);
                if (cacheEntity) {
                    pageCacheManager.cacheEntity(entity, encoded, CacheAdmissionSource.WRITE);
                } else if (effectiveCachePolicy.hotPolicy().evictWhenRejected()) {
                    pageCacheManager.removeEntity(id);
                }
                writeBehindQueue.enqueue(
                        new WriteOperation<>(
                                operation.type(),
                                metadata,
                                id,
                                persistedColumns,
                                encoded,
                                version,
                                operation.createdAt(),
                                dependency));
            }
            if (!projFused) {
                syncProjectionPayloads(entity, false);
            }
            if (watched != null) notifyWatchers(id, watched.payload(), encoded);
            return new WriteReceipt<>(
                    entity,
                    id,
                    metadata.redisNamespace(),
                    OperationType.UPSERT,
                    version,
                    operation.createdAt());
        } finally {
            if (metadata.tenantPurgeEnabled()) invalidateNear(metadata.idAccessor().apply(entity));
            recordRedisWrite(startedAt);
        }
    }

    public T hydrate(T entity, long version) {
        return hydrateInternal(entity, version, true, true, true, CacheAdmissionSource.WRITE);
    }

    public T hydrateWarm(T entity, long version) {
        return hydrateInternal(entity, version, false, false, false, CacheAdmissionSource.WARM);
    }

    @Override
    public T hydrateExternalUpsert(T entity, long version) {
        if (entity == null) {
            throw new IllegalArgumentException("entity must not be null");
        }
        requirePositiveHydrationVersion(version);
        producerGuard.applyBackpressure();
        return hydrateInternal(entity, version, true, true, true, CacheAdmissionSource.READ);
    }

    public void hydrateWarmBatch(List<T> entities, List<Long> versions) {
        hydrateWarmBatch(entities, versions, false, false);
    }

    public void hydrateWarmBatch(
            List<T> entities, List<Long> versions, boolean forceImmediateProjectionRefresh) {
        hydrateWarmBatch(entities, versions, forceImmediateProjectionRefresh, false);
    }

    public void hydrateWarmBatch(
            List<T> entities,
            List<Long> versions,
            boolean forceImmediateProjectionRefresh,
            boolean reindexQueryIndexes) {
        hydrateWarmBatchInternal(
                entities, versions, forceImmediateProjectionRefresh, reindexQueryIndexes);
    }

    /** Returns only rows accepted by the entity hot policy and Redis version fence. */
    public List<T> hydrateWarmBatchAccepted(
            List<T> entities,
            List<Long> versions,
            boolean forceImmediateProjectionRefresh,
            boolean reindexQueryIndexes) {
        return hydrateWarmBatchInternal(
                entities, versions, forceImmediateProjectionRefresh, reindexQueryIndexes);
    }

    /**
     * Incrementally removes cached rows that no longer satisfy the current hot policy. This is
     * cache-only maintenance: it never creates a tombstone or write-behind command.
     */
    public RedisHotSetReconciliationResult reconcileHotSet(
            String cursor, int maxRows, int scanCount) {
        requireTenantMaintenanceScope();
        if (maxRows <= 0) {
            throw new IllegalArgumentException("maxRows must be greater than zero");
        }
        if (scanCount <= 0) {
            throw new IllegalArgumentException("scanCount must be greater than zero");
        }

        String nextCursor = normalizeScanCursor(cursor);
        int inspectedRows = 0;
        int evictedRows = 0;
        int missingRows = 0;
        int invalidRows = 0;
        CachePolicy effectivePolicy = effectiveCachePolicy();
        String hotSetKey = keyStrategy.hotSetKey(metadata.redisNamespace());

        do {
            int remaining = Math.max(1, maxRows - inspectedRows);
            ScanParams params = new ScanParams().count(Math.min(scanCount, remaining));
            ScanResult<Tuple> batch =
                    backgroundJedis.commands().zscan(hotSetKey, nextCursor, params);
            nextCursor = normalizeScanCursor(batch.getCursor());
            List<Tuple> tuples = batch.getResult();
            if (tuples.isEmpty()) {
                continue;
            }
            int batchSize = tuples.size();
            String[] batchKeys = new String[batchSize];
            for (int i = 0; i < batchSize; i++) {
                batchKeys[i] = fastEntityKey(tuples.get(i).getElement());
            }
            List<String> payloads = backgroundJedis.mget(batchKeys);
            ArrayList<ID> batchEvictIds = null;
            for (int i = 0; i < batchSize; i++) {
                String rawId = tuples.get(i).getElement();
                inspectedRows++;
                String encoded = payloads != null && i < payloads.size() ? payloads.get(i) : null;
                if (encoded == null) {
                    if (batchEvictIds == null) batchEvictIds = new ArrayList<>();
                    @SuppressWarnings("unchecked")
                    ID castedId = (ID) rawId;
                    batchEvictIds.add(castedId);
                    evictedRows++;
                    missingRows++;
                    continue;
                }

                T entity;
                try {
                    entity = codec.fromRedisValue(encoded);
                } catch (RuntimeException invalidPayload) {
                    if (batchEvictIds == null) batchEvictIds = new ArrayList<>();
                    @SuppressWarnings("unchecked")
                    ID castedId = (ID) rawId;
                    batchEvictIds.add(castedId);
                    evictedRows++;
                    invalidRows++;
                    continue;
                }
                if (effectivePolicy
                        .hotPolicy()
                        .shouldAdmit(entity, codec, CacheAdmissionSource.SERVE)) {
                    continue;
                }
                if (batchEvictIds == null) batchEvictIds = new ArrayList<>();
                batchEvictIds.add(metadata.idAccessor().apply(entity));
                evictedRows++;
            }
            if (batchEvictIds != null && !batchEvictIds.isEmpty()) {
                for (int i = 0; i < batchEvictIds.size(); i++) {
                    invalidateNear(batchEvictIds.get(i));
                }
                pageCacheManager.removeEntitiesBatch(batchEvictIds);
                if (entityRegistry != null && !entityRegistry.projections(metadata.entityName()).isEmpty()) {
                    deleteProjectionPayloadsBatch(batchEvictIds, false);
                }
            }
        } while (!"0".equals(nextCursor) && inspectedRows < maxRows);

        if (performanceCollector != null && evictedRows > 0) {
            performanceCollector.recordCacheEviction(
                    "policy-reconciliation:" + metadata.entityName(), evictedRows);
        }
        return new RedisHotSetReconciliationResult(
                nextCursor,
                inspectedRows,
                evictedRows,
                missingRows,
                invalidRows,
                "0".equals(nextCursor));
    }

    private List<T> hydrateWarmBatchInternal(
            List<T> entities,
            List<Long> versions,
            boolean forceImmediateProjectionRefresh,
            boolean reindexQueryIndexes) {
        if (!queryIndexManager.hasCompositeSortIndexes()) return hydrateWarmBatchInternalUnfenced(entities, versions, forceImmediateProjectionRefresh, reindexQueryIndexes);
        return queryIndexManager.withCompositeMutation(() -> hydrateWarmBatchInternalUnfenced(entities, versions, forceImmediateProjectionRefresh, reindexQueryIndexes));
    }

    private List<T> hydrateWarmBatchInternalUnfenced(
            List<T> entities,
            List<Long> versions,
            boolean forceImmediateProjectionRefresh,
            boolean reindexQueryIndexes) {
        if (queryIndexManager.hasCompositeSortIndexes()) reindexQueryIndexes = true;
        if (entities == null || entities.isEmpty()) {
            return List.of();
        }
        if (versions == null || versions.size() != entities.size()) {
            throw new IllegalArgumentException(
                    "versions must be present and aligned with entities for hydrateWarmBatch");
        }
        entities.forEach(this::verifyTenant);
        long startedAt = System.nanoTime();
        try {
            CachePolicy effectiveCachePolicy = effectiveCachePolicy();
            int total = entities.size();
            ArrayList<ID> allIds = new ArrayList<>(total);
            ArrayList<Map<String, Object>> allColumns = new ArrayList<>(total);
            ArrayList<String> allPayloads = new ArrayList<>(total);
            ArrayList<Long> allPayloadBytes = new ArrayList<>(total);
            boolean[] policyAdmitted = new boolean[total];
            for (int index = 0; index < total; index++) {
                Long requestedVersion = versions.get(index);
                if (requestedVersion == null) {
                    throw new IllegalArgumentException(
                            "Hydration version must not be null at index " + index);
                }
                requirePositiveHydrationVersion(requestedVersion);
                T entity = entities.get(index);
                ID id = metadata.idAccessor().apply(entity);
                Map<String, Object> columns =
                        com.reactor.cachedb.core.model.DirectEntityColumnMap.viewOrColumns(entity, metadata, codec);
                queryIndexManager.validateCompositeValues(columns);
                String encoded = codec.toRedisValue(entity);
                long estimatedPayloadBytes = estimatePayloadBytes(encoded);
                allIds.add(id);
                allColumns.add(columns);
                allPayloads.add(encoded);
                allPayloadBytes.add(estimatedPayloadBytes);
                policyAdmitted[index] = effectiveCachePolicy.shouldAdmit(columns, CacheAdmissionSource.WARM);
            }
            boolean[] admittedFlags = resolveBatchAdmission(
                    allIds, allColumns, allPayloadBytes, policyAdmitted, CacheAdmissionSource.WARM);
            ArrayList<T> admittedEntities = new ArrayList<>(total);
            ArrayList<ID> admittedIds = new ArrayList<>(total);
            ArrayList<Long> admittedVersions = new ArrayList<>(total);
            ArrayList<Map<String, Object>> admittedColumns = new ArrayList<>(total);
            ArrayList<String> admittedPayloads = new ArrayList<>(total);
            ArrayList<Long> admittedPayloadBytes = new ArrayList<>(total);
            ArrayList<ID> rejectedIds = new ArrayList<>();
            long protectedPreparedBytes = 0;
            boolean protectedEnt = com.reactor.cachedb.core.crypto.EncryptedStorageChecks.protectedEntity(metadata);
            for (int index = 0; index < total; index++) {
                if (admittedFlags[index]) {
                    String encoded = allPayloads.get(index);
                    if (protectedEnt)
                        protectedPreparedBytes = com.reactor.cachedb.core.crypto.EncryptedStorageChecks.preparedBytes(protectedPreparedBytes, encoded, Map.of());
                    admittedEntities.add(entities.get(index));
                    admittedIds.add(allIds.get(index));
                    admittedVersions.add(versions.get(index));
                    admittedColumns.add(allColumns.get(index));
                    admittedPayloads.add(encoded);
                    admittedPayloadBytes.add(allPayloadBytes.get(index));
                } else {
                    rejectedIds.add(allIds.get(index));
                }
            }

            ArrayList<RedisVersionedHydrator.Upsert> hydrationOperations =
                    new ArrayList<>(admittedEntities.size());
            for (int index = 0; index < admittedEntities.size(); index++) {
                ID id = admittedIds.get(index);
                hydrationOperations.add(
                        new RedisVersionedHydrator.Upsert(
                                keyStrategy.entityKey(metadata.redisNamespace(), id),
                                keyStrategy.versionKey(metadata.redisNamespace(), id),
                                keyStrategy.tombstoneKey(metadata.redisNamespace(), id),
                                keyStrategy.durabilityKey(metadata.redisNamespace(), id),
                                admittedPayloads.get(index),
                                admittedVersions.get(index),
                                effectiveCachePolicy.entityTtlSeconds()));
            }
            List<Boolean> hydrationResults = versionedHydrator.upsertBatchWithDurability(hydrationOperations);
            ArrayList<T> hydratedEntities = new ArrayList<>(admittedEntities.size());
            ArrayList<ID> hydratedIds = new ArrayList<>(admittedIds.size());
            ArrayList<Long> hydratedVersions = new ArrayList<>(admittedVersions.size());
            ArrayList<Map<String, Object>> hydratedColumns =
                    new ArrayList<>(admittedColumns.size());
            ArrayList<Long> hydratedPayloadBytes = new ArrayList<>(admittedPayloadBytes.size());
            for (int index = 0; index < hydrationResults.size(); index++) {
                if (hydrationResults.get(index)) {
                    hydratedEntities.add(admittedEntities.get(index));
                    hydratedIds.add(admittedIds.get(index));
                    hydratedVersions.add(admittedVersions.get(index));
                    hydratedColumns.add(admittedColumns.get(index));
                    hydratedPayloadBytes.add(admittedPayloadBytes.get(index));
                }
            }
            if (effectiveCachePolicy.hotPolicy().evictWhenRejected() && !rejectedIds.isEmpty()) {
                pageCacheManager.removeEntitiesBatch(rejectedIds);
            }
            if (!hydratedIds.isEmpty()) {
                LinkedHashMap<ID, T> hydratedById = LinkedHashMap.newLinkedHashMap(hydratedIds.size());
                LinkedHashMap<ID, Map<String, Object>> hydratedColumnsById =
                        LinkedHashMap.newLinkedHashMap(hydratedIds.size());
                LinkedHashMap<ID, Long> hydratedBytesById = LinkedHashMap.newLinkedHashMap(hydratedIds.size());
                for (int index = 0; index < hydratedIds.size(); index++) {
                    ID hid = hydratedIds.get(index);
                    hydratedById.put(hid, hydratedEntities.get(index));
                    hydratedColumnsById.put(hid, hydratedColumns.get(index));
                    hydratedBytesById.put(hid, hydratedPayloadBytes.get(index));
                }
                if (reindexQueryIndexes) {
                    queryIndexManager.reindexBatchWithColumns(hydratedById, hydratedColumnsById);
                }
                pageCacheManager.recordEntityAccessBatch(hydratedColumnsById, hydratedBytesById);
            }
            if (forceImmediateProjectionRefresh) {
                syncProjectionPayloadsBatch(hydratedEntities, true);
            } else {
                enqueueProjectionRefreshBatch(hydratedEntities, hydratedIds);
            }
            return List.copyOf(hydratedEntities);
        } finally {
            recordRedisWrite(startedAt);
        }
    }

    @Override
    public Optional<VersionedEntity<T>> findVersionedById(ID id) {
        if (observationEnabled && !CacheObservationContext.isOwnedBy(observationOwner))
            return CacheObservations.call(observationRecorder, CacheOperation.FIND_VERSIONED_BY_ID, metadata.entityName(),
                    observationOwner, () -> findVersionedById(id));
        if (metadata.tenantPurgeEnabled()) return protectedPointReads().findVersionedById(activeTenant(), id, requiredVersion(id));
        activeTenant();
        long startedAt = System.nanoTime();
        try {
            String entityKey = keyStrategy.entityKey(metadata.redisNamespace(), id);
            String tombstoneKey = keyStrategy.tombstoneKey(metadata.redisNamespace(), id);
            String versionKey = keyStrategy.versionKey(metadata.redisNamespace(), id);
            observationTier(Tier.REDIS);
            List<String> values = jedis.mget(entityKey, tombstoneKey, versionKey);
            if (values.get(1) != null) observationOutcome(Outcome.TOMBSTONE);
            if (values.get(0) == null || values.get(1) != null) {
                return Optional.empty();
            }
            long version = parsePositiveVersion(values.get(2));
            if (version <= 0) {
                throw new IllegalStateException(
                        "Cached entity "
                                + metadata.entityName()
                                + " id="
                                + id
                                + " has no positive Redis version");
            }
            T entity = codec.fromRedisValue(values.get(0));
            verifyTenant(entity);
            if (!pageCacheManager.shouldServeCachedEntity(entity)) {
                if (effectiveCachePolicy().hotPolicy().evictWhenRejected()) {
                    pageCacheManager.removeEntity(id);
                }
                return Optional.empty();
            }
            pageCacheManager.recordEntityAccess(id);
            applyFetchPlan(List.of(entity));
            return Optional.of(new VersionedEntity<>(entity, version));
        } finally {
            recordRedisRead(startedAt);
        }
    }

    public void hydrateProjectionWarmBatch(List<T> entities) {
        requireTenantMaintenanceScope();
        if (entities == null || entities.isEmpty()) {
            return;
        }
        long startedAt = System.nanoTime();
        try {
            warmProjectionPayloadsBatch(entities);
        } finally {
            recordRedisWrite(startedAt);
        }
    }

    /**
     * Warms exactly one registered projection and returns the number of source rows that were
     * processed. A missing projection is a configuration error; silently warming a different
     * surface would make route-coverage evidence untrustworthy.
     */
    public int hydrateProjectionWarmBatchAccepted(List<T> entities, String projectionName) {
        requireTenantMaintenanceScope();
        if (entities == null || entities.isEmpty()) {
            return 0;
        }
        if (projectionName == null || projectionName.isBlank()) {
            throw new IllegalArgumentException("projectionName must not be blank");
        }
        if (entityRegistry == null) {
            throw new IllegalStateException("Projection warm requires an EntityRegistry");
        }
        EntityProjectionBinding<?, ?, ?> selected =
                entityRegistry.projections(metadata.entityName()).stream()
                        .filter(
                                binding ->
                                        binding.projection().name().equals(projectionName.trim()))
                        .findFirst()
                        .orElseThrow(
                                () ->
                                        new IllegalStateException(
                                                "No registered CacheDB projection named "
                                                        + projectionName
                                                        + " for entity "
                                                        + metadata.entityName()));
        long startedAt = System.nanoTime();
        try {
            warmProjectionPayloadBatch(selected, entities);
            return entities.size();
        } finally {
            recordRedisWrite(startedAt);
        }
    }

    private void warmProjectionPayloadsBatch(List<T> entities) {
        if (entities == null || entities.isEmpty() || entityRegistry == null) {
            return;
        }
        Collection<com.reactor.cachedb.core.projection.EntityProjectionBinding<?, ?, ?>> bindings =
                entityRegistry.projections(metadata.entityName());
        if (bindings.isEmpty()) {
            return;
        }
        for (com.reactor.cachedb.core.projection.EntityProjectionBinding<?, ?, ?> rawBinding :
                bindings) {
            warmProjectionPayloadBatch(rawBinding, entities);
        }
    }

    @SuppressWarnings("unchecked")
    private <P> void warmProjectionPayloadBatch(
            com.reactor.cachedb.core.projection.EntityProjectionBinding<?, ?, ?> rawBinding,
            List<T> entities) {
        EntityProjectionBinding<T, P, ID> binding = (EntityProjectionBinding<T, P, ID>) rawBinding;
        ProjectionSupport<T, ID, P> support = projectionSupport(binding);
        ArrayList<P> projections = new ArrayList<>(entities.size());
        ArrayList<ID> deleteIds = new ArrayList<>();
        for (T entity : entities) {
            ID id = metadata.idAccessor().apply(entity);
            P projection = binding.projection().projector().apply(entity);
            if (projection == null) {
                deleteIds.add(id);
            } else {
                projections.add(projection);
            }
        }
        if (!projections.isEmpty()) {
            safeProjectionWarmUpsertBatch(support.refreshRuntime(), projections);
        }
        if (!deleteIds.isEmpty()) {
            applyProjectionDeleteBatch(support, deleteIds, true);
        }
    }

    private T hydrateInternal(
            T entity,
            long version,
            boolean forceImmediateProjectionRefresh,
            boolean reindexQueryIndexes,
            boolean recordPageAccess,
            CacheAdmissionSource source) {
        com.reactor.cachedb.core.crypto.EncryptedStorageChecks.requireBound(metadata, codec);
        if (!queryIndexManager.hasCompositeSortIndexes()) return hydrateInternalUnfenced(entity, version, forceImmediateProjectionRefresh, reindexQueryIndexes, recordPageAccess, source);
        return queryIndexManager.withCompositeMutation(() -> hydrateInternalUnfenced(entity, version, forceImmediateProjectionRefresh, reindexQueryIndexes, recordPageAccess, source));
    }

    private T hydrateInternalUnfenced(
            T entity,
            long version,
            boolean forceImmediateProjectionRefresh,
            boolean reindexQueryIndexes,
            boolean recordPageAccess,
            CacheAdmissionSource source) {
        if (queryIndexManager.hasCompositeSortIndexes()) reindexQueryIndexes = true;
        verifyTenant(entity);
        requirePositiveHydrationVersion(version);
        long startedAt = System.nanoTime();
        try {
            ID id = metadata.idAccessor().apply(entity);
            String redisKey = keyStrategy.entityKey(metadata.redisNamespace(), id);
            String versionKey = keyStrategy.versionKey(metadata.redisNamespace(), id);
            String tombstoneKey = keyStrategy.tombstoneKey(metadata.redisNamespace(), id);
            String encoded = codec.toRedisValue(entity);
            if (com.reactor.cachedb.core.crypto.EncryptedStorageChecks.protectedEntity(metadata))
                com.reactor.cachedb.core.crypto.EncryptedStorageChecks.preparedBytes(0, encoded, Map.of());
            CachePolicy effectiveCachePolicy = effectiveCachePolicy();
            Map<String, Object> columns =
                    com.reactor.cachedb.core.model.DirectEntityColumnMap.viewOrColumns(entity, metadata, codec);
            queryIndexManager.validateCompositeValues(columns);
            long estimatedPayloadBytes = estimatePayloadBytes(encoded);
            boolean cacheEntity =
                    shouldCacheEntity(
                            id, columns, source, effectiveCachePolicy, estimatedPayloadBytes);
            if (!cacheEntity) {
                if (effectiveCachePolicy.hotPolicy().evictWhenRejected()) {
                    pageCacheManager.removeEntity(id);
                }
                syncProjectionPayloads(entity, forceImmediateProjectionRefresh);
                return entity;
            }
            boolean hydrated =
                    versionedHydrator.upsertSingleWithDurability(
                            redisKey,
                            versionKey,
                            tombstoneKey,
                            keyStrategy.durabilityKey(metadata.redisNamespace(), id),
                            encoded,
                            version,
                            effectiveCachePolicy.entityTtlSeconds());
            if (!hydrated) {
                return entity;
            }
            if (reindexQueryIndexes) {
                queryIndexManager.reindex(entity);
            }
            if (recordPageAccess || source == CacheAdmissionSource.WARM) {
                pageCacheManager.recordEntityAccess(id, columns, estimatedPayloadBytes);
            }
            syncProjectionPayloads(entity, forceImmediateProjectionRefresh);
            return entity;
        } finally {
            recordRedisWrite(startedAt);
        }
    }

    @Override
    public void deleteById(ID id) {
        if (observationEnabled && !CacheObservationContext.isOwnedBy(observationOwner)) {
            observeWrite(CacheOperation.DELETE, () -> { deleteById(id); return null; });
            return;
        }
        if (com.reactor.cachedb.core.api.CacheUnitOfWork.active()) {
            var work = com.reactor.cachedb.core.api.CacheUnitOfWork.current();
            work.requireOwner(entityRegistry); work.delete(metadata.entityType(), id); return;
        }
        deleteWithReceipt(id);
    }

    @Override
    public List<WriteReceipt<T, ID>> bulkDelete(Collection<ID> requested) {
        if (observationEnabled && !CacheObservationContext.isOwnedBy(observationOwner))
            return observeWrite(CacheOperation.DELETE, () -> bulkDelete(requested));
        com.reactor.cachedb.core.api.CacheUnitOfWork.rejectImmediateReceipt();
        if (metadata.tenantPurgeEnabled() && !ownedProtectedMutation(activeTenant()))
            return protectedMutation(activeTenant(), () -> bulkDelete(requested));
        RedisEncryptedBulkDeleteChecks.requireScope(metadata);
        if (pointReads == null || functionExecutor == null || !functionExecutor.supportsBulkDelete())
            throw new com.reactor.cachedb.core.api.RepositoryCapabilityUnavailableException(
                    com.reactor.cachedb.core.api.RepositoryCapability.BULK_DELETE, getClass());
        if (!pointReads.acquireBulkDelete())
            throw new java.util.concurrent.RejectedExecutionException("Bulk delete runtime admission is full");
        long startedAt = System.nanoTime();
        try {
            observationTier(Tier.REDIS);
            var ids = RedisBulkDeleteExecutor.copyIds(requested);
            if (ids.isEmpty()) return List.of();
            String tenant = activeTenant();
            com.reactor.cachedb.core.crypto.EncryptedStorageChecks.requireBound(metadata, codec);
            long deadline = pointReads.bulkDeleteDeadline();
            RedisEncryptedBulkDeleteChecks.requireMapping(metadata, codec, entityRegistry);
            RedisEncryptedBulkDeleteChecks.probeIds(metadata, codec, ids, tenant, deadline);
            // No source bootstrap: tenant owner markers are mandatory, including protected/cold IDs.
            RedisBulkDeleteExecutor.requireOwners(jedis, keyStrategy, metadata, ids, tenant, deadline);
            for (ID id : ids) jedis.requireSameSlot(bulkDeleteKeys(id));
            if (entityRegistry != null) {
                var bindings = entityRegistry.projections(metadata.entityName());
                if (bindings.size() > 32) throw new IllegalArgumentException("Bulk delete supports at most 32 projection bindings");

            }
            return queryIndexManager.withCompositeMutation(() -> bulkDeletePrepared(ids, tenant, deadline));
        } finally {
            pointReads.releaseBulkDelete();
            recordRedisWrite(startedAt);
        }
    }

    private List<String> bulkDeleteKeys(ID id) {
        return List.of(keyStrategy.entityKey(metadata.redisNamespace(), id),
                keyStrategy.versionKey(metadata.redisNamespace(), id),
                keyStrategy.tombstoneKey(metadata.redisNamespace(), id), streamKey,
                keyStrategy.compactionPayloadKey(metadata.redisNamespace(), id),
                keyStrategy.compactionPendingKey(metadata.redisNamespace(), id),
                keyStrategy.compactionStreamKey(compactionStreamKey, metadata.redisNamespace(), id, compactionShardCount),
                keyStrategy.compactionStatsKey(metadata.redisNamespace()));
    }

    private List<WriteReceipt<T, ID>> bulkDeletePrepared(List<ID> ids, String tenant, long deadline) {
        var accepted = new ArrayList<WriteReceipt<T, ID>>();
        for (int start = 0; start < ids.size(); start += RedisBulkDeleteExecutor.CHUNK) {
            var batch = ids.subList(start, Math.min(ids.size(), start + RedisBulkDeleteExecutor.CHUNK));
            final List<RedisBulkDeleteExecutor.State> snapshots;
            final List<RedisFunctionExecutor.DeleteRequest> requests;
            final RedisFunctionExecutor.PreparedDeleteBatch prepared;
            try {
                RedisBulkDeleteExecutor.checkDeadline(deadline);
                boolean watched = watching();
                snapshots = RedisBulkDeleteExecutor.states(jedis, keyStrategy, metadata, batch, watched, deadline);
                requests = new ArrayList<>(batch.size());
                long commandBytes = 0; int commandCount = 0;
                for (int i = 0; i < batch.size(); i++) {
                    ID id = batch.get(i); var snapshot = snapshots.get(i);
                    if (metadata.tenantFieldName() != null && !java.util.Objects.equals(tenant, snapshot.owner()))
                        throw new com.reactor.cachedb.core.exception.CacheTenantAccessDeniedException(metadata.entityName());
                    RedisEncryptedBulkDeleteChecks.validateSnapshot(metadata, codec, keyStrategy, id, tenant, snapshot, watched);
                    var indexCommands = queryIndexManager.bulkDeleteCommands(id, snapshot.meta());
                    RedisEncryptedBulkDeleteChecks.validateIndexCommands(metadata, keyStrategy, indexCommands);
                    var maintenance = RedisBulkDeleteExecutor.maintenance(keyStrategy, metadata, id, snapshot, indexCommands);
                    for (var command : maintenance) {
                        if (++commandCount > RedisDeleteCommandBuffer.MAX_COMMANDS)
                            throw new IllegalArgumentException("Delete maintenance exceeds 8192 commands");
                        for (String argument : command) commandBytes += com.reactor.cachedb.core.codec.Utf8Length.of(argument);
                        if (commandBytes > RedisBulkDeleteExecutor.BYTES)
                            throw new IllegalArgumentException("Delete maintenance exceeds 16 MiB");
                    }
                    var operation = new WriteOperation<T, ID>(OperationType.DELETE, metadata, id,
                            Map.of(metadata.idColumn(), id), "", 0L, Instant.now());
                    requests.add(new RedisFunctionExecutor.DeleteRequest(bulkDeleteKeys(id), operation,
                            effectiveCachePolicy(), snapshot.version(),
                            keyStrategy.tenantHotOwnerKey(metadata.redisNamespace(), id), snapshot.hotOwner(), maintenance));
                }
                prepared = functionExecutor.prepareDeleteBatch(requests);
                producerGuard.applyBackpressure();
                RedisBulkDeleteExecutor.checkDeadline(deadline);
            } catch (RuntimeException failure) {
                if (accepted.isEmpty()) throw failure;
                throw bulkDeleteFailure(com.reactor.cachedb.core.api.BulkDeleteFailureException.Phase.PREFLIGHT,
                        accepted, List.of(), List.of(), List.of(), ids.size() - start);
            }
            for (ID id : batch) invalidateNear(id);
            final List<List<String>> replies;
            try { replies = functionExecutor.deleteBatch(prepared); }
            catch (RuntimeException uncertain) {
                // No blind retry: any subset may already be durable in Redis.
                throw bulkDeleteFailure(com.reactor.cachedb.core.api.BulkDeleteFailureException.Phase.MUTATION,
                        accepted, List.of(), batch, List.of(), ids.size() - start - batch.size());
            }
            var changed = new ArrayList<ID>(); var acceptedVersions = new LinkedHashMap<ID,Long>(); var rejected = new ArrayList<ID>();
            var uncertain = new ArrayList<ID>(); var cleanup = new ArrayList<ID>(); int notAttempted = ids.size() - start - batch.size();
            for (int i = 0; i < replies.size(); i++) {
                var reply = replies.get(i); ID id = batch.get(i);
                if ("A".equals(reply.get(0))) {
                    long version;
                    try { version = Long.parseLong(reply.get(1)); }
                    catch (NumberFormatException malformed) { uncertain.add(id); continue; }
                    if (version <= 0) { uncertain.add(id); continue; }
                    accepted.add(new WriteReceipt<>(null, id, metadata.redisNamespace(), OperationType.DELETE,
                            version, requests.get(i).operation().createdAt()));
                    changed.add(id); acceptedVersions.put(id, version);
                    if (!"C".equals(reply.get(2))) cleanup.add(id);
                } else if ("R".equals(reply.get(0))) rejected.add(id);
                else if ("N".equals(reply.get(0))) notAttempted++;
                else uncertain.add(id);
            }
            try {
                pageCacheManager.bulkDeleteObserved(changed);
                queryIndexManager.bulkDeleteObserved();
                deleteProjectionPayloadsBatch(acceptedVersions, deadline);
            } catch (RuntimeException postAcceptance) { for (ID id : changed) if (!cleanup.contains(id)) cleanup.add(id); }
            for (int i = 0; i < batch.size(); i++) if (changed.contains(batch.get(i))) {
                invalidateNear(batch.get(i));
                if (watching()) notifyWatchers(batch.get(i), snapshots.get(i).payload(), null);
            }
            if (!rejected.isEmpty() || !uncertain.isEmpty() || !cleanup.isEmpty() || notAttempted > ids.size() - start - batch.size())
                throw bulkDeleteFailure(cleanup.isEmpty()
                                ? com.reactor.cachedb.core.api.BulkDeleteFailureException.Phase.MUTATION
                                : com.reactor.cachedb.core.api.BulkDeleteFailureException.Phase.CLEANUP,
                        accepted, rejected, uncertain, cleanup, notAttempted);
        }
        return List.copyOf(accepted);
    }

    private com.reactor.cachedb.core.api.BulkDeleteFailureException bulkDeleteFailure(
            com.reactor.cachedb.core.api.BulkDeleteFailureException.Phase phase,
            List<WriteReceipt<T, ID>> accepted, Collection<ID> rejected, Collection<ID> uncertain,
            Collection<ID> cleanup, int notAttempted) {
        return new com.reactor.cachedb.core.api.BulkDeleteFailureException(
                phase, accepted, rejected, uncertain, cleanup, notAttempted);
    }

    @SuppressWarnings("unchecked")
    private void deleteProjectionPayloadsBatch(Map<ID,Long> versions, long deadline) {
        if (versions.isEmpty() || entityRegistry == null) return;
        for (var raw : entityRegistry.projections(metadata.entityName())) {
            var binding = (EntityProjectionBinding<T, Object, ID>) raw;
            // Bulk delete deliberately completes bounded cleanup inline for every refresh mode.
            projectionSupport(binding).readRuntime().deleteBatch(versions, metadata.redisNamespace(), deadline);
        }
    }

    @Override
    public WriteReceipt<T, ID> deleteWithReceipt(ID id) {
        if (observationEnabled && !CacheObservationContext.isOwnedBy(observationOwner))
            return observeWrite(CacheOperation.DELETE, () -> deleteWithReceipt(id));
        if (metadata.tenantPurgeEnabled() && !ownedProtectedMutation(activeTenant()))
            return protectedMutation(activeTenant(), () -> deleteWithReceipt(id));
        observationTier(Tier.REDIS);
        if (!queryIndexManager.hasCompositeSortIndexes()) return deleteWithReceiptUnfenced(id);
        return queryIndexManager.withCompositeMutation(() -> deleteWithReceiptUnfenced(id));
    }

    private WriteReceipt<T, ID> deleteWithReceiptUnfenced(ID id) {
        com.reactor.cachedb.core.api.CacheUnitOfWork.rejectImmediateReceipt();
        if (metadata.tenantPurgeEnabled()) {
            // Protected deletes verify :tenant atomically inside FCALL before any mutation.
            requireProtectedMutation();
        } else {
            verifyProtectedWriteOwner(id, activeTenant());
            ensureTenantOwner(id, false);
        }
        WatchBefore watched = watchBefore(id);
        invalidateNear(id);
        long startedAt = System.nanoTime();
        try {
            producerGuard.applyBackpressure();
            String redisKey = keyStrategy.entityKey(metadata.redisNamespace(), id);
            String versionKey = keyStrategy.versionKey(metadata.redisNamespace(), id);
            String tombstoneKey = keyStrategy.tombstoneKey(metadata.redisNamespace(), id);
            String compactionPayloadKey =
                    keyStrategy.compactionPayloadKey(metadata.redisNamespace(), id);
            String compactionPendingKey =
                    keyStrategy.compactionPendingKey(metadata.redisNamespace(), id);
            String compactionStatsKey = keyStrategy.compactionStatsKey(metadata.redisNamespace());
            String targetCompactionStreamKey =
                    keyStrategy.compactionStreamKey(
                            compactionStreamKey,
                            metadata.redisNamespace(),
                            id,
                            compactionShardCount);
            WriteOperation<T, ID> operation =
                    new WriteOperation<>(
                            OperationType.DELETE,
                            metadata,
                            id,
                            Map.of(metadata.idColumn(), id),
                            "",
                            0L,
                            Instant.now());

            long version;
            if (functionExecutor != null && functionExecutor.enabled()) {
                String hotOwnerKey = keyStrategy.tenantHotOwnerKey(metadata.redisNamespace(), id);
                String indexMetaKey = keyStrategy.indexMetaKey(metadata.redisNamespace(), id);
                var deleteResult = functionExecutor.deleteWithPrefetch(
                        redisKey,
                        versionKey,
                        tombstoneKey,
                        streamKey,
                        compactionPayloadKey,
                        compactionPendingKey,
                        targetCompactionStreamKey,
                        compactionStatsKey,
                        operation, effectiveCachePolicy(), watched == null ? -1 : watched.version(),
                        hotOwnerKey, indexMetaKey);
                version = deleteResult.version();
                if (deleteResult.prefetched()) {
                    pageCacheManager.removeEntityAfterKeyDeletedWithPrefetch(
                            id, deleteResult.rawOwner(), deleteResult.priorMeta());
                } else {
                    pageCacheManager.removeEntityAfterKeyDeleted(id);
                }
            } else {
                version = jedis.commands().incr(versionKey);
                writeTombstoneKey(tombstoneKey, version);
                pageCacheManager.removeEntity(id);
                writeBehindQueue.enqueue(
                        new WriteOperation<>(
                                operation.type(),
                                metadata,
                                id,
                                enrichColumnsForPersistence(operation.columns(), version, true),
                                "",
                                version,
                                operation.createdAt()));
            }
            deleteProjectionPayloads(id, false);
            if (watched != null) notifyWatchers(id, watched.payload(), null);
            return new WriteReceipt<>(
                    null,
                    id,
                    metadata.redisNamespace(),
                    OperationType.DELETE,
                    version,
                    operation.createdAt());
        } finally {
            if (metadata.tenantPurgeEnabled()) invalidateNear(id);
            recordRedisWrite(startedAt);
        }
    }

    @Override
    public EntityRepository<T, ID> withFetchPlan(FetchPlan nextFetchPlan) {
        return new RedisEntityRepository<>(
                jedis,
                metadata,
                codec,
                writeBehindQueue,
                keyStrategy,
                nextFetchPlan,
                cachePolicy,
                functionExecutor,
                producerGuard,
                guardrailConfig,
                streamKey,
                compactionStreamKey,
                compactionShardCount,
                entityRegistry,
                relationBatchLoader,
                relationConfig,
                queryIndexConfig,
                pageLoader,
                byIdLoader,
                queryLoader,
                pageCacheConfig,
                readThroughConfig,
                readShapeGuardrailConfig,
                pageCacheManager,
                queryEvaluator,
                queryIndexManager,
                performanceCollector,
                backgroundJedis,
                projectionRefreshDispatcher,
                projectionRefreshQueue).withMutationConfig(mutationConfig).withWriteCoalescerState(this).withNearCache(nearCacheCoordinator).withReadRuntime(pointReads).withAsyncExecutor(asyncGate).withReadFlights(readFlights).withWatchState(watchState).withVerifiedOwners(verifiedOwners).withObservationState(this).withTenantReadBridgeState(this);
    }

    @Override
    public <P> ProjectionRepository<P, ID> projected(EntityProjection<T, P, ID> projection) {
        if (metadata.tenantPurgeEnabled()) return protectedPointReads().projected(activeTenant(), projection);
        activeTenant();
        if (projection == null) throw new IllegalStateException("An explicit projection contract is required");
        if (entityRegistry == null) {
            throw new IllegalStateException("Projection repositories require an EntityRegistry");
        }
        EntityProjectionBinding<T, P, ID> binding =
                entityRegistry.registerProjection(metadata, projection);
        ProjectionSupport<T, ID, P> support = projectionSupport(binding);
        return new RedisProjectionRepository<T, ID, P>(
                support.readRuntime(),
                support.refreshRuntime(),
                queryEvaluator,
                rawId -> loadProjectionFromBaseEntityPayload(rawId, projection),
                rawIds -> loadProjectionMapFromBaseEntityPayload(rawIds, projection),
                querySpec -> projectQueryFromBaseEntities(querySpec, projection),
                performanceCollector,
                readShapeGuardrailConfig).withTenantScope(metadata, this::projectionOwners)
                .withObservationRecorder(observationRecorder, observationEnabled, observationOwner);
    }

    private Map<String, String> projectionOwners(Collection<String> ids) {
        var result = new LinkedHashMap<String, String>();
        var names = new ArrayList<>(ids);
        for (int start = 0; start < names.size(); start += 128) {
            var batch = names.subList(start, Math.min(names.size(), start + 128));
            var ownerKeys = batch.stream().map(id -> keyStrategy.versionKey(metadata.redisNamespace(), id) + ":tenant").toArray(String[]::new);
            var owners = jedis.mget(ownerKeys);
            for (int i = 0; i < batch.size(); i++) if (owners.get(i) != null) result.put(batch.get(i), owners.get(i));
        }
        return result;
    }

    public FetchPlan fetchPlan() {
        return fetchPlan;
    }

    public CachePolicy cachePolicy() {
        return effectiveCachePolicy();
    }

    private void requirePositiveHydrationVersion(long version) {
        if (version <= 0L) {
            throw new IllegalArgumentException(
                    "Hydration for "
                            + metadata.entityName()
                            + " requires a source version greater than zero");
        }
    }

    private long parsePositiveVersion(String value) {
        if (value == null || value.isBlank()) {
            return 0L;
        }
        try {
            return Math.max(0L, Long.parseLong(value));
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    private void writeTombstoneKey(String tombstoneKey, long version) {
        if (guardrailConfig.tombstoneTtlSeconds() > 0) {
            jedis.commands()
                    .setex(
                            tombstoneKey,
                            guardrailConfig.tombstoneTtlSeconds(),
                            String.valueOf(version));
            return;
        }
        jedis.commands().set(tombstoneKey, String.valueOf(version));
    }

    private CachePolicy effectiveCachePolicy() {
        return producerGuard == null
                ? cachePolicy
                : producerGuard.effectiveCachePolicy(cachePolicy);
    }

    private void evictCacheOnly(Object id) {
        @SuppressWarnings("unchecked")
        ID typedId = (ID) id;
        pageCacheManager.removeEntity(typedId);
        deleteProjectionPayloads(id, true);
    }

    private String normalizeScanCursor(String cursor) {
        return cursor == null || cursor.isBlank() ? "0" : cursor.trim();
    }

    private boolean shouldCacheEntity(
            ID id,
            Map<String, Object> columns,
            CacheAdmissionSource source,
            CachePolicy effectiveCachePolicy,
            long estimatedPayloadBytes) {
        return shouldCacheEntityDetailed(id, columns, source, effectiveCachePolicy, estimatedPayloadBytes)
                != RedisPageCacheManager.TENANT_DENIED;
    }

    private int shouldCacheEntityDetailed(
            ID id,
            Map<String, Object> columns,
            CacheAdmissionSource source,
            CachePolicy effectiveCachePolicy,
            long estimatedPayloadBytes) {
        int status = effectiveCachePolicy.shouldAdmit(columns, source)
                ? pageCacheManager.allowTenantQuotaDetailed(id, columns, estimatedPayloadBytes)
                : RedisPageCacheManager.TENANT_DENIED;
        recordCacheAdmission(source, status != RedisPageCacheManager.TENANT_DENIED);
        return status;
    }

    private boolean[] resolveBatchAdmission(
            List<ID> ids,
            List<Map<String, Object>> columnsList,
            List<Long> payloadBytesList,
            boolean[] policyAdmitted,
            CacheAdmissionSource source) {
        int[] detailed = resolveBatchAdmissionDetailed(ids, columnsList, payloadBytesList, policyAdmitted, source);
        boolean[] out = new boolean[detailed.length];
        for (int i = 0; i < detailed.length; i++) {
            out[i] = detailed[i] != RedisPageCacheManager.TENANT_DENIED;
        }
        return out;
    }

    private int[] resolveBatchAdmissionDetailed(
            List<ID> ids,
            List<Map<String, Object>> columnsList,
            List<Long> payloadBytesList,
            boolean[] policyAdmitted,
            CacheAdmissionSource source) {
        int n = ids.size();
        int[] statuses = new int[n];
        if (!pageCacheManager.isTenantQuotaBounded()) {
            for (int i = 0; i < n; i++) {
                recordCacheAdmission(source, policyAdmitted[i]);
                statuses[i] = policyAdmitted[i]
                        ? RedisPageCacheManager.TENANT_ADMITTED_EXACT
                        : RedisPageCacheManager.TENANT_DENIED;
            }
            return statuses;
        }
        ArrayList<Integer> candidates = new ArrayList<>(n);
        ArrayList<ID> candIds = new ArrayList<>(n);
        ArrayList<Map<String, Object>> candCols = new ArrayList<>(n);
        ArrayList<Long> candBytes = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            if (policyAdmitted[i]) {
                candidates.add(i);
                candIds.add(ids.get(i));
                candCols.add(columnsList.get(i));
                candBytes.add(payloadBytesList.get(i));
            }
        }
        if (!candidates.isEmpty()) {
            int[] quotaResults = pageCacheManager.allowTenantQuotaBatchDetailed(candIds, candCols, candBytes);
            for (int j = 0; j < candidates.size(); j++) {
                statuses[candidates.get(j)] = quotaResults[j];
            }
        }
        for (int i = 0; i < n; i++) {
            recordCacheAdmission(source, statuses[i] != RedisPageCacheManager.TENANT_DENIED);
        }
        return statuses;
    }

    private long estimatePayloadBytes(String encoded) {
        if (encoded == null || encoded.isEmpty()) {
            return 1L;
        }
        return com.reactor.cachedb.core.codec.Utf8Length.of(encoded) + 128L;
    }

    private void recordCacheAdmission(CacheAdmissionSource source, boolean admitted) {
        if (performanceCollector == null) {
            return;
        }
        String routeTag = PerformanceObservationContext.currentTag();
        String tag =
                routeTag.isBlank()
                        ? "entity:"
                                + metadata.entityName()
                                + ":"
                                + (source == null ? CacheAdmissionSource.READ : source).name()
                        : "route:"
                                + routeTag
                                + ":"
                                + (source == null ? CacheAdmissionSource.READ : source).name();
        performanceCollector.recordCacheAdmission(tag, admitted);
    }

    private void recordReadThroughEvent(String event, boolean success) {
        if (performanceCollector == null) {
            return;
        }
        String routeTag = PerformanceObservationContext.currentTag();
        String tag =
                routeTag.isBlank()
                        ? "read-through:entity:" + metadata.entityName() + ":" + event
                        : "read-through:route:" + routeTag + ":" + event;
        performanceCollector.recordCacheAdmission(tag, success);
    }

    private Map<String, Object> enrichColumnsForPersistence(
            Map<String, Object> source, long version, boolean deleting) {
        LinkedHashMap<String, Object> enriched = new LinkedHashMap<>(source);
        enriched.put(metadata.versionColumn(), version);
        if (metadata.deletedColumn() != null) {
            enriched.put(
                    metadata.deletedColumn(),
                    deleting ? metadata.deletedMarkerValue() : metadata.activeMarkerValue());
        }
        return enriched;
    }

    private void applyFetchPlan(List<T> entities) {
        applyFetchPlan(entities, fetchPlan);
    }

    private void applyFetchPlan(List<T> entities, FetchPlan effectiveFetchPlan) {
        if (entities.isEmpty() || effectiveFetchPlan.includes().isEmpty()) {
            return;
        }
        if (effectiveFetchPlan.exceedsDepth(relationConfig.maxFetchDepth())) {
            throw new IllegalArgumentException(
                    "FetchPlan depth "
                            + effectiveFetchPlan.maxDepth()
                            + " exceeds configured maxFetchDepth="
                            + relationConfig.maxFetchDepth()
                            + " for "
                            + metadata.entityName());
        }
        RelationBatchLoader<T> effectiveRelationBatchLoader = currentRelationBatchLoader();
        if (relationConfig.failOnMissingPreloader()
                && effectiveRelationBatchLoader instanceof NoOpRelationBatchLoader) {
            throw new IllegalStateException(
                    "FetchPlan requested relations but no RelationBatchLoader is registered for "
                            + metadata.entityName());
        }
        effectiveRelationBatchLoader.preload(
                entities, new RelationBatchContext(effectiveFetchPlan, relationConfig));
    }

    @SuppressWarnings("unchecked")
    private RelationBatchLoader<T> currentRelationBatchLoader() {
        if (entityRegistry == null) {
            return relationBatchLoader;
        }
        EntityBinding<?, ?> binding = entityRegistry.find(metadata.entityName()).orElse(null);
        if (binding == null || binding.relationBatchLoader() == null) {
            return relationBatchLoader;
        }
        return (RelationBatchLoader<T>) binding.relationBatchLoader();
    }

    @SuppressWarnings("unchecked")
    private EntityPageLoader<T> currentPageLoader() {
        if (entityRegistry == null) {
            return pageLoader;
        }
        EntityBinding<?, ?> binding = entityRegistry.find(metadata.entityName()).orElse(null);
        if (binding == null || binding.pageLoader() == null) {
            return pageLoader;
        }
        return (EntityPageLoader<T>) binding.pageLoader();
    }

    @SuppressWarnings("unchecked")
    private EntityByIdLoader<T, ID> currentByIdLoader() {
        if (entityRegistry == null) {
            return byIdLoader;
        }
        EntityBinding<?, ?> binding = entityRegistry.find(metadata.entityName()).orElse(null);
        if (binding == null || binding.byIdLoader() == null) {
            return byIdLoader;
        }
        return (EntityByIdLoader<T, ID>) binding.byIdLoader();
    }

    @SuppressWarnings("unchecked")
    private EntityQueryLoader<T> currentQueryLoader() {
        if (entityRegistry == null) {
            return queryLoader;
        }
        EntityBinding<?, ?> binding = entityRegistry.find(metadata.entityName()).orElse(null);
        if (binding == null || binding.queryLoader() == null) {
            return queryLoader;
        }
        return (EntityQueryLoader<T>) binding.queryLoader();
    }

    private static final class SingleFlightEntity<T> {
        final T direct;
        final java.util.concurrent.atomic.AtomicBoolean directClaimed = new java.util.concurrent.atomic.AtomicBoolean();
        volatile String encoded;

        SingleFlightEntity(T direct, String encoded) {
            this.direct = direct;
            this.encoded = encoded;
        }
    }

    private static final class SingleFlightList<T> {
        final List<T> direct;
        final java.util.concurrent.atomic.AtomicBoolean directClaimed = new java.util.concurrent.atomic.AtomicBoolean();
        volatile List<String> encoded;

        SingleFlightList(List<T> direct) {
            this.direct = direct == null ? List.of() : List.copyOf(direct);
        }
    }

    private Optional<T> loadByIdFromSource(ID id) {
        if (!readThroughConfig.mode().byIdEnabled() || !readThroughConfig.singleFlight().enabled())
            return loadByIdUncoalesced(id);
        @SuppressWarnings("unchecked")
        SingleFlightEntity<T> box = (SingleFlightEntity<T>) readFlights.load(
                new ReadFlightKey("id", id, RouteCacheContext.currentContract()), () -> {
                    if (useBinaryWire()) {
                        var raw = jedis.mgetBytes(binaryKeyPrefixes.entityKey(id), binaryKeyPrefixes.tombstoneKey(id));
                        if (raw.get(1) != null) return null;
                        if (raw.get(0) != null) return new SingleFlightEntity<>(codec.fromWireBytes(raw.get(0)), null);
                    } else {
                        var values = jedis.mget(fastEntityKey(id), fastTombstoneKey(id));
                        if (values.get(1) != null) return null;
                        if (values.get(0) != null) {
                            return new SingleFlightEntity<>(codec.fromRedisValue(values.get(0)), values.get(0));
                        }
                    }
                    return loadByIdUncoalesced(id).map(e -> new SingleFlightEntity<>(e, null)).orElse(null);
                });
        if (box == null) return Optional.empty();
        if (metadata.deeplyImmutable() || box.directClaimed.compareAndSet(false, true)) {
            return Optional.of(box.direct);
        }
        String serialized = box.encoded;
        if (serialized == null) {
            serialized = codec.toRedisValue(box.direct);
            box.encoded = serialized;
        }
        return Optional.of(codec.fromRedisValue(serialized));
    }

    private Optional<T> loadByIdUncoalesced(ID id) {
        if (!readThroughConfig.mode().byIdEnabled()) {
            recordReadThroughEvent("by-id-disabled", false);
            return Optional.empty();
        }
        EntityByIdLoader<T, ID> effectiveByIdLoader = currentByIdLoader();
        if (effectiveByIdLoader instanceof NoOpEntityByIdLoader) {
            if (readThroughConfig.failOnMissingLoader()) {
                throw new IllegalStateException(
                        "Redis miss for "
                                + metadata.entityName()
                                + " id="
                                + id
                                + " but no EntityByIdLoader is registered");
            }
            recordReadThroughEvent("by-id-loader-missing", false);
            return Optional.empty();
        }
        observationTier(Tier.SOURCE);
        VersionedEntitySourceLoader<T, ID> versionedLoader =
                versionedSourceLoader(effectiveByIdLoader);
        Optional<VersionedEntity<T>> versioned =
                versionedLoader == null
                        ? Optional.empty()
                        : Optional.ofNullable(versionedLoader.loadVersionedById(id))
                                .orElse(Optional.empty());
        Optional<T> loaded =
                versionedLoader == null
                        ? Optional.ofNullable(effectiveByIdLoader.load(id)).orElse(Optional.empty())
                        : versioned.map(VersionedEntity::entity);
        if (loaded.isEmpty()) {
            recordReadThroughEvent("by-id-source-empty", false);
            return Optional.empty();
        }
        if (shouldHydrateReadThrough()) {
            if (versioned.isPresent()) {
                hydrateInternal(
                        loaded.get(),
                        versioned.get().version(),
                        true,
                        true,
                        true,
                        CacheAdmissionSource.READ);
            } else {
                recordReadThroughEvent("by-id-version-unavailable", false);
            }
        }
        recordReadThroughEvent("by-id-loaded", true);
        return loaded;
    }

    private List<T> loadQueryFromSource(QuerySpec querySpec) {
        if (!readThroughConfig.mode().queryEnabled() || !readThroughConfig.singleFlight().enabled())
            return loadQueryUncoalesced(querySpec);
        var selection = new QueryFlightSelection(querySpec.rootGroup(), querySpec.sorts(), querySpec.offset(),
                querySpec.limit(), querySpec.queryTimeoutSeconds(), querySpec.fetchPlan().includes(),
                querySpec.fetchPlan().relationLimits());
        @SuppressWarnings("unchecked")
        SingleFlightList<T> box = (SingleFlightList<T>) readFlights.load(
                new ReadFlightKey("query", selection, RouteCacheContext.currentContract()),
                () -> new SingleFlightList<>(loadQueryUncoalesced(querySpec)));
        return unwrapFlightList(box);
    }

    private List<T> unwrapFlightList(SingleFlightList<T> box) {
        if (box == null || box.direct.isEmpty()) return List.of();
        if (metadata.deeplyImmutable() || box.directClaimed.compareAndSet(false, true)) {
            return box.direct;
        }
        List<String> serialized = box.encoded;
        if (serialized == null) {
            serialized = encodeFlightRows(box.direct);
            box.encoded = serialized;
        }
        return decodeFlightRows(serialized);
    }

    private List<String> encodeFlightRows(List<T> rows) {
        ArrayList<String> values = new ArrayList<>(rows.size());
        long characters = 0;
        for (T entity : rows) {
            String value = codec.toRedisValue(entity);
            characters += value.length();
            if (characters > readThroughConfig.singleFlight().maxResultCharacters())
                throw new IllegalArgumentException("Read-through flight exceeds maxResultCharacters="
                        + readThroughConfig.singleFlight().maxResultCharacters());
            values.add(value);
        }
        return List.copyOf(values);
    }

    private List<T> decodeFlightRows(List<String> values) {
        ArrayList<T> rows = new ArrayList<>(values.size());
        for (String value : values) rows.add(codec.fromRedisValue(value));
        return rows;
    }

    private record ReadFlightKey(String kind, Object selection, RouteCacheContract contract) {}
    private record QueryFlightSelection(com.reactor.cachedb.core.query.QueryGroup root,
            List<QuerySort> sorts, int offset, int limit, int timeout, java.util.Set<String> includes,
            Map<String, Integer> relationLimits) {}

    private List<T> loadQueryUncoalesced(QuerySpec querySpec) {
        RouteCacheContract contract = RouteCacheContext.currentContract();
        if (contract != null && !contract.sourceFallbackAllowed()) {
            recordReadThroughEvent("query-route-hot-only", false);
            return List.of();
        }
        if (!readThroughConfig.mode().queryEnabled()) {
            recordReadThroughEvent("query-disabled", false);
            return List.of();
        }
        if (querySpec.limit() > readThroughConfig.maxQueryLoadRows()) {
            throw new IllegalArgumentException(
                    "Read-through query for "
                            + metadata.entityName()
                            + " requested "
                            + querySpec.limit()
                            + " rows but maxQueryLoadRows="
                            + readThroughConfig.maxQueryLoadRows());
        }
        com.reactor.cachedb.core.crypto.EncryptedStorageChecks.validateSourceQuery(metadata, querySpec);
        EntityQueryLoader<T> effectiveQueryLoader = currentQueryLoader();
        if (effectiveQueryLoader instanceof NoOpEntityQueryLoader) {
            if (readThroughConfig.failOnMissingLoader()) {
                throw new IllegalStateException(
                        "Redis query miss for "
                                + metadata.entityName()
                                + " but no EntityQueryLoader is registered");
            }
            recordReadThroughEvent("query-loader-missing", false);
            return List.of();
        }
        observationTier(Tier.SOURCE);
        VersionedEntitySourceLoader<T, ID> versionedLoader =
                versionedSourceLoader(effectiveQueryLoader);
        List<VersionedEntity<T>> versioned =
                versionedLoader == null ? List.of() : versionedLoader.loadVersionedQuery(querySpec);
        List<T> loaded =
                versionedLoader == null
                        ? effectiveQueryLoader.load(querySpec)
                        : entities(versioned);
        if (loaded == null || loaded.isEmpty()) {
            recordReadThroughEvent("query-source-empty", false);
            return List.of();
        }
        if (loaded.size() > readThroughConfig.maxQueryLoadRows()) {
            throw new IllegalArgumentException(
                    "Read-through query loader for "
                            + metadata.entityName()
                            + " returned "
                            + loaded.size()
                            + " rows but maxQueryLoadRows="
                            + readThroughConfig.maxQueryLoadRows());
        }
        if (shouldHydrateReadThrough()) {
            if (versionedLoader == null) {
                recordReadThroughEvent("query-version-unavailable", false);
            } else {
                hydrateWarmBatchInternal(loaded, versions(versioned), true, true);
            }
        }
        recordReadThroughEvent("query-loaded", true);
        return List.copyOf(loaded);
    }

    private boolean shouldFailOnMissingPageLoader() {
        return pageCacheConfig.failOnMissingPageLoader()
                || (readThroughConfig.mode().pageEnabled()
                        && readThroughConfig.failOnMissingLoader());
    }

    private boolean shouldHydrateReadThrough() {
        return readThroughConfig.hydrateLoadedEntities()
                && (producerGuard == null
                        || !producerGuard.shouldShedReadThroughCache(metadata.redisNamespace()));
    }

    @SuppressWarnings("unchecked")
    private VersionedEntitySourceLoader<T, ID> versionedSourceLoader(Object loader) {
        return loader instanceof VersionedEntitySourceLoader<?, ?> versioned
                ? (VersionedEntitySourceLoader<T, ID>) versioned
                : null;
    }

    private List<T> entities(List<VersionedEntity<T>> versioned) {
        return versioned.stream().map(VersionedEntity::entity).toList();
    }

    private List<Long> versions(List<VersionedEntity<T>> versioned) {
        return versioned.stream().map(VersionedEntity::version).toList();
    }

    private void rejectProjectionOnlyEntityRoute(String shape) {
        if (!readThroughConfig.mode().projectionOnly()) {
            return;
        }
        throw new IllegalStateException(
                shape
                        + " for "
                        + metadata.entityName()
                        + " is disabled because readThrough.mode=PROJECTION_ONLY; use"
                        + " ProjectionRepository or an explicit SQL route");
    }

    private List<String> mgetEntityAndTombstones(
            List<String> entityKeys, List<String> tombstoneKeys) {
        int entityCount = entityKeys.size();
        String[] lookupKeys = new String[entityCount + tombstoneKeys.size()];
        for (int index = 0; index < entityCount; index++) {
            lookupKeys[index] = entityKeys.get(index);
            lookupKeys[entityCount + index] = tombstoneKeys.get(index);
        }
        return jedis.mget(lookupKeys);
    }

    private void syncProjectionPayloads(T entity, boolean forceImmediateRefresh) {
        if (entityRegistry == null) {
            return;
        }
        Collection<com.reactor.cachedb.core.projection.EntityProjectionBinding<?, ?, ?>> bindings =
                entityRegistry.projections(metadata.entityName());
        if (bindings.isEmpty()) {
            return;
        }
        for (com.reactor.cachedb.core.projection.EntityProjectionBinding<?, ?, ?> rawBinding :
                bindings) {
            syncProjectionPayload(rawBinding, entity, forceImmediateRefresh);
        }
    }

    @Override
    public void hydrateExternalDelete(ID id, long version) {
        verifyProtectedWriteOwner(id, activeTenant());
        if (!queryIndexManager.hasCompositeSortIndexes()) { hydrateExternalDeleteUnfenced(id, version); return; }
        queryIndexManager.withCompositeMutation(() -> { hydrateExternalDeleteUnfenced(id, version); return null; });
    }

    private void hydrateExternalDeleteUnfenced(ID id, long version) {
        ensureTenantOwner(id, false);
        if (id == null) {
            throw new IllegalArgumentException("id must not be null");
        }
        long startedAt = System.nanoTime();
        try {
            requirePositiveHydrationVersion(version);
            producerGuard.applyBackpressure();
            String entityKey = keyStrategy.entityKey(metadata.redisNamespace(), id);
            String versionKey = keyStrategy.versionKey(metadata.redisNamespace(), id);
            String tombstoneKey = keyStrategy.tombstoneKey(metadata.redisNamespace(), id);
            boolean hydrated =
                    versionedHydrator.delete(
                            entityKey,
                            versionKey,
                            tombstoneKey,
                            version,
                            guardrailConfig.tombstoneTtlSeconds());
            if (!hydrated) {
                return;
            }
            pageCacheManager.removeEntity(id);
            deleteProjectionPayloads(id, false);
        } finally {
            recordRedisWrite(startedAt);
        }
    }

    private void syncProjectionPayloadsBatch(List<T> entities, boolean forceImmediateRefresh) {
        if (entities == null || entities.isEmpty() || entityRegistry == null) {
            return;
        }
        Collection<com.reactor.cachedb.core.projection.EntityProjectionBinding<?, ?, ?>> bindings =
                entityRegistry.projections(metadata.entityName());
        if (bindings.isEmpty()) {
            return;
        }
        for (com.reactor.cachedb.core.projection.EntityProjectionBinding<?, ?, ?> rawBinding :
                bindings) {
            syncProjectionPayloadBatch(rawBinding, entities, forceImmediateRefresh);
        }
    }

    private void enqueueProjectionRefreshBatch(List<T> entities, Collection<ID> ids) {
        if (ids == null
                || ids.isEmpty()
                || entities == null
                || entities.isEmpty()
                || entityRegistry == null) {
            return;
        }
        Collection<com.reactor.cachedb.core.projection.EntityProjectionBinding<?, ?, ?>> bindings =
                entityRegistry.projections(metadata.entityName());
        if (bindings.isEmpty()) {
            return;
        }
        ArrayList<String> asyncProjectionNames = new ArrayList<>();
        ArrayList<com.reactor.cachedb.core.projection.EntityProjectionBinding<?, ?, ?>>
                synchronousBindings = new ArrayList<>();
        for (com.reactor.cachedb.core.projection.EntityProjectionBinding<?, ?, ?> rawBinding :
                bindings) {
            if (rawBinding.projection().refreshMode().isAsync()) {
                asyncProjectionNames.add(rawBinding.projection().name());
            } else {
                synchronousBindings.add(rawBinding);
            }
        }
        if (!asyncProjectionNames.isEmpty() && projectionRefreshQueue != null) {
            projectionRefreshQueue.enqueueUpsertBatch(
                    metadata.entityName(), asyncProjectionNames, ids);
        }
        if (synchronousBindings.isEmpty()) {
            return;
        }
        for (com.reactor.cachedb.core.projection.EntityProjectionBinding<?, ?, ?> rawBinding :
                synchronousBindings) {
            syncProjectionPayloadBatch(rawBinding, entities, false);
        }
    }

    private final class FusedProjectionPlan<PID> {
        private record SyncSlice<P, PID>(
                RedisProjectionRuntime<P, PID> runtime,
                List<PID> ids,
                List<P> projections,
                int metaOffset) {
            void append(redis.clients.jedis.AbstractPipeline pipe, List<Map<String, String>> allExtraMetas) {
                int count = ids.size();
                List<Map<String, String>> sliceMetas = allExtraMetas != null && allExtraMetas.size() >= metaOffset + count
                        ? allExtraMetas.subList(metaOffset, metaOffset + count)
                        : List.of();
                runtime.appendFusedSyncWrite(pipe, ids, projections, sliceMetas);
            }
            void complete() {
                runtime.completeFusedSyncWrite();
            }
        }

        private final List<SyncSlice<?, PID>> syncSlices;
        private final List<String> asyncProjectionNames;
        private final List<PID> asyncIds;
        private final List<String> metaKeys;

        private FusedProjectionPlan(
                List<SyncSlice<?, PID>> syncSlices,
                List<String> asyncProjectionNames,
                List<PID> asyncIds,
                List<String> metaKeys) {
            this.syncSlices = syncSlices;
            this.asyncProjectionNames = asyncProjectionNames;
            this.asyncIds = asyncIds;
            this.metaKeys = metaKeys;
        }

        List<String> metaKeys() { return metaKeys; }

        void appendToPipeline(redis.clients.jedis.AbstractPipeline pipe, List<Map<String, String>> extraPriorMetas) {
            for (int i = 0; i < syncSlices.size(); i++) {
                syncSlices.get(i).append(pipe, extraPriorMetas);
            }
            if (!asyncProjectionNames.isEmpty() && projectionRefreshQueue != null) {
                projectionRefreshQueue.appendBatchToPipeline(
                        pipe, "UPSERT", metadata.entityName(), asyncProjectionNames, asyncIds);
            }
        }

        void complete() {
            for (int i = 0; i < syncSlices.size(); i++) {
                syncSlices.get(i).complete();
            }
        }
    }

    @SuppressWarnings("unchecked")
    private FusedProjectionPlan<ID> prepareFusedProjections(List<T> entities, List<ID> ids) {
        if (entityRegistry == null
                || entities == null
                || entities.isEmpty()
                || metadata.tenantPurgeEnabled()
                || !jedis.supportsBatchUpsertPipeline()) {
            return null;
        }
        Collection<com.reactor.cachedb.core.projection.EntityProjectionBinding<?, ?, ?>> bindings =
                entityRegistry.projections(metadata.entityName());
        if (bindings.isEmpty()) {
            return null;
        }
        ArrayList<FusedProjectionPlan.SyncSlice<?, ID>> syncSlices = new ArrayList<>(bindings.size());
        ArrayList<String> asyncNames = new ArrayList<>();
        ArrayList<String> metaKeys = new ArrayList<>(bindings.size() * entities.size());
        for (com.reactor.cachedb.core.projection.EntityProjectionBinding<?, ?, ?> rawBinding : bindings) {
            if (rawBinding.projection().refreshMode().isAsync()) {
                if (projectionRefreshQueue == null) {
                    return null;
                }
                asyncNames.add(rawBinding.projection().name());
                continue;
            }
            EntityProjectionBinding<T, Object, ID> binding = (EntityProjectionBinding<T, Object, ID>) rawBinding;
            ProjectionSupport<T, ID, Object> support = projectionSupport(binding);
            RedisProjectionRuntime<Object, ID> runtime = support.readRuntime();
            if (!runtime.canFuseSyncWrite()) {
                return null;
            }
            int offset = metaKeys.size();
            ArrayList<Object> projected = new ArrayList<>(entities.size());
            for (int i = 0, n = entities.size(); i < n; i++) {
                projected.add(binding.projection().projector().apply(entities.get(i)));
                metaKeys.add(runtime.indexMetaKey(ids.get(i)));
            }
            syncSlices.add(new FusedProjectionPlan.SyncSlice<>(runtime, ids, projected, offset));
        }
        if (syncSlices.isEmpty() && asyncNames.isEmpty()) {
            return null;
        }
        return new FusedProjectionPlan<>(syncSlices, asyncNames, ids, metaKeys);
    }

    private void flushFusedProjections(FusedProjectionPlan<ID> plan, List<Map<String, String>> extraPriorMetas) {
        try (redis.clients.jedis.AbstractPipeline pipe = jedis.pipeline()) {
            plan.appendToPipeline(pipe, extraPriorMetas);
            pipe.sync();
        }
        plan.complete();
    }

    private void deleteProjectionPayloadsBatch(List<ID> ids, boolean forceImmediateRefresh) {
        if (ids == null || ids.isEmpty() || entityRegistry == null) {
            return;
        }
        Collection<com.reactor.cachedb.core.projection.EntityProjectionBinding<?, ?, ?>> bindings =
                entityRegistry.projections(metadata.entityName());
        if (bindings.isEmpty()) {
            return;
        }
        ArrayList<String> asyncNames = null;
        for (com.reactor.cachedb.core.projection.EntityProjectionBinding<?, ?, ?> rawBinding : bindings) {
            if (!forceImmediateRefresh
                    && rawBinding.projection().refreshMode().isAsync()
                    && projectionRefreshQueue != null) {
                if (asyncNames == null) asyncNames = new ArrayList<>();
                asyncNames.add(rawBinding.projection().name());
                continue;
            }
            @SuppressWarnings("unchecked")
            EntityProjectionBinding<T, Object, ID> binding = (EntityProjectionBinding<T, Object, ID>) rawBinding;
            applyProjectionDeleteBatch(projectionSupport(binding), ids, forceImmediateRefresh);
        }
        if (asyncNames != null) {
            projectionRefreshQueue.enqueueDeleteBatch(metadata.entityName(), asyncNames, ids);
        }
    }

    private void deleteProjectionPayloads(Object id, boolean forceImmediateRefresh) {
        if (entityRegistry == null) {
            return;
        }
        Collection<com.reactor.cachedb.core.projection.EntityProjectionBinding<?, ?, ?>> bindings =
                entityRegistry.projections(metadata.entityName());
        if (bindings.isEmpty()) {
            return;
        }
        for (com.reactor.cachedb.core.projection.EntityProjectionBinding<?, ?, ?> rawBinding :
                bindings) {
            deleteProjectionPayload(rawBinding, id, forceImmediateRefresh);
        }
    }

    @SuppressWarnings("unchecked")
    private <P> void syncProjectionPayload(
            com.reactor.cachedb.core.projection.EntityProjectionBinding<?, ?, ?> rawBinding,
            T entity,
            boolean forceImmediateRefresh) {
        EntityProjectionBinding<T, P, ID> binding = (EntityProjectionBinding<T, P, ID>) rawBinding;
        if (!forceImmediateRefresh
                && binding.projection().refreshMode().isAsync()
                && projectionRefreshQueue != null) {
            projectionRefreshQueue.enqueueUpsert(
                    metadata.entityName(),
                    binding.projection().name(),
                    metadata.idAccessor().apply(entity));
            return;
        }
        ProjectionSupport<T, ID, P> support = projectionSupport(binding);
        P projection = binding.projection().projector().apply(entity);
        if (projection == null) {
            applyProjectionDelete(
                    support, metadata.idAccessor().apply(entity), forceImmediateRefresh);
            return;
        }
        applyProjectionUpsert(support, projection, forceImmediateRefresh);
    }

    @SuppressWarnings("unchecked")
    private <P> void syncProjectionPayloadBatch(
            com.reactor.cachedb.core.projection.EntityProjectionBinding<?, ?, ?> rawBinding,
            List<T> entities,
            boolean forceImmediateRefresh) {
        EntityProjectionBinding<T, P, ID> binding = (EntityProjectionBinding<T, P, ID>) rawBinding;
        if (!forceImmediateRefresh
                && binding.projection().refreshMode().isAsync()
                && projectionRefreshQueue != null) {
            ArrayList<ID> ids = new ArrayList<>(entities.size());
            for (T entity : entities) {
                ids.add(metadata.idAccessor().apply(entity));
            }
            projectionRefreshQueue.enqueueUpsertBatch(
                    metadata.entityName(), List.of(binding.projection().name()), ids);
            return;
        }
        ProjectionSupport<T, ID, P> support = projectionSupport(binding);
        ArrayList<P> projections = new ArrayList<>(entities.size());
        ArrayList<ID> deleteIds = new ArrayList<>();
        for (T entity : entities) {
            ID id = metadata.idAccessor().apply(entity);
            P projection = binding.projection().projector().apply(entity);
            if (projection == null) {
                deleteIds.add(id);
            } else {
                projections.add(projection);
            }
        }
        applyProjectionUpsertBatch(support, projections, forceImmediateRefresh);
        if (!deleteIds.isEmpty()) {
            applyProjectionDeleteBatch(support, deleteIds, forceImmediateRefresh);
        }
    }

    private <P> void applyProjectionDeleteBatch(
            ProjectionSupport<T, ID, P> support, Collection<ID> ids, boolean forceImmediateRefresh) {
        if (ids == null || ids.isEmpty()) {
            return;
        }
        if (!forceImmediateRefresh && support.binding().projection().refreshMode().isAsync()) {
            throw new IllegalStateException(
                    "Async projection "
                            + support.binding().projection().name()
                            + " requires the durable projection refresh queue");
        }
        RedisProjectionRuntime<P, ID> runtime =
                forceImmediateRefresh ? support.refreshRuntime() : support.readRuntime();
        runtime.deleteBatch(ids);
    }

    @SuppressWarnings("unchecked")
    private <P> void deleteProjectionPayload(
            com.reactor.cachedb.core.projection.EntityProjectionBinding<?, ?, ?> rawBinding,
            Object rawId,
            boolean forceImmediateRefresh) {
        EntityProjectionBinding<T, P, ID> binding = (EntityProjectionBinding<T, P, ID>) rawBinding;
        if (!forceImmediateRefresh
                && binding.projection().refreshMode().isAsync()
                && projectionRefreshQueue != null) {
            projectionRefreshQueue.enqueueDelete(
                    metadata.entityName(), binding.projection().name(), rawId);
            return;
        }
        applyProjectionDelete(projectionSupport(binding), (ID) rawId, forceImmediateRefresh);
    }

    private <P> void applyProjectionUpsert(
            ProjectionSupport<T, ID, P> support, P projection, boolean forceImmediateRefresh) {
        if (projection == null) {
            return;
        }
        if (!forceImmediateRefresh && support.binding().projection().refreshMode().isAsync()) {
            throw new IllegalStateException(
                    "Async projection "
                            + support.binding().projection().name()
                            + " requires the durable projection refresh queue");
        }
        safeProjectionUpsert(
                forceImmediateRefresh ? support.refreshRuntime() : support.readRuntime(),
                projection);
    }

    private <P> void applyProjectionUpsertBatch(
            ProjectionSupport<T, ID, P> support,
            Collection<P> projections,
            boolean forceImmediateRefresh) {
        if (projections == null || projections.isEmpty()) {
            return;
        }
        if (!forceImmediateRefresh && support.binding().projection().refreshMode().isAsync()) {
            throw new IllegalStateException(
                    "Async projection "
                            + support.binding().projection().name()
                            + " requires the durable projection refresh queue");
        }
        safeProjectionUpsertBatch(
                forceImmediateRefresh ? support.refreshRuntime() : support.readRuntime(),
                projections);
    }

    private <P> void applyProjectionDelete(
            ProjectionSupport<T, ID, P> support, ID id, boolean forceImmediateRefresh) {
        if (id == null) {
            return;
        }
        if (!forceImmediateRefresh && support.binding().projection().refreshMode().isAsync()) {
            throw new IllegalStateException(
                    "Async projection "
                            + support.binding().projection().name()
                            + " requires the durable projection refresh queue");
        }
        safeProjectionDelete(
                forceImmediateRefresh ? support.refreshRuntime() : support.readRuntime(), id);
    }

    private <P> void safeProjectionUpsert(RedisProjectionRuntime<P, ID> runtime, P projection) {
        runtime.upsert(projection);
    }

    private <P> void safeProjectionUpsertBatch(
            RedisProjectionRuntime<P, ID> runtime, Collection<P> projections) {
        runtime.upsertBatch(projections);
    }

    private <P> void safeProjectionWarmUpsertBatch(
            RedisProjectionRuntime<P, ID> runtime, Collection<P> projections) {
        runtime.upsertWarmBatch(projections);
    }

    private <P> void safeProjectionDelete(RedisProjectionRuntime<P, ID> runtime, ID id) {
        runtime.delete(id);
    }

    @SuppressWarnings("unchecked")
    private <P> ProjectionSupport<T, ID, P> projectionSupport(
            EntityProjectionBinding<T, P, ID> binding) {
        return (ProjectionSupport<T, ID, P>)
                projectionSupportCache.computeIfAbsent(
                        binding.projection().name(), ignored -> createProjectionSupport(binding));
    }

    private <P> ProjectionSupport<T, ID, P> createProjectionSupport(
            EntityProjectionBinding<T, P, ID> binding) {
        ProjectionEntityMetadata<P, ID> projectionMetadata =
                new ProjectionEntityMetadata<>(metadata, binding.projection());
        ProjectionEntityCodec<P, ID> projectionCodec =
                new ProjectionEntityCodec<>(binding.projection());
        QueryIndexConfig projectionQueryIndexConfig = projectionQueryIndexConfig();
        RedisQueryIndexManager<P, ID> foregroundProjectionQueryIndexManager =
                new RedisQueryIndexManager<>(
                        jedis,
                        projectionMetadata,
                        projectionCodec,
                        keyStrategy,
                        entityRegistry,
                        projectionQueryIndexConfig,
                        relationConfig,
                        queryEvaluator,
                        producerGuard);
        RedisProjectionRuntime<P, ID> readRuntime =
                new RedisProjectionRuntime<>(
                        jedis,
                        projectionMetadata,
                        projectionCodec,
                        keyStrategy,
                        cachePolicy,
                        foregroundProjectionQueryIndexManager,
                        binding);
        RedisProjectionRuntime<P, ID> refreshRuntime = readRuntime;
        if (backgroundJedis != null && backgroundJedis != jedis) {
            RedisQueryIndexManager<P, ID> backgroundProjectionQueryIndexManager =
                    new RedisQueryIndexManager<>(
                            backgroundJedis,
                            projectionMetadata,
                            projectionCodec,
                            keyStrategy,
                            entityRegistry,
                            projectionQueryIndexConfig,
                            relationConfig,
                            queryEvaluator,
                            producerGuard);
            refreshRuntime =
                    new RedisProjectionRuntime<>(
                            backgroundJedis,
                            projectionMetadata,
                            projectionCodec,
                            keyStrategy,
                            cachePolicy,
                            backgroundProjectionQueryIndexManager,
                            binding);
        }
        readRuntime.withAsyncQueue(projectionRefreshQueue);
        refreshRuntime.withAsyncQueue(projectionRefreshQueue);
        return new ProjectionSupport<>(binding, readRuntime, refreshRuntime);
    }

    private QueryIndexConfig projectionQueryIndexConfig() {
        return QueryIndexConfig.builder()
                .exactIndexEnabled(queryIndexConfig.exactIndexEnabled())
                .rangeIndexEnabled(queryIndexConfig.rangeIndexEnabled())
                .prefixIndexEnabled(queryIndexConfig.prefixIndexEnabled())
                .textIndexEnabled(queryIndexConfig.textIndexEnabled())
                .plannerStatisticsEnabled(false)
                .plannerStatisticsPersisted(false)
                .plannerStatisticsTtlMillis(queryIndexConfig.plannerStatisticsTtlMillis())
                .plannerStatisticsSampleSize(queryIndexConfig.plannerStatisticsSampleSize())
                .learnedStatisticsEnabled(false)
                .learnedStatisticsWeight(queryIndexConfig.learnedStatisticsWeight())
                .cacheWarmingEnabled(false)
                .rangeHistogramBuckets(queryIndexConfig.rangeHistogramBuckets())
                .prefixMaxLength(queryIndexConfig.prefixMaxLength())
                .textTokenMinLength(queryIndexConfig.textTokenMinLength())
                .textTokenMaxLength(queryIndexConfig.textTokenMaxLength())
                .textMaxTokensPerValue(queryIndexConfig.textMaxTokensPerValue())
                .maxMaterializedCandidateIds(queryIndexConfig.maxMaterializedCandidateIds())
                .build();
    }

    private <P> Optional<P> loadProjectionFromBaseEntityPayload(
            String rawId, EntityProjection<T, P, ID> projection) {
        List<String> values =
                jedis.mget(
                        keyStrategy.entityKey(metadata.redisNamespace(), rawId),
                        keyStrategy.tombstoneKey(metadata.redisNamespace(), rawId));
        if (values.get(1) != null || values.get(0) == null) {
            return Optional.empty();
        }
        T entity = codec.fromRedisValue(values.get(0));
        return Optional.ofNullable(projection.projector().apply(entity));
    }

    private <P> Map<String, P> loadProjectionMapFromBaseEntityPayload(
            Collection<String> rawIds, EntityProjection<T, P, ID> projection) {
        if (rawIds.isEmpty()) {
            return Map.of();
        }
        List<String> ids = new ArrayList<>(rawIds);
        List<String> entityKeys =
                ids.stream()
                        .map(id -> keyStrategy.entityKey(metadata.redisNamespace(), id))
                        .toList();
        List<String> tombstoneKeys =
                ids.stream()
                        .map(id -> keyStrategy.tombstoneKey(metadata.redisNamespace(), id))
                        .toList();
        List<String> values = mgetEntityAndTombstones(entityKeys, tombstoneKeys);
        LinkedHashMap<String, P> projections = new LinkedHashMap<>();
        for (int index = 0; index < ids.size(); index++) {
            if (values.get(ids.size() + index) != null || values.get(index) == null) {
                continue;
            }
            T entity = codec.fromRedisValue(values.get(index));
            P projected = projection.projector().apply(entity);
            if (projected != null) {
                projections.put(ids.get(index), projected);
            }
        }
        return projections;
    }

    private <P> List<P> projectQueryFromBaseEntities(
            QuerySpec querySpec, EntityProjection<T, P, ID> projection) {
        List<T> entities = query(querySpec);
        ArrayList<P> projections = new ArrayList<>(entities.size());
        for (T entity : entities) {
            P projected = projection.projector().apply(entity);
            if (projected != null) {
                projections.add(projected);
            }
        }
        return List.copyOf(projections);
    }

    private int compareBySorts(
            Map<String, Object> leftColumns,
            Map<String, Object> rightColumns,
            List<QuerySort> sorts) {
        for (QuerySort sort : sorts) {
            int result = queryEvaluator.compareMaps(leftColumns, rightColumns, sort);
            if (result != 0) {
                return result;
            }
        }
        return 0;
    }

    private int compareEntitiesBySorts(T left, T right, List<QuerySort> sorts) {
        for (QuerySort sort : sorts) {
            int result = queryEvaluator.compareColumns(left, right, codec, sort);
            if (result != 0) return result;
        }
        return 0;
    }

    private void recordRedisRead(long startedAtNanos) {
        if (performanceCollector == null) {
            return;
        }
        performanceCollector.recordRedisRead((System.nanoTime() - startedAtNanos) / 1_000L);
    }

    private void recordRedisWrite(long startedAtNanos) {
        if (performanceCollector == null) {
            return;
        }
        performanceCollector.recordRedisWrite((System.nanoTime() - startedAtNanos) / 1_000L);
    }

    private record ProjectionSupport<T, ID, P>(
            EntityProjectionBinding<T, P, ID> binding,
            RedisProjectionRuntime<P, ID> readRuntime,
            RedisProjectionRuntime<P, ID> refreshRuntime) {}
}
