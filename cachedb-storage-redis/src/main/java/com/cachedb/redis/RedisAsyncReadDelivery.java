package com.reactor.cachedb.redis;

import com.reactor.cachedb.core.async.CacheAsyncExecutor;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

/**
 * Lock-free bounded decoded-result owner using a single {@link VarHandle} state bitfield
 * (eliminating {@code ReentrantLock} + {@code NonfairSync} allocation and 6-8 lock ops per read).
 */
final class RedisAsyncReadDelivery<V> {
    private static final int FLAG_BOUND = 1 << 0;
    private static final int FLAG_SETUP_DONE = 1 << 1;
    private static final int FLAG_PRODUCER_DONE = 1 << 2;
    private static final int FLAG_SOURCE_DONE = 1 << 3;
    private static final int FLAG_DELIVERY_DONE = 1 << 4;
    private static final int FLAG_TERMINAL = 1 << 5;
    private static final int FLAG_CANCEL_WANTED = 1 << 6;
    private static final int FLAG_RELEASED = 1 << 7;
    private static final int CALLBACK_UNIT = 1 << 8;
    private static final int CALLBACK_MASK = ~0xFF;
    private static final int IDLE_REQUIRED =
            FLAG_BOUND | FLAG_SETUP_DONE | FLAG_PRODUCER_DONE | FLAG_SOURCE_DONE | FLAG_DELIVERY_DONE;

    private static final VarHandle STATE_VH;
    private static final VarHandle DECODED_BYTES_VH;
    private static final VarHandle DUPLICATE_BYTES_VH;
    static {
        try {
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            STATE_VH = lookup.findVarHandle(RedisAsyncReadDelivery.class, "state", int.class);
            DECODED_BYTES_VH = lookup.findVarHandle(RedisAsyncReadDelivery.class, "decodedBytes", long.class);
            DUPLICATE_BYTES_VH = lookup.findVarHandle(RedisAsyncReadDelivery.class, "duplicateBytes", long.class);
        } catch (ReflectiveOperationException impossible) {
            throw new ExceptionInInitializerError(impossible);
        }
    }

    private final RedisAsyncReadBudget.Lease lease;
    private final Result result = new Result();
    private volatile CompletableFuture<V> source;
    private volatile int state;
    private volatile long decodedBytes;
    private volatile long duplicateBytes;

    RedisAsyncReadDelivery(RedisAsyncReadBudget.Lease lease) {
        this.lease = Objects.requireNonNull(lease);
        lease.armDeadline(this::abort);
    }

    CompletableFuture<V> future() { return result; }

    /** Charge BEFORE decoding, including rejected/cancelled rows which would otherwise allocate first. */
    void charge(long bytes) {
        for (;;) {
            if ((state & FLAG_TERMINAL) != 0) throw new CancellationException("Async read delivery stopped");
            long cur = decodedBytes;
            if (bytes < 0 || bytes > RedisAsyncReadBudget.CONTENT_BYTES - cur)
                throw new IllegalArgumentException("Async decoded input exceeds 16 MiB");
            if (DECODED_BYTES_VH.compareAndSet(this, cur, cur + bytes)) {
                if ((state & FLAG_TERMINAL) != 0) throw new CancellationException("Async read delivery stopped");
                return;
            }
        }
    }

    void chargeDuplicate(long bytes) {
        for (;;) {
            if ((state & FLAG_TERMINAL) != 0) throw new CancellationException("Async read delivery stopped");
            long cur = duplicateBytes;
            if (bytes < 0 || bytes > RedisAsyncReadBudget.CONTENT_BYTES - cur)
                throw new IllegalArgumentException("Async duplicate decode input exceeds 16 MiB");
            if (DUPLICATE_BYTES_VH.compareAndSet(this, cur, cur + bytes)) {
                if ((state & FLAG_TERMINAL) != 0) throw new CancellationException("Async read delivery stopped");
                return;
            }
        }
    }

    void checkActive() {
        if ((state & FLAG_TERMINAL) != 0) throw new CancellationException("Async read delivery stopped");
    }

    <R> R decode(long bytes, java.util.function.Supplier<R> decoder) {
        charge(bytes);
        return decoder.get();
    }

    void bind(CompletableFuture<V> data, CompletableFuture<Void> producer) {
        Objects.requireNonNull(data); Objects.requireNonNull(producer);
        for (;;) {
            int s = state;
            if ((s & FLAG_BOUND) != 0) throw new IllegalStateException("Async result is already bound");
            if (STATE_VH.compareAndSet(this, s, s | FLAG_BOUND)) break;
        }
        source = data;
        boolean cancel = (state & FLAG_CANCEL_WANTED) != 0;
        producer.whenComplete((ignored, failure) -> {
            STATE_VH.getAndBitwiseOr(this, FLAG_PRODUCER_DONE);
            releaseIfIdle();
        });
        data.whenComplete(this::received);
        if (cancel) cancelSource(data);
    }

    void bind(CacheAsyncExecutor gate, CompletableFuture<V> data) {
        bind(data, gate.deliveryCompletion(data));
    }

    void finishSetup() {
        STATE_VH.getAndBitwiseOr(this, FLAG_SETUP_DONE);
        releaseIfIdle();
    }

    void failSetup(Throwable failure) {
        if ((state & FLAG_BOUND) == 0) {
            try {
                bind(CompletableFuture.failedFuture(failure), CompletableFuture.completedFuture(null));
                return;
            } catch (IllegalStateException alreadyBound) {
                // Concurrent bind won; abort below.
            }
        }
        abort(failure);
    }

    private void received(V value, Throwable failure) {
        source = null;
        boolean publish;
        for (;;) {
            int s = state;
            publish = (s & FLAG_TERMINAL) == 0;
            int next = (s | FLAG_SOURCE_DONE | (publish ? FLAG_TERMINAL : 0)) + CALLBACK_UNIT;
            if (STATE_VH.compareAndSet(this, s, next)) break;
        }
        try {
            if (publish) {
                lease.stopDeliveryDeadline();
                if (failure == null) result.complete(value);
                else result.completeExceptionally(unwrap(failure));
            }
        } finally {
            for (;;) {
                int s = state;
                int next = (s - CALLBACK_UNIT) | (publish ? FLAG_DELIVERY_DONE : 0);
                if (STATE_VH.compareAndSet(this, s, next)) break;
            }
            releaseIfIdle();
        }
    }

    private boolean abort(Throwable failure) {
        for (;;) {
            int s = state;
            if ((s & FLAG_TERMINAL) != 0) return false;
            int next = (s | FLAG_TERMINAL | FLAG_CANCEL_WANTED) + CALLBACK_UNIT;
            if (STATE_VH.compareAndSet(this, s, next)) break;
        }
        CompletableFuture<V> active = source;
        try {
            lease.stopDeliveryDeadline();
            // Publish the deadline before a third-party cancel hook can block or throw.
            if (failure instanceof CancellationException) result.cancelClaimed();
            else result.completeExceptionally(failure);
            if (active != null) cancelSource(active);
            return true;
        } finally {
            for (;;) {
                int s = state;
                int next = (s - CALLBACK_UNIT) | FLAG_DELIVERY_DONE;
                if (STATE_VH.compareAndSet(this, s, next)) break;
            }
            releaseIfIdle();
        }
    }

    private void cancelSource(CompletableFuture<V> active) {
        try { active.cancel(false); }
        catch (Throwable ignored) {
            // Producer lifetime remains authoritative; cancellation is best effort, never fake I/O completion.
        }
    }

    private void releaseIfIdle() {
        for (;;) {
            int s = state;
            if ((s & FLAG_RELEASED) != 0
                    || (s & IDLE_REQUIRED) != IDLE_REQUIRED
                    || (s & CALLBACK_MASK) != 0) {
                return;
            }
            if (STATE_VH.compareAndSet(this, s, s | FLAG_RELEASED)) {
                source = null;
                lease.close();
                return;
            }
        }
    }

    private final class Result extends CompletableFuture<V> {
        @Override public boolean cancel(boolean interrupt) {
            return abort(new CancellationException("Async read cancelled")) || isCancelled();
        }
        boolean cancelClaimed() { return super.cancel(false); }
    }

    private static Throwable unwrap(Throwable failure) {
        while ((failure instanceof java.util.concurrent.CompletionException || failure instanceof ExecutionException)
                && failure.getCause() != null) failure = failure.getCause();
        return failure;
    }
}
