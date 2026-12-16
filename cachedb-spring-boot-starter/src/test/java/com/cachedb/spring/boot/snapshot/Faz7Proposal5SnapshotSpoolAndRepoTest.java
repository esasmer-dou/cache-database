package com.reactor.cachedb.spring.boot.snapshot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.reactor.cachedb.core.model.SourceMapping;
import com.reactor.cachedb.core.model.SourceValues;
import com.reactor.cachedb.redis.RedisClientOperations;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import redis.clients.jedis.UnifiedJedis;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies Faz 7 Proposal 5 (Öneri E — Fast Snapshots):
 * - Buffered SnapshotSpool writes & 64 KiB read-ahead across compressed & uncompressed roots
 * - DirectRowDecoder zero-Map JDBC reading in SnapshotJdbcReader
 * - Single-ID fast path & ZRANGE WITHSCORES + batched HMGET/MGET Lua in RedisSnapshotRepository
 */
class Faz7Proposal5SnapshotSpoolAndRepoTest {

    record Root(String id, String body) {}

    @Test
    void snapshotSpoolBufferedCompressedAndUncompressedReadAheadRoundTrips(@TempDir Path dir) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        List<Root> roots = new ArrayList<>();
        for (int i = 0; i < 300; i++) {
            roots.add(new Root("r-" + i, "payload-content-repeated-".repeat(12) + i));
        }

        SnapshotSource<Root> source = new SnapshotSource<>("roots", "SELECT id, body FROM roots", m -> null);
        for (int threshold : new int[]{0, 64}) {
            SnapshotPlan<Root, String> plan = new SnapshotPlan<>(
                    "roots",
                    source,
                    Root::id,
                    List.of(source),
                    String.class,
                    rows -> root -> List.of(root.body()))
                    .withContentReuse()
                    .withSpoolCompression(threshold);
            SnapshotRows snapshotRows = new SnapshotRows(Map.of(source, roots));

            try (SnapshotSpool spool = new SnapshotSpool(dir)) {
                spool.prepare(plan, snapshotRows, mapper, () -> {});
                assertEquals(300, spool.entries().size());
                for (int i = 0; i < 300; i++) {
                    SnapshotSpool.Entry entry = spool.entries().get(i);
                    assertEquals("r-" + i, entry.id());
                    assertNotNull(entry.contentDigest());
                    if (threshold > 0) {
                        assertTrue(entry.storedBytes() < entry.bytes(), "Expected compressed spool entry");
                    }
                    String readBack = spool.read(entry, () -> {});
                    assertEquals("[\"" + roots.get(i).body() + "\"]", readBack);
                }
            }
        }
    }

    @Test
    void snapshotJdbcReaderUsesDirectRowDecoderWithoutMapWrapper() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:faz7_snap_direct_" + UUID.randomUUID() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE items (id VARCHAR(32), body VARCHAR(128))");
            for (int i = 1; i <= 50; i++) {
                st.execute("INSERT INTO items VALUES ('id-" + i + "', 'val-" + i + "')");
            }
        }

        AtomicInteger directCalls = new AtomicInteger();
        SourceMapping.DirectRowDecoder<Root> decoder = new SourceMapping.DirectRowDecoder<>() {
            @Override public Root apply(Map<String, Object> row) {
                throw new AssertionError("DirectRowDecoder must bypass Map row wrapper!");
            }
            @Override public int[] resolveOrdinals(String[] columnLabels) {
                int idIdx = -1, bodyIdx = -1;
                for (int i = 0; i < columnLabels.length; i++) {
                    if ("id".equalsIgnoreCase(columnLabels[i])) idIdx = i;
                    else if ("body".equalsIgnoreCase(columnLabels[i])) bodyIdx = i;
                }
                return new int[]{idIdx, bodyIdx};
            }
            @Override public Root decodeRow(Object[] values, int[] ordinals) {
                directCalls.incrementAndGet();
                return new Root(
                        SourceValues.convert(values[ordinals[0]], "id", String.class),
                        SourceValues.convert(values[ordinals[1]], "body", String.class));
            }
        };

        SnapshotSource<Root> source = new SnapshotSource<>("items", "SELECT id, body FROM items", decoder);
        SnapshotPlan<Root, String> plan = new SnapshotPlan<>(
                "items",
                source,
                Root::id,
                List.of(source),
                String.class,
                rows -> root -> List.of(root.body()));

        SnapshotRows rows = SnapshotJdbcReader.read(ds, plan, SnapshotSettings.defaults(), () -> {});
        assertEquals(50, rows.get(source).size());
        assertEquals(50, directCalls.get());
    }

    @Test
    void redisSnapshotRepositoryUsesBatchedHmgetAndSingleIdFastPath() {
        AtomicReference<String> capturedScript = new AtomicReference<>();
        String gen = UUID.randomUUID().toString();
        RedisClientOperations fakeRedis = new RedisClientOperations() {
            @Override public UnifiedJedis commands() { throw new UnsupportedOperationException(); }
            @Override public Object eval(String script, List<String> keys, List<String> args) {
                capturedScript.set(script);
                if (args.size() == 3) {
                    return List.of(gen, "1700000000000", args.get(2), "FOUND", "1700000000000", "[\"ok\"]");
                }
                return List.of(gen, "1700000000000", "1", "r1", "1700000000000", "[\"v1\"]", "10");
            }
            @Override public void close() {}
        };

        RedisSnapshotRepository repo = new RedisSnapshotRepository(fakeRedis, "snap:orders", true, null);
        SnapshotLookup<String> single = repo.lookupRaw("r1");
        assertTrue(single.isPresent());
        assertEquals("[\"ok\"]", single.rawPayload());
        assertTrue(capturedScript.get().contains("HMGET"), "MULTI_POINT must batch via HMGET");
        assertTrue(capturedScript.get().contains("MGET"), "MULTI_POINT must batch content via MGET");

        var page = repo.findPage("p1", com.reactor.cachedb.core.repository.WindowRequest.first(10));
        assertEquals(1, page.items().size());
        assertTrue(capturedScript.get().contains("WITHSCORES"), "PAGE must use ZRANGE WITHSCORES");
        assertTrue(capturedScript.get().contains("HMGET"), "PAGE must batch payloads/times via HMGET");
    }

    @Test
    void benchmarkDirectRowDecoderVsMapWrapper() throws Exception {
        com.sun.management.ThreadMXBean mx =
                (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:faz7_snap_bench_" + UUID.randomUUID() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        int rowCount = 2_000;
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE items (id VARCHAR(32), body VARCHAR(128))");
            try (var ps = c.prepareStatement("INSERT INTO items VALUES (?, ?)")) {
                for (int i = 1; i <= rowCount; i++) {
                    ps.setString(1, "id-" + i);
                    ps.setString(2, "snapshot-item-body-" + i);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
        }
        SnapshotSource<Root> mapSource = new SnapshotSource<>("items", "SELECT id, body FROM items",
                row -> new Root(String.valueOf(row.get("id")), String.valueOf(row.get("body"))));
        SnapshotPlan<Root, String> mapPlan = new SnapshotPlan<>(
                "items", mapSource, Root::id, List.of(mapSource), String.class, rows -> r -> List.of(r.body()));

        SourceMapping.DirectRowDecoder<Root> direct = new SourceMapping.DirectRowDecoder<>() {
            @Override public Root apply(Map<String, Object> row) { throw new AssertionError(); }
            @Override public int[] resolveOrdinals(String[] labels) {
                int a = -1, b = -1;
                for (int i = 0; i < labels.length; i++) {
                    if ("id".equalsIgnoreCase(labels[i])) a = i;
                    else if ("body".equalsIgnoreCase(labels[i])) b = i;
                }
                return new int[]{a, b};
            }
            @Override public Root decodeRow(Object[] values, int[] ord) {
                return new Root(
                        SourceValues.convert(values[ord[0]], "id", String.class),
                        SourceValues.convert(values[ord[1]], "body", String.class));
            }
        };
        SnapshotSource<Root> directSource = new SnapshotSource<>("items", "SELECT id, body FROM items", direct);
        SnapshotPlan<Root, String> directPlan = new SnapshotPlan<>(
                "items", directSource, Root::id, List.of(directSource), String.class, rows -> r -> List.of(r.body()));

        // Warmup
        for (int i = 0; i < 10; i++) {
            assertEquals(rowCount, SnapshotJdbcReader.read(ds, mapPlan, SnapshotSettings.defaults(), () -> {}).get(mapSource).size());
            assertEquals(rowCount, SnapshotJdbcReader.read(ds, directPlan, SnapshotSettings.defaults(), () -> {}).get(directSource).size());
        }
        int runs = 40;
        long oldA0 = mx.getCurrentThreadAllocatedBytes();
        long oldT0 = System.nanoTime();
        for (int i = 0; i < runs; i++) {
            SnapshotJdbcReader.read(ds, mapPlan, SnapshotSettings.defaults(), () -> {});
        }
        long oldNs = System.nanoTime() - oldT0;
        long oldAllocPerRow = (mx.getCurrentThreadAllocatedBytes() - oldA0) / (runs * rowCount);

        long newA0 = mx.getCurrentThreadAllocatedBytes();
        long newT0 = System.nanoTime();
        for (int i = 0; i < runs; i++) {
            SnapshotJdbcReader.read(ds, directPlan, SnapshotSettings.defaults(), () -> {});
        }
        long newNs = System.nanoTime() - newT0;
        long newAllocPerRow = (mx.getCurrentThreadAllocatedBytes() - newA0) / (runs * rowCount);

        int totalRows = runs * rowCount;
        System.out.printf(Locale.US,
                "E4_SnapshotJdbc_DirectRowDecoder: old=%.3f us/row (%,.0f rows/s, %d B/row) -> new=%.3f us/row (%,.0f rows/s, %d B/row) | %.2fx faster, %.1f%% heap cut%n",
                (double) oldNs / totalRows / 1_000.0, totalRows / (oldNs / 1e9), oldAllocPerRow,
                (double) newNs / totalRows / 1_000.0, totalRows / (newNs / 1e9), newAllocPerRow,
                (double) oldNs / Math.max(1L, newNs),
                100.0 * (1.0 - (double) newAllocPerRow / Math.max(1L, oldAllocPerRow)));
        assertTrue(newAllocPerRow < oldAllocPerRow, "DirectRowDecoder should allocate less per row than Map wrapper");
    }
}
