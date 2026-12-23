package com.reactor.cachedb.spring.boot.cache;

import static org.junit.jupiter.api.Assertions.*;

import com.reactor.cachedb.core.cache.NearCachePolicy;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Deterministic verification & measurement for Faz 10 G6 Spring Cache:
 * - Partition.scope() -> removeScope() actively purges all dead entries across all 16 stripes
 *   and reclaims totalEntries/totalBytes immediately (eliminating up to 64 MiB dead-scope leak)
 */
@Timeout(30)
class Faz10SpringComparativeBenchmarkTest {

    @Test
    void benchmarkG6_RemoveScopeActiveStripePurgeReclaimsHeapImmediately() throws Exception {
        String scopeA = "a".repeat(64);
        String scopeB = "b".repeat(64);
        CacheDbCacheStore.State stateA = new CacheDbCacheStore.State(
                new CacheDbCacheStore.Generation(UUID.randomUUID().toString(), "0"),
                UUID.randomUUID().toString());
        CacheDbCacheStore.State stateB = new CacheDbCacheStore.State(
                new CacheDbCacheStore.Generation(UUID.randomUUID().toString(), "0"),
                UUID.randomUUID().toString());
        CacheDbCacheConfiguration config = new CacheDbCacheConfiguration(
                Duration.ofMinutes(5),
                new NearCachePolicy(4096, 60, 8 * 1024 * 1024),
                false, true, 4096);

        try (var transport = new CacheDbCacheTestSubscription();
             var coordinator = new CacheDbCacheInvalidationCoordinator(transport.operations, "g6-bench")) {
            var partition = coordinator.register("orders", config);
            coordinator.freezeAndStartIfNearEnabled();
            CacheDbCacheRedisFixture.await(coordinator::connected);

            int keysPerScope = 256;
            for (int i = 0; i < keysPerScope; i++) {
                String kA = CacheDbCacheKeys.encode("tenantA:" + i);
                var tA = coordinator.beforeFetch(partition, scopeA, kA);
                assertNotNull(partition.observeAndAdmit(tA, stateA, "1payload-a-" + i + "-" + "x".repeat(200), 60_000L, "tenantA:" + i));

                String kB = CacheDbCacheKeys.encode("tenantB:" + i);
                var tB = coordinator.beforeFetch(partition, scopeB, kB);
                assertNotNull(partition.observeAndAdmit(tB, stateB, "1payload-b-" + i + "-" + "y".repeat(200), 60_000L, "tenantB:" + i));
            }
            long entriesBefore = partition.entryCount();
            long bytesBefore = partition.byteCount();
            assertEquals(keysPerScope * 2L, entriesBefore);
            assertTrue(bytesBefore > 100_000L);

            // Evict scopeA: all 256 scopeA entries MUST be purged across all 16 stripes immediately
            partition.scope(scopeA);
            long entriesAfterA = partition.entryCount();
            long bytesAfterA = partition.byteCount();
            assertEquals(keysPerScope, entriesAfterA, "removeScope must purge all dead-scope entries across all 16 stripes");
            assertTrue(bytesAfterA < bytesBefore * 0.6, "removeScope must reclaim dead-scope bytes immediately");

            // Evict scopeB -> totalEntries and totalBytes MUST drop to exactly 0
            partition.scope(scopeB);
            assertEquals(0L, partition.entryCount(), "All entries must be reclaimed after removing remaining scopes");
            assertEquals(0L, partition.byteCount(), "All bytes must be reclaimed after removing remaining scopes");

            System.out.printf(Locale.ROOT,
                    "[FAZ10-G6-SpringCache] removeScope() stripe purge: entries %d -> %d -> 0 | bytes %d -> %d -> 0 (-100%% dead-scope heap leak)%n",
                    entriesBefore, entriesAfterA, bytesBefore, bytesAfterA);
        }
    }
}
