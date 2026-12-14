package com.reactor.cachedb.redis;

import com.reactor.cachedb.core.config.RedisWriteCoalescingConfig;
import com.reactor.cachedb.core.model.WriteReceipt;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/**
 * Bounded, carrier-pin-free adaptive write micro-batcher for concurrent single-entity {@code save()} calls.
 *
 * <p>Uses RocksDB-style single-batch leader-follower handoff on the calling virtual/platform thread
 * (zero background thread pools, zero {@code synchronized} carrier pinning, zero
 * {@code CompletableFuture.Delayer} timer contention). Each leader executes ONLY its own batch and
 * immediately hands leadership to the next queued head writer, eliminating leader starvation while
 * preserving strict tenant isolation and per-ID ordering.
 */
public final class RedisWriteCoalescer<T, ID> {
    private static final class PendingWrite<T, ID> {
        final T entity;
        final ID id;
        final String tenant;
        final Thread waiter;
        volatile boolean done;
        volatile boolean promotedLeader;
        WriteReceipt<T, ID> receipt;
        Throwable failure;

        PendingWrite(T entity, ID id, String tenant, Thread waiter) {
            this.entity = entity;
            this.id = id;
            this.tenant = tenant;
            this.waiter = waiter;
        }

        void complete(WriteReceipt<T, ID> value) {
            this.receipt = value;
            this.done = true;
            LockSupport.unpark(waiter);
        }

        void completeExceptionally(Throwable error) {
            this.failure = error;
            this.done = true;
            LockSupport.unpark(waiter);
        }

        void promoteToLeader() {
            this.promotedLeader = true;
            LockSupport.unpark(waiter);
        }
    }

    private static final int MAX_CONCURRENT_LEADERS = 4;

    private final RedisWriteCoalescingConfig config;
    private final Function<T, ID> idAccessor;
    private final Function<List<T>, List<WriteReceipt<T, ID>>> batchExecutor;
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition lingerCond = lock.newCondition();
    private final ArrayDeque<PendingWrite<T, ID>> queue = new ArrayDeque<>();
    private final HashSet<ID> inFlightIds = new HashSet<>();
    private int activeLeaders;
    private int lingeringLeaders;
    private String lingeringTenant;
    private boolean hasLingeringTenant;
    private final LongAdder batchesExecuted = new LongAdder();
    private final LongAdder coalescedWrites = new LongAdder();
    private final LongAdder directWrites = new LongAdder();
    private final LongAdder bypassedWrites = new LongAdder();

    RedisWriteCoalescer(
            RedisWriteCoalescingConfig config,
            Function<T, ID> idAccessor,
            Function<List<T>, List<WriteReceipt<T, ID>>> batchExecutor) {
        this.config = Objects.requireNonNull(config, "config");
        this.idAccessor = Objects.requireNonNull(idAccessor, "idAccessor");
        this.batchExecutor = Objects.requireNonNull(batchExecutor, "batchExecutor");
    }

    public long batchesExecuted() {
        return batchesExecuted.sum();
    }

    public long coalescedWrites() {
        return coalescedWrites.sum();
    }

    public long directWrites() {
        return directWrites.sum();
    }

    public long bypassedWrites() {
        return bypassedWrites.sum();
    }

    void recordBypass() {
        bypassedWrites.increment();
    }

    WriteReceipt<T, ID> submit(T entity, String tenant) {
        ID id = idAccessor.apply(entity);
        if (id == null) {
            throw new IllegalArgumentException("Entity id must not be null");
        }
        Thread current = Thread.currentThread();
        PendingWrite<T, ID> request = new PendingWrite<>(entity, id, tenant, current);
        boolean isLeader = false;
        boolean allowLinger = false;
        boolean bypassDirect = false;

        lock.lock();
        try {
            if (queue.size() >= config.maxQueuedRequests()) {
                bypassedWrites.increment();
                bypassDirect = true;
            } else {
                queue.addLast(request);
                if (activeLeaders == 0) {
                    activeLeaders = 1;
                    isLeader = true;
                    allowLinger = true;
                    request.promotedLeader = true;
                } else {
                    boolean sameAsLingering = lingeringLeaders > 0
                            && hasLingeringTenant
                            && Objects.equals(lingeringTenant, tenant);
                    if (sameAsLingering && queue.size() < config.maxBatchSize()) {
                        // Let this request fold into the active lingering batch for the same tenant.
                    } else if (sameAsLingering) {
                        lingerCond.signal();
                    } else if (activeLeaders < MAX_CONCURRENT_LEADERS
                            && !inFlightIds.contains(id)
                            && !hasEarlierSameIdLocked(request)) {
                        // Disjoint tenant (or queue overflow beyond maxBatchSize): run up to 4 batches concurrently.
                        boolean disjointTenant = !hasLingeringTenant || !Objects.equals(lingeringTenant, tenant);
                        if (disjointTenant || queue.size() >= config.maxBatchSize()) {
                            activeLeaders++;
                            isLeader = true;
                            allowLinger = disjointTenant && config.maxBatchSize() > 1;
                            request.promotedLeader = true;
                        }
                    }
                    if (!isLeader && queue.size() >= config.maxBatchSize()) {
                        lingerCond.signalAll();
                    }
                }
            }
        } finally {
            lock.unlock();
        }

        if (bypassDirect) {
            return executeSingleDirect(entity);
        }

        if (isLeader) {
            leadSingleBatch(allowLinger, request);
            if (request.done) {
                return extractResult(request);
            }
        }

        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(config.timeoutMillis());
        while (!request.done) {
            if (request.promotedLeader) {
                leadSingleBatch(false, request);
                if (request.done) {
                    break;
                }
                continue;
            }
            long remaining = deadlineNanos - System.nanoTime();
            if (remaining <= 0L) {
                PendingWrite<T, ID> handoff = cancelOrHandoff(request);
                if (handoff != null) {
                    handoff.promoteToLeader();
                }
                if (request.done) {
                    break;
                }
                throw new IllegalStateException(
                        "Timed out waiting for coalesced Redis write after " + config.timeoutMillis() + " ms");
            }
            LockSupport.parkNanos(this, remaining);
            if (Thread.interrupted()) {
                PendingWrite<T, ID> handoff = cancelOrHandoff(request);
                if (handoff != null) {
                    handoff.promoteToLeader();
                }
                if (request.done) {
                    Thread.currentThread().interrupt();
                    break;
                }
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted waiting for coalesced Redis write");
            }
        }
        return extractResult(request);
    }

    private PendingWrite<T, ID> cancelOrHandoff(PendingWrite<T, ID> request) {
        lock.lock();
        try {
            if (request.done) {
                return null;
            }
            queue.remove(request);
            if (request.promotedLeader) {
                PendingWrite<T, ID> next = findEligibleNextLeaderLocked();
                if (next != null) {
                    next.promotedLeader = true;
                    return next;
                }
                activeLeaders = Math.max(0, activeLeaders - 1);
            }
            return null;
        } finally {
            lock.unlock();
        }
    }

    private boolean hasEarlierSameIdLocked(PendingWrite<T, ID> target) {
        for (PendingWrite<T, ID> item : queue) {
            if (item == target) {
                return false;
            }
            if (item.id.equals(target.id)) {
                return true;
            }
        }
        return false;
    }

    private PendingWrite<T, ID> findEligibleNextLeaderLocked() {
        Set<ID> seen = null;
        for (PendingWrite<T, ID> candidate : queue) {
            boolean firstForId = seen == null ? true : !seen.contains(candidate.id);
            if (seen == null) {
                seen = new HashSet<>();
            }
            seen.add(candidate.id);
            if (firstForId && !candidate.promotedLeader && !inFlightIds.contains(candidate.id)) {
                return candidate;
            }
        }
        return null;
    }

    private WriteReceipt<T, ID> extractResult(PendingWrite<T, ID> request) {
        Throwable failure = request.failure;
        if (failure != null) {
            if (failure instanceof RuntimeException runtime) throw runtime;
            if (failure instanceof Error error) throw error;
            throw new IllegalStateException("Coalesced Redis write failed", failure);
        }
        return request.receipt;
    }

    private WriteReceipt<T, ID> executeSingleDirect(T entity) {
        directWrites.increment();
        List<WriteReceipt<T, ID>> receipts = batchExecutor.apply(List.of(entity));
        return receipts.get(0);
    }

    private void leadSingleBatch(boolean allowInitialLinger, PendingWrite<T, ID> preferredSeed) {
        long lingerNanos = allowInitialLinger ? config.maxLingerMicros() * 1_000L : 0L;
        List<PendingWrite<T, ID>> batch = null;
        String batchTenant = null;
        List<PendingWrite<T, ID>> nextLeaders = null;
        try {
            lock.lock();
            try {
                if (queue.isEmpty()) {
                    return;
                }
                if (lingerNanos > 0L && config.maxBatchSize() > 1) {
                    String seedTenant = preferredSeed != null ? preferredSeed.tenant : queue.peekFirst().tenant;
                    if (countQueuedForTenantLocked(seedTenant) < config.maxBatchSize()) {
                        lingeringLeaders++;
                        if (lingeringLeaders == 1) {
                            lingeringTenant = seedTenant;
                            hasLingeringTenant = true;
                        }
                        try {
                            long remaining = lingerNanos;
                            while (remaining > 0L
                                    && countQueuedForTenantLocked(seedTenant) < config.maxBatchSize()) {
                                try {
                                    remaining = lingerCond.awaitNanos(remaining);
                                } catch (InterruptedException interrupted) {
                                    Thread.currentThread().interrupt();
                                    break;
                                }
                            }
                        } finally {
                            lingeringLeaders--;
                            if (lingeringLeaders == 0) {
                                hasLingeringTenant = false;
                                lingeringTenant = null;
                            }
                        }
                    }
                }
                if (preferredSeed != null) {
                    preferredSeed.promotedLeader = false;
                }
                PendingWrite<T, ID> first = pollFirstEligibleLocked(preferredSeed);
                if (first == null) {
                    return;
                }
                int maxBatch = Math.min(config.maxBatchSize(), queue.size() + 1);
                batch = new ArrayList<>(maxBatch);
                Set<ID> seenIds = maxBatch > 1 ? HashSet.newHashSet(maxBatch) : null;
                batchTenant = first.tenant;
                batch.add(first);
                inFlightIds.add(first.id);
                if (seenIds != null) {
                    seenIds.add(first.id);
                }
                if (batch.size() < config.maxBatchSize() && !queue.isEmpty()) {
                    // Drain compatible items for this tenant preserving strict per-ID order.
                    // Never skip ahead of an earlier queued write for the same ID.
                    Set<ID> blockedIds = null;
                    var it = queue.iterator();
                    while (batch.size() < config.maxBatchSize() && it.hasNext()) {
                        PendingWrite<T, ID> candidate = it.next();
                        if (candidate.promotedLeader) {
                            if (blockedIds == null) blockedIds = new HashSet<>();
                            blockedIds.add(candidate.id);
                            continue;
                        }
                        if (!Objects.equals(batchTenant, candidate.tenant)) {
                            // Preserve cross-tenant isolation and stop scanning if same ID appears across tenants.
                            if (blockedIds == null) blockedIds = new HashSet<>();
                            blockedIds.add(candidate.id);
                            continue;
                        }
                        if (inFlightIds.contains(candidate.id)
                                || (seenIds != null && seenIds.contains(candidate.id))
                                || (blockedIds != null && blockedIds.contains(candidate.id))) {
                            if (blockedIds == null) blockedIds = new HashSet<>();
                            blockedIds.add(candidate.id);
                            continue;
                        }
                        it.remove();
                        batch.add(candidate);
                        inFlightIds.add(candidate.id);
                        if (seenIds != null) {
                            seenIds.add(candidate.id);
                        }
                    }
                }
            } finally {
                lock.unlock();
            }

            if (batch != null && !batch.isEmpty()) {
                executeBatch(batch, batchTenant);
            }
        } finally {
            lock.lock();
            try {
                if (batch != null) {
                    for (int i = 0; i < batch.size(); i++) {
                        inFlightIds.remove(batch.get(i).id);
                    }
                }
                activeLeaders = Math.max(0, activeLeaders - 1);
                while (activeLeaders < MAX_CONCURRENT_LEADERS) {
                    PendingWrite<T, ID> candidate = findEligibleNextLeaderLocked();
                    if (candidate == null) {
                        break;
                    }
                    // Only spawn multiple leaders on handoff if there is work for another tenant or >maxBatchSize.
                    if (activeLeaders > 0 && queue.size() < config.maxBatchSize()
                            && !hasDistinctTenantInQueueLocked(candidate.tenant)) {
                        break;
                    }
                    candidate.promotedLeader = true;
                    activeLeaders++;
                    if (nextLeaders == null) {
                        nextLeaders = new ArrayList<>(2);
                    }
                    nextLeaders.add(candidate);
                }
            } finally {
                lock.unlock();
            }
            if (nextLeaders != null) {
                for (int i = 0; i < nextLeaders.size(); i++) {
                    LockSupport.unpark(nextLeaders.get(i).waiter);
                }
            }
        }
    }

    private int countQueuedForTenantLocked(String tenant) {
        int count = 0;
        for (PendingWrite<T, ID> item : queue) {
            if (Objects.equals(item.tenant, tenant)) {
                count++;
            }
        }
        return count;
    }

    private boolean hasDistinctTenantInQueueLocked(String tenant) {
        for (PendingWrite<T, ID> item : queue) {
            if (!Objects.equals(item.tenant, tenant)) {
                return true;
            }
        }
        return false;
    }

    private PendingWrite<T, ID> pollFirstEligibleLocked(PendingWrite<T, ID> preferredSeed) {
        if (preferredSeed != null && !preferredSeed.done
                && !inFlightIds.contains(preferredSeed.id)
                && !hasEarlierSameIdLocked(preferredSeed)) {
            if (queue.remove(preferredSeed)) {
                preferredSeed.promotedLeader = false;
                return preferredSeed;
            }
        }
        Set<ID> seen = null;
        var it = queue.iterator();
        while (it.hasNext()) {
            PendingWrite<T, ID> candidate = it.next();
            boolean firstForId = seen == null || !seen.contains(candidate.id);
            if (seen == null) {
                seen = new HashSet<>();
            }
            seen.add(candidate.id);
            if (firstForId && !inFlightIds.contains(candidate.id)) {
                it.remove();
                candidate.promotedLeader = false;
                return candidate;
            }
        }
        return null;
    }

    private void executeBatch(List<PendingWrite<T, ID>> batch, String batchTenant) {
        int size = batch.size();
        List<T> entities = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            entities.add(batch.get(i).entity);
        }
        try {
            List<WriteReceipt<T, ID>> receipts;
            if (batchTenant != null) {
                try (var scope = com.reactor.cachedb.core.tenant.CacheTenantContext.withTenant(batchTenant)) {
                    receipts = batchExecutor.apply(entities);
                }
            } else {
                receipts = batchExecutor.apply(entities);
            }
            if (receipts == null || receipts.size() != size) {
                IllegalStateException mismatch = new IllegalStateException(
                        "Coalesced batch receipt count mismatch: expected=" + size
                                + " actual=" + (receipts == null ? -1 : receipts.size()));
                for (int i = 0; i < size; i++) {
                    batch.get(i).completeExceptionally(mismatch);
                }
                return;
            }
            batchesExecuted.increment();
            if (size > 1) {
                coalescedWrites.add(size);
            } else {
                directWrites.increment();
            }
            for (int i = 0; i < size; i++) {
                batch.get(i).complete(receipts.get(i));
            }
        } catch (Throwable failure) {
            for (int i = 0; i < size; i++) {
                batch.get(i).completeExceptionally(failure);
            }
        }
    }
}
