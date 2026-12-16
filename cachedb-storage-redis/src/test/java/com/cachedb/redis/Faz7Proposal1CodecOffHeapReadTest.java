package com.reactor.cachedb.redis;

import com.reactor.cachedb.core.cache.CachePolicy;
import com.reactor.cachedb.core.cache.OffHeapNearCacheConfig;
import com.reactor.cachedb.core.codec.BinaryPayloadCodec;
import com.reactor.cachedb.core.codec.PayloadCompressionCodec;
import com.reactor.cachedb.core.codec.PayloadEntityCodec;
import com.reactor.cachedb.core.config.ReadShapeGuardrailConfig;
import com.reactor.cachedb.core.model.EntityCodec;
import com.reactor.cachedb.core.model.EntityMetadata;
import com.reactor.cachedb.core.model.RelationDefinition;
import org.junit.jupiter.api.Test;
import redis.clients.jedis.UnifiedJedis;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies Faz 7 Proposal 1 (Öneri C):
 * - Seeded Virtual-Thread codec pools (VT_BYTE_POOL / VT_CHAR_POOL)
 * - Zero-copy OffHeapNearCacheSlab.lookupDecoded
 * - Zero-copy PayloadEntityCodec.fromWireBytes(byte[], int, int) + BigDecimal long fast path
 * - ClusterHashTagKeyStrategy.sameSlotPerNamespace + cached namespacePart
 * - RedisPageCacheManager.recordEntityAccessBatch debouncing via RecentTouchFilter
 * - RedisHotSetManager direct ZADD when lruEvictionEnabled is false
 */
class Faz7Proposal1CodecOffHeapReadTest {

    @Test
    void virtualThreadBinaryCodecPoolsSeedAndReuseBuffers() throws Exception {
        int threads = 8;
        int iterations = 100;
        CountDownLatch latch = new CountDownLatch(threads);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        byte[] customPrefix = new byte[]{'P', ':'};
        for (int t = 0; t < threads; t++) {
            int tid = t;
            Thread.startVirtualThread(() -> {
                try {
                    for (int i = 0; i < iterations; i++) {
                        BinaryPayloadCodec.Writer w = BinaryPayloadCodec.writer(3, 64);
                        w.writeLong(0, tid * 1000L + i);
                        w.writeString(1, "tenant-alpha-" + i);
                        w.writeBigDecimal(2, BigDecimal.valueOf(123456789012345L));
                        byte[] wire = w.toByteArray();

                        BinaryPayloadCodec.Reader r = BinaryPayloadCodec.reader(wire, 3);
                        assertEquals(tid * 1000L + i, r.readPrimitiveLong(0));
                        assertEquals("tenant-alpha-" + i, r.readString(1));
                        assertEquals(BigDecimal.valueOf(123456789012345L), r.readBigDecimal(2));
                        r.finish();

                        BinaryPayloadCodec.StringWriter sw = BinaryPayloadCodec.stringWriter(3, 64);
                        sw.writeLong(0, tid * 1000L + i);
                        sw.writeString(1, "ascii-fast-" + i);
                        sw.writeBigDecimal(2, BigDecimal.valueOf(-987654321L));
                        String encoded = sw.toString();
                        assertTrue(BinaryPayloadCodec.isBinaryString(encoded));

                        BinaryPayloadCodec.StringReader sr = BinaryPayloadCodec.stringReader(encoded, 3);
                        assertEquals(tid * 1000L + i, sr.readPrimitiveLong(0));
                        assertEquals("ascii-fast-" + i, sr.readString(1));
                        assertEquals(BigDecimal.valueOf(-987654321L), sr.readBigDecimal(2));
                        sr.finish();

                        // Exercise non-ASCII UTF-8 prefix slow path
                        BinaryPayloadCodec.StringWriter sw2 = BinaryPayloadCodec.stringWriter(1, 32);
                        sw2.writeString(0, "türkçe-öğüşç-" + i);
                        byte[] prefixed = sw2.toUtf8BytesWithPrefix(customPrefix);
                        String s2 = new String(prefixed, StandardCharsets.UTF_8);
                        assertTrue(s2.startsWith("P:~B2:"));
                        BinaryPayloadCodec.StringReader sr2 = BinaryPayloadCodec.stringReader(s2.substring(2), 1);
                        assertEquals("türkçe-öğüşç-" + i, sr2.readString(0));
                        sr2.finish();
                    }
                } catch (Throwable ex) {
                    failure.compareAndSet(null, ex);
                } finally {
                    latch.countDown();
                }
            });
        }
        assertTrue(latch.await(15, TimeUnit.SECONDS));
        assertNull(failure.get());
    }

    @Test
    void offHeapLookupDecodedServesDirectSliceWithoutCopyAcrossPlatformAndVirtualThreads() throws Exception {
        OffHeapNearCacheConfig cfg = OffHeapNearCacheConfig.builder()
                .enabled(true)
                .maxBytes(256 * 1024L)
                .maxEntries(256)
                .ttlSeconds(60)
                .softTtlSeconds(30)
                .build();
        try (OffHeapNearCacheSlab slab = new OffHeapNearCacheSlab(cfg)) {
            BinaryPayloadCodec.Writer w = BinaryPayloadCodec.writer(2, 64);
            w.writeLong(0, 42L);
            w.writeString(1, "hello-offheap");
            byte[] wire = w.toByteArray();
            assertTrue(slab.put("k-42", wire, 60_000L, 7L));

            long now = System.nanoTime();
            // Platform thread decode
            String decodedPlatform = slab.lookupDecoded("k-42", 7L, now, (buf, off, len, ver, softExp) -> {
                assertEquals(7L, ver);
                assertFalse(softExp);
                assertEquals(wire.length, len);
                BinaryPayloadCodec.Reader r = BinaryPayloadCodec.reader(buf, off, len, 2);
                assertEquals(42L, r.readPrimitiveLong(0));
                String s = r.readString(1);
                r.finish();
                return s;
            });
            assertEquals("hello-offheap", decodedPlatform);

            // Virtual thread decode with soft-TTL elapsed
            AtomicReference<String> vtOut = new AtomicReference<>();
            CountDownLatch done = new CountDownLatch(1);
            Thread.startVirtualThread(() -> {
                try {
                    vtOut.set(slab.lookupDecoded("k-42", 7L, now + TimeUnit.SECONDS.toNanos(35),
                            (buf, off, len, ver, softExp) -> {
                                assertTrue(softExp);
                                BinaryPayloadCodec.Reader r = BinaryPayloadCodec.reader(buf, off, len, 2);
                                assertEquals(42L, r.readPrimitiveLong(0));
                                String s = r.readString(1);
                                r.finish();
                                return s;
                            }));
                } finally {
                    done.countDown();
                }
            });
            assertTrue(done.await(5, TimeUnit.SECONDS));
            assertEquals("hello-offheap", vtOut.get());
        }
    }

    @Test
    void payloadEntityCodecSliceDecodeHandlesUncompressedAndCompressedFrames() {
        record Item(long id, String note) {}
        EntityMetadata<Item, Long> meta = new EntityMetadata<>() {
            @Override public String entityName() { return "Item"; }
            @Override public String tableName() { return "items"; }
            @Override public String redisNamespace() { return "items"; }
            @Override public String idColumn() { return "id"; }
            @Override public String versionColumn() { return null; }
            @Override public Class<Item> entityType() { return Item.class; }
            @Override public Function<Item, Long> idAccessor() { return Item::id; }
            @Override public List<String> columns() { return List.of("id", "note"); }
            @Override public Map<String, String> columnTypes() { return Map.of("id", "long", "note", "java.lang.String"); }
            @Override public Set<String> indexedColumns() { return Set.of(); }
            @Override public List<RelationDefinition> relations() { return List.of(); }
        };
        EntityCodec<Item> delegate = new EntityCodec<>() {
            @Override public boolean binaryWireCodec() { return true; }
            @Override public byte[] toWireBytes(Item e) {
                var w = BinaryPayloadCodec.writer(2, 64);
                w.writeLong(0, e.id());
                w.writeString(1, e.note());
                return w.toByteArray();
            }
            @Override public Item fromWireBytes(byte[] wire, int offset, int length) {
                var r = BinaryPayloadCodec.reader(wire, offset, length, 2);
                Item item = new Item(r.readPrimitiveLong(0), r.readString(1));
                r.finish();
                return item;
            }
            @Override public String toRedisValue(Item e) { return e.id() + ":" + e.note(); }
            @Override public Item fromRedisValue(String s) {
                int i = s.indexOf(':');
                return new Item(Long.parseLong(s.substring(0, i)), s.substring(i + 1));
            }
            @Override public Map<String, Object> toColumns(Item e) { return Map.of("id", e.id(), "note", e.note()); }
            @Override public Item fromColumns(Map<String, Object> c) { return new Item((Long) c.get("id"), (String) c.get("note")); }
        };
        EntityCodec<Item> wrapped = PayloadEntityCodec.wrap(delegate, meta, 16);

        // Large payload -> compressed binary frame inside a larger scratch buffer with non-zero offset
        Item large = new Item(99L, "repeating-text-for-gzip-".repeat(20));
        byte[] compressedWire = wrapped.toWireBytes(large);
        assertTrue(PayloadCompressionCodec.isBinaryCompressed(compressedWire, 0, compressedWire.length));
        byte[] padded = new byte[compressedWire.length + 17];
        System.arraycopy(compressedWire, 0, padded, 9, compressedWire.length);
        assertEquals(large, wrapped.fromWireBytes(padded, 9, compressedWire.length));

        // Small payload -> uncompressed binary frame inside padded scratch buffer
        Item small = new Item(7L, "hi");
        byte[] plainWire = wrapped.toWireBytes(small);
        assertFalse(PayloadCompressionCodec.isBinaryCompressed(plainWire, 0, plainWire.length));
        byte[] paddedSmall = new byte[plainWire.length + 11];
        System.arraycopy(plainWire, 0, paddedSmall, 5, plainWire.length);
        assertEquals(small, wrapped.fromWireBytes(paddedSmall, 5, plainWire.length));
    }

    @Test
    void clusterHashTagKeyStrategyReportsSameSlotAndCachesNamespacePart() {
        ClusterHashTagKeyStrategy strategy = new ClusterHashTagKeyStrategy("app");
        assertTrue(strategy.sameSlotPerNamespace());
        assertFalse(new RedisKeyStrategy("app").sameSlotPerNamespace());

        String k1 = strategy.entityKey("orders", 101L);
        String k2 = strategy.tombstoneKey("orders", 101L);
        assertEquals("app:{orders}:entity:101", k1);
        assertEquals("app:{orders}:tombstone:101", k2);
        assertEquals(
                redis.clients.jedis.util.JedisClusterCRC16.getSlot(k1),
                redis.clients.jedis.util.JedisClusterCRC16.getSlot(k2));
    }

    @Test
    void pageCacheManagerBatchAccessDebouncesAndUsesDirectZaddWhenLruDisabled() {
        AtomicInteger zaddBatchCalls = new AtomicInteger();
        AtomicInteger evalCalls = new AtomicInteger();
        UnifiedJedis fakeCommands = new UnifiedJedis() {
            @Override public long zadd(String key, Map<String, Double> scoreMembers) {
                zaddBatchCalls.incrementAndGet();
                return scoreMembers.size();
            }
            @Override public long zadd(String key, double score, String member) {
                zaddBatchCalls.incrementAndGet();
                return 1L;
            }
        };
        RedisClientOperations stubJedis = new RedisClientOperations() {
            @Override public UnifiedJedis commands() { return fakeCommands; }
            @Override public boolean supportsDirectHotSetZadd() { return true; }
            @Override public Object eval(String script, List<String> keys, List<String> args) {
                evalCalls.incrementAndGet();
                return List.of();
            }
            @Override public void close() {}
        };
        RedisKeyStrategy keys = new RedisKeyStrategy("t");
        RedisHotSetManager hotSet = new RedisHotSetManager(stubJedis, keys);
        EntityMetadata<String, Long> md = new EntityMetadata<>() {
            @Override public String entityName() { return "S"; }
            @Override public String tableName() { return "s"; }
            @Override public String redisNamespace() { return "s"; }
            @Override public String idColumn() { return "id"; }
            @Override public String versionColumn() { return null; }
            @Override public Class<String> entityType() { return String.class; }
            @Override public Function<String, Long> idAccessor() { return s -> 1L; }
            @Override public List<String> columns() { return List.of("id"); }
            @Override public Map<String, String> columnTypes() { return Map.of("id", "long"); }
            @Override public Set<String> indexedColumns() { return Set.of(); }
            @Override public List<RelationDefinition> relations() { return List.of(); }
        };
        EntityCodec<String> codec = new EntityCodec<>() {
            @Override public String toRedisValue(String e) { return e; }
            @Override public String fromRedisValue(String s) { return s; }
            @Override public Map<String, Object> toColumns(String e) { return Map.of("id", 1L); }
            @Override public String fromColumns(Map<String, Object> c) { return "x"; }
        };
        CachePolicy policy = CachePolicy.builder()
                .hotEntityLimit(10_000)
                .lruEvictionEnabled(false)
                .accessDebounceMillis(5_000)
                .build();
        RedisPageCacheManager<String, Long> mgr = new RedisPageCacheManager<>(
                stubJedis, md, codec, policy, keys, hotSet, null, null,
                ReadShapeGuardrailConfig.defaults(), null);

        // First call sends direct ZADD (0 Lua EVAL calls)
        mgr.recordEntityAccessBatch(List.of(1L, 2L, 3L));
        assertEquals(1, zaddBatchCalls.get());
        assertEquals(0, evalCalls.get());

        // Immediate repeat for same hot IDs is debounced to 0 Redis calls
        mgr.recordEntityAccessBatch(List.of(1L, 2L, 3L));
        assertEquals(1, zaddBatchCalls.get());

        // New ID passes filter and sends only the delta
        mgr.recordEntityAccessBatch(List.of(1L, 4L));
        assertEquals(2, zaddBatchCalls.get());
        assertEquals(0, evalCalls.get());
    }
}
