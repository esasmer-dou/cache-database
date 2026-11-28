package com.reactor.cachedb.redis;

import static org.junit.jupiter.api.Assertions.*;

import com.reactor.cachedb.core.cache.NearCachePolicy;
import java.util.*;
import org.junit.jupiter.api.Test;

class Faz3RedisOptimizationsTest {

    record ImmutableProduct(long id, String sku, String name) {}

    @Test
    void nearCachePutDecodedEliminatesDuplicatePayloadAndEnforcesIntrusiveLruEviction() {
        // maxEntries = 1 -> single segment with capacity 1, then capacity 4 in 1-segment-friendly policy.
        NearCachePolicy policy = new NearCachePolicy(1, 60, 16_384L, 30);
        RedisNearCacheCoordinator.Store store = new RedisNearCacheCoordinator.Store(policy);

        var stamp1 = store.capture("item-1");
        store.putDecoded("item-1", new ImmutableProduct(1, "SKU-1", "Product 1"), 128, 60_000L, stamp1, 1L);

        long now = System.nanoTime();
        var hit1 = store.lookup("item-1", 1L, now);
        assertNotNull(hit1);
        assertNull(hit1.payload());
        assertEquals(new ImmutableProduct(1, "SKU-1", "Product 1"), hit1.decoded());
        assertEquals(128, hit1.payloadUtf8Bytes());
        assertFalse(hit1.softExpired(now));

        // Put a 2nd entry into capacity=1 store: intrusive LRU evicts item-1 cleanly.
        var stamp2 = store.capture("item-2");
        store.putDecoded("item-2", new ImmutableProduct(2, "SKU-2", "Product 2"), 128, 60_000L, stamp2, 2L);
        assertNull(store.lookup("item-1", 0L, System.nanoTime()));
        assertNotNull(store.lookup("item-2", 2L, System.nanoTime()));

        // Invalidation clears entry cleanly.
        store.invalidate("item-2");
        assertNull(store.lookup("item-2", 0L, System.nanoTime()));
    }

    @Test
    void nearCachePutDecodedFitsMoreEntriesInTightByteBudgetThanPayloadCopy() {
        // 16 segments * ~8 KB = 128 KB total budget; each bigPayload is 400 chars:
        // put(payload + decoded) charges 384 + 2*idLen + 3*400 = ~1594 B
        // putDecoded(decoded only) charges 256 + 2*idLen + 2*400 = ~1066 B
        NearCachePolicy tight = new NearCachePolicy(512, 60, 64_000L, 0);
        RedisNearCacheCoordinator.Store decodedStore = new RedisNearCacheCoordinator.Store(tight);
        RedisNearCacheCoordinator.Store payloadStore = new RedisNearCacheCoordinator.Store(tight);
        String bigPayload = "x".repeat(400);

        int count = 120;
        for (int i = 0; i < count; i++) {
            String id = "row-" + i;
            ImmutableProduct entity = new ImmutableProduct(i, "S" + i, "N" + i);
            var s1 = decodedStore.capture(id);
            decodedStore.putDecoded(id, entity, 400, 60_000L, s1, 1L);
            var s2 = payloadStore.capture(id);
            payloadStore.put(id, bigPayload, entity, 60_000L, s2, 1L);
        }
        int decodedLive = 0;
        int payloadLive = 0;
        long now = System.nanoTime();
        for (int i = 0; i < count; i++) {
            String id = "row-" + i;
            if (decodedStore.lookup(id, 0L, now) != null) decodedLive++;
            if (payloadStore.lookup(id, 0L, now) != null) payloadLive++;
        }
        int finalDecodedLive = decodedLive;
        int finalPayloadLive = payloadLive;
        assertTrue(finalDecodedLive > finalPayloadLive,
                () -> "Expected putDecoded (" + finalDecodedLive + ") > put (" + finalPayloadLive + ")");
    }

    @Test
    void scoreSupportReturnsNullForNonScoreColumns() {
        Map<String, String> types = Map.of(
                "name", "java.lang.String",
                "uid", "java.util.UUID",
                "active", "boolean",
                "amount", "java.math.BigDecimal");
        assertNull(RedisScoreSupport.toScore(types, "name", "alice"));
        assertNull(RedisScoreSupport.toScore(types, "uid", UUID.randomUUID()));
        assertNull(RedisScoreSupport.toScore(types, "active", true));
        assertNotNull(RedisScoreSupport.toScore(types, "amount", new java.math.BigDecimal("12.34")));
    }
}
