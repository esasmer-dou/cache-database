package com.reactor.cachedb.reactor;

import static org.junit.jupiter.api.Assertions.*;

import com.reactor.cachedb.core.api.AsyncEntityRepository;
import com.reactor.cachedb.core.query.AggregateResult;
import com.reactor.cachedb.core.query.AggregateSpec;
import com.reactor.cachedb.core.query.QuerySpec;
import com.reactor.cachedb.core.repository.HotLookup;
import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

/**
 * Deterministic JDK 21 comparative benchmark for Faz 9 F2 Reactor optimizations:
 * - ColdFutureMono future.isDone() zero-whenComplete fast path (L1 near-cache hits)
 * - ListFutureSubscription VarHandle requested/wip fields (zero AtomicLong/AtomicInteger wrappers)
 */
class Faz9ReactorComparativeBenchmarkTest {

    private static final ThreadMXBean THREAD_MX =
            (ThreadMXBean) ManagementFactory.getThreadMXBean();

    private static long allocBytes() {
        return THREAD_MX.getCurrentThreadAllocatedBytes();
    }

    @Test
    void benchmarkF2_ReactorCompletedFutureFastPathAndVarHandleFlux() {
        CompletableFuture<Optional<String>> doneOpt = CompletableFuture.completedFuture(Optional.of("hit-1"));
        CompletableFuture<List<String>> doneList = CompletableFuture.completedFuture(List.of("a", "b", "c", "d"));

        AsyncEntityRepository<String, Long> completedRepo = new AsyncEntityRepository<>() {
            @Override public CompletableFuture<Optional<String>> findByIdAsync(Long id) { return doneOpt; }
            @Override public CompletableFuture<HotLookup<String>> findHotByIdAsync(Long id) {
                return CompletableFuture.completedFuture(HotLookup.hit("hit-1"));
            }
            @Override public CompletableFuture<List<String>> findAllAsync(Collection<Long> ids) { return doneList; }
            @Override public CompletableFuture<String> saveAsync(String entity) { return CompletableFuture.completedFuture(entity); }
            @Override public CompletableFuture<Void> deleteAsync(Long id) { return CompletableFuture.completedFuture(null); }
            @Override public CompletableFuture<List<String>> queryAsync(QuerySpec spec) { return doneList; }
            @Override public CompletableFuture<AggregateResult> aggregateAsync(AggregateSpec spec) { throw new UnsupportedOperationException(); }
            @Override public CompletableFuture<Map<String, AggregateResult>> aggregateByAsync(String c, AggregateSpec s) { throw new UnsupportedOperationException(); }
        };

        // Simulates v0.19.9 async whenComplete path (incomplete at subscribe, completed immediately after)
        AsyncEntityRepository<String, Long> asyncRepo = new AsyncEntityRepository<>() {
            @Override public CompletableFuture<Optional<String>> findByIdAsync(Long id) {
                CompletableFuture<Optional<String>> f = new CompletableFuture<>();
                f.complete(Optional.of("hit-1"));
                // Wait: return doneOpt directly for completedRepo; here keep fresh incomplete to compare against whenComplete path
                return f;
            }
            @Override public CompletableFuture<HotLookup<String>> findHotByIdAsync(Long id) { throw new UnsupportedOperationException(); }
            @Override public CompletableFuture<List<String>> findAllAsync(Collection<Long> ids) { return doneList; }
            @Override public CompletableFuture<String> saveAsync(String entity) { return CompletableFuture.completedFuture(entity); }
            @Override public CompletableFuture<Void> deleteAsync(Long id) { return CompletableFuture.completedFuture(null); }
            @Override public CompletableFuture<List<String>> queryAsync(QuerySpec spec) { return doneList; }
            @Override public CompletableFuture<AggregateResult> aggregateAsync(AggregateSpec spec) { throw new UnsupportedOperationException(); }
            @Override public CompletableFuture<Map<String, AggregateResult>> aggregateByAsync(String c, AggregateSpec s) { throw new UnsupportedOperationException(); }
        };

        ReactiveEntityRepository<String, Long> fastRepo = new ReactiveEntityRepository<>(completedRepo);
        QuerySpec spec = QuerySpec.empty();
        int iters = 100_000;

        for (int i = 0; i < 10_000; i++) {
            assertEquals("hit-1", fastRepo.findById(1L).block());
            assertEquals(4, fastRepo.query(spec).collectList().block().size());
        }

        // BEFORE: v0.19.9 Mono.fromFuture(doneOpt) + handle (always allocates MonoCompletion + whenComplete)
        long a0 = allocBytes();
        long t0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            String v = reactor.core.publisher.Mono.fromFuture(doneOpt).map(Optional::orElseThrow).block();
            if (!"hit-1".equals(v)) throw new AssertionError();
        }
        long beforeNs = System.nanoTime() - t0;
        long beforeAlloc = allocBytes() - a0;

        // AFTER: Faz 9 ColdFutureMono future.isDone() scalar fast path
        long a1 = allocBytes();
        long t1 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            String v = fastRepo.findById(1L).block();
            if (!"hit-1".equals(v)) throw new AssertionError();
        }
        long afterNs = System.nanoTime() - t1;
        long afterAlloc = allocBytes() - a1;

        // VarHandle ListFutureSubscription Flux
        long a2 = allocBytes();
        long t2 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            if (fastRepo.query(spec).collectList().block().size() != 4) throw new AssertionError();
        }
        long fluxNs = System.nanoTime() - t2;
        long fluxAlloc = allocBytes() - a2;

        assertNotNull(asyncRepo);
        System.out.printf(Locale.ROOT,
                "[FAZ9-F2-Reactor] isDone() Mono (%d ops): BEFORE=%.3f us (%.1f B) | AFTER=%.3f us (%.1f B) | speedup=%.2fx | alloc=-%.1f%% | VarHandle Flux=%.3f us (%.1f B)%n",
                iters, beforeNs / 1000.0 / iters, (double) beforeAlloc / iters,
                afterNs / 1000.0 / iters, (double) afterAlloc / iters,
                (double) beforeNs / Math.max(1L, afterNs),
                (1.0 - (double) afterAlloc / beforeAlloc) * 100.0,
                fluxNs / 1000.0 / iters, (double) fluxAlloc / iters);

        assertTrue(afterAlloc < beforeAlloc, "ColdFutureMono isDone() fast path must allocate less heap");
    }
}
