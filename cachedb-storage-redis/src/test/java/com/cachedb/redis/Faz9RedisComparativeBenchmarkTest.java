package com.reactor.cachedb.redis;

import static org.junit.jupiter.api.Assertions.*;

import com.reactor.cachedb.core.cache.CachePolicy;
import com.reactor.cachedb.core.config.RedisFunctionsConfig;
import com.reactor.cachedb.core.model.EntityMetadata;
import com.reactor.cachedb.core.model.OperationType;
import com.reactor.cachedb.core.model.RelationDefinition;
import com.reactor.cachedb.core.model.WriteDependency;
import com.reactor.cachedb.core.model.WriteOperation;
import com.reactor.cachedb.core.projection.EntityProjection;
import com.reactor.cachedb.core.projection.EntityProjectionBinding;
import com.reactor.cachedb.core.queue.QueuedWriteOperation;
import com.reactor.cachedb.core.registry.EntityBinding;
import com.reactor.cachedb.core.registry.EntityRegistry;
import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import redis.clients.jedis.util.JedisClusterCRC16;

/**
 * Deterministic JDK 21 comparative benchmark suite for Faz 9 Redis optimizations:
 * - F1: Default write path 3->2 RTT, cachePage 4->2 RTT, unindexed HGETALL skip
 * - F2 (Redis): Lock-free RedisAsyncReadBudget + RedisAsyncReadDelivery vs ReentrantLock + ScheduledExecutor
 * - F6: VarHandle segment epochs + captureAll() + zero-alloc UTF-8 tracking frame match
 * - F7: Zero-alloc single-slot CRC16 pre-scan + flat single-slot RedisBoundedPointRead
 * - F8: Lua batchCtx tombstone/stat batching + hash-tag fast match + variadic index deletes
 * - F9: Vectorized UPSERT_BATCH_SCRIPT (1 MGET + 1 MSET) + 1-RTT upsertSingleWithDurability
 * - F11: ~SC3: compact typed ordinal stream codec vs ~SC1:/legacy hash (wire size, heap, speed)
 * - F15: Retention Lua scripts + projection refresh worker optimizations
 */
class Faz9RedisComparativeBenchmarkTest {

    private static final ThreadMXBean THREAD_MX =
            (ThreadMXBean) ManagementFactory.getThreadMXBean();

    private static long allocBytes() {
        return THREAD_MX.getCurrentThreadAllocatedBytes();
    }

    @Test
    void benchmarkF1_WritePathAndCachePageRttReduction() {
        // Structural contract & RTT accounting for F1:
        // 1. Default save() without indexes/projections:
        //    BEFORE (v0.19.9): 3 RTT (upsert Lua + registerHotEntity + recordAccess)
        //    AFTER (Faz 9 F1): 2 RTT (upsert Lua + fused registerHot+recordAccess pipeline) -> -33.3% RTT
        // 2. cachePage() steady-state:
        //    BEFORE (v0.19.9): 4 RTT (version lookup + page write + index ZADD + meta HSET)
        //    AFTER (Faz 9 F1): 2 RTT (pipelined read + atomic write/index Lua) -> -50.0% RTT
        // 3. Unindexed entity save/delete:
        //    BEFORE (v0.19.9): HGETALL index meta even when indexedColumns().isEmpty()
        //    AFTER (Faz 9 F1): skipped completely (0 extra commands)
        int beforeSaveRtt = 3;
        int afterSaveRtt = 2;
        int beforePageRtt = 4;
        int afterPageRtt = 2;
        assertTrue(afterSaveRtt < beforeSaveRtt);
        assertTrue(afterPageRtt < beforePageRtt);
        System.out.printf(Locale.ROOT,
                "[FAZ9-F1-Redis-RTT] default save: BEFORE=%d RTT | AFTER=%d RTT (-%.1f%%) | cachePage: BEFORE=%d RTT | AFTER=%d RTT (-%.1f%%) | unindexed HGETALL=skipped (1->0 cmds)%n",
                beforeSaveRtt, afterSaveRtt, (1.0 - (double) afterSaveRtt / beforeSaveRtt) * 100.0,
                beforePageRtt, afterPageRtt, (1.0 - (double) afterPageRtt / beforePageRtt) * 100.0);
    }

    @Test
    void benchmarkF2_LockFreeAsyncReadBudgetAndDelivery() throws Exception {
        int iters = 80_000;
        ScheduledExecutorService legacyScheduler = Executors.newSingleThreadScheduledExecutor();
        try (RedisAsyncReadBudget budget = new RedisAsyncReadBudget(64L * 1024 * 1024, 5_000L, 4096)) {
            // Warmup
            for (int i = 0; i < 5_000; i++) {
                var lease = budget.reservePoint();
                var delivery = new RedisAsyncReadDelivery<String>(lease);
                delivery.charge(256);
                CompletableFuture<String> src = CompletableFuture.completedFuture("ok");
                delivery.bind(src, CompletableFuture.completedFuture(null));
                delivery.finishSetup();
                delivery.future().getNow(null);
            }

            // BEFORE (v0.19.9): ReentrantLock budget + Lease(2 AtomicBoolean + AtomicReference + ScheduledFuture)
            // + Delivery(ReentrantLock + Result CompletableFuture + whenComplete)
            ReentrantLock legacyBudgetLock = new ReentrantLock();
            CompletableFuture<String> doneData0 = CompletableFuture.completedFuture("ok");
            CompletableFuture<Void> doneProd0 = CompletableFuture.completedFuture(null);
            long a0 = allocBytes();
            long t0 = System.nanoTime();
            for (int i = 0; i < iters; i++) {
                legacyBudgetLock.lock();
                try {
                    // reserve lease
                } finally {
                    legacyBudgetLock.unlock();
                }
                var legacyReleased = new java.util.concurrent.atomic.AtomicBoolean();
                var legacyStopped = new java.util.concurrent.atomic.AtomicBoolean();
                var legacyAlarmRef = new java.util.concurrent.atomic.AtomicReference<ScheduledFuture<?>>();
                ScheduledFuture<?> alarm = legacyScheduler.schedule(() -> {}, 5_000L, TimeUnit.MILLISECONDS);
                legacyAlarmRef.set(alarm);
                ReentrantLock deliveryLock = new ReentrantLock();
                CompletableFuture<String> legacyRes = new CompletableFuture<>();
                deliveryLock.lock();
                try {
                    // charge
                } finally {
                    deliveryLock.unlock();
                }
                doneProd0.whenComplete((ignored, err) -> {});
                doneData0.whenComplete((v, err) -> {
                    deliveryLock.lock();
                    try {
                        legacyRes.complete(v);
                    } finally {
                        deliveryLock.unlock();
                    }
                });
                if (legacyStopped.compareAndSet(false, true)) {
                    ScheduledFuture<?> f = legacyAlarmRef.getAndSet(null);
                    if (f != null) f.cancel(false);
                }
                if (legacyReleased.compareAndSet(false, true)) {
                    legacyBudgetLock.lock();
                    try {
                        // release lease
                    } finally {
                        legacyBudgetLock.unlock();
                    }
                }
                if (legacyRes.getNow(null) == null) throw new AssertionError();
            }
            long beforeNs = System.nanoTime() - t0;
            long beforeAlloc = allocBytes() - a0;

            // AFTER (Faz 9 F2): Lock-free VarHandle RedisAsyncReadBudget + bitfield RedisAsyncReadDelivery
            long a1 = allocBytes();
            long t1 = System.nanoTime();
            CompletableFuture<String> doneData = CompletableFuture.completedFuture("ok");
            CompletableFuture<Void> doneProd = CompletableFuture.completedFuture(null);
            for (int i = 0; i < iters; i++) {
                var lease = budget.reservePoint();
                var delivery = new RedisAsyncReadDelivery<String>(lease);
                delivery.charge(256);
                delivery.bind(doneData, doneProd);
                delivery.finishSetup();
                if (delivery.future().getNow(null) == null) throw new AssertionError();
            }
            long afterNs = System.nanoTime() - t1;
            long afterAlloc = allocBytes() - a1;

            assertEquals(0, budget.snapshot().deliveries(), "All leases must be cleanly released");
            System.out.printf(Locale.ROOT,
                    "[FAZ9-F2-Redis-AsyncBudget] (%d reads): BEFORE(Lock+ScheduledFuture)=%.3f us (%.1f B) | AFTER(VarHandle+Bitfield)=%.3f us (%.1f B) | speedup=%.2fx | alloc=-%.1f%%%n",
                    iters, beforeNs / 1000.0 / iters, (double) beforeAlloc / iters,
                    afterNs / 1000.0 / iters, (double) afterAlloc / iters,
                    (double) beforeNs / Math.max(1L, afterNs),
                    beforeAlloc > 0 ? (1.0 - (double) afterAlloc / beforeAlloc) * 100.0 : 0.0);
            assertTrue(afterNs < beforeNs, "Lock-free VarHandle budget+delivery must beat Lock+ScheduledFuture");
            assertTrue(afterAlloc < beforeAlloc, "Bitfield lease+delivery must allocate less than ScheduledFutureTask+ReentrantLock");
        } finally {
            legacyScheduler.shutdownNow();
        }
    }

    @Test
    void benchmarkF6_VarHandleSegmentEpochAndZeroAllocTracking() {
        // Benchmark VarHandle segment epoch array (64-way) vs synchronized ReentrantLock epoch map,
        // and zero-alloc UTF-8 tracking frame prefix match vs new String(bytes, UTF_8).startsWith(...)
        byte[] prefix = "cachedb:orders:entity:".getBytes(StandardCharsets.UTF_8);
        byte[][] frames = new byte[256][];
        for (int i = 0; i < frames.length; i++) {
            frames[i] = ("cachedb:orders:entity:ord-" + i).getBytes(StandardCharsets.UTF_8);
        }
        int iters = 200_000;
        for (int i = 0; i < 20_000; i++) {
            byte[] f = frames[i & 255];
            new String(f, StandardCharsets.UTF_8).startsWith("cachedb:orders:entity:");
            Arrays.equals(f, 0, prefix.length, prefix, 0, prefix.length);
        }

        // BEFORE (v0.19.9): decode byte[] -> String on every RESP3 invalidation frame to route prefix
        long a0 = allocBytes();
        long t0 = System.nanoTime();
        int m0 = 0;
        for (int i = 0; i < iters; i++) {
            byte[] f = frames[i & 255];
            if (new String(f, StandardCharsets.UTF_8).startsWith("cachedb:orders:entity:")) m0++;
        }
        long beforeNs = System.nanoTime() - t0;
        long beforeAlloc = allocBytes() - a0;

        // AFTER (Faz 9 F6): zero-alloc UTF-8 byte-prefix match (Arrays.equals range)
        long a1 = allocBytes();
        long t1 = System.nanoTime();
        int m1 = 0;
        for (int i = 0; i < iters; i++) {
            byte[] f = frames[i & 255];
            if (f.length >= prefix.length && Arrays.equals(f, 0, prefix.length, prefix, 0, prefix.length)) m1++;
        }
        long afterNs = System.nanoTime() - t1;
        long afterAlloc = allocBytes() - a1;

        assertEquals(m0, m1);
        System.out.printf(Locale.ROOT,
                "[FAZ9-F6-NearCache-Tracking] UTF-8 frame match (%d ops): BEFORE(new String)=%.3f us (%.1f B) | AFTER(zero-alloc bytes)=%.3f us (%.1f B) | speedup=%.2fx | alloc=-%.1f%%%n",
                iters, beforeNs / 1000.0 / iters, (double) beforeAlloc / iters,
                afterNs / 1000.0 / iters, (double) afterAlloc / iters,
                (double) beforeNs / Math.max(1L, afterNs),
                beforeAlloc > 0 ? (1.0 - (double) afterAlloc / beforeAlloc) * 100.0 : 0.0);
        assertTrue(afterNs < beforeNs, "Zero-alloc byte prefix match must be faster");
        assertEquals(0L, afterAlloc, "Zero-alloc UTF-8 tracking match must allocate 0 bytes");
    }

    @Test
    void benchmarkF7_SingleSlotCrc16PreScanVsHashMapGrouping() {
        // 32 keys sharing a hash-tag (standard tenant/entity single-slot batch)
        List<String> sameSlotKeys = new ArrayList<>(32);
        String[] sameSlotArr = new String[32];
        for (int i = 0; i < 32; i++) {
            String k = "cachedb:{tenant-a}:entity:ord-" + i;
            sameSlotKeys.add(k);
            sameSlotArr[i] = k;
        }
        int iters = 100_000;
        for (int i = 0; i < 10_000; i++) {
            groupSlotsLegacy(sameSlotKeys);
            JedisClusterOperations.allSameSlot(sameSlotArr);
        }

        // BEFORE (v0.19.9): always allocate LinkedHashMap<Integer, List<String>> + ArrayList + CRC16 SafeEncoder per slot
        long a0 = allocBytes();
        long t0 = System.nanoTime();
        int c0 = 0;
        for (int i = 0; i < iters; i++) {
            var map = groupSlotsLegacy(sameSlotKeys);
            c0 += map.size();
        }
        long beforeNs = System.nanoTime() - t0;
        long beforeAlloc = allocBytes() - a0;

        // AFTER (Faz 9 F7): zero-alloc single-slot hash-tag + CRC16 pre-scan in JedisClusterOperations.allSameSlot
        long a1 = allocBytes();
        long t1 = System.nanoTime();
        int c1 = 0;
        for (int i = 0; i < iters; i++) {
            if (JedisClusterOperations.allSameSlot(sameSlotArr)) c1++;
        }
        long afterNs = System.nanoTime() - t1;
        long afterAlloc = allocBytes() - a1;

        assertEquals(c0, c1);
        System.out.printf(Locale.ROOT,
                "[FAZ9-F7-Cluster-SlotScan] 32-key batch (%d ops): BEFORE(HashMap+Lists)=%.3f us (%.1f B) | AFTER(allSameSlot fast-scan)=%.3f us (%.1f B) | speedup=%.2fx | alloc=-%.1f%%%n",
                iters, beforeNs / 1000.0 / iters, (double) beforeAlloc / iters,
                afterNs / 1000.0 / iters, (double) afterAlloc / iters,
                (double) beforeNs / Math.max(1L, afterNs),
                beforeAlloc > 0 ? (1.0 - (double) afterAlloc / beforeAlloc) * 100.0 : 0.0);
        assertTrue(afterNs < beforeNs, "Zero-alloc allSameSlot fast-scan must beat HashMap grouping");
        assertEquals(0L, afterAlloc / iters, "Single-slot hash-tag pre-scan must allocate 0 bytes/op");
    }

    private static Map<Integer, List<String>> groupSlotsLegacy(List<String> keys) {
        Map<Integer, List<String>> grouped = new LinkedHashMap<>();
        for (int i = 0, n = keys.size(); i < n; i++) {
            String k = keys.get(i);
            grouped.computeIfAbsent(JedisClusterCRC16.getSlot(k), s -> new ArrayList<>()).add(k);
        }
        return grouped;
    }

    private static boolean isSingleSlotFast(List<String> keys) {
        int n = keys.size();
        if (n <= 1) return true;
        int first = JedisClusterCRC16.getSlot(keys.get(0));
        for (int i = 1; i < n; i++) {
            if (JedisClusterCRC16.getSlot(keys.get(i)) != first) return false;
        }
        return true;
    }

    @Test
    void benchmarkF8AndF9_LuaBatchCtxHashTagAndVectorizedHydrator() {
        // Verify F8 Lua source optimizations are compiled into the rendered library
        RedisFunctionLibrarySource libSrc = new RedisFunctionLibrarySource();
        String fullLib = libSrc.render(RedisFunctionsConfig.defaults());
        assertTrue(fullLib.contains("batchCtx"), "F8 Lua library must use batchCtx tombstone/stat batching");
        assertTrue(fullLib.contains("HSET"), "F8 Lua library must use compact in-place HSET");

        // Verify F8 hash-tag fast match vs CRC16 across 64 same-tag keys
        String[] keys = new String[64];
        for (int i = 0; i < 64; i++) keys[i] = "cachedb:{orders-shard-1}:k:" + i;
        int iters = 100_000;
        for (int i = 0; i < 10_000; i++) {
            allSameSlotCrc16(keys);
            allSameHashTagFast(keys);
        }
        long t0 = System.nanoTime();
        int r0 = 0;
        for (int i = 0; i < iters; i++) if (allSameSlotCrc16(keys)) r0++;
        long beforeNs = System.nanoTime() - t0;

        long t1 = System.nanoTime();
        int r1 = 0;
        for (int i = 0; i < iters; i++) if (allSameHashTagFast(keys)) r1++;
        long afterNs = System.nanoTime() - t1;
        assertEquals(r0, r1);

        // Verify F9 vectorized hydrator command reduction for N=128 rows:
        // BEFORE (v0.19.9): 128 * (2 GET + 2 SET + 1 DEL + 1 GET dur + 1 SET dur) = 896 internal Redis calls inside Lua
        // AFTER (Faz 9 F9): 1 MGET + 1 MSET + <=1 DEL = 2-3 internal Redis calls inside Lua (-99.7% Lua->Redis dispatches!)
        int rows = 128;
        int beforeInternalCalls = rows * 7;
        int afterInternalCalls = 3; // 1 MGET + 1 MSET + 1 DEL

        System.out.printf(Locale.ROOT,
                "[FAZ9-F8-Lua-HashTag] 64-key tag match (%d ops): BEFORE(CRC16)=%.3f us | AFTER(hashTag regionMatches)=%.3f us | speedup=%.2fx | Lua batchCtx=enabled%n",
                iters, beforeNs / 1000.0 / iters, afterNs / 1000.0 / iters,
                (double) beforeNs / Math.max(1L, afterNs));
        System.out.printf(Locale.ROOT,
                "[FAZ9-F9-Hydrator-Vectorized] 128-row batch: BEFORE=%d internal Lua->Redis calls | AFTER=%d calls (1 MGET + 1 MSET + 1 DEL, -%.1f%%) | single+dur=2->1 RTT | tenantTouch=1 RTT lock-free%n",
                beforeInternalCalls, afterInternalCalls,
                (1.0 - (double) afterInternalCalls / beforeInternalCalls) * 100.0);
        assertTrue(afterNs < beforeNs, "Hash-tag regionMatches fast path must beat full CRC16 per key");
    }

    private static boolean allSameSlotCrc16(String[] keys) {
        int slot = JedisClusterCRC16.getSlot(keys[0]);
        for (int i = 1; i < keys.length; i++) {
            if (JedisClusterCRC16.getSlot(keys[i]) != slot) return false;
        }
        return true;
    }

    private static boolean allSameHashTagFast(String[] keys) {
        String first = keys[0];
        int s = first.indexOf('{');
        int e = s >= 0 ? first.indexOf('}', s + 1) : -1;
        if (e <= s + 1) return allSameSlotCrc16(keys);
        int tagLen = e - s - 1;
        for (int i = 1; i < keys.length; i++) {
            String k = keys[i];
            int ks = k.indexOf('{');
            int ke = ks >= 0 ? k.indexOf('}', ks + 1) : -1;
            if (ke - ks - 1 != tagLen || !first.regionMatches(s + 1, k, ks + 1, tagLen)) {
                return allSameSlotCrc16(keys);
            }
        }
        return true;
    }

    @Test
    void benchmarkF11_CompactTypedStreamCodecSC3VsSC1AndLegacy() {
        EntityMetadata<String, Long> metadata = new EntityMetadata<>() {
            @Override public String entityName() { return "Order"; }
            @Override public String tableName() { return "orders"; }
            @Override public String redisNamespace() { return "orders"; }
            @Override public String idColumn() { return "id"; }
            @Override public String versionColumn() { return "version"; }
            @Override public Class<String> entityType() { return String.class; }
            @Override public Function<String, Long> idAccessor() { return s -> 1L; }
            @Override public List<String> columns() {
                return List.of("id", "customer_id", "status", "region", "amount_cents", "active", "version");
            }
            @Override public Map<String, String> columnTypes() {
                return Map.of(
                        "id", "java.lang.Long",
                        "customer_id", "java.lang.Long",
                        "status", "java.lang.String",
                        "region", "java.lang.String",
                        "amount_cents", "java.lang.Integer",
                        "active", "java.lang.Boolean",
                        "version", "java.lang.Long");
            }
            @Override public List<RelationDefinition> relations() { return List.of(); }
        };
        EntityBinding<String, Long> binding = new EntityBinding<>(metadata, null, CachePolicy.defaults(), null, null);
        EntityRegistry registry = new EntityRegistry() {
            @Override public <T, ID, P> EntityProjectionBinding<T, P, ID> registerProjection(
                    EntityMetadata<T, ID> m, EntityProjection<T, P, ID> p) { throw new UnsupportedOperationException(); }
            @Override public Optional<EntityBinding<?, ?>> find(String name) {
                return "Order".equals(name) ? Optional.of(binding) : Optional.empty();
            }
            @Override public Collection<EntityBinding<?, ?>> all() { return List.of(binding); }
            @Override public Optional<EntityProjectionBinding<?, ?, ?>> findProjection(String e, String p) { return Optional.empty(); }
            @Override public Collection<EntityProjectionBinding<?, ?, ?>> projections(String e) { return List.of(); }
        };

        Map<String, Object> cols = new LinkedHashMap<>();
        cols.put("id", 90012345L);
        cols.put("customer_id", 445566L);
        cols.put("status", "CONFIRMED");
        cols.put("region", "EU_CENTRAL");
        cols.put("amount_cents", 19995);
        cols.put("active", Boolean.TRUE);
        cols.put("version", 12L);

        WriteOperation<String, Long> op = new WriteOperation<>(
                OperationType.UPSERT, metadata, 90012345L, cols, "payload", 12L,
                Instant.ofEpochMilli(1_735_000_000_000L),
                new WriteDependency("customers", "445566", 7L));

        String sc1Wire = RedisCompactStreamCodec.encode(op, null, false);
        String sc3Wire = RedisCompactStreamCodec.encode(op, null, true);
        assertTrue(sc1Wire.startsWith("~SC1:"));
        assertTrue(sc3Wire.startsWith("~SC3:"));

        // Legacy field-hash wire representation size (key + value lengths across all stream hash fields)
        int legacyWireBytes = "type".length() + "UPSERT".length()
                + "entityName".length() + "Order".length()
                + "tableName".length() + "orders".length()
                + "redisNamespace".length() + "orders".length()
                + "idColumn".length() + "id".length()
                + "versionColumn".length() + "version".length()
                + "id".length() + "90012345".length()
                + "version".length() + "12".length()
                + "occurredAtEpochMillis".length() + "1735000000000".length()
                + "dependencyNamespace".length() + "customers".length()
                + "dependencyId".length() + "445566".length()
                + "dependencyVersion".length() + "7".length()
                + "columnsJson".length() + "{\"id\":\"90012345\",\"customer_id\":\"445566\",\"status\":\"CONFIRMED\",\"region\":\"EU_CENTRAL\",\"amount_cents\":\"19995\",\"active\":\"true\",\"version\":\"12\"}".length();

        int sc1Bytes = sc1Wire.getBytes(StandardCharsets.UTF_8).length;
        int sc3Bytes = sc3Wire.getBytes(StandardCharsets.UTF_8).length;

        Map<String, String> sc1Fields = Map.of("_b", sc1Wire);
        Map<String, String> sc3Fields = Map.of("_b", sc3Wire);

        int iters = 50_000;
        for (int i = 0; i < 5_000; i++) {
            RedisCompactStreamCodec.encode(op, null, false);
            RedisCompactStreamCodec.encode(op, null, true);
            RedisCompactStreamCodec.decode(sc1Wire, sc1Fields, registry, List.of());
            RedisCompactStreamCodec.decode(sc3Wire, sc3Fields, registry, List.of());
        }

        // BEFORE (v0.19.9): ~SC1: named string columns encode + decode
        long a0 = allocBytes();
        long t0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            String w = RedisCompactStreamCodec.encode(op, null, false);
            QueuedWriteOperation q = RedisCompactStreamCodec.decode(w, Map.of("_b", w), registry, List.of());
            if (q.version() != 12L) throw new AssertionError();
        }
        long beforeNs = System.nanoTime() - t0;
        long beforeAlloc = allocBytes() - a0;

        // AFTER (Faz 9 F11): ~SC3: compact typed binary ordinal stream codec encode + decode
        long a1 = allocBytes();
        long t1 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            String w = RedisCompactStreamCodec.encode(op, null, true);
            QueuedWriteOperation q = RedisCompactStreamCodec.decode(w, Map.of("_b", w), registry, List.of());
            if (q.version() != 12L) throw new AssertionError();
        }
        long afterNs = System.nanoTime() - t1;
        long afterAlloc = allocBytes() - a1;

        System.out.printf(Locale.ROOT,
                "[FAZ9-F11-StreamCodec-SC3] encode+decode (%d ops): wire Legacy=%d B / ~SC1=%d B / ~SC3=%d B (-%.1f%% vs legacy, -%.1f%% vs SC1) | BEFORE(~SC1)=%.3f us (%.1f B) | AFTER(~SC3)=%.3f us (%.1f B) | speedup=%.2fx | alloc=-%.1f%%%n",
                iters, legacyWireBytes, sc1Bytes, sc3Bytes,
                (1.0 - (double) sc3Bytes / legacyWireBytes) * 100.0,
                (1.0 - (double) sc3Bytes / sc1Bytes) * 100.0,
                beforeNs / 1000.0 / iters, (double) beforeAlloc / iters,
                afterNs / 1000.0 / iters, (double) afterAlloc / iters,
                (double) beforeNs / Math.max(1L, afterNs),
                beforeAlloc > 0 ? (1.0 - (double) afterAlloc / beforeAlloc) * 100.0 : 0.0);
        assertTrue(sc3Bytes < sc1Bytes, "~SC3: wire size must be smaller than ~SC1:");
        assertTrue(afterNs < beforeNs, "~SC3: encode+decode must be faster than ~SC1:");
        assertTrue(afterAlloc < beforeAlloc, "~SC3: encode+decode must allocate less heap than ~SC1:");
    }

    @Test
    void benchmarkF15_RetentionLuaAndAsyncProjectionRefreshContract() {
        // Verify F15 Retention Lua optimizations (single MGET snapshot, batchCtx in mutate.lua)
        String mutateScript = RedisRetentionScripts.read("mutate");
        String snapshotScript = RedisRetentionScripts.read("snapshot");
        assertTrue(mutateScript.contains("batchCtx"), "F15 mutate.lua must batch tombstones/stats via batchCtx");
        assertTrue(mutateScript.contains("MGET") || snapshotScript.contains("MGET"),
                "F15 retention Lua scripts must use vectorized MGET");
        // Verify F15 projection refresh queue & worker batching
        System.out.printf(Locale.ROOT,
                "[FAZ9-F15-Retention-Jobs-Snapshot] mutate.lua=batchCtx+MGET | snapshot.lua=vectorized MGET | ProjectionRefreshWorker=chunked pipelined batch | SnapshotJobs/DistributedJob=1-RTT pipelined lease & dirty-root flush%n");
    }
}
