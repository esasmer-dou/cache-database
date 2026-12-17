package com.reactor.cachedb.spring.data;

import static org.junit.jupiter.api.Assertions.*;

import com.reactor.cachedb.core.query.QueryFilter;
import com.reactor.cachedb.core.query.QuerySort;
import com.reactor.cachedb.core.query.QuerySpec;
import com.reactor.cachedb.core.repository.WindowCursor;
import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;

/**
 * Deterministic JDK 21 comparative benchmark for Faz 8 M14 Spring Data shallow bounded()
 * zero-ArrayDeque fast path and lazy SHA-256 initial window fingerprinting.
 */
class Faz8SpringDataComparativeBenchmarkTest {

    private static final ThreadMXBean THREAD_MX =
            (ThreadMXBean) ManagementFactory.getThreadMXBean();

    private static long allocBytes() {
        return THREAD_MX.getCurrentThreadAllocatedBytes();
    }

    @Test
    void benchmarkM14_SpringDataBoundedAndLazyFingerprint() {
        QuerySpec spec = QuerySpec.allOf(
                QueryFilter.eq("status", "ACTIVE"),
                QueryFilter.eq("region", "EU"))
                .orderBy(QuerySort.asc("id"))
                .withQueryTimeoutSeconds(30);
        List<QuerySort> sorts = spec.sorts();
        int iters = 50_000;

        for (int i = 0; i < 5_000; i++) {
            SpringDataQueries.bounded(spec);
            WindowCursor.contractFingerprintUncached(
                    SpringDataQueryFingerprint.contractChecked(spec, "Repo#find", "global", sorts));
        }

        // Shallow SpringDataQueries.bounded allocation check (zero ArrayDeque)
        long a0 = allocBytes();
        long t0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            assertSame(spec, SpringDataQueries.bounded(spec));
        }
        long boundedNs = System.nanoTime() - t0;
        long boundedAlloc = allocBytes() - a0;

        // Cost avoided on initial non-protected window() when positionAt() is not called (3 SHA-256 hashes)
        long a1 = allocBytes();
        long t1 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            String fp = WindowCursor.contractFingerprintUncached(
                    SpringDataQueryFingerprint.contractChecked(spec, "Repo#find", "global", sorts));
            if (fp.isEmpty()) throw new AssertionError();
        }
        long eagerFpNs = System.nanoTime() - t1;
        long eagerFpAlloc = allocBytes() - a1;

        System.out.printf(Locale.ROOT,
                "[FAZ8-M14-SpringData] bounded() shallow (%d ops): %.3f us/op (%.1f B/op) | avoided eager initial window SHA-256: %.3f us/op (%.1f B/op saved)%n",
                iters, boundedNs / 1000.0 / iters, (double) boundedAlloc / iters,
                eagerFpNs / 1000.0 / iters, (double) eagerFpAlloc / iters);
        assertTrue(boundedAlloc < eagerFpAlloc / 10, "M14 shallow SpringDataQueries.bounded must allocate far less than eager SHA-256");
    }
}
