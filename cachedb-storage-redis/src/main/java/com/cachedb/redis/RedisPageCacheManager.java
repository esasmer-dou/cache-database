package com.reactor.cachedb.redis;

import com.reactor.cachedb.core.cache.CacheAdmissionSource;
import com.reactor.cachedb.core.cache.CachePolicy;
import com.reactor.cachedb.core.cache.PageWindow;
import com.reactor.cachedb.core.config.ReadShapeGuardrailConfig;
import com.reactor.cachedb.core.guardrail.ReadShapeGuardrails;
import com.reactor.cachedb.core.model.EntityCodec;
import com.reactor.cachedb.core.model.EntityMetadata;
import com.reactor.cachedb.core.queue.StoragePerformanceCollector;
import com.reactor.cachedb.core.route.RouteCacheContext;
import com.reactor.cachedb.core.route.RouteCacheContract;
import com.reactor.cachedb.core.route.TenantCacheQuota;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import redis.clients.jedis.JedisPooled;
import redis.clients.jedis.params.SetParams;

public final class RedisPageCacheManager<T, ID> {

    private static final long TENANT_ADMISSION_LOCK_MILLIS = 30_000L;
    private static final String RELEASE_LOCK_SCRIPT =
            """
            if redis.call('GET', KEYS[1]) == ARGV[1] then
                return redis.call('DEL', KEYS[1])
            end
            return 0
            """;

    /**
     * Single-RTT atomic fast path for tenant quota admission when no distributed lock is active,
     * no cross-tenant transfer occurs, and no eviction is required.
     *
     * <p>KEYS: [1]=tenantSetKey, [2]=payloadBytesKey, [3]=ownerKey, [4]=lockKey
     * <p>ARGV: [1]=id, [2]=nowMs, [3]=incomingBytes, [4]=maxHotRows, [5]=memoryBudgetBytes,
     *          [6]=evictOnBreach(0|1), [7]=encodedOwner
     * <p>Returns: 1 (admitted+reserved), 0 (denied without eviction), -2 (fallback to locked path).
     */
    private static final String ATOMIC_TENANT_ADMIT_SCRIPT =
            """
            local snap = redis.call('MGET', KEYS[4], KEYS[3], KEYS[2])
            if snap[1] then return -2 end
            local owner = snap[2]
            local prevBytes = 0
            if owner then
                local nl1 = string.find(owner, '\\n', 1, true)
                local prevSet = nl1 and string.sub(owner, 1, nl1 - 1) or owner
                if prevSet ~= KEYS[1] then return -2 end
                if nl1 then
                    local nl2 = string.find(owner, '\\n', nl1 + 1, true)
                    if nl2 then
                        prevBytes = tonumber(string.sub(owner, nl2 + 1)) or 0
                    end
                end
            end
            local id = ARGV[1]
            local already = redis.call('ZSCORE', KEYS[1], id) ~= false
            local maxRows = tonumber(ARGV[4])
            local evict = ARGV[6] == '1'
            local sz = nil
            if (not already) and maxRows > 0 then
                sz = redis.call('ZCARD', KEYS[1])
                if sz >= maxRows then
                    return evict and -2 or 0
                end
            end
            local incoming = tonumber(ARGV[3])
            local memBudget = tonumber(ARGV[5])
            local nearBudget = false
            if memBudget > 0 then
                local curPayload = tonumber(snap[3] or '0') or 0
                local basePayload = curPayload - prevBytes
                if basePayload < 0 then basePayload = 0 end
                if sz == nil then sz = redis.call('ZCARD', KEYS[1]) end
                local estOverhead = sz * 112 + 256
                local projected = basePayload + incoming + estOverhead
                if projected >= math.floor(memBudget * 0.85) then
                    nearBudget = true
                    local m1 = redis.pcall('MEMORY', 'USAGE', KEYS[1])
                    local m2 = redis.pcall('MEMORY', 'USAGE', KEYS[2])
                    local overhead = (type(m1) == 'number' and m1 or 0) + (type(m2) == 'number' and m2 or 0)
                    if basePayload + incoming + overhead > memBudget then
                        return evict and -2 or 0
                    end
                end
            end
            redis.call('ZADD', KEYS[1], tonumber(ARGV[2]), id)
            local delta = incoming - prevBytes
            if delta ~= 0 then
                local updated = redis.call('INCRBY', KEYS[2], delta)
                if updated < 0 then redis.call('SET', KEYS[2], '0') end
            end
            if not owner or delta ~= 0 then
                redis.call('SET', KEYS[3], ARGV[7])
            end
            return nearBudget and 1 or 2
            """;

    private static final int TENANT_BATCH_ADMIT_CHUNK = 256;

    /**
     * Single-RTT atomic batch fast path for tenant quota admission across multiple rows of the same
     * tenant when no distributed lock is active, no cross-tenant transfer occurs, and the entire
     * chunk fits within row and memory budgets without eviction.
     *
     * <p>KEYS: [1]=lockKey, [2]=tenantSetKey, [3]=payloadBytesKey, [4..3+n]=ownerKeys
     * <p>ARGV: [1]=nowMs, [2]=maxHotRows, [3]=memoryBudgetBytes, [4]=count,
     *          then pairs (id, incomingBytes) for i=1..count.
     * <p>Returns: 1 (all admitted+reserved), -2 (fallback to per-row admission/eviction).
     */
    private static final String ATOMIC_TENANT_ADMIT_BATCH_SCRIPT =
            """
            if redis.call('EXISTS', KEYS[1]) == 1 then return -2 end
            local count = tonumber(ARGV[4])
            if not count or count < 1 then return 1 end
            local readKeys = {KEYS[3]}
            for i = 1, count do readKeys[i + 1] = KEYS[3 + i] end
            local snap = redis.call('MGET', unpack(readKeys))
            local curPayload = tonumber(snap[1] or '0') or 0
            local prefix = KEYS[2] .. '\\n' .. KEYS[3] .. '\\n'
            local initPrev = {}
            local hasOwner = {}
            for i = 1, count do
                local owner = snap[i + 1]
                local prevBytes = 0
                if owner then
                    hasOwner[i] = true
                    local nl1 = string.find(owner, '\\n', 1, true)
                    local prevSet = nl1 and string.sub(owner, 1, nl1 - 1) or owner
                    if prevSet ~= KEYS[2] then return -2 end
                    if nl1 then
                        local nl2 = string.find(owner, '\\n', nl1 + 1, true)
                        if nl2 then
                            prevBytes = tonumber(string.sub(owner, nl2 + 1)) or 0
                        end
                    end
                else
                    hasOwner[i] = false
                end
                initPrev[i] = prevBytes
            end
            local seenId = {}
            local uniqIds = {}
            local uniqCount = 0
            local prevMap = {}
            local totalDelta = 0
            for i = 1, count do
                local id = ARGV[4 + (i - 1) * 2 + 1]
                local incoming = tonumber(ARGV[4 + (i - 1) * 2 + 2]) or 1
                if not seenId[id] then
                    seenId[id] = true
                    uniqCount = uniqCount + 1
                    uniqIds[uniqCount] = id
                end
                local prev = prevMap[id]
                if prev == nil then prev = initPrev[i] end
                totalDelta = totalDelta + (incoming - prev)
                prevMap[id] = incoming
            end
            local newMembers = 0
            local zmOk = true
            for i = 1, uniqCount, 500 do
                local last = math.min(i + 499, uniqCount)
                if zmOk then
                    local scores = redis.pcall('ZMSCORE', KEYS[2], unpack(uniqIds, i, last))
                    if type(scores) == 'table' then
                        for j = 1, #scores do
                            if scores[j] == false then newMembers = newMembers + 1 end
                        end
                    else
                        zmOk = false
                        for j = i, last do
                            if redis.call('ZSCORE', KEYS[2], uniqIds[j]) == false then newMembers = newMembers + 1 end
                        end
                    end
                else
                    for j = i, last do
                        if redis.call('ZSCORE', KEYS[2], uniqIds[j]) == false then newMembers = newMembers + 1 end
                    end
                end
            end
            local maxRows = tonumber(ARGV[2]) or 0
            local sz = nil
            if maxRows > 0 and newMembers > 0 then
                sz = redis.call('ZCARD', KEYS[2])
                if sz + newMembers > maxRows then return -2 end
            end
            local nextPayload = curPayload + totalDelta
            if nextPayload < 0 then nextPayload = 0 end
            local memBudget = tonumber(ARGV[3]) or 0
            local nearBudget = false
            if memBudget > 0 then
                if sz == nil then sz = redis.call('ZCARD', KEYS[2]) end
                local estOverhead = (sz + newMembers) * 112 + 256
                if nextPayload + estOverhead >= math.floor(memBudget * 0.85) then
                    nearBudget = true
                    local m1 = redis.pcall('MEMORY', 'USAGE', KEYS[2])
                    local m2 = redis.pcall('MEMORY', 'USAGE', KEYS[3])
                    local overhead = (type(m1) == 'number' and m1 or 0) + (type(m2) == 'number' and m2 or 0)
                    if nextPayload + overhead > memBudget then return -2 end
                end
            end
            local ts = ARGV[1]
            local zargs = {}
            local zk = 1
            local msetArgs = {}
            local mk = 1
            for i = 1, count do
                local id = ARGV[4 + (i - 1) * 2 + 1]
                local incoming = tonumber(ARGV[4 + (i - 1) * 2 + 2]) or 1
                zargs[zk] = ts; zargs[zk + 1] = id; zk = zk + 2
                if (not hasOwner[i]) or incoming ~= initPrev[i] then
                    msetArgs[mk] = KEYS[3 + i]
                    msetArgs[mk + 1] = prefix .. tostring(prevMap[id])
                    mk = mk + 2
                end
            end
            redis.call('ZADD', KEYS[2], unpack(zargs))
            if nextPayload ~= curPayload then
                redis.call('SET', KEYS[3], tostring(nextPayload))
            end
            if mk > 1 then
                redis.call('MSET', unpack(msetArgs))
            end
            return nearBudget and 1 or 2
            """;

    /**
     * Single-RTT atomic fast path for post-write/read tenant hot-set access touch and memory
     * reconciliation when no distributed lock is active, ownership matches, and budget is respected.
     *
     * <p>KEYS: [1]=tenantSetKey, [2]=payloadBytesKey, [3]=ownerKey, [4]=lockKey, [5]=entityKey
     * <p>ARGV: [1]=id, [2]=nowMs, [3]=fallbackPayloadBytes, [4]=memoryBudgetBytes
     * <p>Returns: 1 (updated), -2 (fallback to locked path).
     */
    private static final String ATOMIC_TENANT_TOUCH_SCRIPT =
            """
            local snap = redis.call('MGET', KEYS[4], KEYS[3], KEYS[2])
            if snap[1] then return -2 end
            local owner = snap[2]
            local prefix = KEYS[1] .. '\\n' .. KEYS[2] .. '\\n'
            if (not owner) or string.sub(owner, 1, #prefix) ~= prefix then return -2 end
            local prevBytes = tonumber(string.sub(owner, #prefix + 1))
            if not prevBytes then return -2 end
            local slen = redis.call('STRLEN', KEYS[5])
            local incoming = (type(slen) == 'number' and slen > 0) and (slen + 128) or tonumber(ARGV[3])
            if not incoming or incoming < 1 then incoming = 1 end
            local curPayload = tonumber(snap[3] or '0') or 0
            local nextPayload = curPayload - prevBytes + incoming
            if nextPayload < 0 then nextPayload = 0 end
            local memBudget = tonumber(ARGV[4])
            if memBudget > 0 then
                local sz = redis.call('ZCARD', KEYS[1])
                local estOverhead = sz * 112 + 256
                if nextPayload + estOverhead >= math.floor(memBudget * 0.85) then
                    local measured = redis.pcall('MEMORY', 'USAGE', KEYS[5])
                    if type(measured) == 'number' and measured > 0 then
                        incoming = measured
                        nextPayload = curPayload - prevBytes + incoming
                        if nextPayload < 0 then nextPayload = 0 end
                    end
                    local m1 = redis.pcall('MEMORY', 'USAGE', KEYS[1])
                    local m2 = redis.pcall('MEMORY', 'USAGE', KEYS[2])
                    local overhead = (type(m1) == 'number' and m1 or 0) + (type(m2) == 'number' and m2 or 0)
                    if nextPayload + overhead > memBudget then
                        return -2
                    end
                end
            end
            redis.call('ZADD', KEYS[1], tonumber(ARGV[2]), ARGV[1])
            if incoming ~= prevBytes then
                redis.call('SET', KEYS[2], tostring(nextPayload))
                redis.call('SET', KEYS[3], prefix .. tostring(incoming))
            end
            return 1
            """;

    private final RedisClientOperations jedis;
    private final EntityMetadata<T, ID> metadata;
    private final EntityCodec<T> codec;
    private final CachePolicy cachePolicy;
    private final RedisKeyStrategy keyStrategy;
    private final RedisHotSetManager hotSetManager;
    private final RedisQueryIndexManager<T, ID> queryIndexManager;
    private final RedisProducerGuard producerGuard;
    private final ReadShapeGuardrailConfig readShapeGuardrailConfig;
    private final StoragePerformanceCollector performanceCollector;
    private final ThreadLocal<Set<String>> heldTenantLocks = ThreadLocal.withInitial(HashSet::new);

    public RedisPageCacheManager(
            JedisPooled jedis,
            EntityMetadata<T, ID> metadata,
            EntityCodec<T> codec,
            CachePolicy cachePolicy,
            RedisKeyStrategy keyStrategy,
            RedisHotSetManager hotSetManager,
            RedisQueryIndexManager<T, ID> queryIndexManager,
            RedisProducerGuard producerGuard,
            ReadShapeGuardrailConfig readShapeGuardrailConfig) {
        this(
                JedisPooledOperations.of(jedis),
                metadata,
                codec,
                cachePolicy,
                keyStrategy,
                hotSetManager,
                queryIndexManager,
                producerGuard,
                readShapeGuardrailConfig);
    }

    public RedisPageCacheManager(
            RedisClientOperations jedis,
            EntityMetadata<T, ID> metadata,
            EntityCodec<T> codec,
            CachePolicy cachePolicy,
            RedisKeyStrategy keyStrategy,
            RedisHotSetManager hotSetManager,
            RedisQueryIndexManager<T, ID> queryIndexManager,
            RedisProducerGuard producerGuard,
            ReadShapeGuardrailConfig readShapeGuardrailConfig) {
        this(
                jedis,
                metadata,
                codec,
                cachePolicy,
                keyStrategy,
                hotSetManager,
                queryIndexManager,
                producerGuard,
                readShapeGuardrailConfig,
                null);
    }

    public RedisPageCacheManager(
            JedisPooled jedis,
            EntityMetadata<T, ID> metadata,
            EntityCodec<T> codec,
            CachePolicy cachePolicy,
            RedisKeyStrategy keyStrategy,
            RedisHotSetManager hotSetManager,
            RedisQueryIndexManager<T, ID> queryIndexManager,
            RedisProducerGuard producerGuard,
            ReadShapeGuardrailConfig readShapeGuardrailConfig,
            StoragePerformanceCollector performanceCollector) {
        this(
                JedisPooledOperations.of(jedis),
                metadata,
                codec,
                cachePolicy,
                keyStrategy,
                hotSetManager,
                queryIndexManager,
                producerGuard,
                readShapeGuardrailConfig,
                performanceCollector);
    }

    public RedisPageCacheManager(
            RedisClientOperations jedis,
            EntityMetadata<T, ID> metadata,
            EntityCodec<T> codec,
            CachePolicy cachePolicy,
            RedisKeyStrategy keyStrategy,
            RedisHotSetManager hotSetManager,
            RedisQueryIndexManager<T, ID> queryIndexManager,
            RedisProducerGuard producerGuard,
            ReadShapeGuardrailConfig readShapeGuardrailConfig,
            StoragePerformanceCollector performanceCollector) {
        this.jedis = jedis;
        this.metadata = metadata;
        com.reactor.cachedb.core.crypto.EncryptedStorageChecks.requireBound(metadata, codec);
        this.codec = com.reactor.cachedb.core.codec.PayloadEntityCodec.wrap(codec, metadata,
                Math.max(metadata.compressionThresholdBytes(), cachePolicy.compressionThresholdBytes()));
        this.cachePolicy = cachePolicy;
        this.recentTouches = new com.reactor.cachedb.core.cache.RecentTouchFilter(cachePolicy.recentTouchSlots());
        this.keyStrategy = keyStrategy;
        this.hotSetManager = hotSetManager;
        this.queryIndexManager = queryIndexManager;
        this.producerGuard = producerGuard;
        this.readShapeGuardrailConfig = readShapeGuardrailConfig;
        this.performanceCollector = performanceCollector;
    }

    public void recordEntityAccess(ID id) {
        RouteCacheContract contract = RouteCacheContext.currentContract();
        CachePolicy policy = effectiveCachePolicy();
        boolean debounce = contract == null || !contract.tenantQuota().bounded();
        if (debounce && !recentTouches.acquire(id, policy.accessDebounceMillis())) return;
        try { recordEntityAccess(id, null, 0L); }
        catch (RuntimeException failure) { recentTouches.forget(id); throw failure; }
    }

    private static final int MAX_PENDING_ASYNC_TOUCHES = 4096;
    private static final int ASYNC_TOUCH_DRAIN_BATCH = 256;
    private final com.reactor.cachedb.core.cache.RecentTouchFilter recentTouches;
    private final java.util.concurrent.ConcurrentLinkedQueue<ID> pendingAsyncTouches =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final java.util.concurrent.atomic.AtomicInteger pendingAsyncTouchCount =
            new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.concurrent.atomic.AtomicBoolean asyncTouchDraining =
            new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * Non-blocking hot-set touch hint for coalesced async point-read delivery callbacks.
     * When debounced ({@code accessDebounceMillis > 0}) and unbounded by a tenant quota,
     * enqueues the touch into a bounded ring drained asynchronously via 1-RTT {@code recordAccessBatch},
     * preventing synchronous per-hit {@code ZADD} RTTs inside {@code RedisReadCoalescer.deliverBatch}.
     */
    void recordEntityAccessAsync(ID id) {
        if (producerGuard != null && producerGuard.shouldShedHotSetTracking(metadata.redisNamespace())) return;
        RouteCacheContract contract = RouteCacheContext.currentContract();
        CachePolicy policy = effectiveCachePolicy();
        if (policy.hotEntityLimit() == CachePolicy.DISABLED) return;
        boolean canDecouple = (contract == null || !contract.tenantQuota().bounded())
                && policy.accessDebounceMillis() > 0L;
        if (!canDecouple) {
            recordEntityAccess(id);
            return;
        }
        if (!recentTouches.acquire(id, policy.accessDebounceMillis())) {
            return;
        }
        int count = pendingAsyncTouchCount.incrementAndGet();
        if (count > MAX_PENDING_ASYNC_TOUCHES) {
            pendingAsyncTouchCount.decrementAndGet();
            recentTouches.forget(id);
            return;
        }
        pendingAsyncTouches.add(id);
        scheduleAsyncTouchDrain(policy);
    }

    private void scheduleAsyncTouchDrain(CachePolicy policy) {
        if (!asyncTouchDraining.compareAndSet(false, true)) {
            return;
        }
        try {
            Thread.ofVirtual()
                    .name("cachedb-async-touch-drain")
                    .inheritInheritableThreadLocals(false)
                    .start(() -> drainAsyncTouches(policy));
        } catch (RuntimeException | Error failed) {
            asyncTouchDraining.set(false);
        }
    }

    private void drainAsyncTouches(CachePolicy policy) {
        try {
            java.util.ArrayList<ID> batch = new java.util.ArrayList<>(64);
            while (true) {
                batch.clear();
                while (batch.size() < ASYNC_TOUCH_DRAIN_BATCH) {
                    ID next = pendingAsyncTouches.poll();
                    if (next == null) break;
                    pendingAsyncTouchCount.decrementAndGet();
                    batch.add(next);
                }
                if (batch.isEmpty()) {
                    asyncTouchDraining.set(false);
                    if (pendingAsyncTouches.isEmpty() || !asyncTouchDraining.compareAndSet(false, true)) {
                        return;
                    }
                    continue;
                }
                if (producerGuard != null && producerGuard.shouldShedHotSetTracking(metadata.redisNamespace())) {
                    continue;
                }
                try {
                    List<String> evicted = hotSetManager.recordAccessBatch(metadata.redisNamespace(), batch, policy);
                    recordEviction(evicted.size());
                    if (!evicted.isEmpty()) {
                        removeEvictedEntitiesBatch(evicted);
                    }
                } catch (RuntimeException | Error failure) {
                    for (int i = 0; i < batch.size(); i++) {
                        recentTouches.forget(batch.get(i));
                    }
                }
            }
        } finally {
            asyncTouchDraining.set(false);
        }
    }

    void recordEntityAccessBatchAsync(java.util.Collection<ID> ids) {
        if (ids == null || ids.isEmpty()) return;
        if (producerGuard != null && producerGuard.shouldShedHotSetTracking(metadata.redisNamespace())) return;
        RouteCacheContract contract = RouteCacheContext.currentContract();
        CachePolicy policy = effectiveCachePolicy();
        if (policy.hotEntityLimit() == CachePolicy.DISABLED) return;
        boolean canDecouple = (contract == null || !contract.tenantQuota().bounded())
                && policy.accessDebounceMillis() > 0L;
        if (!canDecouple) {
            recordEntityAccessBatch(ids);
            return;
        }
        long windowMillis = policy.accessDebounceMillis();
        boolean enqueued = false;
        for (ID id : ids) {
            if (!recentTouches.acquire(id, windowMillis)) {
                continue;
            }
            int count = pendingAsyncTouchCount.incrementAndGet();
            if (count > MAX_PENDING_ASYNC_TOUCHES) {
                pendingAsyncTouchCount.decrementAndGet();
                recentTouches.forget(id);
                break;
            }
            pendingAsyncTouches.add(id);
            enqueued = true;
        }
        if (enqueued) {
            scheduleAsyncTouchDrain(policy);
        }
    }

    void completeInLuaHotSet(
            java.util.Collection<ID> ids,
            List<String> evicted,
            CachePolicy policy) {
        if (evicted != null && !evicted.isEmpty()) {
            recordEviction(evicted.size());
            removeEvictedEntitiesBatch(evicted);
        }
        markRecentTouches(ids, policy);
    }

    public void recordEntityAccessBatch(java.util.Collection<ID> ids) {
        if (ids.isEmpty()) return;
        if (producerGuard != null && producerGuard.shouldShedHotSetTracking(metadata.redisNamespace())) return;
        RouteCacheContract contract = RouteCacheContext.currentContract();
        CachePolicy policy = effectiveCachePolicy();
        if (policy.hotEntityLimit() == CachePolicy.DISABLED) return;
        boolean debounce = (contract == null || !contract.tenantQuota().bounded())
                && policy.accessDebounceMillis() > 0L;
        java.util.Collection<ID> target = ids;
        java.util.ArrayList<ID> acquired = null;
        if (debounce) {
            long windowMillis = policy.accessDebounceMillis();
            for (ID id : ids) {
                if (recentTouches.acquire(id, windowMillis)) {
                    if (acquired == null) {
                        acquired = new java.util.ArrayList<>(ids.size());
                    }
                    acquired.add(id);
                }
            }
            if (acquired == null) {
                return;
            }
            target = acquired;
        }
        try {
            List<String> evicted = hotSetManager.recordAccessBatch(metadata.redisNamespace(), target, policy);
            recordEviction(evicted.size());
            if (!evicted.isEmpty()) {
                removeEvictedEntitiesBatch(evicted);
            }
        } catch (RuntimeException failure) {
            if (acquired != null) {
                for (ID id : acquired) {
                    recentTouches.forget(id);
                }
            }
            throw failure;
        }
    }

    private void recordEntityAccessBatchUnthrottled(java.util.Collection<ID> ids) {
        if (ids.isEmpty()) return;
        if (producerGuard != null && producerGuard.shouldShedHotSetTracking(metadata.redisNamespace())) return;
        CachePolicy policy = effectiveCachePolicy();
        if (policy.hotEntityLimit() == CachePolicy.DISABLED) return;
        List<String> evicted = hotSetManager.recordAccessBatch(metadata.redisNamespace(), ids, policy);
        recordEviction(evicted.size());
        if (!evicted.isEmpty()) {
            removeEvictedEntitiesBatch(evicted);
        }
        if (policy.accessDebounceMillis() > 0L) {
            long windowMillis = policy.accessDebounceMillis();
            for (ID id : ids) {
                recentTouches.acquire(id, windowMillis);
            }
        }
    }

    static final int TENANT_DENIED = 0;
    static final int TENANT_ADMITTED_NEEDS_TOUCH = 1;
    static final int TENANT_ADMITTED_EXACT = 2;

    boolean canFuseGlobalHotSet(CachePolicy policy) {
        if (producerGuard != null && producerGuard.shouldShedHotSetTracking(metadata.redisNamespace())) {
            return false;
        }
        return policy.hotEntityLimit() == CachePolicy.DISABLED || policy.hotEntityLimit() > 0;
    }

    boolean canFuseWriteAccess(CachePolicy policy) {
        if (!canFuseGlobalHotSet(policy)) {
            return false;
        }
        RouteCacheContract contract = RouteCacheContext.currentContract();
        return contract == null || !contract.tenantQuota().bounded();
    }

    RedisHotSetManager.PipelinedAccessHandle appendFusedWriteAccessHandle(
            redis.clients.jedis.AbstractPipeline pipeline,
            java.util.Collection<ID> ids,
            CachePolicy policy) {
        if (ids == null || ids.isEmpty()) {
            return RedisHotSetManager.PipelinedAccessHandle.HANDLED_NO_RESPONSE;
        }
        return hotSetManager.appendAccessBatchToPipelineHandle(pipeline, metadata.redisNamespace(), ids, policy);
    }

    boolean completeFusedWriteAccess(
            RedisHotSetManager.PipelinedAccessHandle handle,
            java.util.Collection<ID> ids,
            CachePolicy policy) {
        if (handle == null || !handle.executed) {
            return false;
        }
        if (handle.response != null) {
            List<String> evicted;
            try {
                evicted = RedisHotSetManager.parseEvicted(handle.response.get());
            } catch (redis.clients.jedis.exceptions.JedisNoScriptException missing) {
                evicted = hotSetManager.recordAccessBatch(metadata.redisNamespace(), ids, policy);
            } catch (redis.clients.jedis.exceptions.JedisAccessControlException denied) {
                String msg = denied.getMessage();
                if (msg != null && msg.toLowerCase(java.util.Locale.ROOT).contains("evalsha")) {
                    evicted = hotSetManager.recordAccessBatch(metadata.redisNamespace(), ids, policy);
                } else {
                    throw denied;
                }
            }
            recordEviction(evicted.size());
            if (!evicted.isEmpty()) {
                removeEvictedEntitiesBatch(evicted);
            }
        }
        markRecentTouches(ids, policy);
        return true;
    }

    void appendFusedWriteAccess(
            redis.clients.jedis.AbstractPipeline pipeline,
            java.util.Collection<ID> ids,
            CachePolicy policy) {
        appendFusedWriteAccessHandle(pipeline, ids, policy);
    }

    void markRecentTouches(java.util.Collection<ID> ids, CachePolicy policy) {
        if (ids == null || ids.isEmpty() || policy.accessDebounceMillis() <= 0L) {
            return;
        }
        long windowMillis = policy.accessDebounceMillis();
        for (ID id : ids) {
            recentTouches.acquire(id, windowMillis);
        }
    }

    public void recordEntityAccessBatch(Map<ID, Map<String, Object>> columns, Map<ID, Long> payloadBytes) {
        if (columns.size() > 10_000 || !payloadBytes.keySet().containsAll(columns.keySet()))
            throw new IllegalArgumentException("Invalid bounded entity access batch");
        recordEntityAccessBatchUnthrottled(columns.keySet());
        recordTenantAccessBatchOnly(columns, payloadBytes);
    }

    void recordTenantAccessBatchOnly(Map<ID, Map<String, Object>> columns, Map<ID, Long> payloadBytes) {
        if (columns == null || columns.isEmpty()) return;
        RouteCacheContract contract = RouteCacheContext.currentContract();
        if (contract != null && contract.tenantQuota().bounded()) {
            var quota = contract.tenantQuota();
            var tenants = new LinkedHashMap<Object, List<ID>>();
            columns.forEach((id, values) -> {
                Object tenant = columnValue(values, quota.tenantColumn());
                if (tenant != null) tenants.computeIfAbsent(tenant, ignored -> new ArrayList<>()).add(id);
            });
            tenants.forEach((tenant, ids) -> {
                String setKey = keyStrategy.tenantHotSetKey(metadata.redisNamespace(), quota.tenantColumn(), tenant);
                String bytesKey = keyStrategy.tenantHotPayloadBytesKey(metadata.redisNamespace(), quota.tenantColumn(), tenant);
                String lockKey = tenantAdmissionLockKey(setKey);
                var keys = new ArrayList<String>(3 + ids.size() * 2);
                keys.add(lockKey); keys.add(setKey); keys.add(bytesKey);
                var args = new ArrayList<String>(4 + ids.size());
                args.add(Long.toString(System.currentTimeMillis())); args.add(Long.toString(quota.memoryBudgetBytes()));
                args.add(Integer.toString(ids.size())); args.add("1");
                for (ID id : ids) {
                    keys.add(keyStrategy.tenantHotOwnerKey(metadata.redisNamespace(), id));
                    keys.add(keyStrategy.entityKey(metadata.redisNamespace(), id)); args.add(String.valueOf(id));
                }
                boolean sameSlot = true;
                if (jedis.clustered()) try { jedis.requireSameSlot(keys); } catch (IllegalArgumentException crossSlot) { sameSlot = false; }
                if (!sameSlot) { ids.forEach(id -> recordTenantAccess(id, columns.get(id), measuredPayloadBytes(id, payloadBytes.get(id)))); return; }
                // Lock-free 1-RTT fast path when no distributed admission lock is held and budget/ownership are intact.
                long fastCode = -2L;
                try {
                    Object raw = jedis.eval(TENANT_BATCH_TOUCH, keys, args);
                    if (raw instanceof Number num) {
                        fastCode = num.longValue();
                        if (fastCode == 1L) {
                            return;
                        }
                    }
                } catch (RuntimeException ignored) {
                    fastCode = -2L;
                }
                final long priorCode = fastCode;
                try {
                    withTenantAdmissionLock(setKey, () -> {
                        if (priorCode == -2L) {
                            args.set(3, "0");
                            Object lockedRaw = jedis.eval(TENANT_BATCH_TOUCH, keys, args);
                            if (lockedRaw instanceof Number n && n.longValue() == 1L) {
                                return null;
                            }
                        }
                        // Ownership changes and pressure retain the existing locked admission/eviction path.
                        for (ID id : ids) recordTenantAccessLocked(id, contract, quota, tenant,
                                setKey, bytesKey, measuredPayloadBytes(id, payloadBytes.get(id)));
                        return null;
                    });
                } catch (TenantAdmissionBusyException busy) { recordTenantAdmission(contract, String.valueOf(tenant), false); }
            });
        }
    }

    private static final String TENANT_BATCH_TOUCH = """
            if ARGV[4]=='1' and redis.call('EXISTS',KEYS[1])==1 then return -2 end
            local setKey=KEYS[2]
            local bytesKey=KEYS[3]
            local initialTotal=tonumber(redis.call('GET',bytesKey) or '0')
            local total=initialTotal
            local count=tonumber(ARGV[3])
            local prefix=setKey..string.char(10)..bytesKey..string.char(10)
            local sizes={}
            local prevSizes={}
            local chunk=256
            local idx=1
            while idx <= count do
              local stop=math.min(count, idx+chunk-1)
              local okeys={}
              local ok=1
              for i=idx,stop do okeys[ok]=KEYS[2*i+2]; ok=ok+1 end
              local owners=redis.call('MGET',unpack(okeys))
              for i=idx,stop do
                local owner=owners[i-idx+1]
                if not owner or string.sub(owner,1,#prefix) ~= prefix then return 0 end
                local previous=tonumber(string.sub(owner,#prefix+1))
                local slen=redis.call('STRLEN',KEYS[2*i+3])
                if not previous or not slen or slen <= 0 then return 0 end
                local measured=slen+128
                total=total-previous+measured
                sizes[i]=measured
                prevSizes[i]=previous
              end
              idx=stop+1
            end
            local budget=tonumber(ARGV[2])
            if total < 0 then return 0 end
            if budget > 0 then
              local sz=redis.call('ZCARD',setKey)
              local estOverhead=sz*112+256
              if total+estOverhead >= math.floor(budget*0.85) then
                total=initialTotal
                for i=1,count do
                  local m=redis.pcall('MEMORY','USAGE',KEYS[2*i+3])
                  if type(m)=='number' and m > 0 then sizes[i]=m end
                  total=total-prevSizes[i]+sizes[i]
                end
                local m1=redis.pcall('MEMORY','USAGE',setKey)
                local m2=redis.pcall('MEMORY','USAGE',bytesKey)
                local overhead=(type(m1)=='number' and m1 or 0)+(type(m2)=='number' and m2 or 0)
                if total < 0 or total+overhead > budget then return 0 end
              end
            end
            local ts=ARGV[1]
            local zchunk=500
            idx=1
            while idx <= count do
              local stop=math.min(count, idx+zchunk-1)
              local zargs={}
              local k=1
              for i=idx,stop do
                zargs[k]=ts; zargs[k+1]=ARGV[i+4]; k=k+2
              end
              redis.call('ZADD',setKey,unpack(zargs))
              idx=stop+1
            end
            local msetArgs={}
            local mk=1
            for i=1,count do
              if sizes[i] ~= prevSizes[i] then
                msetArgs[mk]=KEYS[2*i+2]
                msetArgs[mk+1]=prefix..tostring(sizes[i])
                mk=mk+2
                if mk > 512 then
                  redis.call('MSET',unpack(msetArgs))
                  msetArgs={}; mk=1
                end
              end
            end
            if mk > 1 then
              redis.call('MSET',unpack(msetArgs))
            end
            if total ~= initialTotal then
              redis.call('SET',bytesKey,tostring(total))
            end
            return 1
            """;

    public void recordEntityAccess(ID id, Map<String, Object> columns) {
        recordEntityAccess(id, columns, 0L);
    }

    public void recordEntityAccess(ID id, Map<String, Object> columns, long payloadBytesFallback) {
        if (producerGuard != null
                && producerGuard.shouldShedHotSetTracking(metadata.redisNamespace())) {
            return;
        }
        List<String> evictedIds =
                hotSetManager.recordAccess(metadata.redisNamespace(), id, effectiveCachePolicy());
        recordEviction(evictedIds.size());
        if (!evictedIds.isEmpty()) {
            removeEvictedEntitiesBatch(evictedIds);
        }
        recordTenantAccessOnly(id, columns, payloadBytesFallback);
    }

    void recordTenantAccessOnly(ID id, Map<String, Object> columns, long payloadBytesFallback) {
        RouteCacheContract contract = RouteCacheContext.currentContract();
        if (columns != null && !columns.isEmpty() && contract != null && contract.tenantQuota().bounded()) {
            if (!tryRecordTenantAccessAtomic(id, columns, contract, payloadBytesFallback)) {
                recordTenantAccess(id, columns, measuredPayloadBytes(id, payloadBytesFallback));
            }
        }
    }

    public void cacheEntity(T entity, String encoded) {
        cacheEntity(entity, encoded, CacheAdmissionSource.WRITE);
    }

    public void cacheEntity(T entity, String encoded, CacheAdmissionSource source) {
        if (!queryIndexManager.hasCompositeSortIndexes()) { cacheEntityUnfenced(entity, encoded, source); return; }
        queryIndexManager.withCompositeMutation(() -> { cacheEntityUnfenced(entity, encoded, source); return null; });
    }

    private void cacheEntityUnfenced(T entity, String encoded, CacheAdmissionSource source) {
        CachePolicy effectiveCachePolicy = effectiveCachePolicy();
        ID id = metadata.idAccessor().apply(entity);
        Map<String, Object> columns = com.reactor.cachedb.core.model.DirectEntityColumnMap.viewOrColumns(entity, metadata, codec);
        queryIndexManager.validateCompositeValues(columns);
        long estimatedPayloadBytes = estimatePayloadBytes(encoded);
        if (!shouldCacheEntity(columns, source, effectiveCachePolicy)
                || !allowTenantQuota(id, columns, estimatedPayloadBytes)) {
            if (effectiveCachePolicy.hotPolicy().evictWhenRejected()) {
                removeEntity(id);
            }
            return;
        }
        String entityKey = keyStrategy.entityKey(metadata.redisNamespace(), id);
        if (effectiveCachePolicy.entityTtlSeconds() > 0) {
            jedis.commands().setex(entityKey, effectiveCachePolicy.entityTtlSeconds(), encoded);
        } else {
            jedis.commands().set(entityKey, encoded);
        }
        queryIndexManager.reindex(entity);
        recordEntityAccess(id, columns, estimatedPayloadBytes);
    }

    void bulkDeleteObserved(java.util.Collection<ID> ids) {
        for (ID id : ids) recentTouches.forget(id);
    }

    /** pages must be the sealed complete page manifest, including the actual LIST/ZSET schema. */
    public RedisPurgeTarget purgeTarget(List<RedisPurgeTarget.Page> pages) {
        return new RedisPurgeTarget(queryIndexManager.purgeLayout(), pages, metadata.tenantFieldName(),
                false, true, id -> {
                    if (id == null) recentTouches.clear();
                    queryIndexManager.purgeInvalidateLocalStatistics();
                });
    }

    static String tenantAdmissionLockKey(String tenantSetKey) { return tenantSetKey + ":admission-lock"; }

    /** Strict reader of the EXISTING owner encoding; legacy/ambiguous records require migration. */
    static long purgeTenantPayloadBytes(String encoded, String expectedSet, String expectedBytes) {
        if (encoded == null) return 0;
        if (encoded.length() > 16384 || expectedSet == null || expectedBytes == null)
            throw RedisIdentityPurgeParticipant.incomplete();
        String[] parts = encoded.split("\\n", -1);
        if (parts.length != 3 || !parts[0].equals(expectedSet) || !parts[1].equals(expectedBytes)
                || !parts[2].matches("0|[1-9][0-9]{0,15}")) throw RedisIdentityPurgeParticipant.incomplete();
        TenantOwnerRecord record = TenantOwnerRecord.decode(encoded);
        if (record.payloadBytes() > 9_007_199_254_740_991L
                || !Long.toString(record.payloadBytes()).equals(parts[2])) throw RedisIdentityPurgeParticipant.incomplete();
        return record.payloadBytes();
    }

    public void removeEntity(ID id) {
        if (!queryIndexManager.hasCompositeSortIndexes()) { removeEntityUnfenced(id, true); return; }
        queryIndexManager.withCompositeMutation(() -> { removeEntityUnfenced(id, true); return null; });
    }

    void removeEntitiesBatch(List<ID> ids) {
        if (ids == null || ids.isEmpty()) {
            return;
        }
        if (ids.size() == 1) {
            removeEntity(ids.get(0));
            return;
        }
        if (!queryIndexManager.hasCompositeSortIndexes()) {
            removeEntitiesBatchUnfenced(ids);
            return;
        }
        queryIndexManager.withCompositeMutation(() -> {
            removeEntitiesBatchUnfenced(ids);
            return null;
        });
    }

    private void removeEntitiesBatchUnfenced(List<ID> ids) {
        int count = ids.size();
        String namespace = metadata.redisNamespace();
        ArrayList<String> idStrings = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            ID id = ids.get(i);
            recentTouches.forget(id);
            idStrings.add(String.valueOf(id));
        }
        var readPipeline = openPipelineQuietly(jedis);
        if (readPipeline == null) {
            for (int i = 0; i < count; i++) {
                removeEntityUnfenced(ids.get(i), true);
            }
            return;
        }
        List<redis.clients.jedis.Response<String>> ownerResponses = new ArrayList<>(count);
        List<redis.clients.jedis.Response<Map<String, String>>> metaResponses = new ArrayList<>(count);
        try (readPipeline) {
            for (int i = 0; i < count; i++) {
                String idValue = idStrings.get(i);
                ownerResponses.add(readPipeline.get(keyStrategy.tenantHotOwnerKey(namespace, idValue)));
                metaResponses.add(readPipeline.hgetAll(keyStrategy.indexMetaKey(namespace, idValue)));
            }
            readPipeline.sync();
        }
        List<Map<String, String>> metaValuesList = new ArrayList<>(count);
        List<ID> activeTenantOwners = null;
        List<String> staleOwnerKeys = null;
        for (int i = 0; i < count; i++) {
            String rawOwner = ownerResponses.get(i).get();
            if (rawOwner != null) {
                TenantOwnerRecord ownerRecord = TenantOwnerRecord.decode(rawOwner);
                if (ownerRecord.tenantSetKey() != null) {
                    if (activeTenantOwners == null) {
                        activeTenantOwners = new ArrayList<>();
                    }
                    activeTenantOwners.add(ids.get(i));
                } else {
                    if (staleOwnerKeys == null) {
                        staleOwnerKeys = new ArrayList<>();
                    }
                    staleOwnerKeys.add(keyStrategy.tenantHotOwnerKey(namespace, idStrings.get(i)));
                }
            }
            metaValuesList.add(metaResponses.get(i).get());
        }
        try (var writePipeline = jedis.pipeline()) {
            for (int i = 0; i < count; i++) {
                writePipeline.del(keyStrategy.entityKey(namespace, idStrings.get(i)));
            }
            writePipeline.zrem(keyStrategy.hotSetKey(namespace), idStrings.toArray(String[]::new));
            if (staleOwnerKeys != null) {
                for (int i = 0; i < staleOwnerKeys.size(); i++) {
                    writePipeline.del(staleOwnerKeys.get(i));
                }
            }
            queryIndexManager.appendBatchDeleteCommands(writePipeline, idStrings, metaValuesList);
            writePipeline.sync();
        }
        if (activeTenantOwners != null) {
            removeTenantMembershipsBatch(activeTenantOwners, idStrings, ownerResponses);
        }
    }

    void removeEntityAfterKeyDeleted(ID id) {
        if (!queryIndexManager.hasCompositeSortIndexes()) { removeEntityUnfenced(id, false); return; }
        queryIndexManager.withCompositeMutation(() -> { removeEntityUnfenced(id, false); return null; });
    }

    void removeEntityAfterKeyDeletedWithPrefetch(ID id, String rawOwner, Map<String, String> metaValues) {
        if (!queryIndexManager.hasCompositeSortIndexes()) {
            removeEntityUnfencedWithPrefetch(id, false, rawOwner, metaValues);
            return;
        }
        queryIndexManager.withCompositeMutation(() -> {
            removeEntityUnfencedWithPrefetch(id, false, rawOwner, metaValues);
            return null;
        });
    }

    private void removeEntityUnfenced(ID id, boolean deleteEntityKey) {
        recentTouches.forget(id);
        String namespace = metadata.redisNamespace();
        String idValue = String.valueOf(id);
        var readPipeline = openPipelineQuietly(jedis);
        if (readPipeline == null) {
            if (deleteEntityKey) {
                jedis.commands().del(keyStrategy.entityKey(namespace, id));
            }
            hotSetManager.remove(namespace, id);
            removeTenantMembership(id);
            queryIndexManager.removeById(id);
            return;
        }
        String ownerKey = keyStrategy.tenantHotOwnerKey(namespace, id);
        redis.clients.jedis.Response<String> ownerResp;
        redis.clients.jedis.Response<Map<String, String>> metaResp;
        try (readPipeline) {
            ownerResp = readPipeline.get(ownerKey);
            metaResp = readPipeline.hgetAll(keyStrategy.indexMetaKey(namespace, idValue));
            readPipeline.sync();
        }
        applyEntityRemovalUnfenced(id, deleteEntityKey, ownerKey, ownerResp.get(), metaResp.get());
    }

    private void removeEntityUnfencedWithPrefetch(
            ID id, boolean deleteEntityKey, String rawOwner, Map<String, String> metaValues) {
        recentTouches.forget(id);
        String namespace = metadata.redisNamespace();
        String ownerKey = keyStrategy.tenantHotOwnerKey(namespace, id);
        applyEntityRemovalUnfenced(id, deleteEntityKey, ownerKey, rawOwner, metaValues);
    }

    private void applyEntityRemovalUnfenced(
            ID id, boolean deleteEntityKey, String ownerKey, String rawOwner, Map<String, String> metaValues) {
        String namespace = metadata.redisNamespace();
        String idValue = String.valueOf(id);
        boolean hasActiveTenantOwner = false;
        boolean deleteStaleOwnerKey = false;
        if (rawOwner != null) {
            TenantOwnerRecord ownerRecord = TenantOwnerRecord.decode(rawOwner);
            if (ownerRecord.tenantSetKey() != null) {
                hasActiveTenantOwner = true;
            } else {
                deleteStaleOwnerKey = true;
            }
        }
        try (var writePipeline = jedis.pipeline()) {
            if (deleteEntityKey) {
                writePipeline.del(keyStrategy.entityKey(namespace, idValue));
            }
            writePipeline.zrem(keyStrategy.hotSetKey(namespace), idValue);
            if (deleteStaleOwnerKey) {
                writePipeline.del(ownerKey);
            }
            queryIndexManager.appendBatchDeleteCommands(writePipeline, List.of(idValue), List.of(metaValues));
            writePipeline.sync();
        }
        if (hasActiveTenantOwner) {
            removeTenantMembership(id);
        }
    }

    /**
     * Batched cleanup for IDs already ZREM'd from the hot-set by Lua.
     * Collapses 6*E sequential eviction RTTs into 2 pipelined RTTs (plus locked tenant cleanup only
     * for IDs that actually hold an active tenant ownership record).
     */
    @SuppressWarnings("unchecked")
    private void removeEvictedEntitiesBatch(List<String> evictedIds) {
        if (evictedIds.isEmpty()) {
            return;
        }
        if (!queryIndexManager.hasCompositeSortIndexes()) {
            removeEvictedEntitiesBatchUnfenced(evictedIds);
            return;
        }
        queryIndexManager.withCompositeMutation(() -> {
            removeEvictedEntitiesBatchUnfenced(evictedIds);
            return null;
        });
    }

    private static redis.clients.jedis.AbstractPipeline openPipelineQuietly(RedisClientOperations jedis) {
        try {
            return jedis.pipeline();
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private void removeEvictedEntitiesBatchUnfenced(List<String> evictedIds) {
        int count = evictedIds.size();
        String namespace = metadata.redisNamespace();
        for (int i = 0; i < count; i++) {
            recentTouches.forget((ID) evictedIds.get(i));
        }
        var readPipeline = openPipelineQuietly(jedis);
        if (readPipeline == null) {
            for (int i = 0; i < count; i++) {
                ID id = (ID) evictedIds.get(i);
                jedis.commands().del(keyStrategy.entityKey(namespace, id));
                removeTenantMembership(id);
                queryIndexManager.removeById(id);
            }
            return;
        }
        List<redis.clients.jedis.Response<String>> ownerResponses = new ArrayList<>(count);
        List<redis.clients.jedis.Response<Map<String, String>>> metaResponses = new ArrayList<>(count);
        try (readPipeline) {
            for (int i = 0; i < count; i++) {
                String idValue = evictedIds.get(i);
                ownerResponses.add(readPipeline.get(keyStrategy.tenantHotOwnerKey(namespace, idValue)));
                metaResponses.add(readPipeline.hgetAll(keyStrategy.indexMetaKey(namespace, idValue)));
            }
            readPipeline.sync();
        }
        List<Map<String, String>> metaValuesList = new ArrayList<>(count);
        List<String> activeTenantOwners = null;
        List<String> staleOwnerKeys = null;
        for (int i = 0; i < count; i++) {
            String rawOwner = ownerResponses.get(i).get();
            if (rawOwner != null) {
                TenantOwnerRecord ownerRecord = TenantOwnerRecord.decode(rawOwner);
                if (ownerRecord.tenantSetKey() != null) {
                    if (activeTenantOwners == null) {
                        activeTenantOwners = new ArrayList<>();
                    }
                    activeTenantOwners.add(evictedIds.get(i));
                } else {
                    if (staleOwnerKeys == null) {
                        staleOwnerKeys = new ArrayList<>();
                    }
                    staleOwnerKeys.add(keyStrategy.tenantHotOwnerKey(namespace, evictedIds.get(i)));
                }
            }
            metaValuesList.add(metaResponses.get(i).get());
        }
        try (var writePipeline = jedis.pipeline()) {
            for (int i = 0; i < count; i++) {
                writePipeline.del(keyStrategy.entityKey(namespace, evictedIds.get(i)));
            }
            if (staleOwnerKeys != null) {
                for (int i = 0; i < staleOwnerKeys.size(); i++) {
                    writePipeline.del(staleOwnerKeys.get(i));
                }
            }
            queryIndexManager.appendBatchDeleteCommands(writePipeline, evictedIds, metaValuesList);
            writePipeline.sync();
        }
        if (activeTenantOwners != null) {
            removeTenantMembershipsBatchByIdStrings(activeTenantOwners, evictedIds, ownerResponses);
        }
    }

    public Optional<List<T>> getCachedPage(PageWindow pageWindow) {
        var policy = effectiveCachePolicy();
        if (policy.admissionEnabled() && policy.hotPolicy().mode() == com.reactor.cachedb.core.cache.EntityHotPolicyMode.COUNT_WINDOW) {
            var fetched = jedis.zrangeWithPayloads(keyStrategy.pageKey(metadata.redisNamespace(), pageWindow.pageNumber()),
                    keyStrategy.tombstoneKey(metadata.redisNamespace(), ""), keyStrategy.entityKey(metadata.redisNamespace(), ""),
                    false, 0, pageWindow.pageSize(), true);
            if (fetched.isPresent()) {
                List<String> payloads = fetched.get();
                if (payloads.isEmpty()) {
                    return Optional.empty();
                }
                var entities = new ArrayList<T>(payloads.size());
                var ids = new ArrayList<ID>(payloads.size());
                for (String payload : payloads) {
                    T entity = codec.fromRedisValue(payload); entities.add(entity); ids.add(metadata.idAccessor().apply(entity));
                }
                recordEntityAccessBatchAsync(ids);
                return Optional.of(List.copyOf(entities));
            }
        }
        List<String> ids =
                jedis.commands()
                        .lrange(
                                keyStrategy.pageKey(
                                        metadata.redisNamespace(), pageWindow.pageNumber()),
                                0,
                                -1);
        if (ids == null || ids.isEmpty()) {
            return Optional.empty();
        }

        int count = ids.size();
        String[] combinedKeys = new String[count * 2];
        for (int index = 0; index < count; index++) {
            String idValue = ids.get(index);
            combinedKeys[index] = keyStrategy.entityKey(metadata.redisNamespace(), idValue);
            combinedKeys[count + index] = keyStrategy.tombstoneKey(metadata.redisNamespace(), idValue);
        }
        List<String> combinedValues = jedis.mget(combinedKeys);
        List<T> entities = new ArrayList<>(count);
        List<ID> accessed = new ArrayList<>(count);
        List<String> staleIndexIds = null;
        boolean complete = true;
        boolean evictRejected = effectiveCachePolicy().hotPolicy().evictWhenRejected();
        for (int index = 0; index < count; index++) {
            String encoded = combinedValues.get(index);
            if (encoded != null && combinedValues.get(count + index) == null) {
                T entity = codec.fromRedisValue(encoded);
                ID id = (ID) ids.get(index);
                if (shouldServeCachedEntity(entity)) {
                    entities.add(entity);
                    accessed.add(id);
                } else if (evictRejected) {
                    removeEntity(id);
                    complete = false;
                }
            } else {
                if (staleIndexIds == null) staleIndexIds = new ArrayList<>();
                staleIndexIds.add(ids.get(index));
                complete = false;
            }
        }
        if (staleIndexIds != null) {
            queryIndexManager.removeBatch(staleIndexIds);
        }
        if (!accessed.isEmpty()) {
            recordEntityAccessBatchAsync(accessed);
        }
        if (!complete || entities.size() != ids.size()) {
            jedis.commands()
                    .del(keyStrategy.pageKey(metadata.redisNamespace(), pageWindow.pageNumber()));
            return Optional.empty();
        }
        return Optional.of(entities);
    }

    public void cachePage(PageWindow pageWindow, List<T> entities) {
        if (producerGuard != null
                && producerGuard.shouldShedPageCacheWrites(metadata.redisNamespace())) {
            return;
        }
        CachePolicy effectiveCachePolicy = effectiveCachePolicy();
        ReadShapeGuardrails.validateLoadedPage(
                metadata.entityName(),
                entities.size(),
                effectiveCachePolicy,
                readShapeGuardrailConfig);
        if (!ReadShapeGuardrails.shouldCacheLoadedPage(
                entities.size(), effectiveCachePolicy, readShapeGuardrailConfig)) {
            return;
        }
        if (entities.isEmpty()) {
            jedis.commands().del(keyStrategy.pageKey(metadata.redisNamespace(), pageWindow.pageNumber()));
            return;
        }
        int size = entities.size();
        ArrayList<ID> idObjs = new ArrayList<>(size);
        String[] idStrings = new String[size];
        ArrayList<String> encodedList = new ArrayList<>(size);
        ArrayList<Map<String, Object>> columnsList = new ArrayList<>(size);
        ArrayList<Long> payloadBytesList = new ArrayList<>(size);
        LinkedHashMap<ID, T> entityMap = LinkedHashMap.newLinkedHashMap(size);
        LinkedHashMap<ID, Map<String, Object>> columnsMap = LinkedHashMap.newLinkedHashMap(size);
        LinkedHashMap<ID, Long> payloadBytesMap = LinkedHashMap.newLinkedHashMap(size);
        for (int i = 0; i < size; i++) {
            T entity = entities.get(i);
            ID id = metadata.idAccessor().apply(entity);
            Map<String, Object> columns = com.reactor.cachedb.core.model.DirectEntityColumnMap.viewOrColumns(entity, metadata, codec);
            queryIndexManager.validateCompositeValues(columns);
            String encoded = codec.toRedisValue(entity);
            long payloadBytes = estimatePayloadBytes(encoded);
            if (!shouldCacheEntity(columns, CacheAdmissionSource.READ, effectiveCachePolicy)) {
                if (effectiveCachePolicy.hotPolicy().evictWhenRejected()) {
                    removeEntity(id);
                }
                return;
            }
            idObjs.add(id);
            idStrings[i] = String.valueOf(id);
            encodedList.add(encoded);
            columnsList.add(columns);
            payloadBytesList.add(payloadBytes);
            entityMap.put(id, entity);
            columnsMap.put(id, columns);
            payloadBytesMap.put(id, payloadBytes);
        }
        if (isTenantQuotaBounded()) {
            boolean[] quotaAdmitted = allowTenantQuotaBatch(idObjs, columnsList, payloadBytesList);
            for (int i = 0; i < size; i++) {
                if (!quotaAdmitted[i]) {
                    if (effectiveCachePolicy.hotPolicy().evictWhenRejected()) {
                        removeEntity(idObjs.get(i));
                    }
                    return;
                }
            }
        }
        String namespace = metadata.redisNamespace();
        String pageKey = keyStrategy.pageKey(namespace, pageWindow.pageNumber());
        Runnable writePage = () -> {
            var writePipeline = openPipelineQuietly(jedis);
            Map<ID, Map<String, String>> priorMetas = null;
            if (writePipeline != null) {
                boolean prefetchMeta = queryIndexManager.canPrefetchPriorMeta();
                ArrayList<redis.clients.jedis.Response<Map<String, String>>> metaResponses =
                        prefetchMeta ? new ArrayList<>(size) : null;
                try (writePipeline) {
                    long entityTtl = effectiveCachePolicy.entityTtlSeconds();
                    for (int i = 0; i < size; i++) {
                        ID idObj = idObjs.get(i);
                        String entityKey = keyStrategy.entityKey(namespace, idObj);
                        if (entityTtl > 0) {
                            writePipeline.setex(entityKey, entityTtl, encodedList.get(i));
                        } else {
                            writePipeline.set(entityKey, encodedList.get(i));
                        }
                        if (prefetchMeta) {
                            metaResponses.add(writePipeline.hgetAll(keyStrategy.indexMetaKey(namespace, idObj)));
                        }
                    }
                    writePipeline.del(pageKey);
                    writePipeline.rpush(pageKey, idStrings);
                    if (effectiveCachePolicy.pageTtlSeconds() > 0) {
                        writePipeline.expire(pageKey, effectiveCachePolicy.pageTtlSeconds());
                    }
                    writePipeline.sync();
                }
                if (prefetchMeta) {
                    priorMetas = LinkedHashMap.newLinkedHashMap(size);
                    for (int i = 0; i < size; i++) {
                        priorMetas.put(idObjs.get(i), metaResponses.get(i).get());
                    }
                }
            } else {
                long entityTtl = effectiveCachePolicy.entityTtlSeconds();
                for (int i = 0; i < size; i++) {
                    String entityKey = keyStrategy.entityKey(namespace, idObjs.get(i));
                    if (entityTtl > 0) {
                        jedis.commands().setex(entityKey, entityTtl, encodedList.get(i));
                    } else {
                        jedis.commands().set(entityKey, encodedList.get(i));
                    }
                }
                jedis.commands().del(pageKey);
                jedis.commands().rpush(pageKey, idStrings);
                if (effectiveCachePolicy.pageTtlSeconds() > 0) {
                    jedis.commands().expire(pageKey, effectiveCachePolicy.pageTtlSeconds());
                }
            }
            if (priorMetas != null) {
                boolean canFuse = canFuseWriteAccess(effectiveCachePolicy);
                RedisHotSetManager.PipelinedAccessHandle[] handleBox = canFuse
                        ? new RedisHotSetManager.PipelinedAccessHandle[1] : null;
                boolean hotSetFused = queryIndexManager.reindexBatchWithPriorMeta(
                        entityMap,
                        columnsMap,
                        priorMetas,
                        canFuse
                                ? pipe -> handleBox[0] = appendFusedWriteAccessHandle(pipe, idObjs, effectiveCachePolicy)
                                : null);
                if (!hotSetFused || !completeFusedWriteAccess(handleBox[0], idObjs, effectiveCachePolicy)) {
                    recordEntityAccessBatch(columnsMap, payloadBytesMap);
                }
            } else {
                queryIndexManager.reindexBatchWithColumns(entityMap, columnsMap);
                recordEntityAccessBatch(columnsMap, payloadBytesMap);
            }
        };
        if (queryIndexManager.hasCompositeSortIndexes()) {
            queryIndexManager.withCompositeMutation(() -> {
                writePage.run();
                return null;
            });
        } else {
            writePage.run();
        }
    }

    public void cachePageMembership(PageWindow pageWindow, List<T> entities) {
        if (producerGuard != null
                && producerGuard.shouldShedPageCacheWrites(metadata.redisNamespace())) {
            return;
        }
        String pageKey = keyStrategy.pageKey(metadata.redisNamespace(), pageWindow.pageNumber());
        if (entities == null || entities.isEmpty()) {
            jedis.commands().del(pageKey);
            return;
        }
        int size = entities.size();
        String[] ids = new String[size];
        var idAccessor = metadata.idAccessor();
        for (int i = 0; i < size; i++) {
            ids[i] = String.valueOf(idAccessor.apply(entities.get(i)));
        }
        long pageTtlSeconds = effectiveCachePolicy().pageTtlSeconds();
        var writePipeline = openPipelineQuietly(jedis);
        if (writePipeline != null) {
            try (writePipeline) {
                writePipeline.del(pageKey);
                writePipeline.rpush(pageKey, ids);
                if (pageTtlSeconds > 0L) {
                    writePipeline.expire(pageKey, pageTtlSeconds);
                }
                writePipeline.sync();
            }
            return;
        }
        jedis.commands().del(pageKey);
        jedis.commands().rpush(pageKey, ids);
        if (pageTtlSeconds > 0L) {
            jedis.commands().expire(pageKey, pageTtlSeconds);
        }
    }

    public List<String> hotEntityIds() {
        CachePolicy effectiveCachePolicy = effectiveCachePolicy();
        if (!effectiveCachePolicy.admissionEnabled()) return List.of();
        return jedis.commands()
                .zrevrange(
                        keyStrategy.hotSetKey(metadata.redisNamespace()),
                        0,
                        effectiveCachePolicy.hotEntityLimit() == CachePolicy.UNBOUNDED
                                ? -1
                                : effectiveCachePolicy.hotEntityLimit() - 1);
    }

    CachePolicy effectiveCachePolicy() {
        return producerGuard == null
                ? cachePolicy
                : producerGuard.effectiveCachePolicy(cachePolicy);
    }

    public boolean shouldServeCachedEntity(T entity) {
        return shouldServeCachedEntity(entity, effectiveCachePolicy());
    }

    boolean shouldServeCachedEntity(T entity, CachePolicy policy) {
        if (policy.hotPolicy().mode() == com.reactor.cachedb.core.cache.EntityHotPolicyMode.COUNT_WINDOW)
            return policy.admissionEnabled();
        return policy.shouldAdmit(entity, codec, CacheAdmissionSource.SERVE);
    }

    boolean isTenantQuotaBounded() {
        RouteCacheContract contract = RouteCacheContext.currentContract();
        return contract != null && contract.tenantQuota().bounded();
    }

    /**
     * Batched lock-free tenant quota admission: groups rows by tenant and validates/reserves up to
     * 256 rows per tenant in a single Lua EVALSHA RTT, falling back to per-row admission only on
     * lock contention, cross-tenant transfer, or budget/row eviction pressure.
     */
    boolean[] allowTenantQuotaBatch(
            List<ID> ids,
            List<Map<String, Object>> columnsList,
            List<Long> estimatedPayloadBytesList) {
        int[] detailed = allowTenantQuotaBatchDetailed(ids, columnsList, estimatedPayloadBytesList);
        boolean[] results = new boolean[detailed.length];
        for (int i = 0; i < detailed.length; i++) {
            results[i] = detailed[i] != TENANT_DENIED;
        }
        return results;
    }

    int[] allowTenantQuotaBatchDetailed(
            List<ID> ids,
            List<Map<String, Object>> columnsList,
            List<Long> estimatedPayloadBytesList) {
        int n = ids.size();
        int[] results = new int[n];
        RouteCacheContract contract = RouteCacheContext.currentContract();
        if (contract == null || !contract.tenantQuota().bounded()) {
            java.util.Arrays.fill(results, TENANT_ADMITTED_EXACT);
            return results;
        }
        TenantCacheQuota quota = contract.tenantQuota();
        LinkedHashMap<Object, ArrayList<Integer>> byTenant = new LinkedHashMap<>(4);
        for (int i = 0; i < n; i++) {
            Object tenantValue = columnValue(columnsList.get(i), quota.tenantColumn());
            if (tenantValue == null) {
                recordTenantAdmission(contract, "missing-tenant", false);
                results[i] = TENANT_DENIED;
            } else {
                byTenant.computeIfAbsent(tenantValue, ignored -> new ArrayList<>()).add(i);
            }
        }
        for (Map.Entry<Object, ArrayList<Integer>> group : byTenant.entrySet()) {
            Object tenantValue = group.getKey();
            ArrayList<Integer> indices = group.getValue();
            int groupSize = indices.size();
            if (groupSize == 1) {
                int idx = indices.get(0);
                results[idx] = allowTenantQuotaDetailed(
                        ids.get(idx), columnsList.get(idx), estimatedPayloadBytesList.get(idx));
                continue;
            }
            String tenantSetKey = keyStrategy.tenantHotSetKey(
                    metadata.redisNamespace(), quota.tenantColumn(), tenantValue);
            String payloadBytesKey = keyStrategy.tenantHotPayloadBytesKey(
                    metadata.redisNamespace(), quota.tenantColumn(), tenantValue);
            String lockKey = tenantAdmissionLockKey(tenantSetKey);
            String tenantStr = String.valueOf(tenantValue);
            for (int start = 0; start < groupSize; start += TENANT_BATCH_ADMIT_CHUNK) {
                int end = Math.min(groupSize, start + TENANT_BATCH_ADMIT_CHUNK);
                int chunkSize = end - start;
                int chunkCode = tryAllowTenantQuotaBatchChunk(
                        ids, estimatedPayloadBytesList, indices, start, chunkSize,
                        tenantSetKey, payloadBytesKey, lockKey, quota);
                if (chunkCode > TENANT_DENIED) {
                    for (int j = start; j < end; j++) {
                        results[indices.get(j)] = chunkCode;
                        recordTenantAdmission(contract, tenantStr, true);
                    }
                } else {
                    for (int j = start; j < end; j++) {
                        int idx = indices.get(j);
                        results[idx] = allowTenantQuotaDetailed(
                                ids.get(idx), columnsList.get(idx), estimatedPayloadBytesList.get(idx));
                    }
                }
            }
        }
        return results;
    }

    private int tryAllowTenantQuotaBatchChunk(
            List<ID> ids,
            List<Long> estimatedPayloadBytesList,
            List<Integer> indices,
            int start,
            int chunkSize,
            String tenantSetKey,
            String payloadBytesKey,
            String lockKey,
            TenantCacheQuota quota) {
        ArrayList<String> keys = new ArrayList<>(3 + chunkSize);
        keys.add(lockKey);
        keys.add(tenantSetKey);
        keys.add(payloadBytesKey);
        ArrayList<String> args = new ArrayList<>(4 + chunkSize * 2);
        args.add(Long.toString(System.currentTimeMillis()));
        args.add(Long.toString(quota.maxHotRows()));
        args.add(Long.toString(quota.memoryBudgetBytes()));
        args.add(Integer.toString(chunkSize));
        String ns = metadata.redisNamespace();
        for (int j = 0; j < chunkSize; j++) {
            int idx = indices.get(start + j);
            ID id = ids.get(idx);
            keys.add(keyStrategy.tenantHotOwnerKey(ns, id));
            args.add(String.valueOf(id));
            args.add(Long.toString(Math.max(1L, estimatedPayloadBytesList.get(idx))));
        }
        if (jedis.clustered()) {
            try {
                jedis.requireSameSlot(keys);
            } catch (IllegalArgumentException crossSlot) {
                return TENANT_DENIED;
            }
        }
        try {
            Object raw = jedis.eval(ATOMIC_TENANT_ADMIT_BATCH_SCRIPT, keys, args);
            if (raw instanceof Number num) {
                long code = num.longValue();
                if (code == 2L) return TENANT_ADMITTED_EXACT;
                if (code == 1L) return TENANT_ADMITTED_NEEDS_TOUCH;
            }
            return TENANT_DENIED;
        } catch (RuntimeException unsupportedOrDenied) {
            return TENANT_DENIED;
        }
    }

    boolean allowTenantQuota(ID id, Map<String, Object> columns) {
        return allowTenantQuota(id, columns, 0L);
    }

    boolean allowTenantQuota(ID id, Map<String, Object> columns, long estimatedPayloadBytes) {
        return allowTenantQuotaDetailed(id, columns, estimatedPayloadBytes) != TENANT_DENIED;
    }

    int allowTenantQuotaDetailed(ID id, Map<String, Object> columns, long estimatedPayloadBytes) {
        RouteCacheContract contract = RouteCacheContext.currentContract();
        if (contract == null || !contract.tenantQuota().bounded()) {
            return TENANT_ADMITTED_EXACT;
        }
        TenantCacheQuota quota = contract.tenantQuota();
        Object tenantValue = columnValue(columns, quota.tenantColumn());
        if (tenantValue == null) {
            recordTenantAdmission(contract, "missing-tenant", false);
            return TENANT_DENIED;
        }
        String tenantSetKey =
                keyStrategy.tenantHotSetKey(
                        metadata.redisNamespace(), quota.tenantColumn(), tenantValue);
        String payloadBytesKey =
                keyStrategy.tenantHotPayloadBytesKey(
                        metadata.redisNamespace(), quota.tenantColumn(), tenantValue);
        int fastCode = tryAllowTenantQuotaAtomic(
                id, contract, quota, tenantValue, tenantSetKey, payloadBytesKey, estimatedPayloadBytes);
        if (fastCode >= 0) {
            return fastCode;
        }
        try {
            return withTenantAdmissionLock(
                    tenantSetKey,
                    () ->
                            allowTenantQuotaLocked(
                                    id,
                                    contract,
                                    quota,
                                    tenantValue,
                                    tenantSetKey,
                                    payloadBytesKey,
                                    estimatedPayloadBytes))
                    ? TENANT_ADMITTED_NEEDS_TOUCH
                    : TENANT_DENIED;
        } catch (TenantAdmissionBusyException exception) {
            recordTenantAdmission(contract, String.valueOf(tenantValue), false);
            return TENANT_DENIED;
        }
    }

    private int tryAllowTenantQuotaAtomic(
            ID id,
            RouteCacheContract contract,
            TenantCacheQuota quota,
            Object tenantValue,
            String tenantSetKey,
            String payloadBytesKey,
            long estimatedPayloadBytes) {
        String ownerKey = keyStrategy.tenantHotOwnerKey(metadata.redisNamespace(), id);
        String lockKey = tenantAdmissionLockKey(tenantSetKey);
        List<String> keys = List.of(tenantSetKey, payloadBytesKey, ownerKey, lockKey);
        if (jedis.clustered()) {
            try {
                jedis.requireSameSlot(keys);
            } catch (IllegalArgumentException crossSlot) {
                return -1;
            }
        }
        long incoming = Math.max(1L, estimatedPayloadBytes);
        String encodedOwner = TenantOwnerRecord.encode(tenantSetKey, payloadBytesKey, incoming);
        Object raw;
        try {
            raw = jedis.eval(
                    ATOMIC_TENANT_ADMIT_SCRIPT,
                    keys,
                    List.of(
                            String.valueOf(id),
                            Long.toString(System.currentTimeMillis()),
                            Long.toString(incoming),
                            Long.toString(quota.maxHotRows()),
                            Long.toString(quota.memoryBudgetBytes()),
                            quota.evictOnBreach() ? "1" : "0",
                            encodedOwner));
        } catch (RuntimeException unsupportedOrDenied) {
            return -1;
        }
        if (!(raw instanceof Number number)) {
            return -1;
        }
        long code = number.longValue();
        if (code == 2L) {
            recordTenantAdmission(contract, String.valueOf(tenantValue), true);
            return TENANT_ADMITTED_EXACT;
        }
        if (code == 1L) {
            recordTenantAdmission(contract, String.valueOf(tenantValue), true);
            return TENANT_ADMITTED_NEEDS_TOUCH;
        }
        if (code == 0L) {
            recordTenantAdmission(contract, String.valueOf(tenantValue), false);
            return TENANT_DENIED;
        }
        return -1;
    }

    private boolean allowTenantQuotaLocked(
            ID id,
            RouteCacheContract contract,
            TenantCacheQuota quota,
            Object tenantValue,
            String tenantSetKey,
            String payloadBytesKey,
            long estimatedPayloadBytes) {
        String idValue = String.valueOf(id);
        TenantOwnerRecord previousOwner = readTenantOwner(id);
        long replacedPayloadBytes =
                tenantSetKey.equals(previousOwner.tenantSetKey())
                        ? previousOwner.payloadBytes()
                        : 0L;
        boolean alreadyMember = jedis.commands().zscore(tenantSetKey, idValue) != null;
        if (!alreadyMember && quota.maxHotRows() > 0L) {
            long tenantSize = jedis.commands().zcard(tenantSetKey);
            if (tenantSize >= quota.maxHotRows()) {
                if (!quota.evictOnBreach()) {
                    recordTenantAdmission(contract, String.valueOf(tenantValue), false);
                    return false;
                }
                long evictCount = tenantSize - quota.maxHotRows() + 1L;
                List<String> evictedIds =
                        jedis.commands().zrange(tenantSetKey, 0, Math.max(0L, evictCount - 1L));
                removeTenantEvictedBatch(evictedIds, tenantSetKey, payloadBytesKey);
                recordEviction(evictedIds.size());
            }
        }
        if (quota.memoryBudgetBytes() > 0L
                && !allowTenantMemoryBudget(
                        tenantSetKey,
                        payloadBytesKey,
                        idValue,
                        quota,
                        estimatedPayloadBytes,
                        replacedPayloadBytes)) {
            recordTenantAdmission(contract, String.valueOf(tenantValue), false);
            return false;
        }
        reserveTenantMembershipLocked(
                id, tenantSetKey, payloadBytesKey, Math.max(1L, estimatedPayloadBytes));
        recordTenantAdmission(contract, String.valueOf(tenantValue), true);
        return true;
    }

    private boolean shouldCacheEntity(
            Map<String, Object> columns,
            CacheAdmissionSource source,
            CachePolicy effectiveCachePolicy) {
        return effectiveCachePolicy.shouldAdmit(columns, source);
    }

    private boolean tryRecordTenantAccessAtomic(
            ID id, Map<String, Object> columns, RouteCacheContract contract, long payloadBytesFallback) {
        TenantCacheQuota quota = contract.tenantQuota();
        Object tenantValue = columnValue(columns, quota.tenantColumn());
        if (tenantValue == null) {
            return true;
        }
        String tenantSetKey =
                keyStrategy.tenantHotSetKey(
                        metadata.redisNamespace(), quota.tenantColumn(), tenantValue);
        String payloadBytesKey =
                keyStrategy.tenantHotPayloadBytesKey(
                        metadata.redisNamespace(), quota.tenantColumn(), tenantValue);
        String ownerKey = keyStrategy.tenantHotOwnerKey(metadata.redisNamespace(), id);
        String lockKey = tenantAdmissionLockKey(tenantSetKey);
        String entityKey = keyStrategy.entityKey(metadata.redisNamespace(), id);
        List<String> keys = List.of(tenantSetKey, payloadBytesKey, ownerKey, lockKey, entityKey);
        if (jedis.clustered()) {
            try {
                jedis.requireSameSlot(keys);
            } catch (IllegalArgumentException crossSlot) {
                return false;
            }
        }
        try {
            Object raw = jedis.eval(
                    ATOMIC_TENANT_TOUCH_SCRIPT,
                    keys,
                    List.of(
                            String.valueOf(id),
                            Long.toString(System.currentTimeMillis()),
                            Long.toString(Math.max(1L, payloadBytesFallback)),
                            Long.toString(quota.memoryBudgetBytes())));
            return raw instanceof Number number && number.longValue() == 1L;
        } catch (RuntimeException unsupportedOrDenied) {
            return false;
        }
    }

    private void recordTenantAccess(ID id, Map<String, Object> columns, long payloadBytes) {
        RouteCacheContract contract = RouteCacheContext.currentContract();
        if (contract == null || !contract.tenantQuota().bounded()) {
            return;
        }
        TenantCacheQuota quota = contract.tenantQuota();
        Object tenantValue = columnValue(columns, quota.tenantColumn());
        if (tenantValue == null) {
            return;
        }
        String tenantSetKey =
                keyStrategy.tenantHotSetKey(
                        metadata.redisNamespace(), quota.tenantColumn(), tenantValue);
        String payloadBytesKey =
                keyStrategy.tenantHotPayloadBytesKey(
                        metadata.redisNamespace(), quota.tenantColumn(), tenantValue);
        try {
            withTenantAdmissionLock(
                    tenantSetKey,
                    () -> {
                        recordTenantAccessLocked(
                                id,
                                contract,
                                quota,
                                tenantValue,
                                tenantSetKey,
                                payloadBytesKey,
                                payloadBytes);
                        return null;
                    });
        } catch (TenantAdmissionBusyException exception) {
            recordTenantAdmission(contract, String.valueOf(tenantValue), false);
        }
    }

    private void invalidateTenantPayload(ID id) {
        jedis.commands().del(keyStrategy.entityKey(metadata.redisNamespace(), id));
        hotSetManager.remove(metadata.redisNamespace(), id);
        queryIndexManager.removeById(id);
    }

    private void recordTenantAccessLocked(
            ID id,
            RouteCacheContract contract,
            TenantCacheQuota quota,
            Object tenantValue,
            String tenantSetKey,
            String payloadBytesKey,
            long payloadBytes) {
        TenantOwnerRecord reservation = readTenantOwner(id);
        if (!tenantSetKey.equals(reservation.tenantSetKey())) {
            if (queryIndexManager.hasCompositeSortIndexes()) {
                queryIndexManager.withCompositeMutation(() -> { invalidateTenantPayload(id); return null; });
            } else invalidateTenantPayload(id);
            recordTenantAdmission(contract, String.valueOf(tenantValue), false);
            return;
        }
        reserveTenantMembershipLocked(id, tenantSetKey, payloadBytesKey, payloadBytes);
        String idValue = String.valueOf(id);
        jedis.commands().zadd(tenantSetKey, System.currentTimeMillis(), idValue);
        if (quota.memoryBudgetBytes() > 0L
                && !tenantWithinMemoryBudget(tenantSetKey, payloadBytesKey, quota)) {
            if (quota.evictOnBreach()) {
                evictUntilTenantMemoryFits(tenantSetKey, payloadBytesKey, idValue, quota, 0L, 0L);
            }
            if (!tenantWithinMemoryBudget(tenantSetKey, payloadBytesKey, quota)) {
                removeEntity(id);
                recordTenantAdmission(contract, String.valueOf(tenantValue), false);
            }
        }
    }

    private void reserveTenantMembershipLocked(
            ID id, String tenantSetKey, String payloadBytesKey, long payloadBytes) {
        String ownerKey = keyStrategy.tenantHotOwnerKey(metadata.redisNamespace(), id);
        String idValue = String.valueOf(id);
        TenantOwnerRecord previousOwner = readTenantOwner(id);
        if (previousOwner.tenantSetKey() != null
                && !previousOwner.tenantSetKey().equals(tenantSetKey)) {
            jedis.commands().zrem(previousOwner.tenantSetKey(), idValue);
            decrementPayloadBytes(previousOwner.payloadBytesKey(), previousOwner.payloadBytes());
        } else if (previousOwner.tenantSetKey() != null) {
            decrementPayloadBytes(previousOwner.payloadBytesKey(), previousOwner.payloadBytes());
        }
        jedis.commands().zadd(tenantSetKey, System.currentTimeMillis(), idValue);
        incrementPayloadBytes(payloadBytesKey, payloadBytes);
        jedis.commands()
                .set(
                        ownerKey,
                        TenantOwnerRecord.encode(tenantSetKey, payloadBytesKey, payloadBytes));
    }

    /**
     * Lock-free 1-RTT batch tenant membership removal: verifies the tenant admission lock is absent,
     * reads current owner records via MGET, validates matching {@code tenantSetKey}, and removes all
     * matching entries via 1 variadic ZREM, 1 clamped DECRBY/DEL on {@code payloadBytesKey}, and 1
     * variadic DEL on owner keys. Returns {@code -2} when a concurrent admission lock requires the
     * locked fallback path.
     *
     * <p>KEYS: {@code [lockKey, tenantSetKey, payloadBytesKey, ownerKey1, ..., ownerKeyN]}<br>
     * ARGV: {@code [expectedTenantSetKey, id1, ..., idN]}
     */
    private static final String ATOMIC_TENANT_REMOVE_BATCH_SCRIPT = """
            if redis.call('EXISTS', KEYS[1]) == 1 then return -2 end
            local n = #KEYS - 3
            if n <= 0 then return 0 end
            local tenantSetKey = KEYS[2]
            local payloadBytesKey = KEYS[3]
            local expectedSet = ARGV[1]
            local ownerKeys = {}
            for i = 1, n do ownerKeys[i] = KEYS[3 + i] end
            local owners = redis.call('MGET', unpack(ownerKeys))
            local zremIds = {}
            local delOwners = {}
            local decrTotal = 0
            local mismatch = 0
            for i = 1, n do
              local raw = owners[i]
              if raw then
                local p1 = string.find(raw, '\\n', 1, true)
                local p2 = p1 and string.find(raw, '\\n', p1 + 1, true) or nil
                if p1 and p2 then
                  local tSet = string.sub(raw, 1, p1 - 1)
                  local bytes = tonumber(string.sub(raw, p2 + 1)) or 0
                  if tSet == expectedSet then
                    zremIds[#zremIds + 1] = ARGV[1 + i]
                    delOwners[#delOwners + 1] = ownerKeys[i]
                    if bytes > 0 then decrTotal = decrTotal + bytes end
                  else
                    mismatch = mismatch + 1
                  end
                else
                  delOwners[#delOwners + 1] = ownerKeys[i]
                end
              end
            end
            if #zremIds > 0 then
              for s = 1, #zremIds, 500 do
                redis.call('ZREM', tenantSetKey, unpack(zremIds, s, math.min(#zremIds, s + 499)))
              end
            end
            if decrTotal > 0 and payloadBytesKey ~= '' then
              local remaining = redis.call('DECRBY', payloadBytesKey, decrTotal)
              if remaining <= 0 then redis.call('DEL', payloadBytesKey) end
            end
            if #delOwners > 0 then
              for s = 1, #delOwners, 500 do
                redis.call('DEL', unpack(delOwners, s, math.min(#delOwners, s + 499)))
              end
            end
            return mismatch
            """;

    private void removeTenantMembershipsBatch(
            List<ID> activeOwners,
            List<String> allIdStrings,
            List<redis.clients.jedis.Response<String>> ownerResponses) {
        if (activeOwners.size() == 1) {
            removeTenantMembership(activeOwners.get(0));
            return;
        }
        String namespace = metadata.redisNamespace();
        LinkedHashMap<String, List<String>> idsBySet = new LinkedHashMap<>(4);
        LinkedHashMap<String, String> bytesKeyBySet = new LinkedHashMap<>(4);
        for (int i = 0; i < allIdStrings.size(); i++) {
            String rawOwner = ownerResponses.get(i).get();
            if (rawOwner == null) continue;
            TenantOwnerRecord rec = TenantOwnerRecord.decode(rawOwner);
            if (rec.tenantSetKey() == null) continue;
            idsBySet.computeIfAbsent(rec.tenantSetKey(), ignored -> new ArrayList<>()).add(allIdStrings.get(i));
            if (rec.payloadBytesKey() != null) {
                bytesKeyBySet.putIfAbsent(rec.tenantSetKey(), rec.payloadBytesKey());
            }
        }
        executeBatchedTenantRemovals(namespace, idsBySet, bytesKeyBySet);
    }

    private void removeTenantMembershipsBatchByIdStrings(
            List<String> activeOwners,
            List<String> allIdStrings,
            List<redis.clients.jedis.Response<String>> ownerResponses) {
        if (activeOwners.size() == 1) {
            @SuppressWarnings("unchecked")
            ID singleId = (ID) activeOwners.get(0);
            removeTenantMembership(singleId);
            return;
        }
        String namespace = metadata.redisNamespace();
        LinkedHashMap<String, List<String>> idsBySet = new LinkedHashMap<>(4);
        LinkedHashMap<String, String> bytesKeyBySet = new LinkedHashMap<>(4);
        for (int i = 0; i < allIdStrings.size(); i++) {
            String rawOwner = ownerResponses.get(i).get();
            if (rawOwner == null) continue;
            TenantOwnerRecord rec = TenantOwnerRecord.decode(rawOwner);
            if (rec.tenantSetKey() == null) continue;
            idsBySet.computeIfAbsent(rec.tenantSetKey(), ignored -> new ArrayList<>()).add(allIdStrings.get(i));
            if (rec.payloadBytesKey() != null) {
                bytesKeyBySet.putIfAbsent(rec.tenantSetKey(), rec.payloadBytesKey());
            }
        }
        executeBatchedTenantRemovals(namespace, idsBySet, bytesKeyBySet);
    }

    @SuppressWarnings("unchecked")
    private void executeBatchedTenantRemovals(
            String namespace,
            LinkedHashMap<String, List<String>> idsBySet,
            LinkedHashMap<String, String> bytesKeyBySet) {
        for (var entry : idsBySet.entrySet()) {
            String tenantSetKey = entry.getKey();
            String payloadBytesKey = bytesKeyBySet.getOrDefault(tenantSetKey, "");
            String lockKey = tenantAdmissionLockKey(tenantSetKey);
            List<String> groupIds = entry.getValue();
            for (int start = 0; start < groupIds.size(); start += 256) {
                List<String> slice = groupIds.subList(start, Math.min(groupIds.size(), start + 256));
                if (!tryAtomicTenantRemoveBatch(namespace, lockKey, tenantSetKey, payloadBytesKey, slice)) {
                    for (int j = 0; j < slice.size(); j++) {
                        removeTenantMembership((ID) slice.get(j));
                    }
                }
            }
        }
    }

    private boolean tryAtomicTenantRemoveBatch(
            String namespace,
            String lockKey,
            String tenantSetKey,
            String payloadBytesKey,
            List<String> idStrings) {
        ArrayList<String> keys = new ArrayList<>(3 + idStrings.size());
        keys.add(lockKey);
        keys.add(tenantSetKey);
        keys.add(payloadBytesKey);
        ArrayList<String> args = new ArrayList<>(1 + idStrings.size());
        args.add(tenantSetKey);
        for (int i = 0; i < idStrings.size(); i++) {
            String idVal = idStrings.get(i);
            keys.add(keyStrategy.tenantHotOwnerKey(namespace, idVal));
            args.add(idVal);
        }
        try {
            jedis.requireSameSlot(keys);
            Object raw = jedis.eval(ATOMIC_TENANT_REMOVE_BATCH_SCRIPT, keys, args);
            return raw instanceof Number num && num.longValue() == 0L;
        } catch (RuntimeException fallback) {
            return false;
        }
    }

    private void removeTenantMembership(ID id) {
        String namespace = metadata.redisNamespace();
        String idValue = String.valueOf(id);
        String ownerKey = keyStrategy.tenantHotOwnerKey(namespace, idValue);
        String rawOwner = jedis.commands().get(ownerKey);
        if (rawOwner == null) {
            return;
        }
        TenantOwnerRecord ownerRecord = TenantOwnerRecord.decode(rawOwner);
        if (ownerRecord.tenantSetKey() == null) {
            jedis.commands().del(ownerKey);
            return;
        }
        String payloadBytesKey = ownerRecord.payloadBytesKey() == null ? "" : ownerRecord.payloadBytesKey();
        if (tryAtomicTenantRemoveBatch(
                namespace,
                tenantAdmissionLockKey(ownerRecord.tenantSetKey()),
                ownerRecord.tenantSetKey(),
                payloadBytesKey,
                List.of(idValue))) {
            return;
        }
        withTenantAdmissionLock(
                ownerRecord.tenantSetKey(),
                () -> {
                    TenantOwnerRecord currentOwner =
                            TenantOwnerRecord.decode(jedis.commands().get(ownerKey));
                    if (currentOwner.tenantSetKey() != null) {
                        jedis.commands().zrem(currentOwner.tenantSetKey(), idValue);
                        decrementPayloadBytes(
                                currentOwner.payloadBytesKey(), currentOwner.payloadBytes());
                    }
                    jedis.commands().del(ownerKey);
                    return null;
                });
    }

    private boolean allowTenantMemoryBudget(
            String tenantSetKey,
            String payloadBytesKey,
            String idValue,
            TenantCacheQuota quota,
            long estimatedPayloadBytes,
            long replacedPayloadBytes) {
        long incomingPayloadBytes = Math.max(1L, estimatedPayloadBytes);
        long budgetBytes = quota.memoryBudgetBytes();
        if (tenantProjectedMemoryBytes(
                        tenantSetKey, payloadBytesKey, incomingPayloadBytes, replacedPayloadBytes, budgetBytes)
                <= budgetBytes) {
            return true;
        }
        if (!quota.evictOnBreach()) {
            return false;
        }
        evictUntilTenantMemoryFits(
                tenantSetKey,
                payloadBytesKey,
                idValue,
                quota,
                incomingPayloadBytes,
                replacedPayloadBytes);
        return tenantProjectedMemoryBytes(
                        tenantSetKey, payloadBytesKey, incomingPayloadBytes, replacedPayloadBytes, budgetBytes)
                <= budgetBytes;
    }

    private void evictUntilTenantMemoryFits(
            String tenantSetKey,
            String payloadBytesKey,
            String protectedId,
            TenantCacheQuota quota,
            long incomingPayloadBytes,
            long replacedPayloadBytes) {
        long budgetBytes = quota.memoryBudgetBytes();
        int attempts = 0;
        long projected;
        while ((projected =
                        tenantProjectedMemoryBytes(
                                tenantSetKey,
                                payloadBytesKey,
                                incomingPayloadBytes,
                                replacedPayloadBytes,
                                budgetBytes))
                > budgetBytes) {
            List<String> candidates = jedis.commands().zrange(tenantSetKey, 0, 31);
            if (candidates == null || candidates.isEmpty()) {
                return;
            }
            List<String> eligible = new ArrayList<>(candidates.size());
            for (int i = 0; i < candidates.size(); i++) {
                String candidate = candidates.get(i);
                if (!candidate.equals(protectedId)) {
                    eligible.add(candidate);
                }
            }
            if (eligible.isEmpty()) {
                return;
            }
            long excessBytes = projected - budgetBytes;
            String namespace = metadata.redisNamespace();
            String[] ownerKeys = new String[eligible.size()];
            for (int i = 0; i < eligible.size(); i++) {
                ownerKeys[i] = keyStrategy.tenantHotOwnerKey(namespace, eligible.get(i));
            }
            List<String> rawOwners = jedis.mget(ownerKeys);
            List<String> victims = new ArrayList<>(eligible.size());
            long reclaimedBytes = 0L;
            for (int i = 0; i < eligible.size(); i++) {
                victims.add(eligible.get(i));
                String rawOwner = rawOwners != null && i < rawOwners.size() ? rawOwners.get(i) : null;
                long ownerBytes = rawOwner == null ? 0L : TenantOwnerRecord.decode(rawOwner).payloadBytes();
                reclaimedBytes += Math.max(1L, ownerBytes);
                if (reclaimedBytes >= excessBytes) {
                    break;
                }
            }
            removeTenantEvictedBatch(victims, tenantSetKey, payloadBytesKey);
            recordEviction(victims.size());
            attempts++;
            if (attempts > 1_024) {
                return;
            }
        }
    }

    /**
     * Batched tenant eviction executed while the caller already holds {@code tenantSetKey}'s
     * admission lock. Collapses per-victim sequential removals into 2 pipelined RTTs.
     */
    @SuppressWarnings("unchecked")
    private void removeTenantEvictedBatch(
            List<String> evictedIds, String lockedTenantSetKey, String lockedPayloadBytesKey) {
        if (evictedIds == null || evictedIds.isEmpty()) {
            return;
        }
        if (evictedIds.size() == 1) {
            removeEntity((ID) evictedIds.get(0));
            return;
        }
        if (!queryIndexManager.hasCompositeSortIndexes()) {
            removeTenantEvictedBatchUnfenced(evictedIds, lockedTenantSetKey, lockedPayloadBytesKey);
            return;
        }
        queryIndexManager.withCompositeMutation(() -> {
            removeTenantEvictedBatchUnfenced(evictedIds, lockedTenantSetKey, lockedPayloadBytesKey);
            return null;
        });
    }

    @SuppressWarnings("unchecked")
    private void removeTenantEvictedBatchUnfenced(
            List<String> evictedIds, String lockedTenantSetKey, String lockedPayloadBytesKey) {
        int count = evictedIds.size();
        String namespace = metadata.redisNamespace();
        for (int i = 0; i < count; i++) {
            recentTouches.forget((ID) evictedIds.get(i));
        }
        var readPipeline = openPipelineQuietly(jedis);
        if (readPipeline == null) {
            for (int i = 0; i < count; i++) {
                removeEntityUnfenced((ID) evictedIds.get(i), true);
            }
            return;
        }
        List<redis.clients.jedis.Response<String>> ownerResponses = new ArrayList<>(count);
        List<redis.clients.jedis.Response<Map<String, String>>> metaResponses = new ArrayList<>(count);
        try (readPipeline) {
            for (int i = 0; i < count; i++) {
                String idValue = evictedIds.get(i);
                ownerResponses.add(readPipeline.get(keyStrategy.tenantHotOwnerKey(namespace, idValue)));
                metaResponses.add(readPipeline.hgetAll(keyStrategy.indexMetaKey(namespace, idValue)));
            }
            readPipeline.sync();
        }
        List<Map<String, String>> metaValuesList = new ArrayList<>(count);
        List<String> sameTenantIds = new ArrayList<>(count);
        List<String> otherTenantIds = null;
        long sameTenantReclaimedBytes = 0L;
        for (int i = 0; i < count; i++) {
            String idValue = evictedIds.get(i);
            String rawOwner = ownerResponses.get(i).get();
            if (rawOwner != null) {
                TenantOwnerRecord ownerRecord = TenantOwnerRecord.decode(rawOwner);
                if (lockedTenantSetKey.equals(ownerRecord.tenantSetKey())) {
                    sameTenantIds.add(idValue);
                    if (lockedPayloadBytesKey != null
                            && lockedPayloadBytesKey.equals(ownerRecord.payloadBytesKey())) {
                        sameTenantReclaimedBytes += Math.max(0L, ownerRecord.payloadBytes());
                    } else if (ownerRecord.payloadBytesKey() != null && ownerRecord.payloadBytes() > 0L) {
                        if (otherTenantIds == null) {
                            otherTenantIds = new ArrayList<>();
                        }
                        otherTenantIds.add(idValue);
                    }
                } else if (ownerRecord.tenantSetKey() != null) {
                    if (otherTenantIds == null) {
                        otherTenantIds = new ArrayList<>();
                    }
                    otherTenantIds.add(idValue);
                } else {
                    sameTenantIds.add(idValue);
                }
            } else {
                sameTenantIds.add(idValue);
            }
            metaValuesList.add(metaResponses.get(i).get());
        }
        String hotSetKey = keyStrategy.hotSetKey(namespace);
        String[] allIdsArr = evictedIds.toArray(String[]::new);
        redis.clients.jedis.Response<Long> remainingBytesResp = null;
        try (var writePipeline = jedis.pipeline()) {
            for (int i = 0; i < count; i++) {
                writePipeline.del(keyStrategy.entityKey(namespace, evictedIds.get(i)));
            }
            writePipeline.zrem(hotSetKey, allIdsArr);
            if (!sameTenantIds.isEmpty()) {
                writePipeline.zrem(lockedTenantSetKey, sameTenantIds.toArray(String[]::new));
                for (int i = 0; i < sameTenantIds.size(); i++) {
                    writePipeline.del(keyStrategy.tenantHotOwnerKey(namespace, sameTenantIds.get(i)));
                }
            }
            if (sameTenantReclaimedBytes > 0L && lockedPayloadBytesKey != null) {
                remainingBytesResp = writePipeline.decrBy(lockedPayloadBytesKey, sameTenantReclaimedBytes);
            }
            queryIndexManager.appendBatchDeleteCommands(writePipeline, evictedIds, metaValuesList);
            writePipeline.sync();
        }
        if (remainingBytesResp != null) {
            Long remaining = remainingBytesResp.get();
            if (remaining != null && remaining <= 0L) {
                jedis.commands().del(lockedPayloadBytesKey);
            }
        }
        if (otherTenantIds != null) {
            for (int i = 0; i < otherTenantIds.size(); i++) {
                removeTenantMembership((ID) otherTenantIds.get(i));
            }
        }
    }

    private boolean tenantWithinMemoryBudget(
            String tenantSetKey, String payloadBytesKey, TenantCacheQuota quota) {
        long budgetBytes = quota.memoryBudgetBytes();
        return tenantProjectedMemoryBytes(tenantSetKey, payloadBytesKey, 0L, 0L, budgetBytes)
                <= budgetBytes;
    }

    private long tenantProjectedMemoryBytes(
            String tenantSetKey,
            String payloadBytesKey,
            long incomingPayloadBytes,
            long replacedPayloadBytes,
            long budgetBytes) {
        long currentPayloadBytes =
                Math.max(
                        0L,
                        parseLong(jedis.commands().get(payloadBytesKey), 0L)
                                - Math.max(0L, replacedPayloadBytes));
        long base = currentPayloadBytes + Math.max(0L, incomingPayloadBytes);
        if (budgetBytes > 0L) {
            long sz = jedis.commands().zcard(tenantSetKey);
            long estimated = base + sz * 112L + 256L;
            if (estimated < (budgetBytes * 85L) / 100L) {
                return estimated;
            }
        }
        return base
                + redisMemoryUsage(tenantSetKey)
                + redisMemoryUsage(payloadBytesKey);
    }

    private long redisMemoryUsage(String key) {
        try {
            Long bytes = jedis.commands().memoryUsage(key);
            return bytes == null ? 0L : Math.max(0L, bytes);
        } catch (RuntimeException ignored) {
            return 0L;
        }
    }

    private long measuredPayloadBytes(ID id, long fallback) {
        long redisBytes = redisMemoryUsage(keyStrategy.entityKey(metadata.redisNamespace(), id));
        return redisBytes > 0L ? redisBytes : Math.max(1L, fallback);
    }

    private long estimatePayloadBytes(String encoded) {
        if (encoded == null || encoded.isEmpty()) {
            return 1L;
        }
        return com.reactor.cachedb.core.codec.Utf8Length.of(encoded) + 128L;
    }

    private TenantOwnerRecord readTenantOwner(ID id) {
        return TenantOwnerRecord.decode(
                jedis.commands().get(keyStrategy.tenantHotOwnerKey(metadata.redisNamespace(), id)));
    }

    private void incrementPayloadBytes(String payloadBytesKey, long bytes) {
        if (payloadBytesKey == null || bytes <= 0L) {
            return;
        }
        jedis.commands().incrBy(payloadBytesKey, bytes);
    }

    private void decrementPayloadBytes(String payloadBytesKey, long bytes) {
        if (payloadBytesKey == null || bytes <= 0L) {
            return;
        }
        long remaining = jedis.commands().decrBy(payloadBytesKey, bytes);
        if (remaining <= 0L) {
            jedis.commands().del(payloadBytesKey);
        }
    }

    private Object columnValue(Map<String, Object> columns, String columnName) {
        if (columns == null || columnName == null) {
            return null;
        }
        if (columns.containsKey(columnName)) {
            return columns.get(columnName);
        }
        for (Map.Entry<String, Object> entry : columns.entrySet()) {
            String key = entry.getKey();
            if (key != null && key.equalsIgnoreCase(columnName)) {
                return entry.getValue();
            }
        }
        return null;
    }

    private void recordTenantAdmission(
            RouteCacheContract contract, String tenantValue, boolean admitted) {
        if (performanceCollector == null) {
            return;
        }
        performanceCollector.recordCacheAdmission(
                "tenant-quota:"
                        + contract.routeName()
                        + ":"
                        + metadata.entityName()
                        + ":"
                        + tenantValue,
                admitted);
    }

    private void recordEviction(int evictedCount) {
        if (performanceCollector == null || evictedCount <= 0) {
            return;
        }
        performanceCollector.recordCacheEviction("entity:" + metadata.entityName(), evictedCount);
    }

    private <R> R withTenantAdmissionLock(String tenantSetKey, Supplier<R> action) {
        String lockKey = tenantAdmissionLockKey(tenantSetKey);
        Set<String> heldLocks = heldTenantLocks.get();
        if (heldLocks.contains(lockKey)) {
            return action.get();
        }
        String owner = UUID.randomUUID().toString();
        boolean acquired = false;
        for (int attempt = 0; attempt < 100 && !acquired; attempt++) {
            acquired =
                    jedis.commands()
                                    .set(
                                            lockKey,
                                            owner,
                                            SetParams.setParams()
                                                    .nx()
                                                    .px(TENANT_ADMISSION_LOCK_MILLIS))
                            != null;
            if (!acquired) {
                sleepTenantLockRetry();
            }
        }
        if (!acquired) {
            throw new TenantAdmissionBusyException();
        }
        heldLocks.add(lockKey);
        try {
            return action.get();
        } finally {
            heldLocks.remove(lockKey);
            if (heldLocks.isEmpty()) {
                heldTenantLocks.remove();
            }
            jedis.eval(RELEASE_LOCK_SCRIPT, List.of(lockKey), List.of(owner));
        }
    }

    private void sleepTenantLockRetry() {
        try {
            Thread.sleep(10L);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(
                    "Interrupted while waiting for tenant cache admission", exception);
        }
    }

    private static final class TenantAdmissionBusyException extends IllegalStateException {
        private TenantAdmissionBusyException() {
            super("Tenant cache admission is busy");
        }
    }

    private long parseLong(String value, long fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private record TenantOwnerRecord(
            String tenantSetKey, String payloadBytesKey, long payloadBytes) {
        private static TenantOwnerRecord decode(String encoded) {
            if (encoded == null || encoded.isBlank()) {
                return new TenantOwnerRecord(null, null, 0L);
            }
            String[] parts = encoded.split("\\n", -1);
            if (parts.length == 1) {
                return new TenantOwnerRecord(parts[0], null, 0L);
            }
            return new TenantOwnerRecord(
                    blankToNull(parts[0]),
                    blankToNull(parts.length > 1 ? parts[1] : null),
                    parsePayloadBytes(parts.length > 2 ? parts[2] : null));
        }

        private static String encode(
                String tenantSetKey, String payloadBytesKey, long payloadBytes) {
            return tenantSetKey + "\n" + payloadBytesKey + "\n" + Math.max(0L, payloadBytes);
        }

        private static String blankToNull(String value) {
            return value == null || value.isBlank() ? null : value;
        }

        private static long parsePayloadBytes(String value) {
            if (value == null || value.isBlank()) {
                return 0L;
            }
            try {
                return Math.max(0L, Long.parseLong(value.trim()));
            } catch (NumberFormatException ignored) {
                return 0L;
            }
        }
    }
}
