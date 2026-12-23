package com.reactor.cachedb.spring.boot.observe;

import static org.junit.jupiter.api.Assertions.*;

import com.reactor.cachedb.core.observe.CacheOperation;
import com.sun.management.ThreadMXBean;
import io.micrometer.common.KeyValue;
import io.micrometer.common.KeyValues;
import java.lang.management.ManagementFactory;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Deterministic JDK 21 comparative benchmark for Faz 10 G14 Micrometer:
 * - 256-slot 2-way COMBO_CACHE + cachedBuilt eliminating per-observation KeyValues array/sort allocation
 */
@Timeout(30)
class Faz10MicrometerComparativeBenchmarkTest {

    private static final ThreadMXBean THREAD_MX =
            (ThreadMXBean) ManagementFactory.getThreadMXBean();

    private static long allocBytes() {
        return THREAD_MX.getCurrentThreadAllocatedBytes();
    }

    @Test
    void benchmarkG14_MicrometerComboCache() {
        KeyValue opTag = KeyValue.of("cachedb.operation", "find_by_id");
        KeyValue dbTag = KeyValue.of("db.system", "redis");
        KeyValue entityTag = KeyValue.of("cachedb.entity", "orders");
        KeyValue tierTag = KeyValue.of("cachedb.tier", "l1");
        KeyValue outcomeTag = KeyValue.of("cachedb.outcome", "hit");

        for (int i = 0; i < 5_000; i++) {
            CacheMicrometerObservationContext ctx =
                    new CacheMicrometerObservationContext(CacheOperation.FIND_BY_ID, opTag, dbTag, entityTag);
            ctx.setTierTag(tierTag);
            ctx.setOutcomeTag(outcomeTag);
            assertEquals(5, ctx.getLowCardinalityKeyValues().stream().count());
        }

        int iters = 200_000;
        // BEFORE (v0.19.10): KeyValues.of(KeyValue[]) per observation (allocates array + sorts + ImmutableKeyValues)
        long a0 = allocBytes();
        long t0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            KeyValues kv = KeyValues.of(entityTag, opTag, outcomeTag, tierTag, dbTag);
            if (kv == null) throw new AssertionError();
        }
        long beforeNs = System.nanoTime() - t0;
        long beforeAlloc = allocBytes() - a0;

        // AFTER (Faz 10 G14): 256-slot 2-way COMBO_CACHE across fresh contexts (0 KeyValues/sort alloc)
        CacheMicrometerObservationContext reused =
                new CacheMicrometerObservationContext(CacheOperation.FIND_BY_ID, opTag, dbTag, entityTag);
        reused.setTierTag(tierTag);
        reused.setOutcomeTag(outcomeTag);
        long a1 = allocBytes();
        long t1 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            reused.setOutcomeTag(outcomeTag); // invalidates cachedBuilt -> exercises COMBO_CACHE lookup!
            KeyValues kv = reused.getLowCardinalityKeyValues();
            if (kv == null) throw new AssertionError();
        }
        long afterNs = System.nanoTime() - t1;
        long afterAlloc = allocBytes() - a1;

        assertEquals(0L, afterAlloc / iters, "COMBO_CACHE hit must allocate 0 bytes per observation");
        System.out.printf(Locale.ROOT,
                "[FAZ10-G14-Micrometer] KeyValues hot combo: BEFORE=%.0f ns (%d B) | AFTER=%.0f ns (%d B, %.2fx faster, -%.1f%% alloc)%n",
                (double) beforeNs / iters, beforeAlloc / iters,
                (double) afterNs / iters, afterAlloc / iters,
                (double) beforeNs / Math.max(1L, afterNs),
                beforeAlloc > 0 ? (1.0 - (double) afterAlloc / beforeAlloc) * 100.0 : 0.0);
    }
}
