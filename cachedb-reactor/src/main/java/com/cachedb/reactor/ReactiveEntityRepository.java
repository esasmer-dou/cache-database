package com.reactor.cachedb.reactor;

import com.reactor.cachedb.core.api.AsyncEntityRepository;
import com.reactor.cachedb.core.async.AsyncRepositoryBounds;
import com.reactor.cachedb.core.query.AggregateResult;
import com.reactor.cachedb.core.query.AggregateSpec;
import com.reactor.cachedb.core.query.QuerySpec;
import com.reactor.cachedb.core.repository.HotLookup;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Function;
import java.util.function.Supplier;
import org.reactivestreams.Subscription;
import reactor.core.CoreSubscriber;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Operators;

/** Cold, per-subscription delegation. No scheduler, blocking call, hidden retry, or unbounded stream. */
public final class ReactiveEntityRepository<T, ID> {
    private final AsyncEntityRepository<T, ID> delegate;

    public ReactiveEntityRepository(AsyncEntityRepository<T, ID> delegate) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
    }

    private <V> Mono<V> call(Supplier<CompletableFuture<V>> operation) {
        return new ColdFutureMono<>(operation, null, false);
    }

    public Mono<T> findById(ID id) {
        return new ColdFutureMono<>(() -> delegate.findByIdAsync(id), null, true);
    }
    public Mono<HotLookup<T>> findHotById(ID id) {
        return call(() -> delegate.findHotByIdAsync(id));
    }
    /** IDs are copied at assembly; each subscription starts a fresh bounded operation. */
    public Flux<T> findAll(Collection<ID> ids) {
        var copy = AsyncRepositoryBounds.copy(ids, QuerySpec.MAX_LIMIT);
        return new ColdListFutureFlux<>(
                () -> delegate.findAllAsync(copy),
                copy.size(),
                "Async bulk result limit exceeded");
    }
    public Mono<T> save(T entity) { return call(() -> delegate.saveAsync(entity)); }
    public Mono<Void> delete(ID id) { return call(() -> delegate.deleteAsync(id)); }
    public Flux<T> query(QuerySpec spec) {
        Objects.requireNonNull(spec, "spec");
        return new ColdListFutureFlux<>(
                () -> delegate.queryAsync(spec),
                spec.limit(),
                "Async query result limit exceeded");
    }
    public Mono<AggregateResult> aggregate(AggregateSpec spec) {
        return call(() -> delegate.aggregateAsync(spec));
    }
    public Mono<Map<String, AggregateResult>> aggregateBy(String column, AggregateSpec spec) {
        return new ColdFutureMono<>(
                () -> delegate.aggregateByAsync(column, spec),
                groups -> {
                    if (groups.size() > com.reactor.cachedb.core.query.FacetAccumulator.MAX_GROUPS) {
                        throw new IllegalStateException("Async facet result limit exceeded");
                    }
                    return groups;
                },
                false);
    }

    /**
     * Single-operator cold Mono collapsing {@code Mono.deferContextual + Mono.fromFuture + handle/map}
     * into one subscription object with direct Reactor Context propagation and cancellation forwarding.
     */
    private static final class ColdFutureMono<V, R> extends Mono<R> {
        private final Supplier<CompletableFuture<V>> operation;
        private final Function<V, R> mapper;
        private final boolean unwrapOptional;

        ColdFutureMono(Supplier<CompletableFuture<V>> operation, Function<V, R> mapper, boolean unwrapOptional) {
            this.operation = operation;
            this.mapper = mapper;
            this.unwrapOptional = unwrapOptional;
        }

        @Override
        @SuppressWarnings("unchecked")
        public void subscribe(CoreSubscriber<? super R> actual) {
            CompletableFuture<V> future;
            try {
                future = CacheReactorContext.call(actual.currentContext(), operation);
            } catch (Throwable failure) {
                Operators.error(actual, failure);
                return;
            }
            if (future.isDone()) {
                deliverCompleted(actual, future);
                return;
            }
            FutureMonoSubscription<V, R> subscription =
                    new FutureMonoSubscription<>(actual, future, mapper, unwrapOptional);
            actual.onSubscribe(subscription);
            if (subscription.isCancelled()) {
                return;
            }
            future.whenComplete(subscription);
        }

        @SuppressWarnings("unchecked")
        private void deliverCompleted(CoreSubscriber<? super R> actual, CompletableFuture<V> future) {
            V value;
            try {
                value = future.join();
            } catch (Throwable failure) {
                Throwable cause = (failure instanceof CompletionException && failure.getCause() != null)
                        ? failure.getCause()
                        : failure;
                Operators.error(actual, cause);
                return;
            }
            if (value == null) {
                Operators.complete(actual);
                return;
            }
            R emitted;
            if (unwrapOptional) {
                Optional<R> optional = (Optional<R>) value;
                if (optional.isEmpty()) {
                    Operators.complete(actual);
                    return;
                }
                emitted = optional.get();
            } else if (mapper != null) {
                try {
                    emitted = mapper.apply(value);
                } catch (Throwable failure) {
                    Operators.error(actual, failure);
                    return;
                }
                if (emitted == null) {
                    Operators.complete(actual);
                    return;
                }
            } else {
                emitted = (R) value;
            }
            actual.onSubscribe(Operators.scalarSubscription(actual, emitted));
        }
    }

    private static final class FutureMonoSubscription<V, R> extends Operators.MonoSubscriber<R, R>
            implements java.util.function.BiConsumer<V, Throwable> {
        private final CompletableFuture<?> future;
        private final Function<V, R> mapper;
        private final boolean unwrapOptional;

        FutureMonoSubscription(
                CoreSubscriber<? super R> actual,
                CompletableFuture<?> future,
                Function<V, R> mapper,
                boolean unwrapOptional) {
            super(actual);
            this.future = future;
            this.mapper = mapper;
            this.unwrapOptional = unwrapOptional;
        }

        @Override
        @SuppressWarnings("unchecked")
        public void accept(V value, Throwable error) {
            if (isCancelled()) {
                return;
            }
            if (error != null) {
                Throwable cause = (error instanceof CompletionException && error.getCause() != null)
                        ? error.getCause()
                        : error;
                onError(cause);
                return;
            }
            if (value == null) {
                onComplete();
                return;
            }
            if (unwrapOptional) {
                Optional<R> optional = (Optional<R>) value;
                if (optional.isPresent()) {
                    complete(optional.get());
                } else {
                    onComplete();
                }
                return;
            }
            if (mapper != null) {
                R mapped;
                try {
                    mapped = mapper.apply(value);
                } catch (Throwable failure) {
                    onError(failure);
                    return;
                }
                if (mapped == null) {
                    onComplete();
                } else {
                    complete(mapped);
                }
                return;
            }
            complete((R) value);
        }

        @Override
        public void cancel() {
            super.cancel();
            future.cancel(true);
        }
    }

    /**
     * Single-operator cold Flux collapsing {@code Mono.deferContextual + Mono.fromFuture + flatMapMany + Flux.fromIterable}
     * into one bounded backpressure-aware subscription.
     */
    private static final class ColdListFutureFlux<T> extends Flux<T> {
        private final Supplier<CompletableFuture<List<T>>> operation;
        private final int maxRows;
        private final String limitExceededMessage;

        ColdListFutureFlux(
                Supplier<CompletableFuture<List<T>>> operation, int maxRows, String limitExceededMessage) {
            this.operation = operation;
            this.maxRows = maxRows;
            this.limitExceededMessage = limitExceededMessage;
        }

        @Override
        public void subscribe(CoreSubscriber<? super T> actual) {
            CompletableFuture<List<T>> future;
            try {
                future = CacheReactorContext.call(actual.currentContext(), operation);
            } catch (Throwable failure) {
                Operators.error(actual, failure);
                return;
            }
            if (future.isDone()) {
                deliverCompleted(actual, future);
                return;
            }
            ListFutureSubscription<T> subscription =
                    new ListFutureSubscription<>(actual, future, maxRows, limitExceededMessage);
            actual.onSubscribe(subscription);
            if (subscription.cancelled) {
                return;
            }
            future.whenComplete(subscription);
        }

        private void deliverCompleted(CoreSubscriber<? super T> actual, CompletableFuture<List<T>> future) {
            List<T> result;
            try {
                result = future.join();
            } catch (Throwable failure) {
                Throwable cause = (failure instanceof CompletionException && failure.getCause() != null)
                        ? failure.getCause()
                        : failure;
                Operators.error(actual, cause);
                return;
            }
            if (result == null || result.isEmpty()) {
                Operators.complete(actual);
                return;
            }
            if (result.size() > maxRows) {
                Operators.error(actual, new IllegalStateException(limitExceededMessage));
                return;
            }
            if (result.size() == 1) {
                actual.onSubscribe(Operators.scalarSubscription(actual, result.get(0)));
                return;
            }
            actual.onSubscribe(new ReadyListSubscription<>(actual, result));
        }
    }

    private static final class ReadyListSubscription<T> implements Subscription {
        private final CoreSubscriber<? super T> actual;
        private final List<T> rows;
        private int index;
        private boolean cancelled;
        private long requested;
        private boolean emitting;

        ReadyListSubscription(CoreSubscriber<? super T> actual, List<T> rows) {
            this.actual = actual;
            this.rows = rows;
        }

        @Override
        public void request(long n) {
            if (!Operators.validate(n) || cancelled) {
                return;
            }
            requested = Operators.addCap(requested, n);
            if (emitting) {
                return;
            }
            emitting = true;
            try {
                int size = rows.size();
                while (!cancelled) {
                    long r = requested;
                    long emitted = 0L;
                    int idx = index;
                    while (emitted != r && idx < size) {
                        if (cancelled) return;
                        actual.onNext(rows.get(idx++));
                        emitted++;
                    }
                    index = idx;
                    if (cancelled) return;
                    if (idx == size) {
                        actual.onComplete();
                        return;
                    }
                    if (r != Long.MAX_VALUE) {
                        requested -= emitted;
                        if (requested == 0L) return;
                    }
                }
            } finally {
                emitting = false;
            }
        }

        @Override
        public void cancel() {
            cancelled = true;
        }
    }

    private static final class ListFutureSubscription<T>
            implements Subscription, java.util.function.BiConsumer<List<T>, Throwable> {
        private static final VarHandle REQUESTED_VH;
        private static final VarHandle WIP_VH;
        static {
            try {
                MethodHandles.Lookup lookup = MethodHandles.lookup();
                REQUESTED_VH = lookup.findVarHandle(ListFutureSubscription.class, "requested", long.class);
                WIP_VH = lookup.findVarHandle(ListFutureSubscription.class, "wip", int.class);
            } catch (ReflectiveOperationException impossible) {
                throw new ExceptionInInitializerError(impossible);
            }
        }
        private final CoreSubscriber<? super T> actual;
        private final CompletableFuture<List<T>> future;
        private final int maxRows;
        private final String limitExceededMessage;
        private volatile long requested;
        private volatile int wip;
        private volatile List<T> rows;
        private volatile Throwable error;
        private volatile boolean completed;
        private volatile boolean cancelled;
        private int index;

        ListFutureSubscription(
                CoreSubscriber<? super T> actual,
                CompletableFuture<List<T>> future,
                int maxRows,
                String limitExceededMessage) {
            this.actual = actual;
            this.future = future;
            this.maxRows = maxRows;
            this.limitExceededMessage = limitExceededMessage;
        }

        @Override
        public void accept(List<T> result, Throwable failure) {
            onFutureComplete(result, failure);
        }

        void onFutureComplete(List<T> result, Throwable failure) {
            if (cancelled) {
                return;
            }
            if (failure != null) {
                error = (failure instanceof CompletionException && failure.getCause() != null)
                        ? failure.getCause()
                        : failure;
            } else if (result != null && result.size() > maxRows) {
                error = new IllegalStateException(limitExceededMessage);
            } else {
                rows = result == null ? List.of() : result;
            }
            completed = true;
            drain();
        }

        @Override
        public void request(long n) {
            if (Operators.validate(n)) {
                for (;;) {
                    long r = requested;
                    if (r == Long.MAX_VALUE) break;
                    long u = Operators.addCap(r, n);
                    if (REQUESTED_VH.compareAndSet(this, r, u)) break;
                }
                if (completed) {
                    drain();
                }
            }
        }

        @Override
        public void cancel() {
            if (!cancelled) {
                cancelled = true;
                future.cancel(true);
            }
        }

        private void drain() {
            if ((int) WIP_VH.getAndAdd(this, 1) != 0) {
                return;
            }
            int missed = 1;
            for (;;) {
                if (cancelled) {
                    return;
                }
                if (completed) {
                    Throwable failure = error;
                    if (failure != null) {
                        actual.onError(failure);
                        return;
                    }
                    List<T> list = rows;
                    int size = list.size();
                    if (size == 0) {
                        actual.onComplete();
                        return;
                    }
                    long r = requested;
                    long emitted = 0L;
                    int idx = index;
                    while (emitted != r && idx < size) {
                        if (cancelled) {
                            return;
                        }
                        actual.onNext(list.get(idx++));
                        emitted++;
                    }
                    index = idx;
                    if (cancelled) {
                        return;
                    }
                    if (idx == size) {
                        actual.onComplete();
                        return;
                    }
                    if (emitted != 0L && r != Long.MAX_VALUE) {
                        REQUESTED_VH.getAndAdd(this, -emitted);
                    }
                }
                missed = (int) WIP_VH.getAndAdd(this, -missed) - missed;
                if (missed == 0) {
                    return;
                }
            }
        }
    }
}
