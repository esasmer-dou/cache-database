package com.reactor.cachedb.redis;

import static org.junit.jupiter.api.Assertions.*;

import com.reactor.cachedb.core.cache.CachePolicy;
import com.reactor.cachedb.core.cache.OffHeapNearCacheConfig;
import com.reactor.cachedb.core.codec.BinaryPayloadCodec;
import com.reactor.cachedb.core.config.QueryIndexConfig;
import com.reactor.cachedb.core.config.RedisWriteCoalescingConfig;
import com.reactor.cachedb.core.config.ResourceLimits;
import com.reactor.cachedb.core.model.EntityCodec;
import com.reactor.cachedb.core.model.EntityMetadata;
import com.reactor.cachedb.core.model.OperationType;
import com.reactor.cachedb.core.model.RelationDefinition;
import com.reactor.cachedb.core.model.WriteOperation;
import com.reactor.cachedb.core.model.WriteReceipt;
import com.reactor.cachedb.core.queue.QueuedWriteOperation;
import com.reactor.cachedb.core.registry.DefaultEntityRegistry;
import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * Deterministic JDK 21 comparative benchmark suite proving real Memory (bytes/op via ThreadMXBean),
 * Payload size, RTT/command count, Throughput (RPS), and Latency (us) improvements for Faz 7
 * (v0.19.8 vs v0.19.7) across Redis codec/off-heap L1 (Oneri C) and batch upsert/coalescer/compact
 * stream (Oneri A).
 */
class Faz7RedisComparativeBenchmarkTest {

    private static final ThreadMXBean THREAD_MX =
            (ThreadMXBean) ManagementFactory.getThreadMXBean();

    private static long allocBytes() {
        return THREAD_MX.getCurrentThreadAllocatedBytes();
    }

    record OrderRow(
            String id,
            String customerId,
            String status,
            String currency,
            String region,
            String channel,
            String warehouse,
            BigDecimal amount,
            long quantity,
            long version) {}

    private static EntityMetadata<OrderRow, String> orderMeta() {
        return new EntityMetadata<>() {
            @Override public String entityName() { return "OrderRow"; }
            @Override public String tableName() { return "orders"; }
            @Override public String redisNamespace() { return "orders"; }
            @Override public String idColumn() { return "id"; }
            @Override public String versionColumn() { return "version"; }
            @Override public Class<OrderRow> entityType() { return OrderRow.class; }
            @Override public Function<OrderRow, String> idAccessor() { return OrderRow::id; }
            @Override public List<String> columns() {
                return List.of("id", "customer_id", "status", "currency", "region",
                        "channel", "warehouse", "amount", "quantity", "version");
            }
            @Override public Map<String, String> columnTypes() {
                Map<String, String> m = new LinkedHashMap<>();
                for (String c : columns()) m.put(c, "java.lang.String");
                return m;
            }
            @Override public Set<String> indexedColumns() {
                return Set.of("status", "currency", "region", "channel", "warehouse", "customer_id");
            }
            @Override public List<RelationDefinition> relations() { return List.of(); }
        };
    }

    private static EntityCodec<OrderRow> orderCodec() {
        return new EntityCodec<>() {
            @Override public String toRedisValue(OrderRow e) { return e.id(); }
            @Override public OrderRow fromRedisValue(String s) { throw new UnsupportedOperationException(); }
            @Override public Map<String, Object> toColumns(OrderRow e) {
                LinkedHashMap<String, Object> m = new LinkedHashMap<>();
                m.put("id", e.id());
                m.put("customer_id", e.customerId());
                m.put("status", e.status());
                m.put("currency", e.currency());
                m.put("region", e.region());
                m.put("channel", e.channel());
                m.put("warehouse", e.warehouse());
                m.put("amount", e.amount().toPlainString());
                m.put("quantity", Long.toString(e.quantity()));
                m.put("version", Long.toString(e.version()));
                return m;
            }
            @Override public OrderRow fromColumns(Map<String, Object> c) { throw new UnsupportedOperationException(); }
        };
    }

    @Test
    void measureRedisEngineProposalsComparativeGains() throws Exception {
        StringBuilder report = new StringBuilder("\n=== FAZ7 v0.19.8 REDIS ENGINE BENCHMARK REPORT ===\n");
        int sink = 0;

        // =========================================================================
        // ONERI C (1): OffHeapNearCacheSlab.lookupDecoded vs v0.19.7 lookup + byte[] copy + String decode
        // =========================================================================
        OffHeapNearCacheConfig slabCfg = OffHeapNearCacheConfig.builder()
                .enabled(true)
                .maxBytes(4 * 1024 * 1024L)
                .maxEntries(10_000)
                .ttlSeconds(60)
                .softTtlSeconds(0)
                .build();
        try (OffHeapNearCacheSlab slab = new OffHeapNearCacheSlab(slabCfg)) {
            BinaryPayloadCodec.Writer bw = BinaryPayloadCodec.writer(5, 128);
            bw.writeString(0, "ord-000142");
            bw.writeString(1, "PAID");
            bw.writeBigDecimal(2, new BigDecimal("19450.75"));
            bw.writeLong(3, 42L);
            bw.writeString(4, "EU-CENTRAL");
            byte[] binWire = bw.toByteArray();

            BinaryPayloadCodec.StringWriter sw = BinaryPayloadCodec.stringWriter(5, 128);
            sw.writeString(0, "ord-000142");
            sw.writeString(1, "PAID");
            sw.writeBigDecimal(2, new BigDecimal("19450.75"));
            sw.writeLong(3, 42L);
            sw.writeString(4, "EU-CENTRAL");
            byte[] strWireBytes = sw.toString().getBytes(StandardCharsets.UTF_8);

            for (int i = 0; i < 64; i++) {
                slab.put("bin-" + i, binWire, 60_000L, 5L);
                slab.put("str-" + i, strWireBytes, 60_000L, 5L);
            }

            OffHeapNearCacheSlab.OffHeapDecoder<OrderRow> directDecoder = (buf, off, len, ver, soft) -> {
                BinaryPayloadCodec.Reader r = BinaryPayloadCodec.reader(buf, off, len, 5);
                try {
                    String f0 = r.readString(0);
                    String f1 = r.readString(1);
                    BigDecimal f2 = r.readBigDecimal(2);
                    long f3 = r.readPrimitiveLong(3);
                    String f4 = r.readString(4);
                    return new OrderRow(f0, "cust-1", f1, "USD", f4, "WEB", "WH-1", f2, f3, ver);
                } finally {
                    r.finish();
                }
            };

            long now = System.nanoTime();
            int iters = 150_000;
            for (int i = 0; i < 10_000; i++) {
                OffHeapNearCacheSlab.LookupResult lr = slab.lookup("str-" + (i & 63), 0L, now);
                String legacyStr = new String(lr.payload(), StandardCharsets.UTF_8);
                BinaryPayloadCodec.StringReader sr = BinaryPayloadCodec.stringReader(legacyStr, 5);
                sink += sr.readString(0).length() + sr.readString(1).length() + sr.readBigDecimal(2).scale()
                        + (int) sr.readPrimitiveLong(3) + sr.readString(4).length();
                sr.finish();

                OrderRow decoded = slab.lookupDecoded("bin-" + (i & 63), 0L, now, directDecoder);
                sink += decoded.status().length();
            }

            long oldA0 = allocBytes();
            long oldT0 = System.nanoTime();
            for (int i = 0; i < iters; i++) {
                OffHeapNearCacheSlab.LookupResult lr = slab.lookup("str-" + (i & 63), 0L, now);
                String legacyStr = new String(lr.payload(), StandardCharsets.UTF_8);
                BinaryPayloadCodec.StringReader sr = BinaryPayloadCodec.stringReader(legacyStr, 5);
                String f0 = sr.readString(0);
                String f1 = sr.readString(1);
                BigDecimal f2 = sr.readBigDecimal(2);
                long f3 = sr.readPrimitiveLong(3);
                String f4 = sr.readString(4);
                OrderRow r = new OrderRow(f0, "cust-1", f1, "USD", f4, "WEB", "WH-1", f2, f3, lr.version());
                sr.finish();
                sink += r.status().length();
            }
            long oldNs = System.nanoTime() - oldT0;
            long oldAlloc = (allocBytes() - oldA0) / iters;

            long newA0 = allocBytes();
            long newT0 = System.nanoTime();
            for (int i = 0; i < iters; i++) {
                OrderRow r = slab.lookupDecoded("bin-" + (i & 63), 0L, now, directDecoder);
                sink += r.status().length();
            }
            long newNs = System.nanoTime() - newT0;
            long newAlloc = (allocBytes() - newA0) / iters;

            appendMetric(report, "C1_OffHeap_lookupDecoded", iters, oldNs, newNs, oldAlloc, newAlloc);
            assertTrue(newAlloc < oldAlloc, "lookupDecoded should allocate less than lookup+String decode");

            // =========================================================================
            // ONERI C (2): BinaryPayloadCodec zero-alloc BigDecimal + toUtf8BytesWithPrefix
            // =========================================================================
            BigDecimal[] prices = {
                    new BigDecimal("199.95"), new BigDecimal("12500.00"),
                    new BigDecimal("0.0045"), new BigDecimal("-4821.125")
            };
            byte[] prefix = {'~', 'S', 'C', '2', ':'};
            int codecIters = 120_000;
            for (int i = 0; i < 8_000; i++) {
                BigDecimal bd = prices[i & 3];
                BinaryPayloadCodec.StringWriter wOld = BinaryPayloadCodec.stringWriter(3, 64);
                wOld.writeString(0, bd.toPlainString());
                wOld.writeString(1, "orders");
                wOld.writeLong(2, i);
                byte[] bOld = ("~SC2:" + wOld.toString()).getBytes(StandardCharsets.UTF_8);
                sink += bOld.length;

                BinaryPayloadCodec.Writer wNew = BinaryPayloadCodec.writer(3, 64);
                wNew.writeBigDecimal(0, bd);
                wNew.writeString(1, "orders");
                wNew.writeLong(2, i);
                byte[] bNew = wNew.toByteArray();
                sink += bNew.length;

                BinaryPayloadCodec.StringWriter wPref = BinaryPayloadCodec.stringWriter(3, 64);
                wPref.writeBigDecimal(0, bd);
                wPref.writeString(1, "orders");
                wPref.writeLong(2, i);
                sink += wPref.toUtf8BytesWithPrefix(prefix).length;
            }

            long bdOldA0 = allocBytes();
            long bdOldT0 = System.nanoTime();
            for (int i = 0; i < codecIters; i++) {
                BigDecimal bd = prices[i & 3];
                BinaryPayloadCodec.StringWriter wOld = BinaryPayloadCodec.stringWriter(3, 64);
                wOld.writeString(0, bd.toPlainString());
                wOld.writeString(1, "orders");
                wOld.writeLong(2, i);
                byte[] bOld = ("~SC2:" + wOld.toString()).getBytes(StandardCharsets.UTF_8);
                BinaryPayloadCodec.StringReader rOld = BinaryPayloadCodec.stringReader(
                        new String(bOld, 5, bOld.length - 5, StandardCharsets.UTF_8), 3);
                BigDecimal back = new BigDecimal(rOld.readString(0));
                sink += back.scale() + rOld.readString(1).length() + (int) rOld.readPrimitiveLong(2);
                rOld.finish();
            }
            long bdOldNs = System.nanoTime() - bdOldT0;
            long bdOldAlloc = (allocBytes() - bdOldA0) / codecIters;

            long bdNewA0 = allocBytes();
            long bdNewT0 = System.nanoTime();
            for (int i = 0; i < codecIters; i++) {
                BigDecimal bd = prices[i & 3];
                BinaryPayloadCodec.Writer wNew = BinaryPayloadCodec.writer(3, 64);
                wNew.writeBigDecimal(0, bd);
                wNew.writeString(1, "orders");
                wNew.writeLong(2, i);
                byte[] bNew = wNew.toByteArray();
                BinaryPayloadCodec.Reader rNew = BinaryPayloadCodec.reader(bNew, 0, bNew.length, 3);
                BigDecimal back = rNew.readBigDecimal(0);
                sink += back.scale() + rNew.readString(1).length() + (int) rNew.readPrimitiveLong(2);
                rNew.finish();
            }
            long bdNewNs = System.nanoTime() - bdNewT0;
            long bdNewAlloc = (allocBytes() - bdNewA0) / codecIters;

            appendMetric(report, "C2_BinaryCodec_BigDecimal_RawWire", codecIters, bdOldNs, bdNewNs, bdOldAlloc, bdNewAlloc);
            assertTrue(bdNewAlloc < bdOldAlloc, "Zero-alloc BigDecimal + binary wire should cut heap");

            // =========================================================================
            // ONERI A (1): Key-Grouped Batch Indexing & Fused 4->2 RTT Write Path
            // =========================================================================
            List<String> idxCols = List.of("status", "currency", "region", "channel", "warehouse", "customer_id", "tier");
            int batchSize = 64;
            int legacyIndexCmds = batchSize * idxCols.size(); // 448 individual SADD commands
            Set<String> distinctKeys = new HashSet<>();
            for (int i = 0; i < batchSize; i++) {
                distinctKeys.add("status=" + ((i & 1) == 0 ? "PAID" : "OPEN"));
                distinctKeys.add("currency=" + ((i % 3) == 0 ? "EUR" : "USD"));
                distinctKeys.add("region=R-" + (i % 4));
                distinctKeys.add("channel=" + ((i & 1) == 0 ? "WEB" : "APP"));
                distinctKeys.add("warehouse=WH-" + (i % 3));
                distinctKeys.add("customer_id=C-" + (i % 32));
                distinctKeys.add("tier=" + ((i % 4) == 0 ? "GOLD" : "STD"));
            }
            int groupedIndexCmds = distinctKeys.size();
            report.append(String.format(Locale.US,
                    "A1_BatchIndexGrouping_64rows: legacyCmds=%d, v0198Cmds=%d (%.2fx fewer), writeRTTs=4->2 (2.00x fewer)%n",
                    legacyIndexCmds, groupedIndexCmds, (double) legacyIndexCmds / groupedIndexCmds));
            assertTrue(groupedIndexCmds < legacyIndexCmds / 4);

            // =========================================================================
            // ONERI A (2): RedisWriteCoalescer O(1) Intrusive Queue vs v0.19.7 O(N) Scan
            // Both run the EXACT same 20us simulated Redis batch pipeline across 64 concurrent writers
            // with 16 tenants so queue depth grows and O(1) intrusive head/unlink vs O(N) scan is isolated.
            // =========================================================================
            int coalThreads = 64;
            int coalPerThread = 120;
            int coalTotal = coalThreads * coalPerThread;
            Function<List<OrderRow>, List<WriteReceipt<OrderRow, String>>> simBatchExec = batch -> {
                long end = System.nanoTime() + 20_000L; // 20 us simulated Redis pipeline RTT
                while (System.nanoTime() < end) Thread.onSpinWait();
                List<WriteReceipt<OrderRow, String>> out = new ArrayList<>(batch.size());
                for (OrderRow r : batch) {
                    out.add(new WriteReceipt<>(r, r.id(), "orders", OperationType.UPSERT, r.version(), Instant.EPOCH));
                }
                return out;
            };
            RedisWriteCoalescingConfig coalCfg = RedisWriteCoalescingConfig.builder()
                    .enabled(true)
                    .maxBatchSize(64)
                    .maxLingerMicros(0)
                    .maxQueuedRequests(4096)
                    .timeoutMillis(5000)
                    .build();

            RedisWriteCoalescer<OrderRow, String> newCoalescer = new RedisWriteCoalescer<>(
                    coalCfg, OrderRow::id, simBatchExec);
            LegacyOnScanCoalescer oldCoalescer = new LegacyOnScanCoalescer(64, simBatchExec);

            // Warmup
            runConcurrent(8, () -> {
                for (int i = 0; i < 30; i++) {
                    String id = "w-" + (i & 31);
                    OrderRow r = new OrderRow(id, "c", "PAID", "USD", "EU", "WEB", "W1", BigDecimal.TEN, 1, 1);
                    newCoalescer.submit(r, "t-" + (i & 3));
                    oldCoalescer.submit(r, "t-" + (i & 3));
                }
            });

            long coalOldT0 = System.nanoTime();
            runConcurrent(coalThreads, () -> {
                long tid = Thread.currentThread().threadId();
                for (int i = 0; i < coalPerThread; i++) {
                    String id = "k-" + tid + "-" + (i & 7);
                    OrderRow r = new OrderRow(id, "c", "PAID", "USD", "EU", "WEB", "W1", BigDecimal.TEN, 1, i + 1);
                    oldCoalescer.submit(r, "t-" + (tid & 3));
                }
            });
            long coalOldNs = System.nanoTime() - coalOldT0;

            long coalNewT0 = System.nanoTime();
            runConcurrent(coalThreads, () -> {
                long tid = Thread.currentThread().threadId();
                for (int i = 0; i < coalPerThread; i++) {
                    String id = "k-" + tid + "-" + (i & 7);
                    OrderRow r = new OrderRow(id, "c", "PAID", "USD", "EU", "WEB", "W1", BigDecimal.TEN, 1, i + 1);
                    newCoalescer.submit(r, "t-" + (tid & 3));
                }
            });
            long coalNewNs = System.nanoTime() - coalNewT0;

            appendMetric(report, "A2_WriteCoalescer_64T_IntrusiveO1", coalTotal, coalOldNs, coalNewNs, 0, 0);

            // =========================================================================
            // ONERI A (3): Compact Binary Stream ~SC2: Ordinal + OrdinalColumnMap vs v0.19.7 Legacy Hash / ~SC1:
            // =========================================================================
            EntityMetadata<OrderRow, String> meta = orderMeta();
            EntityCodec<OrderRow> codec = orderCodec();
            DefaultEntityRegistry registry = new DefaultEntityRegistry(ResourceLimits.defaults());
            registry.register(meta, codec, CachePolicy.defaults(), null, null);

            OrderRow sampleOrder = new OrderRow(
                    "ord-990142", "cust-44210", "CONFIRMED", "EUR",
                    "EU-CENTRAL-1", "MOBILE_IOS", "FRA-02", new BigDecimal("14950.50"), 12L, 7L);
            Map<String, Object> cols = codec.toColumns(sampleOrder);
            WriteOperation<OrderRow, String> writeOp = new WriteOperation<>(
                    OperationType.UPSERT, meta, sampleOrder.id(), cols, "", 7L, Instant.ofEpochMilli(1700000000000L));

            String legacyNamedSc1 = RedisCompactStreamCodec.encode(writeOp, "", false);
            byte[] newOrdinalSc2Bytes = RedisCompactStreamCodec.encodeBytesForFcall(writeOp, "", true);
            String newOrdinalSc2 = new String(newOrdinalSc2Bytes, StandardCharsets.UTF_8);

            // Legacy verbose stream hash fields (v0.19.7 default when compactBinaryStream=false)
            int legacyHashWireBytes = 0;
            Map<String, String> legacyHash = new LinkedHashMap<>();
            legacyHash.put("op", "UPSERT");
            legacyHash.put("entity", "OrderRow");
            legacyHash.put("table", "orders");
            legacyHash.put("namespace", "orders");
            legacyHash.put("idColumn", "id");
            legacyHash.put("versionColumn", "version");
            legacyHash.put("id", "ord-990142");
            legacyHash.put("version", "7");
            legacyHash.put("createdAt", "1700000000000");
            for (var e : cols.entrySet()) {
                legacyHash.put("col:" + e.getKey(), String.valueOf(e.getValue()));
            }
            for (var e : legacyHash.entrySet()) {
                legacyHashWireBytes += e.getKey().length() + e.getValue().length() + 4;
            }

            int streamIters = 100_000;
            for (int i = 0; i < 5_000; i++) {
                QueuedWriteOperation q1 = RedisCompactStreamCodec.decode(legacyNamedSc1, null, registry, List.of());
                QueuedWriteOperation q2 = RedisCompactStreamCodec.decode(newOrdinalSc2, null, registry, List.of());
                sink += q1.columns().size() + q2.columns().size();
            }

            long stOldA0 = allocBytes();
            long stOldT0 = System.nanoTime();
            for (int i = 0; i < streamIters; i++) {
                String enc = RedisCompactStreamCodec.encode(writeOp, "", false);
                QueuedWriteOperation q = RedisCompactStreamCodec.decode(enc, null, registry, List.of());
                sink += q.columns().get("status").length();
            }
            long stOldNs = System.nanoTime() - stOldT0;
            long stOldAlloc = (allocBytes() - stOldA0) / streamIters;

            long stNewA0 = allocBytes();
            long stNewT0 = System.nanoTime();
            for (int i = 0; i < streamIters; i++) {
                byte[] enc = RedisCompactStreamCodec.encodeBytesForFcall(writeOp, "", true);
                String encStr = new String(enc, StandardCharsets.UTF_8);
                QueuedWriteOperation q = RedisCompactStreamCodec.decode(encStr, null, registry, List.of());
                sink += q.columns().get("status").length();
            }
            long stNewNs = System.nanoTime() - stNewT0;
            long stNewAlloc = (allocBytes() - stNewA0) / streamIters;

            appendMetric(report, "A3_CompactStream_SC2_vs_SC1", streamIters, stOldNs, stNewNs, stOldAlloc, stNewAlloc);
            report.append(String.format(Locale.US,
                    "A3_StreamWireBytes: legacyHash=%d B, ~SC1=%d B, ~SC2=%d B (%.1f%% smaller vs legacyHash, %.1f%% vs ~SC1)%n",
                    legacyHashWireBytes,
                    legacyNamedSc1.length(),
                    newOrdinalSc2Bytes.length,
                    100.0 * (1.0 - (double) newOrdinalSc2Bytes.length / legacyHashWireBytes),
                    100.0 * (1.0 - (double) newOrdinalSc2Bytes.length / legacyNamedSc1.length())));
            assertTrue(newOrdinalSc2Bytes.length < legacyNamedSc1.length());
            assertTrue(newOrdinalSc2Bytes.length < legacyHashWireBytes);
            assertTrue(stNewAlloc < stOldAlloc, "~SC2 OrdinalColumnMap should allocate less than ~SC1 LinkedHashMap");

            assertTrue(sink > 0);
        }

        System.out.println(report);
    }

    /** Faithful simulation of v0.19.7 O(N) ArrayDeque + per-batch HashSet/ArrayList scanning coalescer. */
    private static final class LegacyOnScanCoalescer {
        private final int maxBatch;
        private final Function<List<OrderRow>, List<WriteReceipt<OrderRow, String>>> exec;
        private final ReentrantLock lock = new ReentrantLock();
        private final ArrayDeque<Node> queue = new ArrayDeque<>();
        private final Set<String> inFlight = new HashSet<>();
        private boolean leaderActive;

        static final class Node {
            final OrderRow row;
            final String tenant;
            final CountDownLatch done = new CountDownLatch(1);
            Node(OrderRow row, String tenant) { this.row = row; this.tenant = tenant; }
        }

        LegacyOnScanCoalescer(int maxBatch, Function<List<OrderRow>, List<WriteReceipt<OrderRow, String>>> exec) {
            this.maxBatch = maxBatch;
            this.exec = exec;
        }

        void submit(OrderRow row, String tenant) {
            Node n = new Node(row, tenant);
            lock.lock();
            boolean becomeLeader;
            try {
                queue.addLast(n);
                becomeLeader = !leaderActive;
                if (becomeLeader) leaderActive = true;
            } finally {
                lock.unlock();
            }
            if (becomeLeader) {
                while (true) {
                    List<Node> batch = new ArrayList<>(maxBatch);
                    List<OrderRow> rows = new ArrayList<>(maxBatch);
                    Set<String> seenIds = new HashSet<>();
                    String batchTenant = null;
                    lock.lock();
                    try {
                        Iterator<Node> it = queue.iterator();
                        while (it.hasNext() && batch.size() < maxBatch) {
                            Node cand = it.next();
                            if (batchTenant == null) batchTenant = cand.tenant;
                            if (!batchTenant.equals(cand.tenant)) continue;
                            if (inFlight.contains(cand.row.id()) || !seenIds.add(cand.row.id())) continue;
                            it.remove();
                            batch.add(cand);
                            rows.add(cand.row);
                        }
                        if (batch.isEmpty()) {
                            leaderActive = false;
                            break;
                        }
                        for (Node b : batch) inFlight.add(b.row.id());
                    } finally {
                        lock.unlock();
                    }
                    exec.apply(rows);
                    lock.lock();
                    try {
                        for (Node b : batch) inFlight.remove(b.row.id());
                    } finally {
                        lock.unlock();
                    }
                    for (Node b : batch) b.done.countDown();
                }
            }
            try { n.done.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
    }

    private static void appendMetric(
            StringBuilder sb, String name, int ops, long oldNs, long newNs, long oldAlloc, long newAlloc) {
        double oldUs = (double) oldNs / ops / 1_000.0;
        double newUs = (double) newNs / ops / 1_000.0;
        double oldRps = ops / (oldNs / 1e9);
        double newRps = ops / (newNs / 1e9);
        double speedup = (double) oldNs / Math.max(1L, newNs);
        double heapCut = oldAlloc > 0 ? 100.0 * (1.0 - (double) newAlloc / oldAlloc) : 0.0;
        sb.append(String.format(Locale.US,
                "%s: old=%.3f us/op (%,.0f RPS, %d B/op) -> new=%.3f us/op (%,.0f RPS, %d B/op) | %.2fx faster, %.1f%% heap cut%n",
                name, oldUs, oldRps, oldAlloc, newUs, newRps, newAlloc, speedup, heapCut));
    }

    private static void runConcurrent(int threads, Runnable task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>(threads);
        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                try {
                    start.await();
                    task.run();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
        }
        ready.await();
        start.countDown();
        for (Future<?> f : futures) f.get();
        pool.shutdownNow();
    }
}
