package com.reactor.cachedb.redis;

import com.reactor.cachedb.core.config.RedisReadCoalescingConfig;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import redis.clients.jedis.exceptions.JedisConnectionException;
import redis.clients.jedis.exceptions.JedisDataException;

/** Bounded raw transport. Entity, tenant, causal and near-cache policies remain with the caller. */
final class RedisReadCoalescer implements AutoCloseable {
    private static final System.Logger LOG = System.getLogger(RedisReadCoalescer.class.getName());
    static final int HARD_SYNC_OVERFLOW_WAITERS = 8192;
    static final long HARD_SYNC_OVERFLOW_BYTES = 16L * 1024 * 1024;
    private enum Kind { REGULAR, ASYNC_DIRECT, SYNC_DIRECT }
    private static final class Batch {
        private final ArrayList<Request> requests;
        private final Kind kind;
        private final DeliveryLease lease;
        Batch(List<Request> requests, Kind kind, DeliveryLease lease) {
            this.requests = requests instanceof ArrayList<Request> al ? al : new ArrayList<>(requests);
            this.kind = kind; this.lease = lease;
        }
        static Batch single(Request request, Kind kind, DeliveryLease lease) {
            ArrayList<Request> list = new ArrayList<>(1);
            list.add(request);
            return new Batch(list, kind, lease);
        }
        List<Request> requests() { return requests; }
        Kind kind() { return kind; }
        boolean synchronousOnly() {
            for (int i = 0, n = requests.size(); i < n; i++) if (requests.get(i).async) return false;
            return true;
        }
    }
    private static final class DeliveryLease {
        long bytes;
        DeliveryLease(long bytes) { this.bytes = bytes; }
    }
    record AsyncBatchRead(
            CompletableFuture<RedisPointRead[]> result,
            CompletableFuture<Void> physical) {}
    record AsyncRawBatchRead(
            CompletableFuture<RedisBoundedPointRead.RawRead[]> result,
            CompletableFuture<Void> physical) {}

    record State(int inFlight, int asyncDirect, int syncDirect, int queued, long queuedBytes,
            int asyncAdmitted, int deadlineAlarms, int deadlineDeliveries,
            long reservedReplyBytes, int deliveryBatches, int pendingContinuations,
            int syncOverflowWaiters, long syncOverflowBytes) {}

    private final RedisClientOperations client;
    private final Runnable beforeWorkerStart;
    private final RedisReadCoalescingConfig config;
    private final int maxInFlight;
    private final int asyncLimit;
    private final int maxSyncOverflowWaiters;
    private final long maxSyncOverflowBytes;
    private interface DeadlineEntry {
        long deadlineNanos();
        void onDeadline();
    }

    private static final int WHEEL_BUCKETS = 64;
    private static final int WHEEL_MASK = WHEEL_BUCKETS - 1;
    private final Semaphore asyncAdmission;
    private final long wheelTickNanos;
    private final long wheelOriginNanos = System.nanoTime();
    @SuppressWarnings("unchecked")
    private final java.util.Set<DeadlineEntry>[] deadlineWheel = new java.util.Set[WHEEL_BUCKETS];
    private final AtomicInteger activeDeadlineCount = new AtomicInteger();
    private final AtomicBoolean sweeperParked = new AtomicBoolean();
    private final AtomicReference<Thread> deadlineSweeper = new AtomicReference<>();
    private final AtomicInteger deadlineDeliveries = new AtomicInteger();
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition rawIdle = lock.newCondition();
    private final ArrayDeque<Request> queue = new ArrayDeque<>();
    private final ThreadLocal<Boolean> callbackOwner = new ThreadLocal<>();
    private final LongAdder batches = new LongAdder();
    private final LongAdder transported = new LongAdder();
    private final LongAdder coalesced = new LongAdder();
    private final LongAdder bypassed = new LongAdder();
    private int inFlight;
    private int asyncDirect;
    private int syncDirect;
    private int queueReservations;
    private long queuedBytes;
    private long reservedReplyBytes;
    private int deliveryBatches;
    private volatile boolean closed;
    private SyncOverflowWaiter firstSyncOverflow, lastSyncOverflow;
    private int syncOverflowWaiters;
    private long syncOverflowBytes;

    private final class SyncOverflowWaiter {
        final Request request;
        final Condition ready = lock.newCondition();
        SyncOverflowWaiter previous, next;
        boolean linked;
        SyncOverflowWaiter(Request request) { this.request = request; }
    }

    RedisReadCoalescer(RedisClientOperations client, RedisReadCoalescingConfig config, int maxPool) {
        this(client, config, maxPool, HARD_SYNC_OVERFLOW_WAITERS, HARD_SYNC_OVERFLOW_BYTES);
    }

    /** Smaller explicit limits are a package-local deterministic test seam; public runtime uses hard limits. */
    RedisReadCoalescer(RedisClientOperations client, RedisReadCoalescingConfig config, int maxPool,
            int maxSyncOverflowWaiters, long maxSyncOverflowBytes) {
        this(client, config, maxPool, maxSyncOverflowWaiters, maxSyncOverflowBytes, () -> {});
    }

    /** Package-local seam for holding or failing dispatched worker startup deterministically. */
    RedisReadCoalescer(RedisClientOperations client, RedisReadCoalescingConfig config, int maxPool,
            int maxSyncOverflowWaiters, long maxSyncOverflowBytes, Runnable beforeWorkerStart) {
        if (maxSyncOverflowWaiters < 1 || maxSyncOverflowWaiters > HARD_SYNC_OVERFLOW_WAITERS
                || maxSyncOverflowBytes < 1 || maxSyncOverflowBytes > HARD_SYNC_OVERFLOW_BYTES)
            throw new IllegalArgumentException("Invalid sync overflow limits");
        this.maxSyncOverflowWaiters = maxSyncOverflowWaiters;
        this.maxSyncOverflowBytes = maxSyncOverflowBytes;
        this.client = Objects.requireNonNull(client);
        this.beforeWorkerStart = Objects.requireNonNull(beforeWorkerStart);
        this.config = Objects.requireNonNull(config);
        maxInFlight = config.resolveMaxInFlight(maxPool);
        // Also bound raw-completed workers retained by arbitrary inline future callbacks.
        asyncLimit = Math.addExact(config.maxQueuedRequests(),
                Math.addExact(maxInFlight, config.maxAsyncDirect()));
        asyncAdmission = new Semaphore(asyncLimit);
        this.wheelTickNanos = Math.max(
                1_000_000L,
                Math.min(20_000_000L, TimeUnit.MILLISECONDS.toNanos(Math.max(4L, config.timeoutMillis())) / 4L));
        for (int i = 0; i < WHEEL_BUCKETS; i++) {
            deadlineWheel[i] = java.util.concurrent.ConcurrentHashMap.newKeySet(16);
        }
    }

    private int wheelBucketFor(long deadlineNanos) {
        long delta = deadlineNanos - wheelOriginNanos;
        long tick = delta <= 0L ? 0L : delta / wheelTickNanos;
        return (int) (tick & WHEEL_MASK);
    }

    private boolean removeDeadline(DeadlineEntry entry) {
        if (deadlineWheel[wheelBucketFor(entry.deadlineNanos())].remove(entry)) {
            activeDeadlineCount.decrementAndGet();
            return true;
        }
        return false;
    }

    private void registerDeadline(DeadlineEntry entry) {
        if (deadlineWheel[wheelBucketFor(entry.deadlineNanos())].add(entry)) {
            activeDeadlineCount.incrementAndGet();
        }
        Thread sweeper = deadlineSweeper.get();
        if (sweeper == null) {
            Thread candidate = Thread.ofPlatform()
                    .name("cachedb-redis-read-deadlines")
                    .daemon(true)
                    .inheritInheritableThreadLocals(false)
                    .unstarted(this::sweepDeadlines);
            if (deadlineSweeper.compareAndSet(null, candidate)) {
                candidate.start();
                sweeper = candidate;
            } else {
                sweeper = deadlineSweeper.get();
            }
        }
        if (sweeperParked.compareAndSet(true, false)) {
            java.util.concurrent.locks.LockSupport.unpark(sweeper);
        }
    }

    private void sweepDeadlines() {
        long currentTick = 0L;
        while (true) {
            if (activeDeadlineCount.get() == 0) {
                // Existing active deadlines survive close(); exit only once closed AND drained.
                if (closed) return;
                sweeperParked.set(true);
                if (activeDeadlineCount.get() == 0 && !closed) {
                    java.util.concurrent.locks.LockSupport.park();
                }
                sweeperParked.set(false);
                long nowTick = Math.max(0L, (System.nanoTime() - wheelOriginNanos) / wheelTickNanos);
                if (nowTick > currentTick + 1L) {
                    currentTick = nowTick - 1L;
                }
                continue;
            }
            long now = System.nanoTime();
            long targetTick = Math.max(0L, (now - wheelOriginNanos) / wheelTickNanos);
            long minRemaining = wheelTickNanos;
            long startTick = (targetTick - currentTick >= WHEEL_BUCKETS)
                    ? targetTick - WHEEL_BUCKETS + 1L
                    : currentTick;
            for (long tick = startTick; tick <= targetTick; tick++) {
                var bucket = deadlineWheel[(int) (tick & WHEEL_MASK)];
                if (bucket.isEmpty()) continue;
                for (DeadlineEntry entry : bucket) {
                    long remaining = entry.deadlineNanos() - now;
                    if (remaining <= 0L) {
                        if (removeDeadline(entry)) {
                            try {
                                entry.onDeadline();
                            } catch (RuntimeException | Error failure) {
                                LOG.log(System.Logger.Level.ERROR, "Deadline sweeper dispatch failed", failure);
                            }
                        }
                    } else if (remaining < minRemaining) {
                        minRemaining = remaining;
                    }
                }
            }
            if (targetTick > currentTick) {
                currentTick = targetTick;
            }
            if (activeDeadlineCount.get() > 0) {
                java.util.concurrent.locks.LockSupport.parkNanos(minRemaining);
            }
        }
    }

    RedisPointRead readSync(String entity, String tombstone, boolean needTtl) {
        return (RedisPointRead) readSyncInternal(new Request(entity, tombstone, needTtl, false, false));
    }

    RedisBoundedPointRead.RawRead readSyncRaw(String entity, String tombstone, boolean needTtl) {
        return (RedisBoundedPointRead.RawRead) readSyncInternal(new Request(entity, tombstone, needTtl, false, true));
    }

    private Object readSyncInternal(Request request) {
        Batch immediate;
        try { immediate = admit(request); }
        catch (RuntimeException | Error failure) {
            request.physicallyFinished();
            request.deliverRaw(null, failure);
            throw failure;
        }
        if (immediate != null) execute(immediate); // No dispatch, executor hop or parked worker for the first sync read.
        if (request.isSyncCompleted()) {
            return request.unwrapSync();
        }
        request.syncWaiter = Thread.currentThread();
        try {
            for (;;) {
                if (request.isSyncCompleted()) {
                    return request.unwrapSync();
                }
                if (Thread.currentThread().isInterrupted()) {
                    if (unlink(request)) request.physicallyFinished();
                    var failure = new JedisConnectionException(
                            "Interrupted waiting for Redis point read", new InterruptedException());
                    request.deliverRaw(null, failure);
                    throw failure;
                }
                long remaining = request.deadline - System.nanoTime();
                if (remaining <= 0L) {
                    var failure = timeout(new TimeoutException());
                    if (unlink(request)) request.physicallyFinished();
                    request.deliverRaw(null, failure);
                    throw failure;
                }
                java.util.concurrent.locks.LockSupport.parkNanos(remaining);
            }
        } finally {
            request.syncWaiter = null;
        }
    }

    @SuppressWarnings("unchecked")
    CompletableFuture<RedisPointRead> readAsync(String entity, String tombstone, boolean needTtl) {
        return (CompletableFuture<RedisPointRead>) (CompletableFuture<?>) readAsyncInternal(entity, tombstone, needTtl, false);
    }

    @SuppressWarnings("unchecked")
    CompletableFuture<RedisBoundedPointRead.RawRead> readAsyncRaw(String entity, String tombstone, boolean needTtl) {
        return (CompletableFuture<RedisBoundedPointRead.RawRead>) (CompletableFuture<?>) readAsyncInternal(entity, tombstone, needTtl, true);
    }

    private CompletableFuture<Object> readAsyncInternal(String entity, String tombstone, boolean needTtl, boolean rawBinary) {
        Request request;
        try {
            request = new Request(entity, tombstone, needTtl, true, rawBinary);
        } catch (RuntimeException invalid) {
            return CompletableFuture.failedFuture(invalid);
        }
        if (!asyncAdmission.tryAcquire()) {
            bypassed.increment();
            return CompletableFuture.failedFuture(rejected("Redis async delivery admission is full"));
        }
        request.markHasAdmission();
        try {
            request.armDeadline();
            Batch immediate = admit(request);
            if (immediate != null) dispatch(immediate);
        } catch (RuntimeException | Error failure) {
            request.physicallyFinished();
            request.deliverRaw(null, failure);
        }
        return request.future;
    }

    /**
     * Batched async point-read fast path for bulk windows ({@code findAllAsync}): collapses up to
     * 512 misses into 1 {@code RedisBoundedPointRead} RTT, 1 Virtual Thread, 1 delivery lease,
     * and 1 deadline timer. Returns {@code null} when saturated so caller falls back to FIFO queue.
     */
    AsyncBatchRead tryReadBatchAsync(List<RedisBoundedPointRead.KeyPair> keys) {
        AsyncRawBatchRead raw = tryReadBatchAsyncRaw(keys);
        if (raw == null) return null;
        CompletableFuture<RedisPointRead[]> converted = raw.result().thenApply(rawReads -> {
            RedisPointRead[] out = new RedisPointRead[rawReads.length];
            for (int i = 0; i < rawReads.length; i++) {
                out[i] = rawReads[i] == null ? null : rawReads[i].toPointRead();
            }
            return out;
        });
        return new AsyncBatchRead(converted, raw.physical());
    }

    AsyncRawBatchRead tryReadBatchAsyncRaw(List<RedisBoundedPointRead.KeyPair> keys) {
        if (keys == null || keys.size() <= 1 || keys.size() > 512) {
            return null;
        }
        for (int i = 0; i < keys.size(); i++) {
            RedisBoundedPointRead.KeyPair kp = keys.get(i);
            validKey(kp.entity());
            validKey(kp.tombstone());
        }
        if (!asyncAdmission.tryAcquire()) {
            return null;
        }
        DeliveryLease lease = null;
        lock.lock();
        try {
            if (closed || firstSyncOverflow != null || inFlight >= maxInFlight || !deliveryAvailable()) {
                asyncAdmission.release();
                return null;
            }
            inFlight++;
            lease = reserveDelivery();
        } finally {
            lock.unlock();
        }
        DeliveryLease ownedLease = lease;
        CompletableFuture<RedisBoundedPointRead.RawRead[]> result = new CompletableFuture<>();
        CompletableFuture<Void> physical = new CompletableFuture<>();
        AtomicBoolean deliveryClaimed = new AtomicBoolean();
        AtomicBoolean admissionReleased = new AtomicBoolean();
        AtomicBoolean rawFinished = new AtomicBoolean();
        AtomicBoolean alarmDone = new AtomicBoolean();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(config.timeoutMillis());
        Runnable releaseAdmission = () -> {
            if (rawFinished.get() && alarmDone.get() && admissionReleased.compareAndSet(false, true)) {
                asyncAdmission.release();
            }
        };
        DeadlineEntry batchAlarm = new DeadlineEntry() {
            @Override public long deadlineNanos() { return deadline; }
            @Override public void onDeadline() {
                if (deliveryClaimed.compareAndSet(false, true)) {
                    result.completeExceptionally(timeout(new TimeoutException("Redis batched point-read deadline elapsed")));
                }
                alarmDone.set(true);
                releaseAdmission.run();
            }
        };
        registerDeadline(batchAlarm);
        try {
            beforeWorkerStart.run();
            Thread.ofVirtual().name("cachedb-redis-read-batch").inheritInheritableThreadLocals(false).start(() -> {
                RedisBoundedPointRead.RawRead[] reads = null;
                Throwable failure = null;
                long contentBytes = 0L;
                try {
                    if (!result.isDone() && deadline - System.nanoTime() > 0) {
                        batches.increment();
                        transported.add(keys.size());
                        coalesced.add(keys.size() - 1L);
                        var measured = RedisBoundedPointRead.readMeasuredRaw(client, keys, config.maxReplyBytes());
                        reads = measured.reads();
                        contentBytes = measured.contentBytes();
                    }
                } catch (Throwable transportFailure) {
                    if (transportFailure instanceof JedisDataException budget
                            && ("CACHEDB_READ_BUDGET".equals(budget.getMessage())
                                    || "ERR CACHEDB_READ_BUDGET".equals(budget.getMessage()))) {
                        // Budget-only retry: fall back to sequential bounded individual reads.
                        try {
                            reads = new RedisBoundedPointRead.RawRead[keys.size()];
                            for (int i = 0; i < keys.size(); i++) {
                                if (result.isDone() || deadline - System.nanoTime() <= 0) break;
                                var single = RedisBoundedPointRead.readMeasuredRaw(
                                        client, List.of(keys.get(i)), config.maxReplyBytes());
                                reads[i] = single.reads()[0];
                                contentBytes += single.contentBytes();
                            }
                        } catch (Throwable retryFailure) {
                            failure = retryFailure;
                            reads = null;
                        }
                    } else {
                        failure = transportFailure;
                    }
                } finally {
                    List<Batch> next;
                    lock.lock();
                    try {
                        inFlight--;
                        long delta = contentBytes - ownedLease.bytes;
                        ownedLease.bytes = contentBytes;
                        reservedReplyBytes += delta;
                        signalSyncOverflow();
                        next = drain();
                        if (inFlight == 0 && asyncDirect == 0 && syncDirect == 0) {
                            rawIdle.signalAll();
                        }
                    } finally {
                        lock.unlock();
                    }
                    for (Batch nextBatch : next) dispatch(nextBatch);
                    try {
                        if (removeDeadline(batchAlarm)) {
                            alarmDone.set(true);
                        }
                        if (deliveryClaimed.compareAndSet(false, true)) {
                            if (failure != null) result.completeExceptionally(failure);
                            else if (reads != null) result.complete(reads);
                            else result.completeExceptionally(timeout(new TimeoutException("Redis batched point-read deadline elapsed")));
                        }
                    } finally {
                        lock.lock();
                        try {
                            reservedReplyBytes -= ownedLease.bytes;
                            ownedLease.bytes = 0L;
                            deliveryBatches--;
                            signalSyncOverflow();
                            next = drain();
                        } finally {
                            lock.unlock();
                        }
                        for (Batch nextBatch : next) dispatch(nextBatch);
                        physical.complete(null);
                        rawFinished.set(true);
                        releaseAdmission.run();
                    }
                }
            });
        } catch (Throwable dispatchFailure) {
            if (removeDeadline(batchAlarm)) alarmDone.set(true);
            lock.lock();
            try {
                inFlight--;
                reservedReplyBytes -= ownedLease.bytes;
                ownedLease.bytes = 0L;
                deliveryBatches--;
                signalSyncOverflow();
                if (inFlight == 0 && asyncDirect == 0 && syncDirect == 0) rawIdle.signalAll();
            } finally {
                lock.unlock();
            }
            if (deliveryClaimed.compareAndSet(false, true)) result.completeExceptionally(dispatchFailure);
            physical.complete(null);
            rawFinished.set(true);
            releaseAdmission.run();
        }
        return new AsyncRawBatchRead(result, physical);
    }

    private Batch admit(Request request) {
        lock.lock();
        try {
            if (closed) throw rejected("Redis read runtime is closed");
            if (request.isDeliveryClaimed() || request.deadline - System.nanoTime() <= 0)
                throw timeout(new TimeoutException("Redis point-read admission deadline elapsed"));
            if (!config.enabled()) bypassed.increment();
            boolean fifo = config.enabled() || request.async;
            boolean earlierOverflow = !request.async && firstSyncOverflow != null;
            if (!request.async && !deliveryAvailable() && callbackOwned())
                throw rejected("Redis reply delivery memory is full inside an inline completion callback");
            if (fifo && !earlierOverflow && queue.isEmpty() && inFlight < maxInFlight && deliveryAvailable()) {
                inFlight++;
                return Batch.single(request, Kind.REGULAR, reserveDelivery());
            }
            if (fifo && !earlierOverflow && queueReservations < config.maxQueuedRequests()
                    && request.retainedBytes <= config.maxQueuedBytes() - queuedBytes) {
                request.queued = true;
                request.markQueueReserved();
                queueReservations++;
                queue.addLast(request);
                queuedBytes += request.retainedBytes;
                return null;
            }
            if (config.enabled()) bypassed.increment();
            if (!request.async) {
                if (firstSyncOverflow != null || !deliveryAvailable()) return awaitSyncOverflow(request);
                syncDirect++;
                return Batch.single(request, Kind.SYNC_DIRECT, reserveDelivery());
            }
            if (!config.enabled())
                throw rejected("Redis async singleton FIFO queue is full");
            if (asyncDirect >= config.maxAsyncDirect() || !deliveryAvailable())
                throw rejected("Redis async direct overflow admission is full");
            asyncDirect++;
            return Batch.single(request, Kind.ASYNC_DIRECT, reserveDelivery());
        } finally {
            lock.unlock();
        }
    }

    /** Called by the original synchronous caller with lock held; awaitNanos releases that lock. */
    private Batch awaitSyncOverflow(Request request) {
        if (callbackOwned())
            throw rejected("Redis sync overflow cannot wait inside an inline completion callback");
        if (syncOverflowWaiters == maxSyncOverflowWaiters
                || request.retainedBytes > maxSyncOverflowBytes - syncOverflowBytes)
            throw rejected("Redis sync overflow waiter count/byte admission is full");
        var waiter = new SyncOverflowWaiter(request);
        waiter.previous = lastSyncOverflow;
        if (lastSyncOverflow == null) firstSyncOverflow = waiter;
        else lastSyncOverflow.next = waiter;
        lastSyncOverflow = waiter;
        waiter.linked = true;
        syncOverflowWaiters++;
        syncOverflowBytes += request.retainedBytes;
        try {
            for (;;) {
                if (closed) throw rejected("Redis read runtime is closed");
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                long remaining = request.deadline - System.nanoTime();
                if (remaining <= 0)
                    throw timeout(new TimeoutException("Redis sync overflow memory deadline elapsed"));
                if (firstSyncOverflow == waiter && deliveryAvailable()) {
                    removeSyncOverflow(waiter);
                    DeliveryLease lease = reserveDelivery();
                    syncDirect++; // Only actual transport owns this counter, never a memory waiter.
                    signalSyncOverflow();
                    return Batch.single(request, Kind.SYNC_DIRECT, lease);
                }
                waiter.ready.awaitNanos(remaining);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new JedisConnectionException("Interrupted waiting for Redis sync overflow memory", interrupted);
        } finally {
            removeSyncOverflow(waiter);
            signalSyncOverflow();
        }
    }

    /** O(1) unlink even when many interrupted/timed-out callers leave out of order. Caller holds lock. */
    private void removeSyncOverflow(SyncOverflowWaiter waiter) {
        if (!waiter.linked) return;
        if (waiter.previous == null) firstSyncOverflow = waiter.next;
        else waiter.previous.next = waiter.next;
        if (waiter.next == null) lastSyncOverflow = waiter.previous;
        else waiter.next.previous = waiter.previous;
        waiter.previous = null;
        waiter.next = null;
        waiter.linked = false;
        syncOverflowWaiters--;
        syncOverflowBytes -= waiter.request.retainedBytes;
    }

    /** Wake one head only. Admissions chain another signal if a whole reply credit remains. */
    private void signalSyncOverflow() {
        if (firstSyncOverflow != null && deliveryAvailable()) firstSyncOverflow.ready.signal();
    }

    private void dispatch(Batch batch) {
        try {
            beforeWorkerStart.run();
            // Only dispatched workers may continue; an original synchronous caller must return independently.
            Thread.ofVirtual().name("cachedb-redis-read").inheritInheritableThreadLocals(false)
                    .start(() -> {
                        Batch current = batch;
                        while (current != null) current = execute(current, true);
                    });
        } catch (Throwable dispatchFailure) {
            finish(batch, null, dispatchFailure);
        }
    }

    private void execute(Batch batch) {
        execute(batch, false);
    }

    private Batch execute(Batch batch, boolean retainSynchronousSuccessor) {
        List<Request> current = batch.requests();
        var active = new ArrayList<Request>(current.size());
        var keys = new ArrayList<RedisBoundedPointRead.KeyPair>(current.size());
        long now = System.nanoTime();
        for (int i = 0, n = current.size(); i < n; i++) {
            Request request = current.get(i);
            if (!request.isDone() && request.deadline - now > 0) {
                active.add(request);
                keys.add(new RedisBoundedPointRead.KeyPair(request.entity, request.tombstone, request.needTtl));
            }
        }
        RedisBoundedPointRead.RawRead[] results = null;
        long contentBytes = 0;
        Throwable failure = null;
        try {
            if (!keys.isEmpty()) {
                batches.increment();
                transported.add(keys.size());
                coalesced.add(Math.max(0, keys.size() - 1));
                var measured = RedisBoundedPointRead.readMeasuredRaw(client, keys, config.maxReplyBytes());
                results = measured.reads();
                contentBytes = measured.contentBytes();
            }
        } catch (Throwable transportFailure) {
            if (active.size() > 1 && transportFailure instanceof JedisDataException budget
                    && ("CACHEDB_READ_BUDGET".equals(budget.getMessage())
                            || "ERR CACHEDB_READ_BUDGET".equals(budget.getMessage()))) {
                // Only script-owned admission errors are retryable. Never retry transport/ACL/type failures.
                bypassed.add(active.size());
                active.clear();
                return finish(batch, null, null, 0, true, false);
            }
            failure = transportFailure;
        }
        // Map before delivery; skipped/cancelled requests do not shift other identities' positions.
        var mapped = new RedisBoundedPointRead.RawRead[current.size()];
        if (results != null) {
            int index = 0;
            for (int i = 0; i < current.size(); i++)
                if (index < active.size() && current.get(i) == active.get(index))
                    mapped[i] = results[index++];
        }
        if (results != null) java.util.Arrays.fill(results, null);
        active.clear();
        return finish(batch, mapped, failure, contentBytes, false, retainSynchronousSuccessor);
    }

    private void finish(Batch batch, RedisBoundedPointRead.RawRead[] results, Throwable failure) {
        finish(batch, results, failure, 0, false, false);
    }

    private Batch finish(Batch batch, RedisBoundedPointRead.RawRead[] results, Throwable failure, long contentBytes,
            boolean debatch, boolean retainSynchronousSuccessor) {
        boolean synchronousOnly = !debatch && batch.synchronousOnly();
        boolean retain = retainSynchronousSuccessor && synchronousOnly;
        List<Batch> next;
        List<Request> abandoned = null;
        lock.lock();
        try {
            switch (batch.kind()) {
                case REGULAR -> inFlight--;
                case ASYNC_DIRECT -> asyncDirect--;
                case SYNC_DIRECT -> syncDirect--;
            }
            // Physical admission is independent of retained-result memory. No callback runs under this lock.
            reservedReplyBytes -= batch.lease.bytes - contentBytes;
            batch.lease.bytes = contentBytes;
            if (!debatch) for (Request request : batch.requests()) releaseQueueReservation(request);
            if (debatch) {
                abandoned = new ArrayList<>();
                // Reservations never left this queue's accounting. Reverse insertion preserves FIFO order.
                for (int i = batch.requests().size() - 1; i >= 0; i--) {
                    Request request = batch.requests().get(i);
                    if (!closed && !request.isDeliveryClaimed() && request.deadline - System.nanoTime() > 0) {
                        if (!request.isQueueReserved()) throw new IllegalStateException("Debatch without queue reservation");
                        request.individual = true;
                        request.queued = true;
                        queue.addFirst(request);
                    } else {
                        request.markDetached();
                        releaseQueueReservation(request);
                        abandoned.add(request);
                    }
                }
                batch.requests().clear();
            }
            next = drain();
            signalSyncOverflow();
            if (inFlight == 0 && asyncDirect == 0 && syncDirect == 0) rawIdle.signalAll();
        } finally {
            lock.unlock();
        }
        // Private synchronous futures cannot invoke user callbacks; publish them before worker startup.
        List<Batch> deferred = synchronousOnly ? next : null;
        Batch continuation = null;
        try {
            try {
                if (deferred == null) continuation = dispatchOrRetain(next, retain);
                if (abandoned != null) {
                    Throwable rejection = closed ? rejected("Redis read runtime is closed")
                            : timeout(new TimeoutException("Redis point-read deadline elapsed before debatching"));
                    for (Request request : abandoned) request.physicallyFinished();
                    for (Request request : abandoned) if (!request.async) request.deliverRaw(null, rejection);
                    for (Request request : abandoned) if (request.async) request.deliverRaw(null, rejection);
                    abandoned.clear();
                }
                if (synchronousOnly) {
                    deliverBatch(batch, results, failure);
                } else {
                    Boolean outerOwner = callbackOwner.get();
                    callbackOwner.set(Boolean.TRUE);
                    try { deliverBatch(batch, results, failure); }
                    finally {
                        if (outerOwner == null) callbackOwner.remove();
                        else callbackOwner.set(outerOwner);
                    }
                }
            } finally {
                try {
                    if (results != null) java.util.Arrays.fill(results, null);
                    batch.requests().clear(); // Drop all framework-owned completed-future references BEFORE returning credit.
                    lock.lock();
                    try {
                        reservedReplyBytes -= batch.lease.bytes;
                        batch.lease.bytes = 0;
                        deliveryBatches--;
                        next = drain();
                        signalSyncOverflow();
                    } finally { lock.unlock(); }
                } finally {
                    // Both drains own reservations, even if delivery, cleanup or a sibling handoff fails.
                    try {
                        if (deferred != null) continuation = dispatchOrRetain(deferred, retain);
                    } finally {
                        if (next != deferred) {
                            if (continuation == null) continuation = dispatchOrRetain(next, retain);
                            else dispatchOrRetain(next, false);
                        }
                    }
                }
            }
            return continuation;
        } catch (RuntimeException | Error deliveryFailure) {
            // A reserved successor must not be stranded if completion or cleanup fails.
            if (continuation != null) {
                try { dispatch(continuation); }
                catch (RuntimeException | Error handoffFailure) {
                    if (handoffFailure != deliveryFailure) deliveryFailure.addSuppressed(handoffFailure);
                }
            }
            throw deliveryFailure;
        }
    }

    private Batch dispatchOrRetain(List<Batch> next, boolean retain) {
        if (next.isEmpty()) return null;
        // Retain only one wholly synchronous successor; mixed/async and siblings still need workers.
        if (retain && next.size() == 1 && next.getFirst().synchronousOnly()) {
            Batch successor = next.getFirst();
            next.clear();
            return successor;
        }
        Throwable handoffFailure = null;
        for (Batch successor : next) {
            try { dispatch(successor); }
            catch (RuntimeException | Error failure) {
                if (handoffFailure == null) handoffFailure = failure;
                else if (handoffFailure != failure) handoffFailure.addSuppressed(failure);
            }
        }
        next.clear();
        if (handoffFailure != null) return RedisReadCoalescer.<RuntimeException, Batch>rethrow(handoffFailure);
        return null;
    }


    private void deliverBatch(Batch batch, RedisBoundedPointRead.RawRead[] results, Throwable failure) {
        // Physical stages of every row precede all data callbacks, even when those callbacks block.
        for (Request request : batch.requests()) request.physicallyFinished();
        for (int pass = 0; pass < 2; pass++) {
            for (int i = 0; i < batch.requests().size(); i++) {
                Request request = batch.requests().get(i);
                if (request == null || request.async != (pass == 1)) continue;
                batch.requests().set(i, null); // Do not retain completed sibling futures behind another callback.
                Throwable error = failure;
                RedisBoundedPointRead.RawRead result = results == null ? null : results[i];
                if (results != null) results[i] = null;
                if (error == null && (result == null || request.deadline - System.nanoTime() <= 0))
                    error = timeout(new TimeoutException("Redis point-read delivery deadline elapsed"));
                request.deliverRaw(result, error);
            }
        }
    }

    private boolean callbackOwned() {
        Boolean owned = callbackOwner.get();
        if (owned == null) callbackOwner.remove();
        return Boolean.TRUE.equals(owned);
    }

    /** Caller holds lock. Reserve a whole possible reply BEFORE any GET materializes it. */
    private boolean deliveryAvailable() {
        return config.maxReplyBytes() <= config.maxLiveReplyBytes() - reservedReplyBytes;
    }

    private DeliveryLease reserveDelivery() {
        if (!deliveryAvailable()) throw new IllegalStateException("Missing reply-memory reservation");
        reservedReplyBytes += config.maxReplyBytes();
        deliveryBatches++;
        return new DeliveryLease(config.maxReplyBytes());
    }

    /** Caller holds lock; callbacks, network I/O and waiting are forbidden in this method. */
    private List<Batch> drain() {
        if (closed || queue.isEmpty() || inFlight >= maxInFlight || !deliveryAvailable()) {
            return List.of();
        }
        var next = new ArrayList<Batch>(Math.min(maxInFlight - inFlight, queue.size()));
        int identities = config.enabled() ? config.maxBatchKeys() : 1;
        while (!closed && inFlight < maxInFlight && deliveryAvailable()) {
            if (queue.isEmpty()) break;
            var selected = new ArrayList<Request>(Math.min(queue.size(), queue.peekFirst().individual ? 1 : identities));
            long bytes = 0;
            while (!queue.isEmpty() && selected.size() < identities) {
                Request request = queue.peekFirst();
                if (!selected.isEmpty() && (selected.getFirst().individual || request.individual
                        || request.retainedBytes > config.maxQueuedBytes() - bytes)) break;
                queue.removeFirst();
                request.queued = false;
                bytes += request.retainedBytes;
                selected.add(request);
            }
            inFlight++;
            next.add(new Batch(selected, Kind.REGULAR, reserveDelivery()));
        }
        return next;
    }

    private boolean unlink(Request request) {
        lock.lock();
        try {
            if (request.queued && queue.remove(request)) {
                request.queued = false;
                releaseQueueReservation(request);
                request.markDetached();
                return true;
            }
            return false;
        } finally {
            lock.unlock();
        }
    }

    /** Caller holds lock; queued origins retain this reservation through any budget-only retry. */
    private void releaseQueueReservation(Request request) {
        if (!request.clearQueueReserved()) return;
        queueReservations--;
        queuedBytes -= request.retainedBytes;
    }

    private void releaseQueueReservationAfterIo(Request request) {
        if (!request.isQueueReserved()) return;
        lock.lock();
        try { releaseQueueReservation(request); }
        finally { lock.unlock(); }
    }

    CompletableFuture<Void> physicalCompletion(CompletableFuture<?> read) {
        if (read instanceof RedisReadCoalescer.ReadFuture owned) {
            if (owned.request.owner != this) throw new IllegalArgumentException("Read belongs to another Redis runtime");
            return owned.request.physical;
        }
        // The Redis adapter passes only this runtime's immediate failedFuture rejections here.
        if (!read.isDone()) throw new IllegalArgumentException("Read is not owned by this Redis runtime");
        return CompletableFuture.completedFuture(null);
    }

    RedisReadRuntime.Metrics metrics() {
        long count = batches.sum();
        return new RedisReadRuntime.Metrics(count, coalesced.sum(),
                count == 0 ? 0 : (double) transported.sum() / count, bypassed.sum());
    }

    RedisReadRuntime.DeliveryMemory deliveryMemory() {
        lock.lock();
        try { return new RedisReadRuntime.DeliveryMemory(reservedReplyBytes, config.maxLiveReplyBytes(), deliveryBatches); }
        finally { lock.unlock(); }
    }


    RedisReadRuntime.SyncOverflowWaits syncOverflowWaits() {
        lock.lock();
        try { return new RedisReadRuntime.SyncOverflowWaits(
                syncOverflowWaiters, syncOverflowBytes, maxSyncOverflowWaiters, maxSyncOverflowBytes); }
        finally { lock.unlock(); }
    }

    State state() {
        lock.lock();
        try {
            return new State(inFlight, asyncDirect, syncDirect, queueReservations, queuedBytes,
                    asyncLimit - asyncAdmission.availablePermits(), activeDeadlineCount.get(), deadlineDeliveries.get(),
                    reservedReplyBytes, deliveryBatches, (int) queue.stream().filter(request -> request.individual).count(),
                    syncOverflowWaiters, syncOverflowBytes);
        } finally {
            lock.unlock();
        }
    }

    @Override public void close() {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        List<Request> rejected;
        lock.lock();
        try {
            if (closed) return;
            closed = true;
            for (SyncOverflowWaiter waiter = firstSyncOverflow; waiter != null; waiter = waiter.next)
                waiter.ready.signalAll(); // Terminal wakeup of every bounded caller; accounting stays honest until exit.
            rejected = new ArrayList<>(queue);
            queue.clear();
            for (Request request : rejected) {
                request.queued = false;
                request.markDetached();
                releaseQueueReservation(request);
            }
        } finally {
            lock.unlock();
        }
        Thread sweeper = deadlineSweeper.get();
        if (sweeper != null) {
            sweeperParked.set(false);
            java.util.concurrent.locks.LockSupport.unpark(sweeper);
        } // Existing active deadlines survive; sweeper exits cleanly once drained.
        // Every queued/debatched request is charged to the same 4096/16-MiB queue; close uses <=8 chunks.
        for (int offset = 0; offset < rejected.size(); offset += 512) {
            List<Request> chunk = rejected.subList(offset, Math.min(offset + 512, rejected.size()));
            Thread.ofVirtual().name("cachedb-redis-read-close").inheritInheritableThreadLocals(false)
                    .start(() -> {
                        var failure = rejected("Redis read runtime is closed");
                        for (Request request : chunk) if (!request.async) { request.physicallyFinished(); request.deliverRaw(null, failure); }
                        for (Request request : chunk) if (request.async) { request.physicallyFinished(); request.deliverRaw(null, failure); }
                    });
        }
        lock.lock();
        try {
            while (inFlight != 0 || asyncDirect != 0 || syncDirect != 0) {
                long remaining = end - System.nanoTime();
                if (remaining <= 0) break;
                try {
                    rawIdle.awaitNanos(remaining);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            // No fake decrement on shutdown timeout: live I/O owns its counters until finish().
        } finally {
            lock.unlock();
        }
    }

    private final class Request implements DeadlineEntry {
        private static final int FLAG_ADMISSION_RELEASED = 1 << 0;
        private static final int FLAG_DELIVERY_CLAIMED   = 1 << 1;
        private static final int FLAG_PHYSICAL_CLAIMED   = 1 << 2;
        private static final int FLAG_DEADLINE_ARMED     = 1 << 3;
        private static final int FLAG_RAW_FINISHED       = 1 << 4;
        private static final int FLAG_DELIVERY_FINISHED  = 1 << 5;
        private static final int FLAG_DETACHED           = 1 << 6;
        private static final int FLAG_HAS_ADMISSION      = 1 << 7;
        private static final int FLAG_QUEUE_RESERVED     = 1 << 8;
        private static final int FLAG_SYNC_COMPLETED     = 1 << 9;
        private static final int FLAG_ALARM_RUNNING      = 1 << 10;
        private static final int FLAG_ALARM_DONE         = 1 << 11;
        private static final int ADMISSION_READY_MASK =
                FLAG_HAS_ADMISSION | FLAG_RAW_FINISHED | FLAG_DELIVERY_FINISHED;
        private static final int ADMISSION_CHECK_MASK =
                ADMISSION_READY_MASK | FLAG_ADMISSION_RELEASED | FLAG_ALARM_RUNNING;
        private static final java.lang.invoke.VarHandle STATE_VH;
        static {
            try {
                STATE_VH = java.lang.invoke.MethodHandles.lookup()
                        .findVarHandle(Request.class, "state", int.class);
            } catch (ReflectiveOperationException impossible) {
                throw new ExceptionInInitializerError(impossible);
            }
        }

        final String entity;
        final String tombstone;
        final boolean needTtl;
        final boolean async;
        final boolean rawBinary;
        final long retainedBytes;
        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(config.timeoutMillis());
        final RedisReadCoalescer owner = RedisReadCoalescer.this;
        final ReadFuture future;
        final CompletableFuture<Void> physical;
        volatile int state;
        Object syncValue;
        Throwable syncFailure;
        volatile Thread syncWaiter;
        boolean queued; // Actual deque membership, guarded by lock.
        boolean individual; // A budget-only retry must not be merged again.

        Request(String entity, String tombstone, boolean needTtl, boolean async, boolean rawBinary) {
            this.entity = validKey(entity);
            this.tombstone = validKey(tombstone);
            this.needTtl = needTtl;
            this.async = async;
            this.rawBinary = rawBinary;
            this.retainedBytes = 512L + 2L * (entity.length() + tombstone.length());
            this.future = async ? new ReadFuture(this) : null;
            this.physical = async ? new CompletableFuture<>() : null;
        }

        boolean isDeliveryClaimed() { return (state & FLAG_DELIVERY_CLAIMED) != 0; }
        boolean isSyncCompleted() { return (state & FLAG_SYNC_COMPLETED) != 0; }
        boolean isQueueReserved() { return (state & FLAG_QUEUE_RESERVED) != 0; }
        boolean isDetached() { return (state & FLAG_DETACHED) != 0; }
        boolean isDone() {
            return async ? future.isDone() : (state & FLAG_DELIVERY_CLAIMED) != 0;
        }
        void markHasAdmission() { STATE_VH.getAndBitwiseOr(this, FLAG_HAS_ADMISSION); }
        void markQueueReserved() { STATE_VH.getAndBitwiseOr(this, FLAG_QUEUE_RESERVED); }
        void markDetached() { STATE_VH.getAndBitwiseOr(this, FLAG_DETACHED); }
        boolean clearQueueReserved() {
            for (;;) {
                int s = state;
                if ((s & FLAG_QUEUE_RESERVED) == 0) return false;
                if (STATE_VH.compareAndSet(this, s, s & ~FLAG_QUEUE_RESERVED)) return true;
            }
        }
        boolean claimDelivery() {
            for (;;) {
                int s = state;
                if ((s & FLAG_DELIVERY_CLAIMED) != 0) return false;
                if (STATE_VH.compareAndSet(this, s, s | FLAG_DELIVERY_CLAIMED)) return true;
            }
        }
        private boolean claimPhysical() {
            for (;;) {
                int s = state;
                if ((s & FLAG_PHYSICAL_CLAIMED) != 0) return false;
                if (STATE_VH.compareAndSet(this, s, s | FLAG_PHYSICAL_CLAIMED)) return true;
            }
        }
        private boolean tryStartExpiry() {
            for (;;) {
                int s = state;
                if ((s & (FLAG_ALARM_RUNNING | FLAG_ALARM_DONE)) != 0) return false;
                if (STATE_VH.compareAndSet(this, s, s | FLAG_ALARM_RUNNING)) return true;
            }
        }
        private void markExpiryDone() {
            for (;;) {
                int s = state;
                int next = (s & ~FLAG_ALARM_RUNNING) | FLAG_ALARM_DONE;
                if (STATE_VH.compareAndSet(this, s, next)) return;
            }
        }
        Object unwrapSync() {
            Throwable f = this.syncFailure;
            if (f != null) return RedisReadCoalescer.<RuntimeException, Object>rethrow(f);
            return this.syncValue;
        }

        @Override public long deadlineNanos() { return deadline; }
        @Override public void onDeadline() { dispatchExpiry(); }

        void armDeadline() {
            STATE_VH.getAndBitwiseOr(this, FLAG_DEADLINE_ARMED);
            registerDeadline(this);
            if (isDeliveryClaimed()) removeDeadline(this);
        }

        void dispatchExpiry() {
            if (!tryStartExpiry()) return;
            if (isDeliveryClaimed()) {
                markExpiryDone();
                releaseAdmission();
                return;
            }
            deadlineDeliveries.incrementAndGet();
            try {
                // Only expiry gets a per-request delivery VT. Never invoke callbacks on the alarm thread.
                Thread.ofVirtual().name("cachedb-redis-read-expired").inheritInheritableThreadLocals(false)
                        .start(() -> {
                            try { expire(); }
                            finally {
                                deadlineDeliveries.decrementAndGet();
                                markExpiryDone();
                                releaseAdmission();
                            }
                        });
            } catch (RuntimeException | Error failure) {
                deadlineDeliveries.decrementAndGet();
                markExpiryDone();
                releaseAdmission();
                LOG.log(System.Logger.Level.ERROR, "Cannot start bounded Redis deadline delivery", failure);
                throw failure; // JVM thread-creation failure cannot be turned into timer-thread callbacks.
            }
        }

        void cancelAlarm() {
            int s = state;
            if ((s & FLAG_DEADLINE_ARMED) == 0) return;
            for (;;) {
                if ((s & (FLAG_ALARM_RUNNING | FLAG_ALARM_DONE)) != 0) break;
                if (STATE_VH.compareAndSet(this, s, s | FLAG_ALARM_DONE)) break;
                s = state;
            }
            removeDeadline(this);
        }

        void expire() {
            if (!claimDelivery()) return;
            cancelAlarm();
            if (unlink(this) || isDetached()) physicallyFinished();
            completeClaimed(null, timeout(new TimeoutException("Redis point-read delivery deadline elapsed")));
        }

        void physicallyFinished() {
            if (!claimPhysical()) return;
            releaseQueueReservationAfterIo(this);
            if (physical != null) {
                try { physical.complete(null); }
                finally {
                    STATE_VH.getAndBitwiseOr(this, FLAG_RAW_FINISHED);
                    releaseAdmission();
                }
            } else {
                STATE_VH.getAndBitwiseOr(this, FLAG_RAW_FINISHED);
            }
        }

        void deliverRaw(RedisBoundedPointRead.RawRead raw, Throwable failure) {
            if (!claimDelivery()) return;
            if ((state & FLAG_DEADLINE_ARMED) != 0) cancelAlarm();
            Object value = null;
            if (failure == null && raw != null) {
                value = rawBinary ? raw : raw.toPointRead();
            }
            completeClaimed(value, failure);
        }

        void completeClaimed(Object value, Throwable failure) {
            if (!async) {
                this.syncValue = value;
                this.syncFailure = failure;
                STATE_VH.getAndBitwiseOr(this, FLAG_SYNC_COMPLETED | FLAG_DELIVERY_FINISHED);
                Thread waiter = this.syncWaiter;
                if (waiter != null) java.util.concurrent.locks.LockSupport.unpark(waiter);
                return;
            }
            try {
                if (failure == null) future.complete(value);
                else future.completeExceptionally(failure);
            } finally {
                // Hold async admission through callbacks and physical completion, without a lock/raw slot.
                STATE_VH.getAndBitwiseOr(this, FLAG_DELIVERY_FINISHED);
                releaseAdmission();
            }
        }

        void releaseAdmission() {
            for (;;) {
                int s = state;
                if ((s & ADMISSION_CHECK_MASK) != ADMISSION_READY_MASK) return;
                if (STATE_VH.compareAndSet(this, s, s | FLAG_ADMISSION_RELEASED)) {
                    asyncAdmission.release();
                    return;
                }
            }
        }
    }

    private final class ReadFuture extends CompletableFuture<Object> {
        private final Request request;
        ReadFuture(Request request) { this.request = request; }
        @Override public boolean cancel(boolean mayInterruptIfRunning) {
            if (isDone() || !request.claimDelivery()) return isCancelled();
            request.cancelAlarm();
            if (unlink(request) || request.isDetached()) request.physicallyFinished();
            boolean cancelled = false;
            try {
                cancelled = super.cancel(false); // Never interrupt an unrelated request sharing the batch.
                return cancelled;
            } finally {
                Request.STATE_VH.getAndBitwiseOr(request, Request.FLAG_DELIVERY_FINISHED);
                request.releaseAdmission();
            }
        }
    }

    private static String validKey(String key) {
        if (key == null || key.length() > 16_384) throw new IllegalArgumentException("Invalid Redis point-read key");
        return key;
    }
    private static RejectedExecutionException rejected(String reason) { return new RejectedExecutionException(reason); }
    private static JedisConnectionException timeout(TimeoutException cause) {
        return new JedisConnectionException("Redis point read timed out", cause);
    }
    @SuppressWarnings("unchecked")
    private static <E extends Throwable, T> T rethrow(Throwable failure) throws E { throw (E) failure; }
}
