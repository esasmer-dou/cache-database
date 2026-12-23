package com.reactor.cachedb.core.async;

import com.reactor.cachedb.core.trace.TraceContextPropagator;
import com.reactor.cachedb.core.trace.TraceContexts;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;

/**
 * Per-runtime admission gate, not a global resource. Owns its default virtual-thread executor;
 * borrowed executors are never shut down. Borrowed execute() must promptly accept or throw,
 * never block, silently discard, or use caller-runs.
 *
 * Cancellation suppresses an operation which has not started. Once RUNNING, it only cancels
 * delivery: even cancel(true) does not interrupt storage or release its permit early.
 */
public final class CacheAsyncExecutor implements AutoCloseable {
    public static final int DEFAULT_MAX_CONCURRENT = 1024;
    public static final int MAX_CONCURRENT = 65_536;
    public static final Duration DEFAULT_SHUTDOWN_TIMEOUT = Duration.ofSeconds(2);
    private static final CompletableFuture<Void> COMPLETED_VOID = CompletableFuture.completedFuture(null);
    private static final class PaddedPermits {
        @SuppressWarnings("unused")
        long p0, p1, p2, p3, p4, p5, p6, p7;
        volatile int available;
        @SuppressWarnings("unused")
        long q0, q1, q2, q3, q4, q5, q6, q7;
        private static final VarHandle AVAILABLE_VH;
        static {
            try {
                AVAILABLE_VH = MethodHandles.lookup().findVarHandle(PaddedPermits.class, "available", int.class);
            } catch (ReflectiveOperationException impossible) {
                throw new ExceptionInInitializerError(impossible);
            }
        }

        PaddedPermits(int initial) {
            this.available = initial;
            this.sharded = initial >= 64;
            if (this.sharded) {
                this.shards = new java.util.concurrent.atomic.AtomicIntegerArray(STRIPE_COUNT * STRIPE_STRIDE);
                int base = initial / STRIPE_COUNT;
                int rem = initial % STRIPE_COUNT;
                for (int i = 0; i < STRIPE_COUNT; i++) {
                    this.shards.set(i * STRIPE_STRIDE, base + (i < rem ? 1 : 0));
                }
            } else {
                this.shards = null;
            }
        }

        private final boolean sharded;
        private final java.util.concurrent.atomic.AtomicIntegerArray shards;

        boolean tryAcquire() {
            return tryAcquireStripe() >= 0;
        }

        int tryAcquireStripe() {
            if (!sharded) {
                for (;;) {
                    int cur = available;
                    if (cur <= 0) return -1;
                    if (AVAILABLE_VH.compareAndSet(this, cur, cur - 1)) return 0;
                }
            }
            int home = currentStripe();
            for (int probe = 0; probe < STRIPE_COUNT; probe++) {
                int idx = ((home / STRIPE_STRIDE + probe) & STRIPE_MASK) * STRIPE_STRIDE;
                for (;;) {
                    int cur = shards.get(idx);
                    if (cur <= 0) break;
                    if (shards.compareAndSet(idx, cur, cur - 1)) return idx;
                }
            }
            return -1;
        }

        void release() {
            releaseStripe(sharded ? currentStripe() : 0);
        }

        void releaseStripe(int stripeIdx) {
            if (!sharded) {
                AVAILABLE_VH.getAndAdd(this, 1);
                return;
            }
            shards.getAndAdd(stripeIdx >= 0 ? stripeIdx : currentStripe(), 1);
        }

        int availablePermits() {
            if (!sharded) return available;
            int sum = 0;
            for (int i = 0; i < STRIPE_COUNT; i++) {
                sum += shards.get(i * STRIPE_STRIDE);
            }
            return sum;
        }
    }

    private static final int STRIPE_COUNT = 16;
    private static final int STRIPE_MASK = STRIPE_COUNT - 1;
    private static final int STRIPE_STRIDE = 16; // 16 ints = 64-byte cache line per stripe

    private static int currentStripe() {
        long tid = Thread.currentThread().threadId();
        return ((int) ((tid ^ (tid >>> 6)) & STRIPE_MASK)) * STRIPE_STRIDE;
    }

    private final int maxConcurrent;
    private final Executor executor;
    private final ExecutorService owned;
    private final TraceContextPropagator trace;
    private final Duration shutdownTimeout;
    private final PaddedPermits permits;
    // Canceled borrowed-executor queue entries still consume a dispatch slot until drained.
    // This prevents cancellation storms from growing even an unbounded borrowed queue.
    private final PaddedPermits dispatchSlots;
    private final ReentrantLock lifecycle = new ReentrantLock();
    private final Condition idle = lifecycle.newCondition();
    private final java.util.concurrent.atomic.AtomicIntegerArray activeTaskStripes =
            new java.util.concurrent.atomic.AtomicIntegerArray(STRIPE_COUNT * STRIPE_STRIDE);
    private final AtomicInteger idleWaiters = new AtomicInteger();
    private final LongAdder externalOutstanding = new LongAdder();
    private final LongAdder externalAccepted = new LongAdder(), externalRejected = new LongAdder();
    private final LongAdder externalCompleted = new LongAdder(), externalFailed = new LongAdder(), externalCancelled = new LongAdder();
    private final LongAdder accepted = new LongAdder(), rejected = new LongAdder();
    private final LongAdder completed = new LongAdder(), failed = new LongAdder(), cancelled = new LongAdder();
    private volatile boolean closed;

    public CacheAsyncExecutor() {
        this(DEFAULT_MAX_CONCURRENT, TraceContexts.threadLocal());
    }

    public CacheAsyncExecutor(int maxConcurrent, TraceContextPropagator trace) {
        this(maxConcurrent, null, trace, DEFAULT_SHUTDOWN_TIMEOUT);
    }

    public CacheAsyncExecutor(int maxConcurrent, Executor executor, TraceContextPropagator trace) {
        this(maxConcurrent, Objects.requireNonNull(executor, "executor"), trace, DEFAULT_SHUTDOWN_TIMEOUT);
    }

    /** A null executor in this overload explicitly selects an owned virtual-thread executor. */
    public CacheAsyncExecutor(int maxConcurrent, Executor executor, TraceContextPropagator trace,
            Duration shutdownTimeout) {
        if (maxConcurrent < 1 || maxConcurrent > MAX_CONCURRENT)
            throw new IllegalArgumentException("maxConcurrent must be in 1..65536");
        this.trace = Objects.requireNonNull(trace, "trace");
        this.shutdownTimeout = checkedTimeout(shutdownTimeout);
        this.maxConcurrent = maxConcurrent;
        permits = new PaddedPermits(maxConcurrent);
        dispatchSlots = new PaddedPermits(maxConcurrent);
        owned = executor == null ? Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name("cachedb-async-", 0).inheritInheritableThreadLocals(false).factory()) : null;
        this.executor = executor == null ? owned : executor;
    }

    public <V> CompletableFuture<V> submit(Callable<V> operation) { return submitInternal(operation, false); }

    private <V> CompletableFuture<V> submitInternal(Callable<V> operation, boolean tracked) {
        Objects.requireNonNull(operation, "operation");
        int activeStripe = currentStripe();
        activeTaskStripes.getAndAdd(activeStripe, 1);
        if (closed) {
            decrementActive(activeStripe);
            return rejection(CacheAsyncRejectedException.Reason.CLOSED);
        }
        int permitStripe = permits.tryAcquireStripe();
        if (permitStripe < 0) {
            decrementActive(activeStripe);
            return rejection(CacheAsyncRejectedException.Reason.SATURATED);
        }
        int dispatchStripe = dispatchSlots.tryAcquireStripe();
        if (dispatchStripe < 0) {
            permits.releaseStripe(permitStripe);
            decrementActive(activeStripe);
            return rejection(CacheAsyncRejectedException.Reason.SATURATED);
        }
        Task<V> task;
        try {
            task = new Task<>(operation, activeStripe, permitStripe, dispatchStripe);
            accepted.increment();
        } catch (RuntimeException | Error failure) {
            permits.releaseStripe(permitStripe);
            dispatchSlots.releaseStripe(dispatchStripe);
            decrementActive(activeStripe);
            return CompletableFuture.failedFuture(failure);
        }

        // Third-party context capture and executor dispatch must never run under the lifecycle lock.
        try {
            // Clean unpooled virtual-thread fast path: when all 5 contexts are empty and we own
            // a thread-per-task VT executor (inheritInheritableThreadLocals=false), skip wrapper
            // lambdas and ThreadLocalMap initialization completely.
            task.capturedContext = (owned != null && CacheAsyncContext.isAllEmpty(trace))
                    ? null
                    : CacheAsyncContext.CapturedContext.capture(trace);
            if (closed) { task.capturedContext = null; task.reject(new CacheAsyncRejectedException(CacheAsyncRejectedException.Reason.CLOSED)); }
            else if (task.isCancelled()) { task.capturedContext = null; task.releaseDispatch(); }
            else executor.execute(task);
        } catch (RuntimeException failure) {
            task.reject(new CacheAsyncRejectedException(
                    CacheAsyncRejectedException.Reason.EXECUTOR_REJECTED, failure));
        } catch (Error fatal) {
            task.reject(fatal);
            if (!tracked) throw fatal;
            task.completeExceptionally(fatal);
        } finally { task.submittingThread = null; }
        return task;
    }

    /** Actual worker publication lifetime; cancellation alone never certifies physical exit. */
    public <V> ExternalOperation<V> submitTracked(Callable<V> operation) {
        CompletableFuture<V> result = submitInternal(operation, true);
        return new ExternalOperation<>(result, deliveryCompletion(result));
    }

    /** Includes framework publication/cancellation callbacks, not consumer retention after completion. */
    public CompletableFuture<Void> deliveryCompletion(CompletableFuture<?> operation) {
        if (operation instanceof CacheAsyncExecutor.Task<?> task) {
            if (task.owner != this) throw new IllegalArgumentException("Foreign async worker");
            return task.deliveryLifetime();
        }
        if (operation instanceof CacheAsyncExecutor.ExternalTask<?, ?> task) {
            if (task.owner != this) throw new IllegalArgumentException("Foreign external operation");
            return task.deliveryLifetime();
        }
        if (!operation.isDone()) throw new IllegalArgumentException("Unowned incomplete operation");
        return COMPLETED_VOID;
    }

    /** A nonblocking per-request transport future plus its honest physical-I/O lifetime. */
    public record ExternalOperation<R>(CompletableFuture<R> result, CompletableFuture<Void> physical) {
        public ExternalOperation {
            Objects.requireNonNull(result, "result");
            Objects.requireNonNull(physical, "physical");
        }
    }

    /** Capture the configured trace, tenant, causal and route context at callback registration. */
    public Runnable contextual(Runnable callback) { return CacheAsyncContext.wrap(trace, callback); }

    /**
     * Admit an externally completed operation without execute(), a parked worker or a dispatch slot.
     * start must only enqueue nonblocking work. physical must not complete until actual I/O exits.
     * mapper may decode/validate but must not block awaiting another future.
     */
    public <R, V> CompletableFuture<V> submitExternal(
            java.util.function.Supplier<ExternalOperation<R>> start,
            java.util.function.Function<R, V> mapper) {
        Objects.requireNonNull(start, "start");
        Objects.requireNonNull(mapper, "mapper");
        int activeStripe = currentStripe();
        activeTaskStripes.getAndAdd(activeStripe, 1);
        if (closed) {
            decrementActive(activeStripe);
            return externalRejection(CacheAsyncRejectedException.Reason.CLOSED);
        }
        int permitStripe = permits.tryAcquireStripe();
        if (permitStripe < 0) {
            decrementActive(activeStripe);
            return externalRejection(CacheAsyncRejectedException.Reason.SATURATED);
        }
        ExternalTask<R, V> task;
        try {
            task = new ExternalTask<>(mapper, true, activeStripe, permitStripe);
            externalOutstanding.increment();
            externalAccepted.increment();
        } catch (RuntimeException | Error failure) {
            permits.releaseStripe(permitStripe);
            decrementActive(activeStripe);
            return CompletableFuture.failedFuture(failure);
        }
        try {
            task.capturedContext = CacheAsyncContext.CapturedContext.capture(trace);
            if (closed || task.isCancelRequested()) {
                task.notStarted(closed ? new CacheAsyncRejectedException(CacheAsyncRejectedException.Reason.CLOSED)
                        : new java.util.concurrent.CancellationException("Async read cancelled before enqueue"));
                return task;
            }
            ExternalOperation<R> operation = Objects.requireNonNull(start.get(), "external operation");
            CompletableFuture<R> resFuture = operation.result();
            CompletableFuture<Void> physFuture = operation.physical();
            task.source = resFuture;
            if ((Object) physFuture == (Object) resFuture) {
                task.sharedPhysical = true;
            } else if (physFuture.isDone()) {
                task.markCompletedPhysicalInline(physFuture);
            } else {
                physFuture.whenComplete((ignored, problem) -> task.physicalFinished(problem));
            }
            resFuture.whenComplete(task);
            if (task.isCancelRequested()) resFuture.cancel(false);
        } catch (Throwable failure) {
            task.notStarted(failure);
        }
        return task;
    }

    /**
     * Contextual mapping inside an ALREADY admitted bounded operation (for example a 512-row window).
     * Does not acquire another permit or dispatch a worker. The returned physical stage includes mapping scopes.
     */
    public <R, V> ExternalOperation<V> mapExternal(
            ExternalOperation<R> operation, java.util.function.Function<R, V> mapper) {
        Objects.requireNonNull(operation, "operation");
        ExternalTask<R, V> task = new ExternalTask<>(Objects.requireNonNull(mapper, "mapper"), false, 0, 0);
        CompletableFuture<R> resFuture = operation.result();
        CompletableFuture<Void> physFuture = operation.physical();
        task.source = resFuture;
        if ((Object) physFuture == (Object) resFuture) {
            task.sharedPhysical = true;
        } else if (physFuture.isDone()) {
            task.markCompletedPhysicalInline(physFuture);
        } else {
            physFuture.whenComplete((ignored, failure) -> task.physicalFinished(failure));
        }
        try {
            task.capturedContext = CacheAsyncContext.CapturedContext.capture(trace);
            resFuture.whenComplete(task);
        } catch (Throwable failure) {
            task.notStarted(failure);
            resFuture.cancel(false);
        }
        return new ExternalOperation<>(task, task.physicalLifetime);
    }

    public record ExternalSnapshot(int outstanding, long accepted, long rejected, long completed, long failed, long cancelled) {}
    public ExternalSnapshot externalSnapshot() {
        return new ExternalSnapshot((int) Math.max(0L, externalOutstanding.sum()), externalAccepted.sum(), externalRejected.sum(),
                externalCompleted.sum(), externalFailed.sum(), externalCancelled.sum());
    }
    private <V> CompletableFuture<V> externalRejection(CacheAsyncRejectedException.Reason reason) {
        externalRejected.increment();
        return CompletableFuture.failedFuture(new CacheAsyncRejectedException(reason));
    }

    /** Read-only fast-path lifecycle check; admission still checks atomically with activeTasks. */
    public boolean accepting() { return !closed; }

    /** Reject new operations without interrupting already admitted callbacks or storage I/O. */
    public void stopAccepting() {
        lifecycle.lock();
        try {
            closed = true;
            idle.signalAll();
        } finally { lifecycle.unlock(); }
    }

    private <V> CompletableFuture<V> rejection(CacheAsyncRejectedException.Reason reason) {
        rejected.increment();
        return CompletableFuture.failedFuture(new CacheAsyncRejectedException(reason));
    }

    private int sumActiveTasks() {
        int sum = 0;
        for (int i = 0; i < STRIPE_COUNT; i++) {
            sum += activeTaskStripes.get(i * STRIPE_STRIDE);
        }
        return sum;
    }

    private void decrementActive(int activeStripe) {
        activeTaskStripes.getAndAdd(activeStripe, -1);
        if ((closed || idleWaiters.get() > 0) && sumActiveTasks() == 0) {
            lifecycle.lock();
            try {
                idle.signalAll();
            } finally {
                lifecycle.unlock();
            }
        }
    }

    private void releaseAdmittedPermit(int activeStripe, int permitStripe) {
        permits.releaseStripe(permitStripe);
        decrementActive(activeStripe);
    }

    /** Snapshot values are diagnostic, not an admission reservation. No tenant/id labels. */
    public Snapshot snapshot() {
        return new Snapshot(maxConcurrent, permits.availablePermits(),
                maxConcurrent - dispatchSlots.availablePermits(), closed,
                accepted.sum(), rejected.sum(), completed.sum(), failed.sum(), cancelled.sum());
    }

    public record Snapshot(int maxConcurrent, int availablePermits, int outstandingDispatches,
            boolean closed, long accepted, long rejected, long completed, long failed, long cancelled) {}

    /** Includes RUNNING I/O even when its public future is canceled. Does not wait for canceled queue stubs. */
    public boolean awaitIdle(Duration timeout) throws InterruptedException {
        long remaining = checkedTimeout(timeout).toNanos();
        lifecycle.lockInterruptibly();
        idleWaiters.incrementAndGet();
        try {
            while (sumActiveTasks() > 0) {
                if (remaining <= 0) return false;
                remaining = idle.awaitNanos(remaining);
            }
            return true;
        } finally {
            idleWaiters.decrementAndGet();
            lifecycle.unlock();
        }
    }

    private static Duration checkedTimeout(Duration timeout) {
        if (timeout == null || timeout.isNegative() || timeout.isZero()
                || timeout.compareTo(Duration.ofSeconds(30)) > 0)
            throw new IllegalArgumentException("timeout must be in (0, 30 seconds]");
        return timeout;
    }

    /**
     * Rejects new work, then waits up to the configured budget. On expiry interrupts only
     * owned workers and throws; uncooperative I/O stays counted until it actually exits.
     * No retries, rollback, or fabricated completion. May be retried after storage drains.
     */
    @Override public void close() {
        stopAccepting();
        if (owned != null) owned.shutdown();
        long deadline = System.nanoTime() + shutdownTimeout.toNanos();
        try {
            boolean drained = awaitIdle(shutdownTimeout);
            long remaining = Math.max(0, deadline - System.nanoTime());
            boolean terminated = owned == null || owned.awaitTermination(remaining, TimeUnit.NANOSECONDS);
            if (!drained || !terminated) {
                if (owned != null) owned.shutdownNow();
                throw new IllegalStateException("CacheDB async shutdown timed out; outstanding I/O remains counted");
            }
        } catch (InterruptedException interrupted) {
            if (owned != null) owned.shutdownNow();
            Thread.currentThread().interrupt();
            throw new IllegalStateException("CacheDB async shutdown interrupted", interrupted);
        }
    }

    private final class ExternalTask<R, V> extends CompletableFuture<V>
            implements BiConsumer<R, Throwable>, Runnable {
        private static final int FLAG_CANCEL_REQUESTED = 1;
        private static final int FLAG_FINISHED = 2;
        private static final int FLAG_PUBLISHED = 4;
        private static final int FLAG_CANCELLATION_RECORDED = 8;
        private static final VarHandle DELIVERY_LIFETIME_VH;
        private static final VarHandle FLAGS_VH;
        private static final VarHandle PUBLISHERS_VH;
        static {
            try {
                MethodHandles.Lookup lookup = MethodHandles.lookup();
                DELIVERY_LIFETIME_VH = lookup.findVarHandle(
                        ExternalTask.class, "deliveryLifetime", CompletableFuture.class);
                FLAGS_VH = lookup.findVarHandle(ExternalTask.class, "flags", int.class);
                PUBLISHERS_VH = lookup.findVarHandle(ExternalTask.class, "publishers", int.class);
            } catch (ReflectiveOperationException impossible) {
                throw new ExceptionInInitializerError(impossible);
            }
        }

        private final CacheAsyncExecutor owner = CacheAsyncExecutor.this;
        private volatile CompletableFuture<Void> deliveryLifetime;
        private volatile int publishers;
        private volatile boolean publicationExited;
        private final boolean admitted;
        private final int activeStripe;
        private final int permitStripe;
        private final CompletableFuture<Void> physicalLifetime;
        private boolean sharedPhysical;
        private volatile int flags;
        private volatile boolean physicalDone;
        private volatile boolean callbackDone;
        private volatile Throwable physicalFailure;
        private volatile Throwable failure;
        private volatile CompletableFuture<R> source;
        private volatile CacheAsyncContext.CapturedContext capturedContext;
        private java.util.function.Function<R, V> mapper;
        private R raw;
        private V value;

        ExternalTask(java.util.function.Function<R, V> mapper, boolean admitted, int activeStripe, int permitStripe) {
            this.mapper = mapper;
            this.admitted = admitted;
            this.activeStripe = activeStripe;
            this.permitStripe = permitStripe;
            this.physicalLifetime = admitted ? null : new CompletableFuture<>();
        }

        void markCompletedPhysicalInline(CompletableFuture<Void> physFuture) {
            if (physFuture.isCompletedExceptionally()) {
                try {
                    physFuture.join();
                } catch (Throwable problem) {
                    physicalFailure = unwrapCompletion(problem);
                }
            }
            physicalDone = true;
        }

        boolean isCancelRequested() {
            return (flags & FLAG_CANCEL_REQUESTED) != 0;
        }

        private boolean claimFlag(int bit) {
            return (((int) FLAGS_VH.getAndBitwiseOr(this, bit)) & bit) == 0;
        }

        CompletableFuture<Void> deliveryLifetime() {
            CompletableFuture<Void> existing = deliveryLifetime;
            if (existing != null) return existing;
            if (publicationExited && publishers == 0) return COMPLETED_VOID;
            CompletableFuture<Void> created = new CompletableFuture<>();
            if (!DELIVERY_LIFETIME_VH.compareAndSet(this, null, created)) {
                created = deliveryLifetime;
            }
            if (publicationExited && publishers == 0) {
                created.complete(null);
            }
            return created;
        }

        private void completeDeliveryLifetimeIfReady() {
            if (((int) PUBLISHERS_VH.getAndAdd(this, -1) - 1) == 0 && publicationExited) {
                CompletableFuture<Void> existing = deliveryLifetime;
                if (existing != null) existing.complete(null);
            }
        }

        @Override public void accept(R response, Throwable problem) {
            received(response, problem);
        }

        @Override public void run() {
            map();
        }

        void received(R response, Throwable problem) {
            raw = response;
            failure = unwrapCompletion(problem);
            if (sharedPhysical) {
                physicalFailure = failure;
                physicalDone = true;
            }
            try {
                CacheAsyncContext.CapturedContext ctx = capturedContext;
                if (ctx != null) ctx.run(this);
            } catch (Throwable contextFailure) {
                if (failure != null && failure != contextFailure) contextFailure.addSuppressed(failure);
                failure = contextFailure;
            } finally {
                raw = null;
                mapper = null;
                capturedContext = null;
                callbackDone = true;
                publishIfFinished();
            }
        }

        void map() {
            if (failure != null || isCancelRequested() || isDone()) return;
            try { value = mapper.apply(raw); }
            catch (Throwable problem) { failure = problem; }
        }

        void physicalFinished(Throwable problem) {
            physicalFailure = unwrapCompletion(problem);
            physicalDone = true;
            publishIfFinished();
        }

        void notStarted(Throwable problem) {
            failure = problem;
            if (source == null) physicalDone = true;
            raw = null;
            mapper = null;
            capturedContext = null;
            callbackDone = true;
            publishIfFinished();
        }

        private void publishIfFinished() {
            if (!callbackDone || (!physicalDone && failure == null && physicalFailure == null)) {
                return;
            }
            PUBLISHERS_VH.getAndAdd(this, 1);
            try { publishResultIfFinished(); }
            finally { completeDeliveryLifetimeIfReady(); }
        }

        private void publishResultIfFinished() {
            if (!callbackDone) return;
            Throwable problem = failure != null ? failure : physicalFailure;
            if (!physicalDone) {
                if (problem != null && !isCancelRequested() && claimFlag(FLAG_PUBLISHED)) {
                    if (admitted) externalFailed.increment();
                    super.completeExceptionally(problem);
                }
                return;
            }
            // Fast path: claim both FINISHED and PUBLISHED in a single CAS when uncancelled.
            int prevFlags = (int) FLAGS_VH.getAndBitwiseOr(this, FLAG_FINISHED);
            if ((prevFlags & FLAG_FINISHED) != 0) return;
            V result = value;
            value = null;
            source = null;
            if (admitted) {
                externalOutstanding.decrement();
                releaseAdmittedPermit(activeStripe, permitStripe);
            }
            if (physicalLifetime != null) physicalLifetime.complete(null);
            if ((prevFlags & FLAG_CANCEL_REQUESTED) != 0 || !claimFlag(FLAG_PUBLISHED)) {
                publicationExited = true;
                return;
            }
            if (admitted) {
                if (problem == null) externalCompleted.increment(); else externalFailed.increment();
            }
            try { if (problem == null) super.complete(result); else super.completeExceptionally(problem); }
            finally { publicationExited = true; }
        }

        @Override public boolean cancel(boolean mayInterruptIfRunning) {
            if (isDone()) return isCancelled();
            PUBLISHERS_VH.getAndAdd(this, 1);
            try {
                FLAGS_VH.getAndBitwiseOr(this, FLAG_CANCEL_REQUESTED);
                CompletableFuture<R> active = source;
                try { if (active != null) active.cancel(false); }
                finally {
                    boolean changed = super.cancel(false);
                    if (admitted && changed && claimFlag(FLAG_CANCELLATION_RECORDED)) {
                        externalCancelled.increment();
                    }
                }
                return isCancelled();
            } finally { completeDeliveryLifetimeIfReady(); }
        }
    }

    private static Throwable unwrapCompletion(Throwable failure) {
        while ((failure instanceof java.util.concurrent.CompletionException
                || failure instanceof java.util.concurrent.ExecutionException) && failure.getCause() != null)
            failure = failure.getCause();
        return failure;
    }

    private final class Task<V> extends CompletableFuture<V> implements Runnable {
        private static final int FLAG_DISPATCH_RELEASED = 1;
        private static final int FLAG_CANCELLATION_RECORDED = 2;
        private static final int FLAG_PERMIT_RELEASED = 4;
        private static final VarHandle LIFETIME_VH;
        private static final VarHandle FLAGS_VH;
        private static final VarHandle PUBLISHERS_VH;
        private static final VarHandle STATE_VH;
        static {
            try {
                MethodHandles.Lookup lookup = MethodHandles.lookup();
                LIFETIME_VH = lookup.findVarHandle(
                        Task.class, "lifetime", CompletableFuture.class);
                FLAGS_VH = lookup.findVarHandle(Task.class, "flags", int.class);
                PUBLISHERS_VH = lookup.findVarHandle(Task.class, "publishers", int.class);
                STATE_VH = lookup.findVarHandle(Task.class, "state", int.class);
            } catch (ReflectiveOperationException impossible) {
                throw new ExceptionInInitializerError(impossible);
            }
        }

        private final CacheAsyncExecutor owner = CacheAsyncExecutor.this;
        private final int activeStripe;
        private final int permitStripe;
        private final int dispatchStripe;
        private volatile CompletableFuture<Void> lifetime;
        private volatile int publishers;
        private volatile boolean executionExited;
        private static final int QUEUED = 0, RUNNING = 1, DONE = 2;
        private volatile int state = QUEUED;
        private volatile int flags;
        private volatile Callable<V> operation;
        private volatile CacheAsyncContext.CapturedContext capturedContext;
        private volatile Thread submittingThread = Thread.currentThread();
        private V value;
        private Throwable failure;

        Task(Callable<V> operation, int activeStripe, int permitStripe, int dispatchStripe) {
            this.operation = operation;
            this.activeStripe = activeStripe;
            this.permitStripe = permitStripe;
            this.dispatchStripe = dispatchStripe;
        }

        private boolean claimFlag(int bit) {
            return (((int) FLAGS_VH.getAndBitwiseOr(this, bit)) & bit) == 0;
        }

        CompletableFuture<Void> deliveryLifetime() {
            CompletableFuture<Void> existing = lifetime;
            if (existing != null) return existing;
            if (executionExited && publishers == 0) return COMPLETED_VOID;
            CompletableFuture<Void> created = new CompletableFuture<>();
            if (!LIFETIME_VH.compareAndSet(this, null, created)) {
                created = lifetime;
            }
            if (executionExited && publishers == 0) {
                created.complete(null);
            }
            return created;
        }

        void invoke() {
            try { value = operation.call(); }
            catch (Throwable problem) { failure = problem; }
        }

        private void releasePermitOnce() {
            if (claimFlag(FLAG_PERMIT_RELEASED)) {
                releaseAdmittedPermit(activeStripe, permitStripe);
            }
        }

        @Override public void run() {
            if (Thread.currentThread() == submittingThread) {
                reject(new CacheAsyncRejectedException(CacheAsyncRejectedException.Reason.INLINE_EXECUTOR));
                return;
            }
            if (!STATE_VH.compareAndSet(this, QUEUED, RUNNING)) {
                releaseDispatch();
                return;
            }
            PUBLISHERS_VH.getAndAdd(this, 1);
            try {
                try {
                    CacheAsyncContext.CapturedContext ctx = capturedContext;
                    if (ctx == null) invoke();
                    else ctx.run(this::invoke);
                }
                catch (Throwable contextFailure) {
                    if (failure != null && failure != contextFailure) contextFailure.addSuppressed(failure);
                    failure = contextFailure;
                }
            } finally {
                operation = null;
                capturedContext = null;
                state = DONE;
                releasePermitOnce();
                releaseDispatch();
            }
            try { publishWorkerResult(); }
            finally {
                executionExited = true;
                PUBLISHERS_VH.getAndAdd(this, -1);
                publishLifetime();
            }
        }

        private void publishWorkerResult() {
            V result = value;
            Throwable problem = failure;
            value = null;
            failure = null;
            if (problem == null) {
                completed.increment();
                super.complete(result);
            } else {
                failed.increment();
                super.completeExceptionally(problem);
            }
            if (problem instanceof Error fatal) throw fatal;
        }

        @Override public boolean cancel(boolean mayInterruptIfRunning) {
            if (isDone()) return isCancelled();
            PUBLISHERS_VH.getAndAdd(this, 1);
            boolean detached = false;
            try {
                if (STATE_VH.compareAndSet(this, QUEUED, DONE)) {
                    operation = null;
                    capturedContext = null;
                    releasePermitOnce();
                    detached = true;
                }
                boolean changed = super.cancel(false);
                if (changed && claimFlag(FLAG_CANCELLATION_RECORDED)) {
                    cancelled.increment();
                }
                return changed;
            } finally {
                if (detached) executionExited = true;
                PUBLISHERS_VH.getAndAdd(this, -1);
                publishLifetime();
            }
        }

        void reject(Throwable problem) {
            PUBLISHERS_VH.getAndAdd(this, 1);
            boolean detached = false;
            try {
                if (STATE_VH.compareAndSet(this, QUEUED, DONE)) {
                    operation = null;
                    capturedContext = null;
                    rejected.increment();
                    releasePermitOnce();
                    releaseDispatch();
                    detached = true;
                    super.completeExceptionally(problem);
                } else if (state == DONE) releaseDispatch();
            } finally {
                if (detached) executionExited = true;
                PUBLISHERS_VH.getAndAdd(this, -1);
                publishLifetime();
            }
        }

        private void publishLifetime() {
            if (executionExited && publishers == 0) {
                CompletableFuture<Void> existing = lifetime;
                if (existing != null) existing.complete(null);
            }
        }

        private void releaseDispatch() {
            if (claimFlag(FLAG_DISPATCH_RELEASED)) {
                dispatchSlots.releaseStripe(dispatchStripe);
            }
        }
    }
}
