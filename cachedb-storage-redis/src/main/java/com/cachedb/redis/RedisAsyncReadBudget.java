package com.reactor.cachedb.redis;

import com.reactor.cachedb.core.config.RedisReadCoalescingConfig;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;
import redis.clients.jedis.exceptions.JedisConnectionException;

/**
 * Lock-free native result ownership with lazy parked deadline sweeper and bitfield leases.
 * Eliminates the global {@code ReentrantLock}, per-read {@code ScheduledFutureTask} heap node,
 * and 3 per-lease atomic wrapper allocations while preserving every delivery-credit invariant.
 */
final class RedisAsyncReadBudget implements AutoCloseable {
    static final long CONTENT_BYTES = 16L * 1024 * 1024;
    static final long BULK_BYTES = 3 * CONTENT_BYTES;
    static final long WORKER_BYTES = 2 * CONTENT_BYTES;
    static final long HARD_RESULT_BYTES = 128L * 1024 * 1024;
    static final int HARD_DELIVERIES = 6144;
    record Snapshot(long reservedBytes, long limitBytes, int deliveries, int expiryWorkers) {}
    private static final System.Logger LOG = System.getLogger(RedisAsyncReadBudget.class.getName());

    private static final int MAX_STRIPES = 16;

    private static final class PaddedDeliveryCounter {
        @SuppressWarnings("unused")
        long p0, p1, p2, p3, p4, p5, p6, p7;
        final int quota;
        volatile int active;
        @SuppressWarnings("unused")
        long q0, q1, q2, q3, q4, q5, q6, q7;
        static final VarHandle ACTIVE_VH;
        static {
            try {
                ACTIVE_VH = MethodHandles.lookup().findVarHandle(PaddedDeliveryCounter.class, "active", int.class);
            } catch (ReflectiveOperationException impossible) {
                throw new ExceptionInInitializerError(impossible);
            }
        }
        PaddedDeliveryCounter(int quota) { this.quota = quota; }
    }

    private static final VarHandle RESERVED_BYTES_VH;
    private static final VarHandle CLOSED_VH;
    static {
        try {
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            RESERVED_BYTES_VH = lookup.findVarHandle(RedisAsyncReadBudget.class, "reservedBytes", long.class);
            CLOSED_VH = lookup.findVarHandle(RedisAsyncReadBudget.class, "closed", boolean.class);
        } catch (ReflectiveOperationException impossible) {
            throw new ExceptionInInitializerError(impossible);
        }
    }

    private static final int WHEEL_BUCKETS = 64;
    private static final int WHEEL_MASK = WHEEL_BUCKETS - 1;
    private final long byteLimit, timeoutMillis;
    private final long wheelTickNanos;
    private final long wheelOriginNanos = System.nanoTime();
    private final int deliveryLimit;
    private final PaddedDeliveryCounter[] deliveryStripes;
    private final int stripeMask;
    @SuppressWarnings("unchecked")
    private final Set<Lease>[] leaseStripes;
    @SuppressWarnings("unchecked")
    private final Set<Lease>[] deadlineWheel = new Set[WHEEL_BUCKETS];
    private final AtomicInteger activeDeadlineCount = new AtomicInteger();
    private final AtomicBoolean sweeperParked = new AtomicBoolean();
    private final AtomicReference<Thread> deadlineSweeper = new AtomicReference<>();
    private final AtomicInteger expiryWorkers = new AtomicInteger();
    private volatile long reservedBytes;
    private volatile boolean closed;

    RedisAsyncReadBudget(RedisReadCoalescingConfig config) {
        this(Math.min(config.maxLiveReplyBytes(), HARD_RESULT_BYTES), config.timeoutMillis(), HARD_DELIVERIES);
    }

    @SuppressWarnings("unchecked")
    RedisAsyncReadBudget(long byteLimit, long timeoutMillis, int deliveryLimit) {
        if (byteLimit < 1 || byteLimit > HARD_RESULT_BYTES || timeoutMillis < 1 || timeoutMillis > 300000
                || deliveryLimit < 1 || deliveryLimit > HARD_DELIVERIES)
            throw new IllegalArgumentException("Invalid native read delivery bounds");
        this.byteLimit = byteLimit;
        this.timeoutMillis = timeoutMillis;
        this.deliveryLimit = deliveryLimit;
        int stripes = deliveryLimit >= MAX_STRIPES ? MAX_STRIPES : Integer.highestOneBit(deliveryLimit);
        this.deliveryStripes = new PaddedDeliveryCounter[stripes];
        this.leaseStripes = new Set[stripes];
        this.stripeMask = stripes - 1;
        int base = deliveryLimit / stripes;
        int rem = deliveryLimit % stripes;
        for (int i = 0; i < stripes; i++) {
            this.deliveryStripes[i] = new PaddedDeliveryCounter(base + (i < rem ? 1 : 0));
            this.leaseStripes[i] = ConcurrentHashMap.newKeySet(32);
        }
        this.wheelTickNanos = Math.max(
                1_000_000L,
                Math.min(20_000_000L, TimeUnit.MILLISECONDS.toNanos(Math.max(4L, timeoutMillis)) / 4L));
        for (int i = 0; i < WHEEL_BUCKETS; i++) {
            deadlineWheel[i] = ConcurrentHashMap.newKeySet(16);
        }
    }

    Lease reservePoint() { return reserve(0); }
    Lease reserveWorker() { return reserve(WORKER_BYTES); }
    Lease reserveBulk() { return reserve(BULK_BYTES); }

    private int acquireDeliveryStripe() {
        long tid = Thread.currentThread().threadId();
        int start = ((int) (tid ^ (tid >>> 5))) & stripeMask;
        int stripes = deliveryStripes.length;
        for (int i = 0; i < stripes; i++) {
            int idx = (start + i) & stripeMask;
            PaddedDeliveryCounter counter = deliveryStripes[idx];
            for (;;) {
                int cur = counter.active;
                if (cur >= counter.quota) break;
                if (PaddedDeliveryCounter.ACTIVE_VH.compareAndSet(counter, cur, cur + 1)) {
                    return idx;
                }
            }
        }
        throw new RejectedExecutionException("Native read result/delivery admission is full");
    }

    private void releaseDeliveryStripe(int stripe) {
        PaddedDeliveryCounter.ACTIVE_VH.getAndAdd(deliveryStripes[stripe], -1);
    }

    private Lease reserve(long charge) {
        if (closed) throw new RejectedExecutionException("Native read runtime is closed");
        int stripe = acquireDeliveryStripe();
        if (charge > 0L) {
            for (;;) {
                long cur = reservedBytes;
                if (charge > byteLimit - cur) {
                    releaseDeliveryStripe(stripe);
                    throw new RejectedExecutionException("Native read result/delivery admission is full");
                }
                if (RESERVED_BYTES_VH.compareAndSet(this, cur, cur + charge)) break;
            }
        }
        Lease lease = new Lease(charge, stripe);
        leaseStripes[stripe].add(lease);
        if (closed) {
            leaseStripes[stripe].remove(lease);
            if (charge > 0L) RESERVED_BYTES_VH.getAndAdd(this, -charge);
            releaseDeliveryStripe(stripe);
            throw new RejectedExecutionException("Native read runtime is closed");
        }
        return lease;
    }

    Snapshot snapshot() {
        int totalDeliveries = 0;
        for (PaddedDeliveryCounter counter : deliveryStripes) {
            totalDeliveries += counter.active;
        }
        return new Snapshot(reservedBytes, byteLimit, totalDeliveries, expiryWorkers.get());
    }

    private int wheelBucketFor(long deadlineNanos) {
        long delta = deadlineNanos - wheelOriginNanos;
        long tick = delta <= 0L ? 0L : delta / wheelTickNanos;
        return (int) (tick & WHEEL_MASK);
    }

    private boolean removeDeadline(Lease lease) {
        if (deadlineWheel[wheelBucketFor(lease.deadline)].remove(lease)) {
            activeDeadlineCount.decrementAndGet();
            return true;
        }
        return false;
    }

    private void registerDeadline(Lease lease) {
        if (deadlineWheel[wheelBucketFor(lease.deadline)].add(lease)) {
            activeDeadlineCount.incrementAndGet();
        }
        if (lease.isAlarmStoppedOrClosed()) {
            removeDeadline(lease);
            return;
        }
        if (closed) {
            removeDeadline(lease);
            lease.rejectOnClose();
            return;
        }
        Thread sweeper = deadlineSweeper.get();
        if (sweeper == null) {
            Thread candidate = Thread.ofPlatform()
                    .name("cachedb-native-read-deadlines")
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
            LockSupport.unpark(sweeper);
        }
    }

    private void sweepDeadlines() {
        long currentTick = 0L;
        while (true) {
            if (activeDeadlineCount.get() == 0) {
                if (closed) return;
                sweeperParked.set(true);
                if (activeDeadlineCount.get() == 0 && !closed) {
                    LockSupport.park();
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
                Set<Lease> bucket = deadlineWheel[(int) (tick & WHEEL_MASK)];
                if (bucket.isEmpty()) continue;
                for (Lease lease : bucket) {
                    long remaining = lease.deadline - now;
                    if (remaining <= 0L) {
                        if (removeDeadline(lease)) {
                            lease.dispatchTimeout();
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
                LockSupport.parkNanos(minRemaining);
            }
        }
    }

    final class Lease implements AutoCloseable {
        private static final int FLAG_ARMED = 1;
        private static final int FLAG_CLOSE_REQUESTED = 2;
        private static final int FLAG_RETURNED = 4;
        private static final int ALARM_DISPATCHED = 8;
        private static final int ALARM_DONE = 16;
        private static final VarHandle STATE_VH;
        static {
            try {
                STATE_VH = MethodHandles.lookup().findVarHandle(Lease.class, "state", int.class);
            } catch (ReflectiveOperationException impossible) {
                throw new ExceptionInInitializerError(impossible);
            }
        }

        private final long charge;
        private final int stripe;
        private final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        private volatile int state;
        private volatile Consumer<Throwable> failureDelivery;

        Lease(long charge, int stripe) { this.charge = charge; this.stripe = stripe; }

        boolean isAlarmStoppedOrClosed() {
            return (state & (FLAG_CLOSE_REQUESTED | ALARM_DISPATCHED | ALARM_DONE)) != 0;
        }

        void armDeadline(Consumer<Throwable> delivery) {
            Objects.requireNonNull(delivery);
            for (;;) {
                int s = state;
                if ((s & FLAG_ARMED) != 0) throw new IllegalStateException("Native read deadline already armed");
                if (STATE_VH.compareAndSet(this, s, s | FLAG_ARMED)) {
                    if ((s & FLAG_CLOSE_REQUESTED) != 0) return;
                    break;
                }
            }
            this.failureDelivery = delivery;
            if (closed) {
                rejectOnClose();
                return;
            }
            registerDeadline(this);
        }

        void rejectOnClose() {
            if (failureDelivery != null) {
                dispatchFailure(new RejectedExecutionException("Native read runtime is closed"));
            }
        }

        private void dispatchTimeout() {
            dispatchFailure(new JedisConnectionException(
                    "Native read delivery timed out", new TimeoutException("Native read deadline elapsed")));
        }

        private void dispatchFailure(Throwable failure) {
            for (;;) {
                int s = state;
                if ((s & (ALARM_DISPATCHED | ALARM_DONE)) != 0) return;
                if (STATE_VH.compareAndSet(this, s, s | ALARM_DISPATCHED)) break;
            }
            removeDeadline(this);
            expiryWorkers.incrementAndGet();
            try {
                Thread.ofVirtual().name("cachedb-native-read-expired").inheritInheritableThreadLocals(false).start(() -> {
                    try {
                        if ((state & FLAG_CLOSE_REQUESTED) == 0) {
                            Consumer<Throwable> delivery = failureDelivery;
                            if (delivery != null) delivery.accept(failure);
                        }
                    } finally {
                        expiryWorkers.decrementAndGet();
                        STATE_VH.getAndBitwiseOr(this, ALARM_DONE);
                        returnCredit();
                    }
                });
            } catch (RuntimeException | Error failed) {
                expiryWorkers.decrementAndGet();
                STATE_VH.getAndBitwiseOr(this, ALARM_DONE);
                returnCredit();
                LOG.log(System.Logger.Level.ERROR, "Cannot start bounded native deadline delivery", failed);
            }
        }

        void stopDeliveryDeadline() {
            for (;;) {
                int s = state;
                if ((s & (ALARM_DISPATCHED | ALARM_DONE)) != 0) break;
                if (STATE_VH.compareAndSet(this, s, s | ALARM_DONE)) break;
            }
            removeDeadline(this);
        }

        @Override public void close() {
            STATE_VH.getAndBitwiseOr(this, FLAG_CLOSE_REQUESTED);
            stopDeliveryDeadline();
            returnCredit();
        }

        private void returnCredit() {
            for (;;) {
                int s = state;
                if ((s & FLAG_CLOSE_REQUESTED) == 0 || (s & FLAG_RETURNED) != 0) return;
                if ((s & ALARM_DISPATCHED) != 0 && (s & ALARM_DONE) == 0) return;
                if (STATE_VH.compareAndSet(this, s, s | FLAG_RETURNED)) break;
            }
            failureDelivery = null;
            leaseStripes[stripe].remove(this);
            if (charge > 0L) RESERVED_BYTES_VH.getAndAdd(RedisAsyncReadBudget.this, -charge);
            releaseDeliveryStripe(stripe);
        }
    }

    @Override public void close() {
        if (!CLOSED_VH.compareAndSet(this, false, true)) return;
        for (Set<Lease> stripeSet : leaseStripes) {
            for (Lease lease : stripeSet) {
                lease.rejectOnClose();
            }
        }
        Thread sweeper = deadlineSweeper.get();
        if (sweeper != null) {
            sweeperParked.set(false);
            LockSupport.unpark(sweeper);
        }
    }
}
