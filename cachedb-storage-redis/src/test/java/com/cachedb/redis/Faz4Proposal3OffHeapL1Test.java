package com.reactor.cachedb.redis;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.reactor.cachedb.core.cache.NearCachePolicy;
import com.reactor.cachedb.core.cache.OffHeapNearCacheConfig;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

final class Faz4Proposal3OffHeapL1Test {

    @Test
    void roundTripVersionGuardTtlAndBackwardShiftDeletionPreserveIntegrity() {
        OffHeapNearCacheConfig cfg = OffHeapNearCacheConfig.builder()
                .enabled(true)
                .maxEntries(20_000)
                .maxBytes(16L * 1024 * 1024)
                .ttlSeconds(30)
                .softTtlSeconds(10)
                .build();

        try (OffHeapNearCacheSlab slab = new OffHeapNearCacheSlab(cfg)) {
            int count = 12_000;
            for (int i = 0; i < count; i++) {
                String id = (i % 97 == 0) ? ("türkçe-öğı-" + i) : ("ord-" + i);
                byte[] payload = ("raw-binary-payload-for-order-" + i).getBytes(StandardCharsets.UTF_8);
                assertTrue(slab.put(id, payload, 30_000L, i + 1L));
            }
            assertEquals(count, slab.liveEntries());

            long now = System.nanoTime();
            for (int i = 0; i < count; i++) {
                String id = (i % 97 == 0) ? ("türkçe-öğı-" + i) : ("ord-" + i);
                byte[] expected = ("raw-binary-payload-for-order-" + i).getBytes(StandardCharsets.UTF_8);
                OffHeapNearCacheSlab.LookupResult hit = slab.lookup(id, i + 1L, now);
                assertNotNull(hit, "Missing key " + id);
                assertArrayEquals(expected, hit.payload());
                assertEquals(i + 1L, hit.version());
                // Causal version guard: minVersion higher than stored version must return null
                assertNull(slab.lookup(id, i + 2L, now));
            }

            // Monotonic version guard: older version must NOT overwrite newer version
            byte[] older = "stale-v1".getBytes(StandardCharsets.UTF_8);
            assertFalse(slab.put("ord-5", older, 30_000L, 2L));
            assertArrayEquals("raw-binary-payload-for-order-5".getBytes(StandardCharsets.UTF_8),
                    slab.lookup("ord-5", 0L, now).payload());

            // Invalidate every other key (heavy backward-shift deletion) and verify surviving keys
            for (int i = 0; i < count; i += 2) {
                String id = (i % 97 == 0) ? ("türkçe-öğı-" + i) : ("ord-" + i);
                slab.invalidate(id);
            }
            assertEquals(count / 2, slab.liveEntries());
            for (int i = 0; i < count; i++) {
                String id = (i % 97 == 0) ? ("türkçe-öğı-" + i) : ("ord-" + i);
                OffHeapNearCacheSlab.LookupResult hit = slab.lookup(id, 0L, now);
                if (i % 2 == 0) {
                    assertNull(hit, "Invalidated key must not be returned: " + id);
                } else {
                    assertNotNull(hit, "Surviving key must remain reachable after backward-shift: " + id);
                    assertArrayEquals(("raw-binary-payload-for-order-" + i).getBytes(StandardCharsets.UTF_8),
                            hit.payload());
                }
            }

            // Expired TTL check
            long futureNanos = now + TimeUnit.SECONDS.toNanos(60);
            assertNull(slab.lookup("ord-1", 0L, futureNanos));
        }
    }

    @Test
    void ringWrapAroundEvictionNeverCorruptsNewestPayloads() {
        // Small 256 KiB slab (16 KiB per stripe) forced to wrap around multiple times
        OffHeapNearCacheConfig cfg = OffHeapNearCacheConfig.builder()
                .enabled(true)
                .maxEntries(10_000)
                .maxBytes(256L * 1024)
                .ttlSeconds(30)
                .build();

        try (OffHeapNearCacheSlab slab = new OffHeapNearCacheSlab(cfg)) {
            byte[] pad = new byte[512];
            for (int i = 0; i < 4_000; i++) {
                pad[0] = (byte) (i & 0xFF);
                pad[1] = (byte) ((i >>> 8) & 0xFF);
                pad[511] = (byte) ((i * 31) & 0xFF);
                assertTrue(slab.put("k-" + i, pad, 30_000L, i + 1L));
            }
            assertTrue(slab.evictions() > 3_000, "Expected ring wrap-around evictions, got " + slab.evictions());
            assertTrue(slab.liveBytes() <= slab.capacityBytes());

            // Most recent entries must be intact and uncorrupted
            long now = System.nanoTime();
            int intactRecent = 0;
            for (int i = 3_950; i < 4_000; i++) {
                OffHeapNearCacheSlab.LookupResult res = slab.lookup("k-" + i, 0L, now);
                if (res != null) {
                    assertEquals(512, res.payload().length);
                    assertEquals((byte) (i & 0xFF), res.payload()[0]);
                    assertEquals((byte) ((i >>> 8) & 0xFF), res.payload()[1]);
                    assertEquals((byte) ((i * 31) & 0xFF), res.payload()[511]);
                    intactRecent++;
                }
            }
            assertTrue(intactRecent >= 40, "Expected almost all most-recent entries intact, got " + intactRecent);
        }
    }

    @Test
    void concurrentVirtualThreadReadsWritesInvalidationsAndSafeClose() throws Exception {
        OffHeapNearCacheConfig cfg = OffHeapNearCacheConfig.builder()
                .enabled(true)
                .maxEntries(4_096)
                .maxBytes(4L * 1024 * 1024)
                .ttlSeconds(30)
                .build();

        OffHeapNearCacheSlab slab = new OffHeapNearCacheSlab(cfg);
        AtomicBoolean stop = new AtomicBoolean();
        AtomicInteger verifiedReads = new AtomicInteger();
        CountDownLatch started = new CountDownLatch(16);

        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < 16; t++) {
                final int tid = t;
                futures.add(exec.submit(() -> {
                    started.countDown();
                    int iter = 0;
                    while (!stop.get() && iter < 2_500) {
                        int keyNum = (tid * 131 + iter) & 511;
                        String id = "item-" + keyNum;
                        if ((iter & 3) == 0) {
                            String body = "payload-v1-" + keyNum;
                            slab.put(id, body.getBytes(StandardCharsets.UTF_8), 30_000L, iter + 1L);
                        } else if ((iter & 15) == 1) {
                            slab.invalidate(id);
                        } else {
                            OffHeapNearCacheSlab.LookupResult hit = slab.lookup(id, 0L, System.nanoTime());
                            if (hit != null) {
                                String expected = "payload-v1-" + keyNum;
                                assertEquals(expected, new String(hit.payload(), StandardCharsets.UTF_8));
                                verifiedReads.incrementAndGet();
                            }
                        }
                        iter++;
                    }
                }));
            }
            assertTrue(started.await(5, TimeUnit.SECONDS));
            Thread.sleep(25);
            // Close concurrently while readers/writers are still active — must never throw or corrupt!
            slab.close();
            stop.set(true);
            for (Future<?> f : futures) {
                f.get(10, TimeUnit.SECONDS);
            }
        }
        assertTrue(slab.isClosed());
        assertNull(slab.lookup("item-1", 0L, System.nanoTime()));
        assertTrue(verifiedReads.get() > 0);
    }

    @Test
    void nearCacheStoreInvalidationAndClearPropagateToAttachedOffHeapSlab() {
        NearCachePolicy heapPolicy = new NearCachePolicy(100, 30, 1024 * 1024);
        RedisNearCacheCoordinator.Store store = new RedisNearCacheCoordinator.Store(heapPolicy);
        OffHeapNearCacheConfig offCfg = OffHeapNearCacheConfig.builder()
                .enabled(true)
                .maxEntries(10_000)
                .maxBytes(4L * 1024 * 1024)
                .ttlSeconds(30)
                .build();
        store.attachOffHeap(offCfg);
        try {
            var stamp = store.capture("42");
            byte[] raw = new byte[] {(byte) 0xCB, 0x02, 0x01, 0x01, 0x0A};
            assertTrue(store.putOffHeap("42", raw, 30_000L, stamp, 7L));
            assertNotNull(store.offHeapSlab().lookup("42", 7L, System.nanoTime()));

            // Single-key invalidation (same hook RESP3 tracking calls)
            store.invalidate("42");
            assertNull(store.offHeapSlab().lookup("42", 0L, System.nanoTime()));

            // Re-insert and verify clear() (same hook FLUSHALL / reconnect calls)
            var stamp2 = store.capture("99");
            assertTrue(store.putOffHeap("99", raw, 30_000L, stamp2, 8L));
            assertEquals(1, store.offHeapSlab().liveEntries());
            store.clear();
            assertEquals(0, store.offHeapSlab().liveEntries());
        } finally {
            store.closeOffHeap();
        }
    }
}
