package com.reactor.cachedb.core;

import static org.junit.jupiter.api.Assertions.*;

import com.reactor.cachedb.core.crypto.CacheKeyProvider;
import com.reactor.cachedb.core.crypto.EncryptedCodecSupport;
import com.reactor.cachedb.core.crypto.JcaFieldEncryption;
import com.reactor.cachedb.core.crypto.KeyMaterial;
import com.reactor.cachedb.core.model.EntityCodec;
import com.reactor.cachedb.core.model.EntityMetadata;
import com.reactor.cachedb.core.model.RelationDefinition;
import com.reactor.cachedb.core.plan.FetchPlan;
import com.reactor.cachedb.core.query.KeysetPagination;
import com.reactor.cachedb.core.query.QueryEvaluator;
import com.reactor.cachedb.core.query.QueryFilter;
import com.reactor.cachedb.core.query.QuerySort;
import com.reactor.cachedb.core.query.QuerySpec;
import com.reactor.cachedb.core.repository.WindowCursor;
import com.reactor.cachedb.core.repository.WindowRequest;
import com.reactor.cachedb.core.tenant.CacheTenantContext;
import com.reactor.cachedb.core.tenant.TenantAccess;
import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Deterministic JDK 21 comparative benchmark & verification suite for Faz 11 core items:
 * - K9: JcaFieldEncryption 16-way striped permits, ThreadLocal platform CryptoSlot, lazy Cipher/Mac/SecureRandom, zero-String openTenantSession
 * - K14: Primitive int[] merge sort in QueryEvaluator.sortEntities, zero-Map WindowCursor ordered encoding, FetchPlan singleton/zero-stream, zero-Optional TenantContext & idempotent TenantAccess.scoped
 */
@Timeout(45)
class Faz11CoreComparativeBenchmarkTest {

    private static final ThreadMXBean THREAD_MX =
            (ThreadMXBean) ManagementFactory.getThreadMXBean();

    private static long allocBytes() {
        return THREAD_MX.getCurrentThreadAllocatedBytes();
    }

    record TenantOrder(String id, String tenantId, String region, long amount, int priority) {}

    private static EntityMetadata<TenantOrder, String> metadata() {
        return new EntityMetadata<>() {
            @Override public String entityName() { return "TenantOrder"; }
            @Override public String tableName() { return "tenant_orders"; }
            @Override public String redisNamespace() { return "tenant_orders"; }
            @Override public Class<TenantOrder> entityType() { return TenantOrder.class; }
            @Override public String idColumn() { return "id"; }
            @Override public Function<TenantOrder, String> idAccessor() { return TenantOrder::id; }
            @Override public String tenantFieldName() { return "tenant_id"; }
            @Override public String extractTenantId(TenantOrder e) { return e.tenantId(); }
            @Override public List<String> columns() { return List.of("id", "tenant_id", "region", "amount", "priority"); }
            @Override public Map<String, String> columnTypes() {
                return Map.of(
                        "id", "java.lang.String",
                        "tenant_id", "java.lang.String",
                        "region", "java.lang.String",
                        "amount", "java.lang.Long",
                        "priority", "java.lang.Integer");
            }
            @Override public List<RelationDefinition> relations() { return List.of(); }
            @Override public Set<String> indexedColumns() { return Set.of("tenant_id", "region", "amount"); }
        };
    }

    private static EntityCodec<TenantOrder> codec() {
        return new EntityCodec<>() {
            @Override public String toRedisValue(TenantOrder e) { return e.id(); }
            @Override public TenantOrder fromRedisValue(String s) { throw new UnsupportedOperationException(); }
            @Override public Map<String, Object> toColumns(TenantOrder e) {
                var m = LinkedHashMap.<String, Object>newLinkedHashMap(5);
                m.put("id", e.id()); m.put("tenant_id", e.tenantId()); m.put("region", e.region());
                m.put("amount", e.amount()); m.put("priority", e.priority());
                return m;
            }
            @Override public boolean directColumnAccess() { return true; }
            @Override public boolean ordinalColumnAccess() { return true; }
            @Override public Object entityColumnValueAt(TenantOrder e, int idx) {
                return switch (idx) {
                    case 0 -> e.id();
                    case 1 -> e.tenantId();
                    case 2 -> e.region();
                    case 3 -> e.amount();
                    case 4 -> e.priority();
                    default -> null;
                };
            }
            @Override public Object entityColumnValue(TenantOrder e, String col) {
                return switch (col) {
                    case "id" -> e.id();
                    case "tenant_id" -> e.tenantId();
                    case "region" -> e.region();
                    case "amount" -> e.amount();
                    case "priority" -> e.priority();
                    default -> null;
                };
            }
        };
    }

    private static CacheKeyProvider keyProvider() {
        byte[] enc = new byte[32];
        byte[] mac = new byte[32];
        Arrays.fill(enc, (byte) 0x3A);
        Arrays.fill(mac, (byte) 0x5C);
        KeyMaterial km = new KeyMaterial("k1", enc, mac);
        return new CacheKeyProvider() {
            @Override public KeyMaterial current(String ring) { return km; }
            @Override public Optional<KeyMaterial> byId(String ring, String keyId) {
                return "k1".equals(keyId) ? Optional.of(km) : Optional.empty();
            }
        };
    }

    @Test
    void benchmarkK9_StripedPermitsThreadLocalSlotAndZeroStringTenantSession() throws Exception {
        JcaFieldEncryption crypto = new JcaFieldEncryption(keyProvider(), 64);
        // Semantic parity: openTenantSession produces envelopes decryptable by tenantNamespace + openSession & vice versa
        String legacyNs = EncryptedCodecSupport.tenantNamespace("customers", "tenant-eu-01");
        String envLegacy;
        try (var s = crypto.openSession(legacyNs, "row-42")) {
            envLegacy = s.encrypt("pii", "email", "alice@example.com");
        }
        String envTenant;
        try (var s = crypto.openTenantSession("customers", "tenant-eu-01", "row-42")) {
            assertEquals("alice@example.com", s.decrypt("pii", "email", envLegacy));
            envTenant = s.encrypt("pii", "email", "bob@example.com");
        }
        try (var s = crypto.openSession(legacyNs, "row-42")) {
            assertEquals("bob@example.com", s.decrypt("pii", "email", envTenant));
        }
        // Blind index parity
        String biLegacy;
        try (var s = crypto.openBlindIndexSession(legacyNs)) {
            biLegacy = s.blindIndex("pii", "email", "alice@example.com");
        }
        try (var s = crypto.openTenantBlindIndexSession("customers", "tenant-eu-01")) {
            assertEquals(biLegacy, s.blindIndex("pii", "email", "alice@example.com"));
        }

        // Exact maxConcurrent enforcement under striped permits (maxConcurrent = 17 across 16 stripes)
        JcaFieldEncryption bounded = new JcaFieldEncryption(keyProvider(), 17);
        List<JcaFieldEncryption.BatchSession> held = new ArrayList<>();
        try {
            for (int i = 0; i < 17; i++) {
                var s = bounded.openSession("ns", "r" + i);
                s.blindIndex("pii", "email", "v" + i);
                held.add(s);
            }
            var extra = bounded.openSession("ns", "r17");
            assertThrows(Exception.class, () -> extra.blindIndex("pii", "email", "overflow"));
            extra.close();
        } finally {
            held.forEach(JcaFieldEncryption.BatchSession::close);
        }

        // Benchmark 1: single-thread openTenantSession vs legacy tenantNamespace + openSession (decrypt 3 fields)
        String[] envs = new String[3];
        try (var s = crypto.openTenantSession("customers", "tenant-eu-01", "row-99")) {
            envs[0] = s.encrypt("pii", "email", "user@domain.com");
            envs[1] = s.encrypt("pii", "phone", "+90-555-010-2030");
            envs[2] = s.encrypt("pii", "ssn", "123-45-6789");
        }
        for (int i = 0; i < 1_000; i++) {
            String ns = EncryptedCodecSupport.tenantNamespace("customers", "tenant-eu-01");
            try (var s = crypto.openSession(ns, "row-99")) {
                s.decrypt("pii", "email", envs[0]);
            }
            try (var s = crypto.openTenantSession("customers", "tenant-eu-01", "row-99")) {
                s.decrypt("pii", "email", envs[0]);
            }
        }
        int iters = 15_000;
        long a0 = allocBytes();
        long t0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            String ns = EncryptedCodecSupport.tenantNamespace("customers", "tenant-eu-01");
            try (var s = crypto.openSession(ns, "row-99")) {
                s.decrypt("pii", "email", envs[0]);
                s.decrypt("pii", "phone", envs[1]);
                s.decrypt("pii", "ssn", envs[2]);
            }
        }
        long beforeNs = System.nanoTime() - t0;
        long beforeAlloc = allocBytes() - a0;

        long a1 = allocBytes();
        long t1 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            try (var s = crypto.openTenantSession("customers", "tenant-eu-01", "row-99")) {
                s.decrypt("pii", "email", envs[0]);
                s.decrypt("pii", "phone", envs[1]);
                s.decrypt("pii", "ssn", envs[2]);
            }
        }
        long afterNs = System.nanoTime() - t1;
        long afterAlloc = allocBytes() - a1;
        assertTrue(afterAlloc < beforeAlloc, "openTenantSession must allocate less than legacy tenantNamespace()");

        // Benchmark 2: 8-thread concurrent blindIndex throughput vs single-CAS permit counter simulation
        int threads = 8;
        int opsPerThread = 25_000;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            AtomicInteger legacyPermit = new AtomicInteger();
            CountDownLatch start1 = new CountDownLatch(1);
            CountDownLatch done1 = new CountDownLatch(threads);
            long ct0 = System.nanoTime();
            for (int t = 0; t < threads; t++) {
                pool.execute(() -> {
                    try { start1.await(); } catch (InterruptedException ignored) {}
                    for (int i = 0; i < opsPerThread; i++) {
                        while (true) {
                            int c = legacyPermit.get();
                            if (c < 64 && legacyPermit.compareAndSet(c, c + 1)) break;
                        }
                        try {
                            String ns = EncryptedCodecSupport.tenantNamespace("customers", "tenant-eu-01");
                            if (ns.isEmpty()) throw new AssertionError();
                        } finally {
                            legacyPermit.decrementAndGet();
                        }
                    }
                    done1.countDown();
                });
            }
            start1.countDown();
            assertTrue(done1.await(20, TimeUnit.SECONDS));
            long legacyContendedNs = System.nanoTime() - ct0;

            CountDownLatch start2 = new CountDownLatch(1);
            CountDownLatch done2 = new CountDownLatch(threads);
            long ct1 = System.nanoTime();
            for (int t = 0; t < threads; t++) {
                pool.execute(() -> {
                    try { start2.await(); } catch (InterruptedException ignored) {}
                    for (int i = 0; i < opsPerThread; i++) {
                        try (var s = crypto.openTenantBlindIndexSession("customers", "tenant-eu-01")) {
                            s.blindIndex("pii", "email", "alice@example.com");
                        }
                    }
                    done2.countDown();
                });
            }
            start2.countDown();
            assertTrue(done2.await(20, TimeUnit.SECONDS));
            long stripedNs = System.nanoTime() - ct1;
            double rps = (threads * (double) opsPerThread) / (stripedNs / 1e9);

            System.out.printf(Locale.ROOT,
                    "[FAZ11-K9-Crypto] 3-field tenant decrypt: BEFORE=%.2f us (%d B/row) | AFTER=%.2f us (%d B/row, %.2fx, %.1f%% alloc) | 8T blindIndex=%.0f ops/s (legacyCAS-only=%.1f ms)%n",
                    beforeNs / 1000.0 / iters, beforeAlloc / iters,
                    afterNs / 1000.0 / iters, afterAlloc / iters,
                    (double) beforeNs / Math.max(1L, afterNs),
                    (afterAlloc - beforeAlloc) * 100.0 / Math.max(1L, beforeAlloc),
                    rps, legacyContendedNs / 1e6);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void benchmarkK14_ZeroAllocSortWindowCursorFetchPlanAndTenant() {
        var meta = metadata();
        var cdc = codec();
        var evaluator = new QueryEvaluator();

        // 1. QueryEvaluator.sortEntities: primitive int[] stable merge sort vs legacy boxed Integer[] + Comparable[][]
        int n = 1_000;
        Random rng = new Random(42);
        List<TenantOrder> source = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            source.add(new TenantOrder("ord-" + String.format("%04d", i), "t1", "EU", rng.nextInt(50), i));
        }
        List<QuerySort> sorts = List.of(QuerySort.desc("amount"), QuerySort.asc("id"));

        // Verify exact sort order & stability
        ArrayList<TenantOrder> afterList = new ArrayList<>(source);
        evaluator.sortEntities(afterList, meta, cdc, sorts);
        for (int i = 1; i < afterList.size(); i++) {
            TenantOrder prev = afterList.get(i - 1);
            TenantOrder cur = afterList.get(i);
            assertTrue(prev.amount() > cur.amount()
                    || (prev.amount() == cur.amount() && prev.id().compareTo(cur.id()) <= 0));
        }

        // Warmup
        for (int w = 0; w < 200; w++) {
            ArrayList<TenantOrder> copy = new ArrayList<>(source);
            evaluator.sortEntities(copy, meta, cdc, sorts);
        }
        int sortIters = 1_500;
        long sA0 = allocBytes();
        long sT0 = System.nanoTime();
        for (int iter = 0; iter < sortIters; iter++) {
            ArrayList<TenantOrder> copy = new ArrayList<>(source);
            // Legacy boxed Integer[] + Comparable[][] Schwartzian sort
            Comparable<?>[][] keys = new Comparable<?>[n][2];
            Integer[] idx = new Integer[n];
            for (int i = 0; i < n; i++) {
                TenantOrder e = copy.get(i);
                keys[i][0] = e.amount();
                keys[i][1] = e.id();
                idx[i] = i;
            }
            Arrays.sort(idx, (a, b) -> {
                @SuppressWarnings({"unchecked", "rawtypes"})
                int c = ((Comparable) keys[b][0]).compareTo(keys[a][0]);
                if (c != 0) return c;
                @SuppressWarnings({"unchecked", "rawtypes"})
                int c2 = ((Comparable) keys[a][1]).compareTo(keys[b][1]);
                return c2;
            });
            Object[] snap = copy.toArray();
            for (int i = 0; i < n; i++) {
                @SuppressWarnings("unchecked")
                TenantOrder moved = (TenantOrder) snap[idx[i]];
                copy.set(i, moved);
            }
        }
        long sortBeforeNs = System.nanoTime() - sT0;
        long sortBeforeAlloc = allocBytes() - sA0;

        long sA1 = allocBytes();
        long sT1 = System.nanoTime();
        for (int iter = 0; iter < sortIters; iter++) {
            ArrayList<TenantOrder> copy = new ArrayList<>(source);
            evaluator.sortEntities(copy, meta, cdc, sorts);
        }
        long sortAfterNs = System.nanoTime() - sT1;
        long sortAfterAlloc = allocBytes() - sA1;
        assertTrue(sortAfterAlloc < sortBeforeAlloc, "Primitive merge sort must allocate far less heap than boxed Integer[]/Comparable[][]");

        // 2. WindowCursor.encodeOrderedWithFingerprint / decodeOrderedWithFingerprint vs legacy LinkedHashMap
        Object[] vals = {9950L, "ord-0420"};
        String fp = WindowCursor.contractFingerprint("orders:v1:fp");
        String token = WindowCursor.encodeOrderedWithFingerprint(sorts, vals, fp);
        assertEquals(vals[0], WindowCursor.decodeOrderedWithFingerprint(token, fp, sorts)[0]);
        assertEquals(vals[1], WindowCursor.decodeOrderedWithFingerprint(token, fp, sorts)[1]);
        int wcIters = 100_000;
        for (int i = 0; i < 2_000; i++) {
            WindowCursor.encodeOrderedWithFingerprint(sorts, vals, fp);
        }
        long wA0 = allocBytes();
        long wT0 = System.nanoTime();
        for (int i = 0; i < wcIters; i++) {
            LinkedHashMap<String, Object> m = LinkedHashMap.newLinkedHashMap(2);
            m.put("amount", 9950L);
            m.put("id", "ord-0420");
            String t = WindowCursor.encodeWithFingerprint(m, fp);
            WindowCursor.decodeWithFingerprint(t, fp);
        }
        long wcBeforeNs = System.nanoTime() - wT0;
        long wcBeforeAlloc = allocBytes() - wA0;

        long wA1 = allocBytes();
        long wT1 = System.nanoTime();
        for (int i = 0; i < wcIters; i++) {
            String t = WindowCursor.encodeOrderedWithFingerprint(sorts, vals, fp);
            WindowCursor.decodeOrderedWithFingerprint(t, fp, sorts);
        }
        long wcAfterNs = System.nanoTime() - wT1;
        long wcAfterAlloc = allocBytes() - wA1;
        assertTrue(wcAfterAlloc < wcBeforeAlloc);

        // 3. FetchPlan singleton + TenantAccess.scoped idempotency + resolveActiveTenantOrThrow
        assertSame(FetchPlan.empty(), FetchPlan.empty());
        assertEquals(FetchPlan.empty(), FetchPlan.of());
        FetchPlan plan = FetchPlan.of("customer", "items.product");
        assertTrue(plan.includes("customer"));
        assertEquals(2, plan.maxDepth());
        assertEquals(FetchPlan.of("product"), plan.nestedUnder("items"));

        try (var scope = CacheTenantContext.withTenant("tenant-a")) {
            assertEquals("tenant-a", CacheTenantContext.currentTenantOrNull());
            QuerySpec preScoped = QuerySpec.allOf(QueryFilter.eq("tenant_id", "tenant-a"), QueryFilter.eq("region", "EU"));
            assertSame(preScoped, TenantAccess.scoped(meta, preScoped), "Idempotent TenantAccess.scoped must return exact QuerySpec without rebuilding");
            // KeysetPagination O(1) slice when !hasMore
            var window = KeysetPagination.sourceWindowWithFingerprint(afterList.subList(0, 10),
                    WindowRequest.first(20), sorts, cdc::entityColumnValue, fp);
            assertFalse(window.hasNext());
            assertEquals(10, window.items().size());
        }

        System.out.printf(Locale.ROOT,
                "[FAZ11-K14-Core] sortEntities(1000): BEFORE=%.1f us (%d B/sort) | AFTER=%.1f us (%d B/sort, %.2fx, %.1f%% alloc) | WindowCursor: BEFORE=%.0f ns (%d B) | AFTER=%.0f ns (%d B, %.2fx, %.1f%% alloc)%n",
                sortBeforeNs / 1000.0 / sortIters, sortBeforeAlloc / sortIters,
                sortAfterNs / 1000.0 / sortIters, sortAfterAlloc / sortIters,
                (double) sortBeforeNs / Math.max(1L, sortAfterNs),
                (sortAfterAlloc - sortBeforeAlloc) * 100.0 / Math.max(1L, sortBeforeAlloc),
                (double) wcBeforeNs / wcIters, wcBeforeAlloc / wcIters,
                (double) wcAfterNs / wcIters, wcAfterAlloc / wcIters,
                (double) wcBeforeNs / Math.max(1L, wcAfterNs),
                (wcAfterAlloc - wcBeforeAlloc) * 100.0 / Math.max(1L, wcBeforeAlloc));
    }
}
