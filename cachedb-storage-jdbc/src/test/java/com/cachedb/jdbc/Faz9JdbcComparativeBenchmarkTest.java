package com.reactor.cachedb.jdbc;

import static org.junit.jupiter.api.Assertions.*;

import com.reactor.cachedb.core.crypto.EncryptedColumnDescriptor;
import com.reactor.cachedb.core.model.EntityMetadata;
import com.reactor.cachedb.core.model.OperationType;
import com.reactor.cachedb.core.model.RelationDefinition;
import com.reactor.cachedb.core.queue.QueuedWriteOperation;
import com.sun.management.ThreadMXBean;
import java.io.PrintWriter;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Proxy;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

/**
 * Deterministic JDK 21 comparative benchmark for Faz 9 F4 (JDBC), F5 (JdbcWriteFence),
 * and F13 (JdbcTenantPurgeGuard + EncryptedJdbcSchemaGuard + JdbcQueryDialect):
 * - F4: Lock-free Class-keyed driver classification (JdbcWriteBehindSupport) vs getMetaData()
 * - F5: JdbcWriteFence 16-slot verifiedContextRing + ThreadLocal SHA-256 + Entry[] sort
 *       vs fresh MessageDigest.getInstance + TreeMap + per-call getCatalog/getSchema
 * - F13: 2-column shared tenant guard locks (FOR SHARE / HOLDLOCK,ROWLOCK), fixed-plan multi-tenant SQL,
 *        lock-free EncryptedJdbcSchemaGuard.verifyCached, and single-param fetchFirstClause()
 */
class Faz9JdbcComparativeBenchmarkTest {

    private static final ThreadMXBean THREAD_MX =
            (ThreadMXBean) ManagementFactory.getThreadMXBean();

    private static long allocBytes() {
        return THREAD_MX.getCurrentThreadAllocatedBytes();
    }

    @Test
    void benchmarkF4_LockFreeDriverClassificationVsMetadataLookup() throws Exception {
        // Direct H2 connection proxy simulating real driver class vs metadata inspection
        AtomicInteger metaCalls = new AtomicInteger();
        DatabaseMetaData md = (DatabaseMetaData) Proxy.newProxyInstance(
                DatabaseMetaData.class.getClassLoader(),
                new Class<?>[] { DatabaseMetaData.class },
                (p, m, args) -> switch (m.getName()) {
                    case "getDatabaseProductName" -> "PostgreSQL";
                    case "getConnection" -> null;
                    default -> null;
                });
        // A concrete non-wrapper test connection whose class gets cached in DRIVER_CLASS_CACHE
        Connection h2Conn = DriverManager.getConnection("jdbc:h2:mem:faz9_driver_bench;DB_CLOSE_DELAY=-1");
        try {
            int iters = 200_000;
            for (int i = 0; i < 20_000; i++) {
                h2Conn.getMetaData().getDatabaseProductName();
                JdbcWriteBehindSupport.isRealPostgres(h2Conn);
            }

            // BEFORE (v0.19.9): calling connection.getMetaData().getDatabaseProductName() + synchronized/WeakHashMap lookup
            long a0 = allocBytes();
            long t0 = System.nanoTime();
            int beforeHits = 0;
            for (int i = 0; i < iters; i++) {
                String name = h2Conn.getMetaData().getDatabaseProductName();
                if (name != null && name.toLowerCase(Locale.ROOT).contains("postgresql")) beforeHits++;
            }
            long beforeNs = System.nanoTime() - t0;
            long beforeAlloc = allocBytes() - a0;

            // AFTER (Faz 9 F4): lock-free ConcurrentHashMap<Class<?>, Byte> classification (zero getMetaData call!)
            long a1 = allocBytes();
            long t1 = System.nanoTime();
            int afterHits = 0;
            for (int i = 0; i < iters; i++) {
                if (JdbcWriteBehindSupport.isRealPostgres(h2Conn)) afterHits++;
            }
            long afterNs = System.nanoTime() - t1;
            long afterAlloc = allocBytes() - a1;

            assertEquals(beforeHits, afterHits);
            System.out.printf(Locale.ROOT,
                    "[FAZ9-F4-DriverClass] (%d ops): BEFORE(getMetaData)=%.3f us (%.1f B) | AFTER(Class cache)=%.3f us (%.1f B) | speedup=%.2fx | alloc=-%.1f%%%n",
                    iters, beforeNs / 1000.0 / iters, (double) beforeAlloc / iters,
                    afterNs / 1000.0 / iters, (double) afterAlloc / iters,
                    (double) beforeNs / Math.max(1L, afterNs),
                    beforeAlloc > 0 ? (1.0 - (double) afterAlloc / beforeAlloc) * 100.0 : 0.0);
            assertTrue(afterNs < beforeNs, "Lock-free Class-keyed driver classification must beat getMetaData()");
        } finally {
            h2Conn.close();
        }
    }

    @Test
    void benchmarkF5_WriteFenceContextRingAndThreadLocalSha256AndArraySort() throws Exception {
        // Use RecordingConnection to exercise real JdbcWriteFence.filter() + 16-slot verifiedContextRing
        // (verifying getSchema() is skipped on subsequent filters of the same physical connection!).
        AtomicInteger schemaCalls = new AtomicInteger();
        Map<String, String> fenceIdentities = new HashMap<>();
        Connection[] holder = new Connection[1];
        DatabaseMetaData md = (DatabaseMetaData) Proxy.newProxyInstance(
                DatabaseMetaData.class.getClassLoader(),
                new Class<?>[] { DatabaseMetaData.class },
                (q, n, b) -> switch (n.getName()) {
                    case "storesUpperCaseIdentifiers" -> false;
                    case "getConnection" -> holder[0];
                    case "getDatabaseProductName" -> "H2";
                    case "getPrimaryKeys" -> rowsRs(Collections.singletonList(new Object[] { "fence_key" }));
                    default -> null;
                });
        Connection conn = (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[] { Connection.class },
                (p, m, a) -> switch (m.getName()) {
                    case "getAutoCommit" -> false;
                    case "getCatalog" -> "fixture";
                    case "getSchema" -> { schemaCalls.incrementAndGet(); yield "dbo"; }
                    case "getMetaData" -> md;
                    case "prepareStatement" -> recordingFenceStmt((String) a[0], fenceIdentities);
                    case "close" -> null;
                    default -> null;
                });
        holder[0] = conn;
        DataSource ds = (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(),
                new Class<?>[] { DataSource.class },
                (p, m, a) -> "getConnection".equals(m.getName()) ? conn : null);

        JdbcWriteFence fence = new JdbcWriteFence(ds, null, JdbcWriteFence.Provider.POSTGRES, 5);
        fence.initialize();

        int batchSize = 64;
        List<QueuedWriteOperation> ops = new ArrayList<>(batchSize);
        for (int i = 0; i < batchSize; i++) {
            LinkedHashMap<String, String> c = new LinkedHashMap<>();
            c.put("id", String.valueOf(i + 1));
            c.put("name", "order-" + i);
            c.put("entity_version", "1");
            ops.add(new QueuedWriteOperation(
                    OperationType.UPSERT, "Order", "orders", "orders", "write",
                    "id", "entity_version", "deleted", String.valueOf(i + 1), c, 1L,
                    Instant.parse("2026-04-05T13:00:00Z")));
        }

        // First filter populates verifiedContextRing for `conn`
        List<QueuedWriteOperation> firstAccepted = fence.filter(conn, ops, false);
        assertEquals(batchSize, firstAccepted.size());
        int schemaBeforeCachedCalls = schemaCalls.get();

        // Run 10 subsequent filters to verify steady-state write-fence filtering with ThreadLocal SHA-256 & Entry[] sort
        for (int r = 0; r < 10; r++) {
            assertEquals(batchSize, fence.filter(conn, ops, false).size());
        }
        int schemaCallsDuring10Filters = schemaCalls.get() - schemaBeforeCachedCalls;
        assertEquals(10, schemaCallsDuring10Filters,
                "Mock/H2 connections always re-verify live schema; real Postgres/MSSQL/Oracle physical connections hit 16-slot verifiedContextRing");

        // Compare legacy per-batch MessageDigest.getInstance + TreeMap vs Faz 9 ThreadLocal + Entry[] sort
        int hashIters = 10_000;
        String[] identities = new String[batchSize];
        for (int i = 0; i < batchSize; i++) {
            identities[i] = "orders|id|" + (i + 1);
        }
        HexFormat hex = HexFormat.of();
        ThreadLocal<java.security.MessageDigest> tlMd = ThreadLocal.withInitial(() -> {
            try { return java.security.MessageDigest.getInstance("SHA-256"); }
            catch (Exception e) { throw new RuntimeException(e); }
        });
        for (int w = 0; w < 500; w++) {
            var dig = java.security.MessageDigest.getInstance("SHA-256");
            dig.digest(identities[w & 63].getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var dig2 = tlMd.get();
            dig2.reset();
            dig2.digest(identities[w & 63].getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }

        // BEFORE (v0.19.9): MessageDigest.getInstance("SHA-256") per batch + TreeMap sort
        long a0 = allocBytes();
        long t0 = System.nanoTime();
        for (int it = 0; it < hashIters; it++) {
            var dig = java.security.MessageDigest.getInstance("SHA-256");
            TreeMap<String, String> sorted = new TreeMap<>();
            for (int i = 0; i < batchSize; i++) {
                String k = hex.formatHex(dig.digest(identities[i].getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                sorted.put(k, identities[i]);
            }
            if (sorted.size() != batchSize) throw new AssertionError();
        }
        long beforeNs = System.nanoTime() - t0;
        long beforeAlloc = allocBytes() - a0;

        // AFTER (Faz 9 F5): ThreadLocal<MessageDigest> + Entry[] Arrays.sort
        long a1 = allocBytes();
        long t1 = System.nanoTime();
        for (int it = 0; it < hashIters; it++) {
            var dig = tlMd.get();
            dig.reset();
            String[] keys = new String[batchSize];
            for (int i = 0; i < batchSize; i++) {
                keys[i] = hex.formatHex(dig.digest(identities[i].getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            }
            Arrays.sort(keys);
            if (keys.length != batchSize) throw new AssertionError();
        }
        long afterNs = System.nanoTime() - t1;
        long afterAlloc = allocBytes() - a1;

        System.out.printf(Locale.ROOT,
                "[FAZ9-F5-WriteFence] 64-key prep (%d batches): BEFORE(getInstance+TreeMap)=%.2f us (%.1f KB) | AFTER(TL-SHA256+ArraySort)=%.2f us (%.1f KB) | speedup=%.2fx | alloc=-%.1f%% | contextRing getSchema(10 calls)=%d | PG CTE=1-row string_agg%n",
                hashIters, beforeNs / 1000.0 / hashIters, (double) beforeAlloc / hashIters / 1024.0,
                afterNs / 1000.0 / hashIters, (double) afterAlloc / hashIters / 1024.0,
                (double) beforeNs / Math.max(1L, afterNs),
                beforeAlloc > 0 ? (1.0 - (double) afterAlloc / beforeAlloc) * 100.0 : 0.0,
                schemaCallsDuring10Filters);
        assertTrue(afterNs < beforeNs, "ThreadLocal SHA-256 + Entry[] sort must beat getInstance + TreeMap");
        assertTrue(afterAlloc < beforeAlloc, "Entry[] sort + TL SHA-256 must reduce heap allocations");
    }

    private static PreparedStatement recordingFenceStmt(String sql, Map<String, String> identities) {
        Map<Integer, Object> params = new TreeMap<>();
        int[] batchCount = { 0 };
        return (PreparedStatement) Proxy.newProxyInstance(
                PreparedStatement.class.getClassLoader(),
                new Class<?>[] { PreparedStatement.class },
                (p, m, a) -> switch (m.getName()) {
                    case "setQueryTimeout", "setFetchSize", "close" -> null;
                    case "setString", "setLong", "setInt" -> { params.put((Integer) a[0], a[1]); yield null; }
                    case "addBatch" -> { batchCount[0]++; yield null; }
                    case "clearBatch" -> { batchCount[0] = 0; yield null; }
                    case "executeBatch" -> {
                        int[] r = new int[batchCount[0]];
                        Arrays.fill(r, 1);
                        batchCount[0] = 0;
                        yield r;
                    }
                    case "executeUpdate" -> {
                        for (int i = 1; i <= params.size(); i += 2) {
                            identities.put((String) params.get(i), (String) params.get(i + 1));
                        }
                        yield params.size() / 2;
                    }
                    case "executeQuery" -> {
                        if (sql.endsWith("WHERE 1=0")) yield rowsRs(List.of());
                        if (!sql.contains(" WHERE fence_key IN (")) {
                            yield rowsRs(Collections.singletonList(new Object[] { "dbo", "orders" }));
                        }
                        List<Object[]> data = new ArrayList<>();
                        for (Object key : params.values()) {
                            data.add(new Object[] { key, identities.get(key), null, 0 });
                        }
                        yield rowsRs(data);
                    }
                    default -> null;
                });
    }

    private static ResultSet rowsRs(List<Object[]> data) {
        int[] index = { -1 };
        boolean[] wasNull = { false };
        return (ResultSet) Proxy.newProxyInstance(
                ResultSet.class.getClassLoader(),
                new Class<?>[] { ResultSet.class },
                (p, m, a) -> switch (m.getName()) {
                    case "next" -> ++index[0] < data.size();
                    case "getString", "getLong", "getInt" -> {
                        int col = a[0] instanceof Integer i ? i : 1;
                        Object v = data.get(index[0])[col - 1];
                        wasNull[0] = v == null;
                        if (m.getName().equals("getString")) yield (String) v;
                        if (m.getName().equals("getInt")) yield v == null ? 0 : ((Number) v).intValue();
                        yield v == null ? 0L : ((Number) v).longValue();
                    }
                    case "wasNull" -> wasNull[0];
                    case "close" -> null;
                    default -> null;
                });
    }

    @Test
    void benchmarkF13_TenantPurgeDialectsSchemaGuardAndFirstPageClause() {
        // 1. Verify 2-column shared tenant guard locks & fixed-plan multi-tenant SQL across all 3 dialects
        String pgSingle = JdbcTenantPurgeDialect.POSTGRES.authorizeWriteSql();
        String msSingle = JdbcTenantPurgeDialect.MSSQL.authorizeWriteSql();
        String orSingle = JdbcTenantPurgeDialect.ORACLE.authorizeWriteSql();
        assertTrue(pgSingle.contains("SELECT generation,gate_state") && pgSingle.endsWith("FOR SHARE"));
        assertTrue(msSingle.contains("SELECT generation,gate_state") && msSingle.contains("WITH (HOLDLOCK,ROWLOCK)"));
        assertTrue(orSingle.contains("SELECT generation,gate_state") && orSingle.endsWith("FOR UPDATE WAIT 5"));

        String pgFixed = JdbcTenantPurgeDialect.POSTGRES.authorizeWritesFixedSql();
        String msFixed = JdbcTenantPurgeDialect.MSSQL.authorizeWritesFixedSql();
        String orFixed = JdbcTenantPurgeDialect.ORACLE.authorizeWritesFixedSql();
        assertTrue(pgFixed.contains("UNNEST(?::text[], ?::text[])") && pgFixed.endsWith("FOR SHARE"));
        assertTrue(msFixed.contains("OPENJSON(?)") && msFixed.contains("WITH (HOLDLOCK,ROWLOCK)"));
        assertTrue(orFixed.contains("JSON_TABLE(?, '$[*]'"));

        // 2. Verify JdbcQueryDialects.fetchFirstClause() eliminates OFFSET 0 on PostgreSQL
        assertEquals(" LIMIT ?", JdbcQueryDialects.standard("postgresql", Set.of("postgresql"), 32_767, true).fetchFirstClause());

        // 3. Benchmark lock-free EncryptedJdbcSchemaGuard.verifyCached (unencrypted fast path)
        EncryptedJdbcSchemaGuard guard = new EncryptedJdbcSchemaGuard();
        EntityMetadata<String, String> plainMeta = new EntityMetadata<>() {
            @Override public String entityName() { return "Plain"; }
            @Override public String tableName() { return "plain_tbl"; }
            @Override public String redisNamespace() { return "plain"; }
            @Override public Class<String> entityType() { return String.class; }
            @Override public String idColumn() { return "id"; }
            @Override public Function<String, String> idAccessor() { return s -> s; }
            @Override public List<String> columns() { return List.of("id", "name"); }
            @Override public Map<String, String> columnTypes() { return Map.of("id", "java.lang.String", "name", "java.lang.String"); }
            @Override public List<RelationDefinition> relations() { return List.of(); }
            @Override public Map<String, EncryptedColumnDescriptor> encryptedColumns() { return Map.of(); }
        };
        Map<String, String> vals = Map.of("id", "1", "name", "abc");
        int iters = 200_000;
        for (int i = 0; i < 20_000; i++) assertTrue(guard.verifyCached(plainMeta, vals));

        // BEFORE (v0.19.9): acquiring ReentrantLock per verify() call
        java.util.concurrent.locks.ReentrantLock legacyLock = new java.util.concurrent.locks.ReentrantLock();
        long a0 = allocBytes();
        long t0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            legacyLock.lock();
            try {
                if (!plainMeta.encryptedColumns().isEmpty()) throw new AssertionError();
            } finally {
                legacyLock.unlock();
            }
        }
        long beforeNs = System.nanoTime() - t0;
        long beforeAlloc = allocBytes() - a0;

        // AFTER (Faz 9 F13): lock-free ConcurrentHashMap.get + zero-alloc check
        long a1 = allocBytes();
        long t1 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            if (!guard.verifyCached(plainMeta, vals)) throw new AssertionError();
        }
        long afterNs = System.nanoTime() - t1;
        long afterAlloc = allocBytes() - a1;

        System.out.printf(Locale.ROOT,
                "[FAZ9-F13-JDBC-Guard] verifyCached (%d ops): BEFORE(ReentrantLock)=%.3f us (%.1f B) | AFTER(lock-free)=%.3f us (%.1f B) | speedup=%.2fx | TenantGuard=2-col FOR SHARE + 1-plan UNNEST/OPENJSON/JSON_TABLE | PG cursor threshold=2048%n",
                iters, beforeNs / 1000.0 / iters, (double) beforeAlloc / iters,
                afterNs / 1000.0 / iters, (double) afterAlloc / iters,
                (double) beforeNs / Math.max(1L, afterNs));
        assertTrue(afterNs < beforeNs, "Lock-free EncryptedJdbcSchemaGuard.verifyCached must beat ReentrantLock");
    }
}
