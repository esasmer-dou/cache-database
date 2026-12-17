package com.reactor.cachedb.reactor;

import static org.junit.jupiter.api.Assertions.*;

import com.reactor.cachedb.core.api.AsyncEntityRepository;
import com.reactor.cachedb.core.query.AggregateResult;
import com.reactor.cachedb.core.query.AggregateSpec;
import com.reactor.cachedb.core.query.QuerySpec;
import com.reactor.cachedb.core.repository.HotLookup;
import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Deterministic JDK 21 comparative benchmark for Faz 8 M12 Reactor single-operator
 * ColdFutureMono & ColdListFutureFlux vs legacy multi-operator Mono.deferContextual + fromFuture.
 */
class Faz8ReactorComparativeBenchmarkTest {

    private static final ThreadMXBean THREAD_MX =
            (ThreadMXBean) ManagementFactory.getThreadMXBean();

    private static long allocBytes() {
        return THREAD_MX.getCurrentThreadAllocatedBytes();
    }

    @Test
    void benchmarkM12_SingleOperatorMonoAndFlux() {
        CompletableFuture<Optional<String>> doneOpt = CompletableFuture.completedFuture(Optional.of("row-1"));
        CompletableFuture<List<String>> doneList = CompletableFuture.completedFuture(List.of("r1", "r2", "r3", "r4"));
        AsyncEntityRepository<String, Long> stub = new AsyncEntityRepository<>() {
            @Override public CompletableFuture<Optional<String>> findByIdAsync(Long id) { return doneOpt; }
            @Override public CompletableFuture<HotLookup<String>> findHotByIdAsync(Long id) { throw new UnsupportedOperationException(); }
            @Override public CompletableFuture<List<String>> findAllAsync(Collection<Long> ids) { return doneList; }
            @Override public CompletableFuture<String> saveAsync(String entity) { return CompletableFuture.completedFuture(entity); }
            @Override public CompletableFuture<Void> deleteAsync(Long id) { return CompletableFuture.completedFuture(null); }
            @Override public CompletableFuture<List<String>> queryAsync(QuerySpec spec) { return doneList; }
            @Override public CompletableFuture<AggregateResult> aggregateAsync(AggregateSpec spec) { throw new UnsupportedOperationException(); }
            @Override public CompletableFuture<Map<String, AggregateResult>> aggregateByAsync(String c, AggregateSpec s) { throw new UnsupportedOperationException(); }
        };
        ReactiveEntityRepository<String, Long> repo = new ReactiveEntityRepository<>(stub);
        QuerySpec spec = QuerySpec.builder().limit(10).build();
        int iters = 50_000;

        // Warmup
        for (int i = 0; i < 5_000; i++) {
            assertEquals("row-1", legacyFindById(stub, 1L).block());
            assertEquals("row-1", repo.findById(1L).block());
            assertEquals(4, legacyQuery(stub, spec).collectList().block().size());
            assertEquals(4, repo.query(spec).collectList().block().size());
        }

        // BEFORE: Mono.deferContextual + Mono.fromFuture + handle
        long a0 = allocBytes();
        long t0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            if (!"row-1".equals(legacyFindById(stub, 1L).block())) throw new AssertionError();
        }
        long monoBeforeNs = System.nanoTime() - t0;
        long monoBeforeAlloc = allocBytes() - a0;

        // AFTER: single-operator ColdFutureMono
        long a1 = allocBytes();
        long t1 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            if (!"row-1".equals(repo.findById(1L).block())) throw new AssertionError();
        }
        long monoAfterNs = System.nanoTime() - t1;
        long monoAfterAlloc = allocBytes() - a1;

        // BEFORE: Mono.deferContextual + Mono.fromFuture + flatMapMany + Flux.fromIterable
        long a2 = allocBytes();
        long t2 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            if (legacyQuery(stub, spec).collectList().block().size() != 4) throw new AssertionError();
        }
        long fluxBeforeNs = System.nanoTime() - t2;
        long fluxBeforeAlloc = allocBytes() - a2;

        // AFTER: single-operator ColdListFutureFlux
        long a3 = allocBytes();
        long t3 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            if (repo.query(spec).collectList().block().size() != 4) throw new AssertionError();
        }
        long fluxAfterNs = System.nanoTime() - t3;
        long fluxAfterAlloc = allocBytes() - a3;

        System.out.printf(Locale.ROOT,
                "[FAZ8-M12-Reactor-Mono] findById (%d ops): BEFORE=%.3f us (%.1f B) | AFTER=%.3f us (%.1f B) | speedup=%.2fx | alloc=%.1f%%%n",
                iters, monoBeforeNs / 1000.0 / iters, (double) monoBeforeAlloc / iters,
                monoAfterNs / 1000.0 / iters, (double) monoAfterAlloc / iters,
                (double) monoBeforeNs / Math.max(1L, monoAfterNs),
                monoBeforeAlloc > 0 ? (1.0 - (double) monoAfterAlloc / monoBeforeAlloc) * 100.0 : 0.0);
        System.out.printf(Locale.ROOT,
                "[FAZ8-M12-Reactor-Flux] query (%d ops): BEFORE=%.3f us (%.1f B) | AFTER=%.3f us (%.1f B) | speedup=%.2fx | alloc=%.1f%%%n",
                iters, fluxBeforeNs / 1000.0 / iters, (double) fluxBeforeAlloc / iters,
                fluxAfterNs / 1000.0 / iters, (double) fluxAfterAlloc / iters,
                (double) fluxBeforeNs / Math.max(1L, fluxAfterNs),
                fluxBeforeAlloc > 0 ? (1.0 - (double) fluxAfterAlloc / fluxBeforeAlloc) * 100.0 : 0.0);

        assertTrue(monoAfterAlloc < monoBeforeAlloc, "Single-operator ColdFutureMono must allocate less heap");
        assertTrue(fluxAfterAlloc < fluxBeforeAlloc, "Single-operator ColdListFutureFlux must allocate less heap");
    }

    private static Mono<String> legacyFindById(AsyncEntityRepository<String, Long> delegate, Long id) {
        return Mono.deferContextual(ctx -> Mono.fromFuture(() -> CacheReactorContext.call(ctx, () -> delegate.findByIdAsync(id))))
                .handle((optional, sink) -> { if (optional.isPresent()) sink.next(optional.get()); });
    }

    private static Flux<String> legacyQuery(AsyncEntityRepository<String, Long> delegate, QuerySpec spec) {
        return Mono.deferContextual(ctx -> Mono.fromFuture(() -> CacheReactorContext.call(ctx, () -> delegate.queryAsync(spec))))
                .flatMapMany(rows -> {
                    if (rows.size() > spec.limit()) return Flux.error(new IllegalStateException("limit"));
                    return rows.isEmpty() ? Flux.empty() : Flux.fromIterable(rows);
                });
    }
}
