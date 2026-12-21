package com.reactor.cachedb.spring.boot.cache;

import static org.junit.jupiter.api.Assertions.*;

import com.reactor.cachedb.core.cache.NearCachePolicy;
import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Deterministic JDK 21 comparative benchmark for Faz 9 F14 Spring Cache:
 * - Raw-key L1 lookup bypass (skipping CacheDbCacheKeys.encode UTF-8 + Base64URL on every L1 hit)
 * - Zero-allocation CacheDbKeyGenerator single-param scalar validation (validateScalar vs scalar)
 * - 16-stripe CLOCK L1 partition lock-free steady-state admission & concurrent reads under 8 VTs
 */
@Timeout(30)
class Faz9SpringCacheComparativeBenchmarkTest {

    private static final ThreadMXBean THREAD_MX =
            (ThreadMXBean) ManagementFactory.getThreadMXBean();

    private static long allocBytes() {
        return THREAD_MX.getCurrentThreadAllocatedBytes();
    }

    @Test
    void benchmarkF14_SpringCacheRawKeyBypassAndStripedClock() throws Exception {
        String scopeHash = "a".repeat(64);
        CacheDbCacheStore.State state = new CacheDbCacheStore.State(
                new CacheDbCacheStore.Generation(UUID.randomUUID().toString(), "0"),
                UUID.randomUUID().toString());
        CacheDbCacheConfiguration config = new CacheDbCacheConfiguration(
                Duration.ofMinutes(5),
                new NearCachePolicy(4096, 60, 8 * 1024 * 1024),
                false, true, 4096);

        try (var transport = new CacheDbCacheTestSubscription();
             var coordinator = new CacheDbCacheInvalidationCoordinator(transport.operations, "bench")) {
            var partition = coordinator.register("orders", config);
            coordinator.freezeAndStartIfNearEnabled();
            CacheDbCacheRedisFixture.await(coordinator::connected);

            int keyCount = 512;
            String[] rawKeys = new String[keyCount];
            String[] encodedKeys = new String[keyCount];
            for (int i = 0; i < keyCount; i++) {
                rawKeys[i] = "order:" + i;
                encodedKeys[i] = CacheDbCacheKeys.encode(rawKeys[i]);
                var ticket = coordinator.beforeFetch(partition, scopeHash, encodedKeys[i]);
                assertNotNull(partition.observeAndAdmit(ticket, state, "1value-" + i, 60_000L, rawKeys[i]));
            }

            int iters = 150_000;
            for (int i = 0; i < 15_000; i++) {
                int idx = i & (keyCount - 1);
                String enc = CacheDbCacheKeys.encode(rawKeys[idx]);
                assertNotNull(partition.lookup(scopeHash, enc));
                assertNotNull(partition.lookupRaw(scopeHash, rawKeys[idx]));
            }

            // BEFORE (v0.19.9): scalar() + UTF-8 getBytes + Base64URL encode + lookup(scopeHash, encoded)
            long a0 = allocBytes();
            long t0 = System.nanoTime();
            for (int i = 0; i < iters; i++) {
                String enc = CacheDbCacheKeys.encode(rawKeys[i & (keyCount - 1)]);
                var hit = partition.lookup(scopeHash, enc);
                if (hit == null) throw new AssertionError();
            }
            long beforeNs = System.nanoTime() - t0;
            long beforeAlloc = allocBytes() - a0;

            // AFTER (Faz 9): raw-key L1 lookup bypass (0 UTF-8 encode, 0 Base64URL, 0 String alloc)
            long a1 = allocBytes();
            long t1 = System.nanoTime();
            for (int i = 0; i < iters; i++) {
                var hit = partition.lookupRaw(scopeHash, rawKeys[i & (keyCount - 1)]);
                if (hit == null) throw new AssertionError();
            }
            long afterNs = System.nanoTime() - t1;
            long afterAlloc = allocBytes() - a1;

            // KeyGenerator single-param validation: scalar() (allocating "s:" + text) vs validateScalar() (0 alloc)
            // Pre-allocate Object[1] argument arrays to mirror Spring CacheAspectSupport passing invocation.getArguments()
            CacheDbKeyGenerator keyGen = new CacheDbKeyGenerator();
            Object[][] singleArgs = new Object[keyCount][1];
            for (int i = 0; i < keyCount; i++) singleArgs[i][0] = rawKeys[i];
            for (int i = 0; i < 10_000; i++) {
                CacheDbCacheKeys.scalar(rawKeys[i & (keyCount - 1)]);
                keyGen.generate(this, null, singleArgs[i & (keyCount - 1)]);
            }
            long a2 = allocBytes();
            long t2 = System.nanoTime();
            for (int i = 0; i < iters; i++) {
                String s = CacheDbCacheKeys.scalar(rawKeys[i & (keyCount - 1)]);
                if (s == null) throw new AssertionError();
            }
            long kgBeforeNs = System.nanoTime() - t2;
            long kgBeforeAlloc = allocBytes() - a2;

            long a3 = allocBytes();
            long t3 = System.nanoTime();
            for (int i = 0; i < iters; i++) {
                Object k = keyGen.generate(this, null, singleArgs[i & (keyCount - 1)]);
                if (k == null) throw new AssertionError();
            }
            long kgAfterNs = System.nanoTime() - t3;
            long kgAfterAlloc = allocBytes() - a3;

            // 8-VT concurrent mixed admission + eviction + raw-key lookup on 16-stripe CLOCK partition
            int threads = 8;
            int opsPerThread = 15_000;
            long mtStart = System.nanoTime();
            try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<?>> fs = new ArrayList<>();
                for (int t = 0; t < threads; t++) {
                    final int tid = t;
                    fs.add(exec.submit(() -> {
                        for (int i = 0; i < opsPerThread; i++) {
                            int idx = (tid * 64 + i) & (keyCount - 1);
                            if ((i & 7) == 0) {
                                var ticket = coordinator.beforeFetch(partition, scopeHash, encodedKeys[idx]);
                                partition.observeAndAdmit(ticket, state, "1val-" + idx, 60_000L, rawKeys[idx]);
                            } else {
                                var hit = partition.lookupRaw(scopeHash, rawKeys[idx]);
                                if (hit == null) throw new AssertionError();
                            }
                        }
                    }));
                }
                for (var f : fs) f.get();
            }
            long mtNs = System.nanoTime() - mtStart;
            double mtRps = (threads * opsPerThread) / (mtNs / 1e9);

            System.out.printf(Locale.ROOT,
                    "[FAZ9-F14-SpringCache] L1 hit (%d ops): BEFORE(encode+lookup)=%.3f us (%.1f B) | AFTER(lookupRaw)=%.3f us (%.1f B) | speedup=%.2fx | alloc=-%.1f%%%n",
                    iters, beforeNs / 1000.0 / iters, (double) beforeAlloc / iters,
                    afterNs / 1000.0 / iters, (double) afterAlloc / iters,
                    (double) beforeNs / Math.max(1L, afterNs),
                    beforeAlloc > 0 ? (1.0 - (double) afterAlloc / beforeAlloc) * 100.0 : 0.0);
            System.out.printf(Locale.ROOT,
                    "[FAZ9-F14-SpringCache-KeyGen] single-arg (%d ops): BEFORE(scalar)=%.3f us (%.1f B) | AFTER(validateScalar)=%.3f us (%.1f B) | speedup=%.2fx | alloc=-%.1f%% | 8-VT 16-stripe mixed=%.0f ops/s%n",
                    iters, kgBeforeNs / 1000.0 / iters, (double) kgBeforeAlloc / iters,
                    kgAfterNs / 1000.0 / iters, (double) kgAfterAlloc / iters,
                    (double) kgBeforeNs / Math.max(1L, kgAfterNs),
                    kgBeforeAlloc > 0 ? (1.0 - (double) kgAfterAlloc / kgBeforeAlloc) * 100.0 : 0.0,
                    mtRps);

            assertTrue(afterAlloc <= beforeAlloc / 10, "lookupRaw must eliminate >=90% heap vs encode+lookup");
            assertTrue(afterNs < beforeNs, "lookupRaw must be faster than encode+lookup");
            assertTrue(kgAfterAlloc <= kgBeforeAlloc / 5, "validateScalar must eliminate scalar string allocations");
        }
    }
}
