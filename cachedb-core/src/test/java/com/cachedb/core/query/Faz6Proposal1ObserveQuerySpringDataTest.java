package com.reactor.cachedb.core.query;

import static org.junit.jupiter.api.Assertions.*;

import com.reactor.cachedb.core.cache.CacheAdmissionSource;
import com.reactor.cachedb.core.cache.EntityHotPolicy;
import com.reactor.cachedb.core.model.NumericValues;
import com.reactor.cachedb.core.observe.CacheObservationContext;
import com.reactor.cachedb.core.observe.CacheObservationRecorder;
import com.reactor.cachedb.core.observe.CacheOperation;
import com.reactor.cachedb.core.observe.CacheObservations;
import com.reactor.cachedb.core.observe.NoOpCacheObservationRecorder;
import com.reactor.cachedb.core.observe.ObservingTraceContextPropagator;
import com.reactor.cachedb.core.observe.Outcome;
import com.reactor.cachedb.core.observe.Tier;
import com.reactor.cachedb.core.queue.StoragePerformanceCollector;
import com.reactor.cachedb.core.repository.WindowCursor;
import com.reactor.cachedb.core.repository.WindowRequest;
import com.reactor.cachedb.core.trace.TraceContextPropagator;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class Faz6Proposal1ObserveQuerySpringDataTest {

    @Test
    void storagePerformanceCollectorAtomicMaxAndResetRingFull() {
        var collector = new StoragePerformanceCollector();
        for (int i = 1; i <= 500; i++) {
            collector.recordRedisRead("orders:findById", i * 10L);
        }
        var snap = collector.snapshot();
        assertEquals(500L, snap.redisRead().operationCount());
        assertEquals(5000L, snap.redisRead().maxMicros());
        assertEquals(5000L, snap.redisRead().lastMicros());
        assertEquals(500L, snap.redisReadBreakdown().get("orders:findById").operationCount());

        var afterReset = collector.reset();
        assertEquals(500L, afterReset.redisRead().operationCount());
        // After reset(), ringFull must be cleared so the first new sample is deterministically visible.
        collector.recordRedisRead("orders:findById", 42L);
        var fresh = collector.snapshot();
        assertEquals(1L, fresh.redisRead().operationCount());
        assertEquals(42L, fresh.redisRead().maxMicros());
        assertEquals(42L, fresh.redisRead().p95Micros());
        assertEquals(42L, fresh.redisRead().p99Micros());
    }

    @Test
    void queryEvaluatorInLookupCacheHandlesLargeInListsAndStringFilters() {
        var evaluator = new QueryEvaluator();
        var ids = new ArrayList<Integer>(256);
        for (int i = 0; i < 256; i++) {
            ids.add(i * 3);
        }
        QueryFilter inFilter = QueryFilter.in("id", ids);
        for (int i = 0; i < 256; i++) {
            assertTrue(evaluator.matches(Map.of("id", i * 3), inFilter));
            assertFalse(evaluator.matches(Map.of("id", i * 3 + 1), inFilter));
        }
        assertTrue(evaluator.matches(Map.of("name", "alpha-beta"), QueryFilter.contains("name", "beta")));
        assertTrue(evaluator.matches(Map.of("name", "alpha-beta"), QueryFilter.startsWith("name", "alpha")));
        assertFalse(evaluator.matches(Map.of("name", "alpha-beta"), QueryFilter.startsWith("name", "beta")));
    }

    @Test
    void aggregateAccumulatorPrimitiveFastPathOverflowAndMixedDecimalPrecision() {
        var integral = new AggregateResult.Accumulator();
        for (int i = 1; i <= 1000; i++) {
            integral.add(i);
        }
        integral.add(null);
        var integralRes = integral.result();
        assertEquals(1001L, integralRes.count());
        assertEquals(BigDecimal.valueOf(500_500L), integralRes.sum());
        assertEquals(BigDecimal.ONE, integralRes.min());
        assertEquals(BigDecimal.valueOf(1000L), integralRes.max());
        assertEquals(500.5d, integralRes.average().orElseThrow(), 1e-9);

        // Long overflow promotes transparently to BigDecimal without losing accuracy.
        var overflow = new AggregateResult.Accumulator();
        overflow.add(Long.MAX_VALUE);
        overflow.add(10L);
        overflow.add(-5L);
        var ovRes = overflow.result();
        assertEquals(3L, ovRes.count());
        assertEquals(BigDecimal.valueOf(Long.MAX_VALUE).add(BigDecimal.valueOf(5L)), ovRes.sum());
        assertEquals(BigDecimal.valueOf(-5L), ovRes.min());
        assertEquals(BigDecimal.valueOf(Long.MAX_VALUE), ovRes.max());

        // Mixed integral + decimal + float exactness.
        var mixed = new AggregateResult.Accumulator();
        mixed.add(10);
        mixed.add(new BigDecimal("0.25"));
        mixed.add(0.5f);
        var mixedRes = mixed.result();
        assertEquals(new BigDecimal("10.75"), mixedRes.sum());
        assertEquals(new BigDecimal("0.25"), mixedRes.min());
        assertEquals(BigDecimal.TEN, mixedRes.max());
        assertEquals(BigDecimal.valueOf(42L), NumericValues.boundedDecimal(42));
    }

    @Test
    void facetAccumulatorDeterministicSortedOrderAndNonStringKeyCaching() {
        var facets = new FacetAccumulator();
        for (int i = 0; i < 5_000; i++) {
            facets.add(i % 20, i % 10, false);
        }
        var result = facets.result();
        assertEquals(20, result.size());
        assertIterableEquals(new TreeSet<>(result.keySet()), result.keySet());
        long total = result.values().stream().mapToLong(AggregateResult::count).sum();
        assertEquals(5_000L, total);
        assertEquals(Map.of(), new FacetAccumulator().result());
    }

    @Test
    void entityHotPolicyFastTimeDispatchAndIsoDateParsing() {
        Instant now = Instant.parse("2026-06-15T12:00:00Z");
        var policy = EntityHotPolicy.timeWindow("updatedAt", 3600);
        assertTrue(policy.shouldAdmit(Map.of("updatedAt", "2026-06-15T11:30:00Z"), CacheAdmissionSource.READ, now));
        assertFalse(policy.shouldAdmit(Map.of("updatedAt", "2026-06-15T10:00:00Z"), CacheAdmissionSource.READ, now));
        assertTrue(policy.shouldAdmit(Map.of("updatedAt", "2026-06-15T13:30:00+02:00"), CacheAdmissionSource.READ, now));
        assertTrue(policy.shouldAdmit(Map.of("updatedAt", "2026-06-15T11:45:00"), CacheAdmissionSource.READ, now));
        assertTrue(policy.shouldAdmit(
                Map.of("updatedAt", "2026-06-15"),
                CacheAdmissionSource.READ,
                LocalDate.of(2026, 6, 15).atStartOfDay().plusMinutes(30).toInstant(ZoneOffset.UTC)));
        assertTrue(policy.shouldAdmit(Map.of("updatedAt", Instant.now()), CacheAdmissionSource.WRITE));
        assertTrue(policy.shouldAdmit(Map.of("updatedAt", System.currentTimeMillis()), CacheAdmissionSource.WRITE));
        assertFalse(policy.shouldAdmit(Map.of("updatedAt", "not-a-date"), CacheAdmissionSource.READ, now));

        var statePolicy = EntityHotPolicy.stateWindow("status", List.of("OPEN", "PENDING"));
        assertTrue(statePolicy.shouldAdmit(Map.of("status", "OPEN"), CacheAdmissionSource.READ));
        assertFalse(statePolicy.shouldAdmit(Map.of("status", "CLOSED"), CacheAdmissionSource.READ));
    }

    @Test
    void observationsNoOpShortCircuitAndAsyncCompletionWithoutExtraAttach() {
        assertEquals("ok", CacheObservations.call(
                NoOpCacheObservationRecorder.INSTANCE, CacheOperation.FIND_BY_ID, "Order", new Object(), () -> "ok"));
        var future = CompletableFuture.completedFuture("async-ok");
        assertSame(future, CacheObservations.callAsync(
                NoOpCacheObservationRecorder.INSTANCE, CacheOperation.FIND_BY_ID, "Order", new Object(), () -> future));

        AtomicInteger closes = new AtomicInteger();
        var lastOutcome = new java.util.concurrent.atomic.AtomicReference<Outcome>();
        CacheObservationRecorder recorder = op -> new CacheObservationRecorder.Scope() {
            @Override public void tier(Tier tier) {}
            @Override public void outcome(Outcome outcome) { lastOutcome.set(outcome); }
            @Override public void error(Throwable failure) {}
            @Override public void close() { closes.incrementAndGet(); }
        };
        var pending = new CompletableFuture<String>();
        var returned = CacheObservations.callAsync(recorder, CacheOperation.FIND_BY_ID, "Order", new Object(), () -> pending);
        assertSame(pending, returned);
        assertEquals(0, closes.get());
        pending.complete("done");
        assertEquals(1, closes.get());
        assertEquals(Outcome.HIT, lastOutcome.get());
        assertSame(NoOpCacheObservationRecorder.SCOPE, CacheObservationContext.current());

        AtomicInteger delegateRestores = new AtomicInteger();
        TraceContextPropagator delegate = new TraceContextPropagator() {
            @Override public Map<String, String> capture() { return Map.of(); }
            @Override public Scope restore(Map<String, String> metadata) {
                delegateRestores.incrementAndGet();
                assertTrue(metadata.isEmpty());
                return () -> {};
            }
        };
        var prop = new ObservingTraceContextPropagator(delegate, () -> null, true);
        assertTrue(prop.capture().isEmpty());
        try (var s = prop.restore(Map.of())) {
            assertEquals(1, delegateRestores.get());
        }
    }

    @Test
    void keysetApplyDecodedMatchesApplyAndCachesContractFingerprint() {
        var sorts = List.of(QuerySort.desc("created_at"), QuerySort.asc("id"));
        var values = Map.<String, Object>of("created_at", Instant.parse("2026-06-15T12:00:00Z"), "id", 42L);
        String contract = "orders.latest|tenant:a";
        String fp1 = WindowCursor.contractFingerprint(contract);
        String fp2 = WindowCursor.contractFingerprint(contract);
        assertEquals(fp1, fp2);
        String encoded = WindowCursor.encode(values, contract);
        Map<String, Object> decoded = WindowCursor.decode(encoded, contract);
        QuerySpec viaToken = KeysetPagination.apply(
                QuerySpec.allOf(), WindowRequest.of(25, WindowCursor.encode(decoded)), sorts);
        QuerySpec viaDecoded = KeysetPagination.applyDecoded(QuerySpec.allOf(), 25, sorts, decoded);
        assertEquals(viaToken.rootGroup(), viaDecoded.rootGroup());
        assertEquals(viaToken.sorts(), viaDecoded.sorts());
        assertEquals(viaToken.limit(), viaDecoded.limit());
        assertEquals(viaToken.keysetSeek(), viaDecoded.keysetSeek());
    }
}
