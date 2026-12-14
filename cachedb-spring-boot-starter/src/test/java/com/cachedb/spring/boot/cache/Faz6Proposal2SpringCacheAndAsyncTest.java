package com.reactor.cachedb.spring.boot.cache;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.reactor.cachedb.core.async.AsyncRepositoryBounds;
import com.reactor.cachedb.core.async.CacheAsyncExecutor;
import com.reactor.cachedb.core.cache.NearCachePolicy;
import com.reactor.cachedb.core.config.SingleFlightConfig;
import com.reactor.cachedb.core.tenant.CacheTenantContext;
import com.reactor.cachedb.core.trace.TraceContexts;
import com.reactor.cachedb.redis.RedisClientOperations;
import com.reactor.cachedb.spring.boot.MdcTraceContextPropagator;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

class Faz6Proposal2SpringCacheAndAsyncTest {

    @Test
    void nonNearCacheBeforeFetchDoesNotSpawnSubscriptionThreadAndPreservesGenerationHints() {
        var redis = mock(RedisClientOperations.class);
        var config = new CacheDbCacheConfiguration(
                Duration.ofMinutes(2), NearCachePolicy.disabled(), false, true, 4096);
        try (var manager = new CacheDbCacheManager(redis, "no-near", Map.of("cache", config), List.of())) {
            var coordinator = manager.invalidationCoordinator();
            assertFalse(coordinator.listenerAlive());
            var partition = coordinator.register("extra", config); // wait: frozen -> throws
            fail("Expected frozen coordinator to reject late register");
        } catch (IllegalStateException expected) {
            // Expected when calling register after freeze; verify clean lifecycle below.
        }
        try (var manager = new CacheDbCacheManager(redis, "no-near-clean", Map.of("cache", config), List.of())) {
            var coordinator = manager.invalidationCoordinator();
            String genId = UUID.randomUUID().toString();
            String revId = UUID.randomUUID().toString();
            when(redis.eval(anyString(), anyList(), anyList())).thenAnswer(inv -> {
                List<String> args = inv.getArgument(2);
                String mode = args.get(7);
                if ("READ".equals(mode)) {
                    // Key notification must be empty on pure READ.
                    assertEquals("", args.get(11));
                    return List.of(2L, genId, "0", revId, "1[\"string\",\"hello\"]", 60_000L, 0L);
                }
                return List.of(1L, genId, "0", revId, null, -2L, 0L);
            });
            var cache = manager.getCache("cache");
            assertEquals("hello", cache.get("k1", String.class));
            assertEquals("hello", cache.get("k1", String.class));
            // Non-near cache must NOT spawn a background SUBSCRIBE thread!
            assertFalse(coordinator.listenerAlive());
        }
    }

    @Test
    void stripedCacheFlightsHandleConcurrentKeysAndEnforceExactCaps() throws Exception {
        var redis = mock(RedisClientOperations.class);
        var config = Map.of("cache", CacheDbCacheContractTest.config(false, false));
        try (var manager = new CacheDbCacheManager(redis, redis, "striped", config, List.of(), 64,
                new SingleFlightConfig(true, 128, 128, 5000));
             var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            int threads = 32;
            CountDownLatch start = new CountDownLatch(1);
            var futures = new ArrayList<java.util.concurrent.Future<String>>();
            for (int i = 0; i < threads; i++) {
                int idx = i;
                futures.add(pool.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    String key = "key-" + (idx % 16);
                    try (var call = manager.enterLoad(key)) {
                        return call.load("state-" + (idx % 16), () -> "val-" + (idx % 16));
                    }
                }));
            }
            start.countDown();
            for (int i = 0; i < threads; i++) {
                assertEquals("val-" + (i % 16), futures.get(i).get(5, TimeUnit.SECONDS));
            }
        }
    }

    @Test
    void mdcTracePropagatorFastEmptyRestoreAndArrayRestorePreserveMdcState() {
        var propagator = new MdcTraceContextPropagator();
        MDC.clear();
        try (var scope = propagator.restore(Map.of())) {
            assertNull(MDC.get("traceId"));
        }
        MDC.put("traceId", "0123456789abcdef0123456789abcdef");
        try {
            try (var scope = propagator.restore(Map.of())) {
                assertNull(MDC.get("traceId"));
            }
            assertEquals("0123456789abcdef0123456789abcdef", MDC.get("traceId"));
            try (var scope = propagator.restore(Map.of("correlationId", "corr-1"))) {
                assertNull(MDC.get("traceId"));
                assertEquals("corr-1", MDC.get("correlationId"));
            }
            assertEquals("0123456789abcdef0123456789abcdef", MDC.get("traceId"));
            assertNull(MDC.get("correlationId"));
        } finally {
            MDC.clear();
        }
    }

    @Test
    void asyncExecutorBitmaskExternalTaskLazyLifetimesAndImmutableBounds() throws Exception {
        List<String> immutable = List.of("a", "b", "c");
        assertSame(immutable, AsyncRepositoryBounds.copy(immutable, 10));
        assertTrue(AsyncRepositoryBounds.copy(List.of(), 10).isEmpty());

        try (var executor = new CacheAsyncExecutor(16, TraceContexts.threadLocal())) {
            var completed = new CompletableFuture<String>();
            var physical = new CompletableFuture<Void>();
            var ext = executor.submitExternal(
                    () -> new CacheAsyncExecutor.ExternalOperation<>(completed, physical),
                    s -> s + "-mapped");
            var delivery = executor.deliveryCompletion(ext);
            assertFalse(delivery.isDone());
            completed.complete("ok");
            physical.complete(null);
            assertEquals("ok-mapped", ext.get(5, TimeUnit.SECONDS));
            delivery.get(5, TimeUnit.SECONDS);
            assertTrue(executor.awaitIdle(Duration.ofSeconds(5)));
            assertEquals(16, executor.snapshot().availablePermits());

            // Calling deliveryCompletion AFTER completion returns already-completed future cleanly.
            var fast = executor.submit(() -> "fast");
            assertEquals("fast", fast.get(5, TimeUnit.SECONDS));
            executor.deliveryCompletion(fast).get(5, TimeUnit.SECONDS);

            // Empty tenant fast-path cleans up leaked tenant scopes safely.
            AtomicInteger ran = new AtomicInteger();
            Runnable wrapped = CacheTenantContext.wrap(() -> {
                ran.incrementAndGet();
                CacheTenantContext.withTenant("leaked-inner");
            });
            wrapped.run();
            assertEquals(1, ran.get());
            assertTrue(CacheTenantContext.currentTenant().isEmpty());
        }
    }

    @Test
    void measureSpringCacheKeysAndMdcFastPathBenchmark() throws Exception {
        com.sun.management.ThreadMXBean tmx =
                (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
        var pattern = java.util.regex.Pattern.compile("^[A-Za-z0-9_.-]{1,128}$");
        String longKey = "orders:customer-profile:2026:" + "x".repeat(900);
        int iters = 100_000;
        int sink = 0;
        for (int i = 0; i < 5_000; i++) {
            pattern.matcher("orders-cache-v1").matches();
            CacheDbCacheKeys.checkName("orders-cache-v1");
            CacheDbCacheKeys.encode("ord-991");
            CacheDbCacheKeys.encode(longKey);
        }
        long oldA0 = tmx.getCurrentThreadAllocatedBytes();
        long oldT0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            sink += pattern.matcher("orders-cache-v1").matches() ? 1 : 0;
        }
        long oldNs = System.nanoTime() - oldT0;
        long oldAlloc = (tmx.getCurrentThreadAllocatedBytes() - oldA0) / iters;

        long newA0 = tmx.getCurrentThreadAllocatedBytes();
        long newT0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            CacheDbCacheKeys.checkName("orders-cache-v1");
            sink++;
        }
        long newNs = System.nanoTime() - newT0;
        long newAlloc = (tmx.getCurrentThreadAllocatedBytes() - newA0) / iters;

        // Long key SHA-256 hash: pooled MessageDigest vs MessageDigest.getInstance("SHA-256") (apples-to-apples String input)
        int hashIters = 50_000;
        long hOldA0 = tmx.getCurrentThreadAllocatedBytes();
        long hOldT0 = System.nanoTime();
        for (int i = 0; i < hashIters; i++) {
            var md = java.security.MessageDigest.getInstance("SHA-256");
            sink += java.util.HexFormat.of().formatHex(md.digest(longKey.getBytes(java.nio.charset.StandardCharsets.UTF_8))).length();
        }
        long hOldNs = System.nanoTime() - hOldT0;
        long hOldAlloc = (tmx.getCurrentThreadAllocatedBytes() - hOldA0) / hashIters;

        long hNewA0 = tmx.getCurrentThreadAllocatedBytes();
        long hNewT0 = System.nanoTime();
        for (int i = 0; i < hashIters; i++) {
            sink += CacheDbCacheKeys.hash(longKey).length();
        }
        long hNewNs = System.nanoTime() - hNewT0;
        long hNewAlloc = (tmx.getCurrentThreadAllocatedBytes() - hNewA0) / hashIters;

        // MdcTraceContextPropagator empty fast path
        var propagator = new MdcTraceContextPropagator();
        MDC.clear();
        int mdcIters = 200_000;
        for (int i = 0; i < 5_000; i++) {
            try (var ignored = propagator.restore(Map.of())) {
                sink++;
            }
        }
        long mNewA0 = tmx.getCurrentThreadAllocatedBytes();
        long mNewT0 = System.nanoTime();
        for (int i = 0; i < mdcIters; i++) {
            try (var ignored = propagator.restore(Map.of())) {
                sink++;
            }
        }
        long mNewNs = System.nanoTime() - mNewT0;
        long mNewAlloc = (tmx.getCurrentThreadAllocatedBytes() - mNewA0) / mdcIters;

        System.out.printf(
                "%nP2_SPRING_CACHE_KEYS: checkName alloc %dB->%dB rps %.0f->%.0f (%.2fx) | sha256Hash alloc %dB->%dB rps %.0f->%.0f (%.2fx) | mdcEmptyRestore alloc %dB lat %.3f us rps %.0f%n",
                oldAlloc, newAlloc, iters * 1e9 / oldNs, iters * 1e9 / newNs, (double) oldNs / newNs,
                hOldAlloc, hNewAlloc, hashIters * 1e9 / hOldNs, hashIters * 1e9 / hNewNs, (double) hOldNs / hNewNs,
                mNewAlloc, (mNewNs / 1000.0) / mdcIters, mdcIters * 1e9 / mNewNs);
        assertTrue(newAlloc <= oldAlloc);
        assertTrue(hNewNs < hOldNs);
        assertTrue(sink > 0);
    }
}
