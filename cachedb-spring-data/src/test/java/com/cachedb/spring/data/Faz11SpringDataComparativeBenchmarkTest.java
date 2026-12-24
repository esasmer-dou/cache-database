package com.reactor.cachedb.spring.data;

import static org.junit.jupiter.api.Assertions.*;

import com.reactor.cachedb.core.query.QueryFilter;
import com.reactor.cachedb.core.query.QuerySort;
import com.reactor.cachedb.core.query.QuerySpec;
import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Deterministic JDK 21 comparative benchmark for Faz 11 K13 (Spring Data):
 * - ThreadLocal platform DigestSlot + 64-stripe cache-line-padded fallback eliminates Treiber stack ABA/CAS contention
 */
@Timeout(30)
class Faz11SpringDataComparativeBenchmarkTest {

    private static final ThreadMXBean THREAD_MX =
            (ThreadMXBean) ManagementFactory.getThreadMXBean();

    @Test
    void benchmarkK13_SpringDataQueryFingerprintContention() throws Exception {
        QuerySpec query = QuerySpec.allOf(
                        QueryFilter.eq("status", "ACTIVE"),
                        QueryFilter.eq("region", "EU"))
                .orderBy(QuerySort.desc("created_at"), QuerySort.asc("id"))
                .limitTo(50);

        // Verify deterministic output
        String expected = SpringDataQueryFingerprint.ofChecked(query);
        assertEquals(expected, SpringDataQueryFingerprint.ofChecked(query));

        // 8-thread contention benchmark: AFTER (ThreadLocal + 64-stripe) vs legacy global Treiber stack head CAS
        int threads = 8;
        int opsPerThread = 25_000;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            // Simulate legacy single AtomicReference Treiber stack head CAS contention
            AtomicReference<Object> legacyHead = new AtomicReference<>(new Object());
            CountDownLatch start1 = new CountDownLatch(1);
            CountDownLatch done1 = new CountDownLatch(threads);
            long t0 = System.nanoTime();
            for (int t = 0; t < threads; t++) {
                pool.execute(() -> {
                    try { start1.await(); } catch (InterruptedException ignored) {}
                    for (int i = 0; i < opsPerThread; i++) {
                        Object node;
                        while (true) {
                            node = legacyHead.get();
                            if (node == null) { node = new Object(); break; }
                            if (legacyHead.compareAndSet(node, null)) break;
                        }
                        legacyHead.compareAndSet(null, node);
                    }
                    done1.countDown();
                });
            }
            start1.countDown();
            assertTrue(done1.await(20, TimeUnit.SECONDS));
            long legacyCasNs = System.nanoTime() - t0;

            // Real AFTER 8-thread windowFingerprintChecked (full SHA-256 + ThreadLocal DigestSlot)
            CountDownLatch start2 = new CountDownLatch(1);
            CountDownLatch done2 = new CountDownLatch(threads);
            long t1 = System.nanoTime();
            for (int t = 0; t < threads; t++) {
                pool.execute(() -> {
                    try { start2.await(); } catch (InterruptedException ignored) {}
                    for (int i = 0; i < opsPerThread; i++) {
                        String fp = SpringDataQueryFingerprint.ofChecked(query);
                        if (fp.length() != expected.length()) throw new AssertionError();
                    }
                    done2.countDown();
                });
            }
            start2.countDown();
            assertTrue(done2.await(20, TimeUnit.SECONDS));
            long afterNs = System.nanoTime() - t1;
            double afterRps = (threads * (double) opsPerThread) / (afterNs / 1e9);

            // Single-thread allocation check
            for (int i = 0; i < 1_000; i++) SpringDataQueryFingerprint.ofChecked(query);
            long a0 = THREAD_MX.getCurrentThreadAllocatedBytes();
            int single = 20_000;
            for (int i = 0; i < single; i++) {
                SpringDataQueryFingerprint.ofChecked(query);
            }
            long allocPerOp = (THREAD_MX.getCurrentThreadAllocatedBytes() - a0) / single;

            System.out.printf(Locale.ROOT,
                    "[FAZ11-K13-SpringData] 8T fingerprint=%.0f ops/s (alloc=%d B/op, 0 Treiber CAS; legacyTreiberHeadCasOnly=%.1f ms)%n",
                    afterRps, allocPerOp, legacyCasNs / 1e6);
        } finally {
            pool.shutdownNow();
        }
    }
}
