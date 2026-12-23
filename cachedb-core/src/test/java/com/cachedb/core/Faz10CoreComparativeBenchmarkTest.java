package com.reactor.cachedb.core;

import static org.junit.jupiter.api.Assertions.*;

import com.reactor.cachedb.core.async.CacheAsyncExecutor;
import com.reactor.cachedb.core.causal.CacheCausalContext;
import com.reactor.cachedb.core.codec.BinaryPayloadCodec;
import com.reactor.cachedb.core.codec.CachePayloadUpcaster;
import com.reactor.cachedb.core.codec.PayloadCompressionCodec;
import com.reactor.cachedb.core.codec.PayloadEntityCodec;
import com.reactor.cachedb.core.crypto.CacheKeyProvider;
import com.reactor.cachedb.core.crypto.EncryptedQueuedWrites;
import com.reactor.cachedb.core.crypto.JcaFieldEncryption;
import com.reactor.cachedb.core.crypto.KeyMaterial;
import com.reactor.cachedb.core.model.EntityCodec;
import com.reactor.cachedb.core.model.EntityMetadata;
import com.reactor.cachedb.core.model.OperationType;
import com.reactor.cachedb.core.model.RelationDefinition;
import com.reactor.cachedb.core.query.KeysetPagination;
import com.reactor.cachedb.core.query.QueryEvaluator;
import com.reactor.cachedb.core.query.QueryFilter;
import com.reactor.cachedb.core.query.QuerySort;
import com.reactor.cachedb.core.query.QuerySpec;
import com.reactor.cachedb.core.queue.QueuedWriteOperation;
import com.reactor.cachedb.core.queue.StoragePerformanceCollector;
import com.reactor.cachedb.core.repository.WindowCursor;
import com.reactor.cachedb.core.tenant.CacheTenantContext;
import com.reactor.cachedb.core.trace.TraceContexts;
import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Deterministic JDK 21 comparative benchmark & contract suite for Faz 10 core items:
 * - G7: 16-way 64B-padded StoragePerformanceCollector stripes + 16-shard CacheAsyncExecutor PaddedPermits + isDone fast path
 * - G12: AutoCloseable CAS-pooled BinaryPayloadCodec + single-pass framed compressVersionedBytesIfBeneficial + O(1) String short-circuit
 * - G14: Compiled QueryEvaluator + Schwartzian sortEntities, WindowCursor 4096-slot 2-way ring, lazy CacheCausalContext, CacheTenantContext.bind
 * - G15 (Crypto): BatchSession zero-substring cached keyId + openBlindIndexSession + single-pass EncryptedQueuedWrites
 */
@Timeout(45)
class Faz10CoreComparativeBenchmarkTest {

    private static final ThreadMXBean THREAD_MX =
            (ThreadMXBean) ManagementFactory.getThreadMXBean();

    private static long allocBytes() {
        return THREAD_MX.getCurrentThreadAllocatedBytes();
    }

    record ItemRow(String id, String status, String region, long score, BigDecimal amount, int qty) {}

    private static EntityMetadata<ItemRow, String> metadata() {
        return new EntityMetadata<>() {
            @Override public String entityName() { return "ItemRow"; }
            @Override public String tableName() { return "item_rows"; }
            @Override public String redisNamespace() { return "item_rows"; }
            @Override public Class<ItemRow> entityType() { return ItemRow.class; }
            @Override public String idColumn() { return "id"; }
            @Override public Function<ItemRow, String> idAccessor() { return ItemRow::id; }
            @Override public List<String> columns() { return List.of("id", "status", "region", "score", "amount", "qty"); }
            @Override public Map<String, String> columnTypes() {
                return Map.of("id", "java.lang.String", "status", "java.lang.String", "region", "java.lang.String",
                        "score", "java.lang.Long", "amount", "java.math.BigDecimal", "qty", "java.lang.Integer");
            }
            @Override public List<RelationDefinition> relations() { return List.of(); }
            @Override public Set<String> indexedColumns() { return Set.of("status", "region"); }
        };
    }

    private static EntityCodec<ItemRow> codec() {
        return new EntityCodec<>() {
            @Override public String toRedisValue(ItemRow e) { return e.id(); }
            @Override public ItemRow fromRedisValue(String s) { throw new UnsupportedOperationException(); }
            @Override public Map<String, Object> toColumns(ItemRow e) {
                var m = LinkedHashMap.<String, Object>newLinkedHashMap(6);
                m.put("id", e.id()); m.put("status", e.status()); m.put("region", e.region());
                m.put("score", e.score()); m.put("amount", e.amount()); m.put("qty", e.qty());
                return m;
            }
            @Override public boolean directColumnAccess() { return true; }
            @Override public boolean ordinalColumnAccess() { return true; }
            @Override public Object entityColumnValueAt(ItemRow e, int idx) {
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
            @Override public Object entityColumnValue(ItemRow e, String col) {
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
    void benchmarkG7_StripedCollectorAndShardedAsyncExecutor() throws Exception {
        int threads = 8;
        int opsPerThread = 150_000;
        // BEFORE (v0.19.10): shared AtomicLong max/last/epoch/sampleIndex + AtomicLongArray ring
        var legacyOps = new java.util.concurrent.atomic.LongAdder();
        var legacyTotal = new java.util.concurrent.atomic.LongAdder();
        var legacyMax = new java.util.concurrent.atomic.AtomicLong();
        var legacyLast = new java.util.concurrent.atomic.AtomicLong();
        var legacyEpoch = new java.util.concurrent.atomic.AtomicLong();
        var legacyIdx = new java.util.concurrent.atomic.AtomicLong();
        AtomicLongArray legacyRing = new AtomicLongArray(256);
        long t0 = System.nanoTime();
        try (var pool = Executors.newFixedThreadPool(threads)) {
            List<Future<?>> fs = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                fs.add(pool.submit(() -> {
                    for (int i = 0; i < opsPerThread; i++) {
                        long v = 120L + (i & 63);
                        long now = System.currentTimeMillis();
                        legacyOps.increment();
                        legacyTotal.add(v);
                        legacyMax.accumulateAndGet(v, Math::max);
                        legacyLast.set(v);
                        legacyEpoch.set(now);
                        legacyRing.set((int) (legacyIdx.getAndIncrement() & 255L), v);
                    }
                }));
            }
            for (var f : fs) f.get();
        }
        long legacyCollectorNs = System.nanoTime() - t0;

        // AFTER (Faz 10 G7): 16-way 64B-padded stripes with opaque writes
        StoragePerformanceCollector collector = new StoragePerformanceCollector();
        long t1 = System.nanoTime();
        try (var pool = Executors.newFixedThreadPool(threads)) {
            List<Future<?>> fs = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                fs.add(pool.submit(() -> {
                    for (int i = 0; i < opsPerThread; i++) {
                        collector.recordRedisRead(120L + (i & 63));
                    }
                }));
            }
            for (var f : fs) f.get();
        }
        long stripedCollectorNs = System.nanoTime() - t1;
        assertEquals((long) threads * opsPerThread, collector.snapshot().redisRead().operationCount());

        // CacheAsyncExecutor: pre-completed submitExternal fast path + 16-shard PaddedPermits
        try (CacheAsyncExecutor exec = new CacheAsyncExecutor(1024, TraceContexts.threadLocal())) {
            CompletableFuture<String> done = CompletableFuture.completedFuture("ok");
            CompletableFuture<Void> donePhys = CompletableFuture.completedFuture(null);
            var extOp = new CacheAsyncExecutor.ExternalOperation<>(done, donePhys);
            for (int i = 0; i < 10_000; i++) {
                assertEquals("ok!", exec.submitExternal(() -> extOp, s -> s + "!").join());
            }
            int extIters = 100_000;
            long a0 = allocBytes();
            long te0 = System.nanoTime();
            for (int i = 0; i < extIters; i++) {
                String res = exec.submitExternal(() -> extOp, s -> s).getNow(null);
                if (res == null) throw new AssertionError();
            }
            long extNs = System.nanoTime() - te0;
            long extAlloc = allocBytes() - a0;
            assertEquals(1024, exec.snapshot().availablePermits());

            System.out.printf(Locale.ROOT,
                    "[FAZ10-G7-Collector+Async] 8-thread collector: BEFORE=%.2f ms | AFTER=%.2f ms (%.2fx faster) | submitExternal(isDone): %.1f ns/op, %d B/op%n",
                    legacyCollectorNs / 1e6, stripedCollectorNs / 1e6,
                    (double) legacyCollectorNs / Math.max(1L, stripedCollectorNs),
                    (double) extNs / extIters, extAlloc / extIters);
        }
    }

    @Test
    void benchmarkG12_CodecPoolFramedCompressionAndShortCircuit() throws Exception {
        // 1. Verify AutoCloseable returns buffer on mid-encode exception (no stuck ThreadLocal inUse flag)
        for (int i = 0; i < 200; i++) {
            assertThrows(IllegalStateException.class, () -> {
                try (var sw = BinaryPayloadCodec.stringWriter(2, 64)) {
                    sw.writeString(0, "ok");
                    throw new IllegalStateException("simulated field encode error");
                }
            });
            try (var sw = BinaryPayloadCodec.stringWriter(2, 64)) {
                sw.writeString(0, "recovered-" + i);
                assertTrue(sw.toString().startsWith("~B2:"));
            }
        }
        // Verify CAS pool reuse under Virtual Threads
        try (var vt = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<byte[]>> futures = new ArrayList<>();
            for (int i = 0; i < 256; i++) {
                final int idx = i;
                futures.add(vt.submit(() -> {
                    try (var w = BinaryPayloadCodec.writer(3, 64)) {
                        w.writeInt(0, idx);
                        w.writeString(1, "vt-item-" + idx);
                        w.writeLong(2, idx * 100L);
                        return w.toByteArray();
                    }
                }));
            }
            for (int i = 0; i < 256; i++) {
                byte[] bytes = futures.get(i).get();
                var r = BinaryPayloadCodec.reader(bytes, 0, bytes.length, 3);
                assertEquals(i, r.readPrimitiveInt(0));
                assertEquals("vt-item-" + i, r.readString(1));
                assertEquals(i * 100L, r.readPrimitiveLong(2));
            }
        }

        // 2. Single-pass framed compression via PayloadEntityCodec.toWireBytes vs legacy copy+compress
        byte[] header = "~V:2|".getBytes(StandardCharsets.UTF_8);
        String repeatedPayload = "order-payload-repeated-segment-0123456789-".repeat(60);
        byte[] body = repeatedPayload.getBytes(StandardCharsets.UTF_8);
        EntityCodec<byte[]> rawBinaryCodec = new EntityCodec<>() {
            @Override public boolean binaryWireCodec() { return true; }
            @Override public byte[] toWireBytes(byte[] entity) { return entity; }
            @Override public byte[] fromWireBytes(byte[] wire, int off, int len) { return Arrays.copyOfRange(wire, off, off + len); }
            @Override public String toRedisValue(byte[] entity) { return new String(entity, StandardCharsets.UTF_8); }
            @Override public byte[] fromRedisValue(String encoded) { return encoded.getBytes(StandardCharsets.UTF_8); }
            @Override public Map<String, Object> toColumns(byte[] entity) { return Map.of(); }
        };
        EntityMetadata<byte[], String> v2Meta = new EntityMetadata<>() {
            @Override public String entityName() { return "RawBytes"; }
            @Override public String tableName() { return "raw_bytes"; }
            @Override public String redisNamespace() { return "raw_bytes"; }
            @Override public Class<byte[]> entityType() { return byte[].class; }
            @Override public String idColumn() { return "id"; }
            @Override public Function<byte[], String> idAccessor() { return b -> "1"; }
            @Override public List<String> columns() { return List.of("id"); }
            @Override public Map<String, String> columnTypes() { return Map.of("id", "java.lang.String"); }
            @Override public List<RelationDefinition> relations() { return List.of(); }
            @Override public int schemaVersion() { return 2; }
            @Override public CachePayloadUpcaster payloadUpcaster() {
                return new CachePayloadUpcaster() {
                    @Override public int targetVersion() { return 2; }
                    @Override public String upcast(String payload, int fromVersion, int targetVersion) { return payload; }
                };
            }
        };
        PayloadEntityCodec<byte[]> versionedCompressed = new PayloadEntityCodec<>(rawBinaryCodec, v2Meta, 512);
        int compIters = 15_000;
        for (int i = 0; i < 1_000; i++) {
            byte[] framed = versionedCompressed.toWireBytes(body);
            byte[] decoded = versionedCompressed.fromWireBytes(framed);
            assertArrayEquals(body, decoded);
        }
        long a0 = allocBytes();
        long t0 = System.nanoTime();
        for (int i = 0; i < compIters; i++) {
            byte[] combined = new byte[header.length + body.length];
            System.arraycopy(header, 0, combined, 0, header.length);
            System.arraycopy(body, 0, combined, header.length, body.length);
            byte[] out = PayloadCompressionCodec.compressBytesIfBeneficial(combined, 512);
            if (out.length == 0) throw new AssertionError();
        }
        long beforeCompNs = System.nanoTime() - t0;
        long beforeCompAlloc = allocBytes() - a0;

        long a1 = allocBytes();
        long t1 = System.nanoTime();
        for (int i = 0; i < compIters; i++) {
            byte[] out = versionedCompressed.toWireBytes(body);
            if (out.length == 0) throw new AssertionError();
        }
        long afterCompNs = System.nanoTime() - t1;
        long afterCompAlloc = allocBytes() - a1;

        // 3. O(1) String short-circuit when len * 3 < threshold
        String shortText = "short-entity-payload-48-bytes-0123456789abcdefgh";
        int scIters = 300_000;
        for (int i = 0; i < 10_000; i++) {
            assertSame(shortText, PayloadCompressionCodec.compressIfBeneficial(shortText, 512));
        }
        long a2 = allocBytes();
        long t2 = System.nanoTime();
        for (int i = 0; i < scIters; i++) {
            String s = PayloadCompressionCodec.compressIfBeneficial(shortText, 512);
            if (s != shortText) throw new AssertionError();
        }
        long scNs = System.nanoTime() - t2;
        long scAlloc = allocBytes() - a2;
        assertTrue(afterCompAlloc < beforeCompAlloc, "Single-pass framed compression must allocate less");

        System.out.printf(Locale.ROOT,
                "[FAZ10-G12-Compression] framed compress: BEFORE=%.1f ns (%d B) | AFTER=%.1f ns (%d B, -%.1f%% alloc) | short-circuit: %.1f ns/op, %d B/op%n",
                (double) beforeCompNs / compIters, beforeCompAlloc / compIters,
                (double) afterCompNs / compIters, afterCompAlloc / compIters,
                (1.0 - (double) afterCompAlloc / Math.max(1L, beforeCompAlloc)) * 100.0,
                (double) scNs / scIters, scAlloc / scIters);
    }

    @Test
    void benchmarkG14_QueryEvaluatorWindowCursorCausalAndTenant() {
        var meta = metadata();
        var cdc = codec();
        QueryEvaluator evaluator = new QueryEvaluator();
        QuerySpec spec = QuerySpec.allOf(
                        QueryFilter.eq("status", "ACTIVE"),
                        QueryFilter.in("region", List.of("EU", "US", "APAC", "TR", "UK", "DE", "FR", "JP", "CA", "BR")),
                        QueryFilter.gt("score", 500L))
                .orderBy(List.of(QuerySort.desc("score"), QuerySort.asc("id")))
                .limitTo(50);

        List<ItemRow> rows = new ArrayList<>(500);
        for (int i = 0; i < 500; i++) {
            rows.add(new ItemRow("id-" + i, (i & 1) == 0 ? "ACTIVE" : "CLOSED",
                    (i % 3 == 0) ? "EU" : "LATAM", (i * 37L) % 1000L, BigDecimal.valueOf(i), i));
        }

        var compiled = evaluator.compile(meta, cdc, spec.rootGroup());
        for (ItemRow r : rows) {
            assertEquals(evaluator.matches(r, cdc, spec.rootGroup()), compiled.test(r));
        }

        int evalRounds = 3_000;
        for (int r = 0; r < 200; r++) {
            for (ItemRow row : rows) compiled.test(row);
        }
        long a0 = allocBytes();
        long t0 = System.nanoTime();
        int mBefore = 0;
        for (int r = 0; r < evalRounds; r++) {
            for (int i = 0; i < rows.size(); i++) {
                if (evaluator.matches(rows.get(i), cdc, spec.rootGroup())) mBefore++;
            }
        }
        long beforeEvalNs = System.nanoTime() - t0;
        long beforeEvalAlloc = allocBytes() - a0;

        long a1 = allocBytes();
        long t1 = System.nanoTime();
        int mAfter = 0;
        for (int r = 0; r < evalRounds; r++) {
            for (int i = 0; i < rows.size(); i++) {
                if (compiled.test(rows.get(i))) mAfter++;
            }
        }
        long afterEvalNs = System.nanoTime() - t1;
        long afterEvalAlloc = allocBytes() - a1;
        assertEquals(mBefore, mAfter);

        // Schwartzian sortEntities correctness
        ArrayList<ItemRow> sortedA = new ArrayList<>(rows);
        ArrayList<ItemRow> sortedB = new ArrayList<>(rows);
        evaluator.sortEntities(sortedA, meta, cdc, spec.sorts());
        sortedB.sort(Comparator.comparingLong(ItemRow::score).reversed().thenComparing(ItemRow::id));
        assertEquals(sortedB, sortedA);

        // WindowCursor lock-free 4096-slot ring + pooled digest + Map.of
        String fp = KeysetPagination.cursorContractFingerprint("items-route", "global", spec.sorts());
        Map<String, Object> cursorVals = Map.of("score", rows.get(0).score(), "id", rows.get(0).id());
        int curIters = 50_000;
        for (int i = 0; i < 2_000; i++) {
            String tok = WindowCursor.encodeWithFingerprint(cursorVals, fp);
            assertEquals(2, WindowCursor.decodeWithFingerprint(tok, fp).size());
        }
        long ac0 = allocBytes();
        long tc0 = System.nanoTime();
        for (int i = 0; i < curIters; i++) {
            String tok = WindowCursor.encodeWithFingerprint(cursorVals, fp);
            if (tok.isEmpty()) throw new AssertionError();
        }
        long curNs = System.nanoTime() - tc0;
        long curAlloc = allocBytes() - ac0;

        // CacheCausalContext lazy token + single-entry fast path + CacheTenantContext.bind
        int ctxIters = 150_000;
        long acc0 = allocBytes();
        long tcc0 = System.nanoTime();
        for (int i = 0; i < ctxIters; i++) {
            try (var scope = CacheCausalContext.withMinVersion("orders", "42", 7L);
                 var tenantScope = CacheTenantContext.withTenant("tenant-a")) {
                if (CacheCausalContext.requiredVersion("orders", "42") != 7L) throw new AssertionError();
                if (!"tenant-a".equals(CacheTenantContext.currentTenantOrNull())) throw new AssertionError();
            }
        }
        long ctxNs = System.nanoTime() - tcc0;
        long ctxAlloc = allocBytes() - acc0;

        System.out.printf(Locale.ROOT,
                "[FAZ10-G14-Core] CompiledFilter(500 rows): BEFORE=%.2f us (%d B) | AFTER=%.2f us (%d B, %.2fx faster) | WindowCursor=%.0f ns (%d B) | Causal+Tenant=%.0f ns (%d B)%n",
                beforeEvalNs / (evalRounds * 1e3), beforeEvalAlloc / evalRounds,
                afterEvalNs / (evalRounds * 1e3), afterEvalAlloc / evalRounds,
                (double) beforeEvalNs / Math.max(1L, afterEvalNs),
                (double) curNs / curIters, curAlloc / curIters,
                (double) ctxNs / ctxIters, ctxAlloc / ctxIters);
    }

    @Test
    void benchmarkG15_CryptoBatchBlindIndexZeroSubstrDecryptAndSinglePassQueued() {
        byte[] aesKey = new byte[32];
        byte[] hmacKey = new byte[32];
        Arrays.fill(aesKey, (byte) 0x3A);
        Arrays.fill(hmacKey, (byte) 0x5C);
        KeyMaterial km = new KeyMaterial("k2026", aesKey, hmacKey);
        var providerLookups = new java.util.concurrent.atomic.AtomicInteger();
        CacheKeyProvider provider = new CacheKeyProvider() {
            @Override public KeyMaterial current(String ring) { providerLookups.incrementAndGet(); return km; }
            @Override public Optional<KeyMaterial> byId(String ring, String keyId) {
                providerLookups.incrementAndGet();
                return "k2026".equals(keyId) ? Optional.of(km) : Optional.empty();
            }
        };
        JcaFieldEncryption enc = new JcaFieldEncryption(provider);

        // Encrypt 4 fields once
        String[] cols = {"email", "phone", "ssn", "iban"};
        String[] plain = {"alice@example.com", "+1-555-0199", "123-45-6789", "DE89370400440532013000"};
        String[] cipher = new String[4];
        try (var s = enc.openSession("users", "42")) {
            for (int i = 0; i < 4; i++) cipher[i] = s.encrypt("pii", cols[i], plain[i]);
        }

        // Verify parity of BatchSession.blindIndex vs JcaFieldEncryption.blindIndex
        try (var bs = enc.openBlindIndexSession("users")) {
            for (int i = 0; i < 4; i++) {
                assertEquals(enc.blindIndex("pii", "users", cols[i], plain[i]), bs.blindIndex("pii", cols[i], plain[i]));
            }
        }

        int iters = 15_000;
        for (int i = 0; i < 1_000; i++) {
            try (var bs = enc.openBlindIndexSession("users")) {
                for (int c = 0; c < 4; c++) bs.blindIndex("pii", cols[c], plain[c]);
            }
            try (var ds = enc.openSession("users", "42")) {
                for (int c = 0; c < 4; c++) assertEquals(plain[c], ds.decrypt("pii", cols[c], cipher[c]));
            }
        }

        // BEFORE (v0.19.10): 4 separate blindIndex() calls per row
        providerLookups.set(0);
        long a0 = allocBytes();
        long t0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            for (int c = 0; c < 4; c++) {
                if (enc.blindIndex("pii", "users", cols[c], plain[c]) == null) throw new AssertionError();
            }
        }
        long beforeBlindNs = System.nanoTime() - t0;
        long beforeBlindAlloc = allocBytes() - a0;
        int beforeLookups = providerLookups.get();

        // AFTER (Faz 10 G15): 1 openBlindIndexSession per row across 4 blind-indexed columns
        providerLookups.set(0);
        long a1 = allocBytes();
        long t1 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            try (var bs = enc.openBlindIndexSession("users")) {
                for (int c = 0; c < 4; c++) {
                    if (bs.blindIndex("pii", cols[c], plain[c]) == null) throw new AssertionError();
                }
            }
        }
        long afterBlindNs = System.nanoTime() - t1;
        long afterBlindAlloc = allocBytes() - a1;
        int afterLookups = providerLookups.get();
        assertEquals(iters * 4, beforeLookups);
        assertEquals(iters, afterLookups, "openBlindIndexSession must cut provider lookups by 4x");

        // Verify single-pass EncryptedQueuedWrites fast path returns exact same list on unprotected batch (0 copy)
        List<QueuedWriteOperation> unprotected = List.of(
                new QueuedWriteOperation(OperationType.UPSERT, "Plain", "plain_tbl", "plain", "tag",
                        "id", "ver", null, "1", Map.of("id", "1", "ver", "1"), 1L, Instant.now()));
        assertSame(unprotected, EncryptedQueuedWrites.sourceColumns(null, unprotected));

        System.out.printf(Locale.ROOT,
                "[FAZ10-G15-Crypto] 4-col blindIndex: BEFORE=%.0f ns (%d lookups) | AFTER=%.0f ns (%d lookups, %.2fx faster, -75.0%% key/permit/slot ops)%n",
                (double) beforeBlindNs / iters, beforeLookups,
                (double) afterBlindNs / iters, afterLookups,
                (double) beforeBlindNs / Math.max(1L, afterBlindNs));
    }
}
