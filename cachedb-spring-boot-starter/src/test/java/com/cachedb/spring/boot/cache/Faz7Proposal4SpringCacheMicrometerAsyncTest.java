package com.reactor.cachedb.spring.boot.cache;

import com.reactor.cachedb.core.async.CacheAsyncContext;
import com.reactor.cachedb.core.async.CacheAsyncExecutor;
import com.reactor.cachedb.core.observe.CacheObservationRecorder;
import com.reactor.cachedb.core.observe.CacheOperation;
import com.reactor.cachedb.core.observe.Outcome;
import com.reactor.cachedb.core.observe.Tier;
import com.reactor.cachedb.core.repository.WindowCursor;
import com.reactor.cachedb.core.tenant.CacheTenantContext;
import com.reactor.cachedb.core.trace.TraceContexts;
import com.reactor.cachedb.spring.boot.observe.CacheObservationTagPolicy;
import com.reactor.cachedb.spring.boot.observe.MicrometerCacheObservationRecorder;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies Faz 7 Proposal 4 (Öneri D):
 * - Zero-Jackson RFC-8259 CacheDbJsonCacheValueCodec with zero-substring wire offset decoding
 * - Lock-free VarHandle MicrometerCacheObservationRecorder under heavy VT concurrency
 * - Clean-VT CacheAsyncExecutor fast path when all 5 contexts are empty
 * - WindowCursor uncached fingerprint & decodeWithFingerprint (zero cache thrashing)
 */
class Faz7Proposal4SpringCacheMicrometerAsyncTest {

    @Test
    void zeroJacksonJsonCodecRoundTripsAllScalarsEscapesAndRejectsMalformed() throws Exception {
        CacheDbJsonCacheValueCodec codec = new CacheDbJsonCacheValueCodec(65_536);

        Object[] samples = {
                "hello \"world\" \\ \n\t\r\b\f \u0001 Türkçe ğüşiöç 🚀",
                'Z',
                Boolean.TRUE,
                Boolean.FALSE,
                (byte) -42,
                (short) 32000,
                123456789,
                987654321012345L,
                3.25f,
                2.718281828459045d,
                UUID.randomUUID(),
                new BigInteger("1234567890123456789012345678901234567890"),
                new BigDecimal("99999999999999.123456789")
        };

        for (Object sample : samples) {
            String json = codec.encodeValue(sample);
            assertEquals(sample, codec.decodeValue(json), "Direct decode mismatch for " + sample.getClass());
            // Zero-substring offset decoding for Spring Cache "1" + json wire frames
            String wire = "1" + json;
            assertEquals(sample, codec.decodeValue(wire, 1), "Offset decode mismatch for " + sample.getClass());
        }

        // Strict RFC-8259 rejections
        assertThrows(IOException.class, () -> codec.decodeValue("[\"string\",\"ok\"] trailing"));
        assertThrows(IOException.class, () -> codec.decodeValue("[\"string\",\"bad\ncontrol\"]"));
        assertThrows(IOException.class, () -> codec.decodeValue("[\"string\",\"\\x\"]"));
        assertThrows(IOException.class, () -> codec.decodeValue("[\"unknown\",\"1\"]"));
        assertThrows(IOException.class, () -> codec.decodeValue("[\"boolean\",\"yes\"]"));
        assertThrows(IOException.class, () -> codec.encodeValue(Double.NaN));
    }

    @Test
    void lockFreeMicrometerRecorderHandlesConcurrentVirtualThreadsWithoutLocks() throws Exception {
        AtomicInteger startedCount = new AtomicInteger();
        AtomicInteger stoppedCount = new AtomicInteger();
        AtomicInteger errorCount = new AtomicInteger();

        ObservationRegistry registry = ObservationRegistry.create();
        registry.observationConfig().observationHandler(new ObservationHandler<Observation.Context>() {
            @Override public boolean supportsContext(Observation.Context context) { return true; }
            @Override public void onStart(Observation.Context context) { startedCount.incrementAndGet(); }
            @Override public void onStop(Observation.Context context) { stoppedCount.incrementAndGet(); }
            @Override public void onError(Observation.Context context) { errorCount.incrementAndGet(); }
        });

        MicrometerCacheObservationRecorder recorder = new MicrometerCacheObservationRecorder(
                registry, new CacheObservationTagPolicy(Set.of("Order"), Set.of("hot")));

        int tasks = 200;
        CountDownLatch done = new CountDownLatch(tasks);
        try (ExecutorService vts = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < tasks; i++) {
                final int idx = i;
                vts.submit(() -> {
                    try (CacheObservationRecorder.Scope scope = recorder.start(CacheOperation.FIND_BY_ID)) {
                        scope.entity("Order");
                        scope.route("hot");
                        scope.databaseSystem("redis");
                        try (CacheObservationRecorder.Binding ignored = scope.makeCurrent()) {
                            scope.tier(Tier.L1);
                            scope.tier(Tier.REDIS);
                            if ((idx & 7) == 0) {
                                scope.error(new RuntimeException("boom"));
                            } else {
                                scope.outcome(Outcome.HIT);
                            }
                        }
                    } finally {
                        done.countDown();
                    }
                });
            }
            assertTrue(done.await(10, TimeUnit.SECONDS));
        }

        assertEquals(tasks, startedCount.get());
        assertEquals(tasks, stoppedCount.get());
        assertEquals(tasks / 8, errorCount.get());
        assertEquals(0L, recorder.instrumentationFailures());
    }

    @Test
    void cleanVirtualThreadFastPathExecutesAndRespectsAmbientTenantWhenPresent() throws Exception {
        assertTrue(CacheAsyncContext.isAllEmpty(TraceContexts.threadLocal()));
        try (CacheAsyncExecutor executor = new CacheAsyncExecutor()) {
            // Empty context -> clean VT fast path (0 wrappers)
            CompletableFuture<String> clean = executor.submit(() -> {
                assertNull(CacheTenantContext.currentTenantOrNull());
                return "ok";
            });
            assertEquals("ok", clean.get(5, TimeUnit.SECONDS));

            // Non-empty tenant context -> propagates properly
            try (var ignored = CacheTenantContext.withTenant("acme")) {
                assertFalse(CacheAsyncContext.isAllEmpty(TraceContexts.threadLocal()));
                CompletableFuture<String> scoped = executor.submit(CacheTenantContext::currentTenantOrNull);
                assertEquals("acme", scoped.get(5, TimeUnit.SECONDS));
            }
        }
    }

    @Test
    void windowCursorUncachedFingerprintMatchesCachedAndDecodesWithoutRehashing() {
        String contract = "spring-data-window|orders|tenant:acme|id:ASC|param=42";
        String fpCached = WindowCursor.contractFingerprint(contract);
        String fpUncached = WindowCursor.contractFingerprintUncached(contract);
        assertEquals(fpCached, fpUncached);

        String token = WindowCursor.encodeWithFingerprint(Map.of("id", 99L), fpUncached);
        Map<String, Object> decoded = WindowCursor.decodeWithFingerprint(token, fpUncached);
        assertEquals(99L, decoded.get("id"));
    }
}
