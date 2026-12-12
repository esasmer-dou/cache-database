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

    private final RedisWriteCoalescingConfig config;
    private final Function<T, ID> idAccessor;
    private final Function<List<T>, List<WriteReceipt<T, ID>>> batchExecutor;
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition lingerCond = lock.newCondition();
    private final ArrayDeque<PendingWrite<T, ID>> queue = new ArrayDeque<>();
    private boolean leaderActive;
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
        boolean bypassDirect = false;

        lock.lock();
        try {
            if (queue.size() >= config.maxQueuedRequests()) {
                bypassedWrites.increment();
                bypassDirect = true;
            } else {
                queue.addLast(request);
                if (!leaderActive) {
                    leaderActive = true;
                    isLeader = true;
                } else if (queue.size() >= config.maxBatchSize()) {
                    lingerCond.signal();
                }
            }
        } finally {
            lock.unlock();
        }

        if (bypassDirect) {
            return executeSingleDirect(entity);
        }

        if (isLeader) {
            leadSingleBatch(true);
            return extractResult(request);
        }

        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(config.timeoutMillis());
        while (!request.done) {
            if (request.promotedLeader) {
                leadSingleBatch(false);
                break;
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
                PendingWrite<T, ID> next = queue.peekFirst();
                if (next != null) {
                    return next;
                }
                leaderActive = false;
            }
            return null;
        } finally {
            lock.unlock();
        }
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

    private void leadSingleBatch(boolean allowInitialLinger) {
        long lingerNanos = allowInitialLinger ? config.maxLingerMicros() * 1_000L : 0L;
        List<PendingWrite<T, ID>> batch = null;
        String batchTenant = null;
        PendingWrite<T, ID> nextLeader = null;
        try {
            lock.lock();
            try {
                if (queue.isEmpty()) {
                    leaderActive = false;
                    return;
                }
                if (lingerNanos > 0L && queue.size() == 1 && config.maxBatchSize() > 1) {
                    long remaining = lingerNanos;
                    while (remaining > 0L && queue.size() < config.maxBatchSize()) {
                        try {
                            remaining = lingerCond.awaitNanos(remaining);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                }
                int maxBatch = Math.min(config.maxBatchSize(), queue.size());
                batch = new ArrayList<>(maxBatch);
                Set<ID> seenIds = maxBatch > 1 ? HashSet.newHashSet(maxBatch) : null;
                PendingWrite<T, ID> first = queue.pollFirst();
                batchTenant = first.tenant;
                batch.add(first);
                if (seenIds != null) {
                    seenIds.add(first.id);
                }
                while (batch.size() < config.maxBatchSize() && !queue.isEmpty()) {
                    PendingWrite<T, ID> peek = queue.peekFirst();
                    // Preserve strict tenant isolation and per-ID ordering.
                    if (!Objects.equals(batchTenant, peek.tenant)) {
                        break;
                    }
                    if (seenIds != null && !seenIds.add(peek.id)) {
                        break;
                    }
                    batch.add(queue.pollFirst());
                }
            } finally {
                lock.unlock();
            }

            executeBatch(batch, batchTenant);
        } finally {
            lock.lock();
            try {
                PendingWrite<T, ID> head = queue.peekFirst();
                if (head != null) {
                    // Hand leadership immediately to the next queued writer so this thread returns without starvation.
                    nextLeader = head;
                } else {
                    leaderActive = false;
                }
            } finally {
                lock.unlock();
            }
            if (nextLeader != null) {
                nextLeader.promoteToLeader();
            }
        }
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
