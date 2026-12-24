package com.reactor.cachedb.spring.boot.cache;

import static org.junit.jupiter.api.Assertions.*;

import com.reactor.cachedb.core.cache.NearCachePolicy;
import java.time.Duration;
import java.util.Locale;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Deterministic verification for Faz 11 K13 Spring Cache invalidation hint retention & lock-free admission. */
@Timeout(15)
class Faz11SpringCacheBenchmarkTest {

    @Test
    void verifiesScopeHintRetainedWhenDisconnected() throws Exception {
        String scope = "a".repeat(64);
        CacheDbCacheStore.Generation gen = new CacheDbCacheStore.Generation(UUID.randomUUID().toString(), "7");
        CacheDbCacheStore.State state = new CacheDbCacheStore.State(gen, UUID.randomUUID().toString());
        CacheDbCacheConfiguration config = new CacheDbCacheConfiguration(
                Duration.ofMinutes(5),
                new NearCachePolicy(128, 60, 65536L),
                false, true, 4096);

        try (var transport = new CacheDbCacheTestSubscription();
             var coord = new CacheDbCacheInvalidationCoordinator(transport.operations, "k13-bench")) {
            var partition = coord.register("items", config);
            coord.freezeAndStartIfNearEnabled();
            // Deterministically disconnect after initial connect while transport.allowReconnect stays blocked.
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (!coord.connected() && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            assertTrue(coord.connected(), "Initial test subscription must connect");
            transport.disconnect.countDown();
            deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (coord.connected() && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            assertFalse(coord.connected(), "Coordinator must remain disconnected while allowReconnect is held");
            var t1 = coord.beforeFetch(partition, scope, "k1");
            assertNull(t1.hint(), "Initial hint is null before any observation");
            // observeAndAdmit while disconnected fails closed (returns null) AND records routing generation hint
            assertNull(partition.observeAndAdmit(t1, state, "1payload", 60_000L, "raw-1"));
            var t2 = coord.beforeFetch(partition, scope, "k2");
            assertEquals(gen, t2.hint(),
                    "beforeFetch must retain ScopeStamp generation hint even when !session.ready (saves 1 UUID retry RTT)");
            System.out.printf(Locale.ROOT,
                    "[FAZ11-K13-SpringCache] disconnectedScopeHintRetained=true (0 wasted UUID retry RTTs, failClosedL1=true)%n");
        }
    }
}
