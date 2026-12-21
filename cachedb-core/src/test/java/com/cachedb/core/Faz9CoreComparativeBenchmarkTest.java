package com.reactor.cachedb.core;

import static org.junit.jupiter.api.Assertions.*;

import com.reactor.cachedb.core.async.CacheAsyncContext;
import com.reactor.cachedb.core.async.CacheAsyncExecutor;
import com.reactor.cachedb.core.cache.RecentTouchFilter;
import com.reactor.cachedb.core.causal.CacheCausalContext;
import com.reactor.cachedb.core.codec.BinaryPayloadCodec;
import com.reactor.cachedb.core.codec.PayloadCompressionCodec;
import com.reactor.cachedb.core.crypto.CacheKeyProvider;
import com.reactor.cachedb.core.crypto.JcaFieldEncryption;
import com.reactor.cachedb.core.crypto.KeyMaterial;
import com.reactor.cachedb.core.model.DirectEntityColumnMap;
import com.reactor.cachedb.core.model.EntityCodec;
import com.reactor.cachedb.core.model.EntityMetadata;
import com.reactor.cachedb.core.model.RelationDefinition;
import com.reactor.cachedb.core.protection.ProtectionKey;
import com.reactor.cachedb.core.query.KeysetPagination;
import com.reactor.cachedb.core.query.QueryFilter;
import com.reactor.cachedb.core.query.QuerySort;
import com.reactor.cachedb.core.query.QuerySpec;
import com.reactor.cachedb.core.repository.WindowCursor;
import com.reactor.cachedb.core.repository.WindowRequest;
import com.reactor.cachedb.core.trace.TraceContexts;
import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;

/**
 * Deterministic JDK 21 comparative benchmark & contract suite for Faz 9 core items:
 * - F2 Core: CacheAsyncContext.CapturedContext.EMPTY, CacheAsyncExecutor PaddedPermits + ExternalTask,
 *            CacheCausalContext fast decodeSlice & cached encodeToken, RecentTouchFilter 2-way associativity
 * - F10: Striped cache-line-padded pools (JcaFieldEncryption, Compression, ProtectionKey, WindowCursor)
 *        and row-scoped JcaFieldEncryption.BatchSession (4 encrypted columns)
 * - F12 Core: BinaryPayloadCodec fractional BigDecimal & unboxed StringWriter numbers,
 *             DirectEntityColumnMap ordinalColumnAccess, WindowCursor zero-Map streaming,
 *             KeysetPagination Page-1 & QuerySpec.ofAndNodes
 */
class Faz9CoreComparativeBenchmarkTest {

    private static final ThreadMXBean THREAD_MX =
            (ThreadMXBean) ManagementFactory.getThreadMXBean();

    private static long allocBytes() {
        return THREAD_MX.getCurrentThreadAllocatedBytes();
    }

    record SampleRow(String id, String status, String region, long score, BigDecimal amount, int qty) {}

    private static EntityMetadata<SampleRow, String> metadata() {
        return new EntityMetadata<>() {
            @Override public String entityName() { return "SampleRow"; }
            @Override public String tableName() { return "sample_rows"; }
            @Override public String redisNamespace() { return "sample_rows"; }
            @Override public Class<SampleRow> entityType() { return SampleRow.class; }
            @Override public String idColumn() { return "id"; }
            @Override public Function<SampleRow, String> idAccessor() { return SampleRow::id; }
            @Override public List<String> columns() { return List.of("id", "status", "region", "score", "amount", "qty"); }
            @Override public Map<String, String> columnTypes() {
                return Map.of("id", "java.lang.String", "status", "java.lang.String", "region", "java.lang.String",
                        "score", "java.lang.Long", "amount", "java.math.BigDecimal", "qty", "java.lang.Integer");
            }
            @Override public List<RelationDefinition> relations() { return List.of(); }
            @Override public Set<String> indexedColumns() { return Set.of("status", "region"); }
        };
    }

    private static EntityCodec<SampleRow> codec(boolean ordinalAccess) {
        return new EntityCodec<>() {
            @Override public String toRedisValue(SampleRow e) { return e.id(); }
            @Override public SampleRow fromRedisValue(String s) { throw new UnsupportedOperationException(); }
            @Override public Map<String, Object> toColumns(SampleRow e) {
                var m = LinkedHashMap.<String, Object>newLinkedHashMap(6);
                m.put("id", e.id()); m.put("status", e.status()); m.put("region", e.region());
                m.put("score", e.score()); m.put("amount", e.amount()); m.put("qty", e.qty());
                return m;
            }
            @Override public boolean directColumnAccess() { return true; }
            @Override public boolean ordinalColumnAccess() { return ordinalAccess; }
            @Override public Object entityColumnValueAt(SampleRow e, int idx) {
                return switch (idx) {
                    case 0 -> e.id();
                    case 1 -> e.status();
                    case 2 -> e.region();
                    case 3 -> e.score();
                    case 4 -> e.amount();
                    case 5 -> e.qty();
                    default -> null;
                };
            }
            @Override public Object entityColumnValue(SampleRow e, String col) {
                return switch (col) {
                    case "id" -> e.id();
                    case "status" -> e.status();
                    case "region" -> e.region();
                    case "score" -> e.score();
                    case "amount" -> e.amount();
                    case "qty" -> e.qty();
                    default -> null;
                };
            }
        };
    }

    @Test
    void benchmarkF10_BatchSessionAndStripedPools() throws Exception {
        byte[] aesRaw = new byte[32];
        byte[] macRaw = new byte[32];
        for (int i = 0; i < 32; i++) { aesRaw[i] = (byte) (i + 1); macRaw[i] = (byte) (i + 33); }
        KeyMaterial key = new KeyMaterial("k1", aesRaw, macRaw);
        AtomicInteger lookups = new AtomicInteger();
        CacheKeyProvider provider = new CacheKeyProvider() {
            @Override public KeyMaterial current(String keyRing) { lookups.incrementAndGet(); return key; }
            @Override public Optional<KeyMaterial> byId(String keyRing, String keyId) {
                lookups.incrementAndGet(); return "k1".equals(keyId) ? Optional.of(key) : Optional.empty();
            }
        };
        JcaFieldEncryption engine = new JcaFieldEncryption(provider);

        String[] cols = {"email", "phone", "ssn", "address"};
        String[] vals = {"alice@example.com", "+1-555-0199", "123-45-6789", "42 Reactor Ave, Suite 900"};
        int iters = 8_000;

        for (int i = 0; i < 1_000; i++) {
            String[] enc = new String[4];
            try (var s = engine.openSession("tenant-a:users", "usr-42")) {
                for (int c = 0; c < 4; c++) enc[c] = s.encrypt("pii", cols[c], vals[c]);
                for (int c = 0; c < 4; c++) assertEquals(vals[c], s.decrypt("pii", cols[c], enc[c]));
            }
        }

        // BEFORE: 4 separate encrypt + 4 separate decrypt per row
        lookups.set(0);
        long a0 = allocBytes();
        long t0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            String e0 = engine.encrypt("pii", "tenant-a:users", "usr-42", cols[0], vals[0]);
            String e1 = engine.encrypt("pii", "tenant-a:users", "usr-42", cols[1], vals[1]);
            String e2 = engine.encrypt("pii", "tenant-a:users", "usr-42", cols[2], vals[2]);
            String e3 = engine.encrypt("pii", "tenant-a:users", "usr-42", cols[3], vals[3]);
            if (engine.decrypt("pii", "tenant-a:users", "usr-42", cols[0], e0).length()
                    + engine.decrypt("pii", "tenant-a:users", "usr-42", cols[1], e1).length()
                    + engine.decrypt("pii", "tenant-a:users", "usr-42", cols[2], e2).length()
                    + engine.decrypt("pii", "tenant-a:users", "usr-42", cols[3], e3).length() == 0) {
                throw new AssertionError();
            }
        }
        long beforeNs = System.nanoTime() - t0;
        long beforeAlloc = allocBytes() - a0;
        int beforeLookups = lookups.get();

        // AFTER: row-scoped BatchSession (1 permit, 1 slot, 1 AAD prefix, 1 key lookup per row)
        lookups.set(0);
        long a1 = allocBytes();
        long t1 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            String e0, e1, e2, e3;
            try (var s = engine.openSession("tenant-a:users", "usr-42")) {
                e0 = s.encrypt("pii", cols[0], vals[0]);
                e1 = s.encrypt("pii", cols[1], vals[1]);
                e2 = s.encrypt("pii", cols[2], vals[2]);
                e3 = s.encrypt("pii", cols[3], vals[3]);
            }
            try (var s = engine.openSession("tenant-a:users", "usr-42")) {
                if (s.decrypt("pii", cols[0], e0).length()
                        + s.decrypt("pii", cols[1], e1).length()
                        + s.decrypt("pii", cols[2], e2).length()
                        + s.decrypt("pii", cols[3], e3).length() == 0) {
                    throw new AssertionError();
                }
            }
        }
        long afterNs = System.nanoTime() - t1;
        long afterAlloc = allocBytes() - a1;
        int afterLookups = lookups.get();

        // Multi-VT concurrency throughput for striped Compression & ProtectionKey pools (8 virtual threads)
        byte[] compressible = ("{\"tenant\":\"acme\",\"status\":\"ACTIVE\",\"payload\":\"" + "cachedb-".repeat(64) + "\"}")
                .getBytes(StandardCharsets.UTF_8);
        int vtThreads = 8;
        int vtOpsPerThread = 2_000;
        long vtStart = System.nanoTime();
        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < vtThreads; t++) {
                final int tid = t;
                futures.add(exec.submit(() -> {
                    for (int i = 0; i < vtOpsPerThread; i++) {
                        byte[] z = PayloadCompressionCodec.compressBytesIfBeneficial(compressible, 64);
                        byte[] out = PayloadCompressionCodec.decompressBytesIfNeeded(z, 1024 * 1024);
                        if (out.length != compressible.length) throw new AssertionError();
                        ProtectionKey pk = ProtectionKey.of("orders", "tenant-" + tid);
                        if (pk.tenantToken().length() != 64) throw new AssertionError();
                    }
                }));
            }
            for (var f : futures) f.get();
        }
        long vtNs = System.nanoTime() - vtStart;
        double vtRps = (vtThreads * vtOpsPerThread) / (vtNs / 1e9);

        System.out.printf(Locale.ROOT,
                "[FAZ9-F10-BatchSession] 4-col enc+dec (%d rows): BEFORE=%.2f us (%.1f B, %d keyLookups) | AFTER=%.2f us (%.1f B, %d keyLookups) | speedup=%.2fx | lookups=-%.1f%% | VT-8 striped compress+PK=%.0f ops/s%n",
                iters, beforeNs / 1000.0 / iters, (double) beforeAlloc / iters, beforeLookups,
                afterNs / 1000.0 / iters, (double) afterAlloc / iters, afterLookups,
                (double) beforeNs / Math.max(1L, afterNs),
                (1.0 - (double) afterLookups / beforeLookups) * 100.0, vtRps);

        assertEquals(iters * 8, beforeLookups);
        assertEquals(iters * 2, afterLookups, "BatchSession must cut provider lookups by 4x on 4-column rows");
    }

    @Test
    void benchmarkF12_CoreBinaryBigDecimalOrdinalMapCursorAndQuerySpec() {
        // 1. BinaryPayloadCodec fractional BigDecimal + DirectEntityColumnMap ordinalColumnAccess
        BigDecimal price = new BigDecimal("1499.95");
        BigDecimal zeroScale2 = new BigDecimal("0.00");
        int iters = 60_000;
        for (int i = 0; i < 5_000; i++) {
            var w = BinaryPayloadCodec.writer(3, 64);
            w.writeBigDecimal(0, price);
            w.writeBigDecimal(1, zeroScale2);
            w.writeLong(2, 42L);
            byte[] wire = w.toByteArray();
            var r = BinaryPayloadCodec.reader(wire, 3);
            assertEquals(price, r.readBigDecimal(0));
            assertEquals(zeroScale2, r.readBigDecimal(1));
        }

        long aBd = allocBytes();
        long tBd = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            var w = BinaryPayloadCodec.writer(3, 64);
            w.writeBigDecimal(0, price);
            w.writeBigDecimal(1, zeroScale2);
            w.writeLong(2, i);
            byte[] wire = w.toByteArray();
            if (wire.length < 4) throw new AssertionError();
        }
        long bdAfterNs = System.nanoTime() - tBd;
        long bdAfterAlloc = allocBytes() - aBd;

        // 2. DirectEntityColumnMap ordinal vs string switch
        SampleRow row = new SampleRow("id-42", "ACTIVE", "EU", 99L, price, 7);
        EntityMetadata<SampleRow, String> meta = metadata();
        DirectEntityColumnMap<SampleRow> strMap = new DirectEntityColumnMap<>(row, meta, codec(false));
        DirectEntityColumnMap<SampleRow> ordMap = new DirectEntityColumnMap<>(row, meta, codec(true));
        int mapIters = 100_000;
        long[] sink = {0};
        for (int i = 0; i < 10_000; i++) {
            strMap.forEach((k, v) -> sink[0] += v.hashCode());
            ordMap.forEach((k, v) -> sink[0] += v.hashCode());
        }
        long tMap0 = System.nanoTime();
        for (int i = 0; i < mapIters; i++) strMap.forEach((k, v) -> sink[0] += v.hashCode());
        long mapBeforeNs = System.nanoTime() - tMap0;
        long tMap1 = System.nanoTime();
        for (int i = 0; i < mapIters; i++) ordMap.forEach((k, v) -> sink[0] += v.hashCode());
        long mapAfterNs = System.nanoTime() - tMap1;

        // 3. QuerySpec.builder() + orderBy + withQueryTimeoutSeconds + Page-1 Keyset vs QuerySpec.ofAndNodes + Page-1 single copy
        List<QuerySort> sorts = List.of(QuerySort.desc("score"), QuerySort.asc("id"));
        WindowRequest page1 = WindowRequest.first(50);
        String fp = KeysetPagination.cursorContractFingerprint("orders-route", "global", sorts);
        int qIters = 60_000;
        for (int i = 0; i < 5_000; i++) {
            QuerySpec b = QuerySpec.builder().filter(QueryFilter.eq("status", "ACTIVE"))
                    .filter(QueryFilter.eq("region", "EU")).queryTimeoutSeconds(30).build();
            b.orderBy(sorts).limitTo(page1.queryLimit());
            QuerySpec f = QuerySpec.ofAndNodes(List.of(QueryFilter.eq("status", "ACTIVE"),
                    QueryFilter.eq("region", "EU")), List.of(), 100, 30);
            KeysetPagination.applyWithFingerprint(f, page1, sorts, fp);
        }
        long aQ0 = allocBytes();
        long tQ0 = System.nanoTime();
        for (int i = 0; i < qIters; i++) {
            QuerySpec b = QuerySpec.allOf(QueryFilter.eq("status", "ACTIVE"), QueryFilter.eq("region", "EU"))
                    .withQueryTimeoutSeconds(30);
            QuerySpec out = b.orderBy(sorts).limitTo(page1.queryLimit());
            if (out.limit() != 51) throw new AssertionError();
        }
        long qBeforeNs = System.nanoTime() - tQ0;
        long qBeforeAlloc = allocBytes() - aQ0;

        long aQ1 = allocBytes();
        long tQ1 = System.nanoTime();
        for (int i = 0; i < qIters; i++) {
            QuerySpec f = QuerySpec.ofAndNodes(List.of(QueryFilter.eq("status", "ACTIVE"),
                    QueryFilter.eq("region", "EU")), List.of(), 100, 30);
            QuerySpec out = KeysetPagination.applyWithFingerprint(f, page1, sorts, fp);
            if (out.limit() != 51) throw new AssertionError();
        }
        long qAfterNs = System.nanoTime() - tQ1;
        long qAfterAlloc = allocBytes() - aQ1;

        // 4. WindowCursor zero-Map encodeWithFingerprint + decodeWithFingerprint
        Map<String, Object> cursorVals = Map.of("score", 99L, "id", "id-42");
        String tok = WindowCursor.encodeWithFingerprint(cursorVals, fp);
        assertEquals(99L, WindowCursor.decodeWithFingerprint(tok, fp).get("score"));
        long aCur = allocBytes();
        long tCur = System.nanoTime();
        for (int i = 0; i < 30_000; i++) {
            String t = WindowCursor.encodeWithFingerprint(cursorVals, fp);
            Map<String, Object> dec = WindowCursor.decodeWithFingerprint(t, fp);
            if (dec.size() != 2) throw new AssertionError();
        }
        long curNs = System.nanoTime() - tCur;
        long curAlloc = allocBytes() - aCur;

        System.out.printf(Locale.ROOT,
                "[FAZ9-F12-Core] QuerySpec+Page1 (%d ops): BEFORE=%.3f us (%.1f B) | AFTER=%.3f us (%.1f B) | speedup=%.2fx | alloc=-%.1f%% | DirectMap ordinal speedup=%.2fx | BigDecimal(1499.95+0.00)=%.3f us (%.1f B) | WindowCursor rt=%.3f us (%.1f B)%n",
                qIters, qBeforeNs / 1000.0 / qIters, (double) qBeforeAlloc / qIters,
                qAfterNs / 1000.0 / qIters, (double) qAfterAlloc / qIters,
                (double) qBeforeNs / Math.max(1L, qAfterNs),
                (1.0 - (double) qAfterAlloc / qBeforeAlloc) * 100.0,
                (double) mapBeforeNs / Math.max(1L, mapAfterNs),
                bdAfterNs / 1000.0 / iters, (double) bdAfterAlloc / iters,
                curNs / 1000.0 / 30_000, (double) curAlloc / 30_000);

        assertTrue(qAfterAlloc < qBeforeAlloc, "QuerySpec.ofAndNodes + Page-1 single copy must allocate less");
    }

    @Test
    void benchmarkF2_CoreAsyncContextExecutorCausalAndTouchFilter() throws Exception {
        // 1. CacheAsyncContext.CapturedContext.EMPTY vs legacy CacheAsyncContext.wrap
        int iters = 100_000;
        Runnable noop = () -> {};
        for (int i = 0; i < 10_000; i++) {
            CacheAsyncContext.wrap(TraceContexts.threadLocal(), noop).run();
            CacheAsyncContext.CapturedContext.capture(TraceContexts.threadLocal()).run(noop);
        }
        long aCtx0 = allocBytes();
        long tCtx0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            CacheAsyncContext.wrap(TraceContexts.threadLocal(), noop).run();
        }
        long ctxBeforeNs = System.nanoTime() - tCtx0;
        long ctxBeforeAlloc = allocBytes() - aCtx0;

        long aCtx1 = allocBytes();
        long tCtx1 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            CacheAsyncContext.CapturedContext ctx = CacheAsyncContext.CapturedContext.capture(TraceContexts.threadLocal());
            ctx.run(noop);
        }
        long ctxAfterNs = System.nanoTime() - tCtx1;
        long ctxAfterAlloc = allocBytes() - aCtx1;

        // 2. CacheAsyncExecutor.submitExternal with PaddedPermits + flat CapturedContext + ExternalTask BiConsumer/Runnable
        try (CacheAsyncExecutor exec = new CacheAsyncExecutor(1024, TraceContexts.threadLocal())) {
            CompletableFuture<String> readyVal = CompletableFuture.completedFuture("ok");
            CompletableFuture<Void> readyPhys = CompletableFuture.completedFuture(null);
            CacheAsyncExecutor.ExternalOperation<String> op = new CacheAsyncExecutor.ExternalOperation<>(readyVal, readyPhys);
            int extIters = 40_000;
            for (int i = 0; i < 5_000; i++) {
                assertEquals("ok", exec.submitExternal(() -> op, s -> s).join());
            }
            long aExt = allocBytes();
            long tExt = System.nanoTime();
            for (int i = 0; i < extIters; i++) {
                if (!"ok".equals(exec.submitExternal(() -> op, s -> s).join())) throw new AssertionError();
            }
            long extNs = System.nanoTime() - tExt;
            long extAlloc = allocBytes() - aExt;

            // 3. CacheCausalContext cached encodeToken + fast decodeSlice
            String token;
            try (var s = CacheCausalContext.withMinVersion("orders", "ord-100", 5L)) {
                token = CacheCausalContext.encodeToken();
                assertEquals(token, CacheCausalContext.encodeToken());
            }
            long aCau = allocBytes();
            long tCau = System.nanoTime();
            for (int i = 0; i < 30_000; i++) {
                try (var s = CacheCausalContext.withToken(token)) {
                    if (CacheCausalContext.encodeToken().isEmpty()) throw new AssertionError();
                }
            }
            long cauNs = System.nanoTime() - tCau;
            long cauAlloc = allocBytes() - aCau;

            // 4. RecentTouchFilter 2-way set-associative + Murmur3 mixer collision suppression vs 1-way direct-mapped
            // Realistic production load: 1024 UUID keys in a 4096-slot filter (25% load factor)
            int capacity = 4096;
            int keys = 1024;
            String[] uuidKeys = new String[keys];
            for (int i = 0; i < keys; i++) {
                uuidKeys[i] = UUID.nameUUIDFromBytes(("order-" + i).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
            }
            // BEFORE (v0.19.9): 1-way direct-mapped slots[floorMod(id.hashCode(), capacity)]
            String[] legacySlots = new String[capacity];
            for (int i = 0; i < keys; i++) {
                String k = uuidKeys[i];
                legacySlots[Math.floorMod(k.hashCode(), capacity)] = k;
            }
            int legacySuppressed = 0;
            for (int i = 0; i < keys; i++) {
                String k = uuidKeys[i];
                int idx = Math.floorMod(k.hashCode(), capacity);
                if (k.equals(legacySlots[idx])) legacySuppressed++;
                else legacySlots[idx] = k;
            }

            // AFTER (Faz 9 F2): 2-way set-associative RecentTouchFilter with Murmur3 bit mixing
            RecentTouchFilter filter = new RecentTouchFilter(capacity);
            for (int i = 0; i < keys; i++) filter.acquire(uuidKeys[i], 5_000L);
            int suppressed = 0;
            for (int i = 0; i < keys; i++) {
                if (!filter.acquire(uuidKeys[i], 5_000L)) suppressed++;
            }

            int legacyMisses = keys - legacySuppressed;
            int afterMisses = keys - suppressed;
            System.out.printf(Locale.ROOT,
                    "[FAZ9-F2-Core] CapturedContext.EMPTY (%d ops): BEFORE=%.3f us (%.1f B) | AFTER=%.3f us (%.1f B) | alloc=-%.1f%% | submitExternal=%.3f us (%.1f B) | causal rt=%.3f us (%.1f B) | touch misses: BEFORE(1-way)=%d/%d (hit %.1f%%) vs AFTER(2-way)=%d/%d (hit %.1f%%, -%.1f%% misses)%n",
                    iters, ctxBeforeNs / 1000.0 / iters, (double) ctxBeforeAlloc / iters,
                    ctxAfterNs / 1000.0 / iters, (double) ctxAfterAlloc / iters,
                    ctxBeforeAlloc > 0 ? (1.0 - (double) ctxAfterAlloc / ctxBeforeAlloc) * 100.0 : 0.0,
                    extNs / 1000.0 / extIters, (double) extAlloc / extIters,
                    cauNs / 1000.0 / 30_000, (double) cauAlloc / 30_000,
                    legacyMisses, keys, legacySuppressed * 100.0 / keys,
                    afterMisses, keys, suppressed * 100.0 / keys,
                    legacyMisses > 0 ? (1.0 - (double) afterMisses / legacyMisses) * 100.0 : 0.0);

            assertEquals(0L, ctxAfterAlloc, "CapturedContext.EMPTY must allocate 0 bytes");
            assertTrue(afterMisses < legacyMisses / 2,
                    "2-way RecentTouchFilter must cut collision misses by >50% vs 1-way direct-mapped");
        }
    }
}
