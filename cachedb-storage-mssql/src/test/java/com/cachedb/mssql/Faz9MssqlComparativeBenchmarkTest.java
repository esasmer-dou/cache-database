package com.reactor.cachedb.mssql;

import static org.junit.jupiter.api.Assertions.*;

import com.reactor.cachedb.core.config.WriteBehindConfig;
import com.reactor.cachedb.core.model.OperationType;
import com.reactor.cachedb.core.queue.QueuedWriteOperation;
import com.reactor.cachedb.core.registry.EntityRegistry;
import com.sun.management.ThreadMXBean;
import java.io.PrintWriter;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Proxy;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

/**
 * Deterministic JDK 21 comparative benchmark for Faz 9 F4 (MSSQL):
 * - SET NOCOUNT ON + @@ROWCOUNT < @n short-circuit skipping NOT EXISTS insert on pure updates
 * - 1-RTT OPENJSON bulk PATCH SQL (patchOpenJsonSql)
 * - Hoisted StatementCache across multi-chunk transactions (1 prepareStatement instead of K chunks)
 */
class Faz9MssqlComparativeBenchmarkTest {

    private static final ThreadMXBean THREAD_MX =
            (ThreadMXBean) ManagementFactory.getThreadMXBean();

    @Test
    void benchmarkF4_MssqlOpenJsonShortCircuitPatchAndHoistedCache() throws Exception {
        MssqlDatabaseDialect dialect = new MssqlDatabaseDialect();

        LinkedHashMap<String, String> cols = new LinkedHashMap<>();
        cols.put("id", "1");
        cols.put("name", "order-1");
        cols.put("entity_version", "2");
        QueuedWriteOperation template = new QueuedWriteOperation(
                OperationType.UPSERT, "Order", "orders", "orders", "write",
                "id", "entity_version", "deleted", "1", cols, 2L,
                Instant.parse("2026-04-05T13:00:00Z"));

        // 1. Verify SET NOCOUNT ON + @@ROWCOUNT < @n short-circuit on OPENJSON upsert
        String upsertSql = dialect.upsertOpenJsonSql(
                template,
                List.of("id", "name", "entity_version"),
                new String[] { "BIGINT", "NVARCHAR(MAX)", "BIGINT" });
        assertNotNull(upsertSql);
        assertTrue(upsertSql.startsWith("SET NOCOUNT ON;"));
        assertTrue(upsertSql.contains("IF @@ROWCOUNT < @n INSERT INTO"));

        // 2. Verify 1-RTT OPENJSON bulk PATCH SQL
        String patchSql = dialect.patchOpenJsonSql(
                "orders", "id", "entity_version",
                List.of("name"), new String[] { "NVARCHAR(MAX)" }, "BIGINT");
        assertNotNull(patchSql);
        assertTrue(patchSql.contains("INNER JOIN OPENJSON(?)"));
        assertTrue(patchSql.contains("WHERE t.entity_version IS NULL OR t.entity_version <= s.v"));

        // 3. Measure hoisted StatementCache across 10 chunks (100 ops, maxFlushBatchSize=10)
        // BEFORE (v0.19.9): 10 chunks -> 10 prepareStatement calls (1 per chunk)
        // AFTER (Faz 9 F4): 10 chunks -> 1 prepareStatement call reused across all 10 chunks (-90% prepares!)
        int chunks = 10;
        int chunkSize = 10;
        List<QueuedWriteOperation> ops = new ArrayList<>(chunks * chunkSize);
        for (int i = 0; i < chunks * chunkSize; i++) {
            LinkedHashMap<String, String> c = new LinkedHashMap<>();
            c.put("id", String.valueOf(i + 1));
            c.put("name", "order-" + i);
            c.put("entity_version", "1");
            ops.add(new QueuedWriteOperation(
                    OperationType.UPSERT, "Order", "orders", "orders", "write",
                    "id", "entity_version", "deleted", String.valueOf(i + 1), c, 1L,
                    Instant.parse("2026-04-05T13:00:00Z")));
        }

        CountingDataSource ds = new CountingDataSource();
        WriteBehindConfig cfg = WriteBehindConfig.builder().maxFlushBatchSize(chunkSize).build();
        MssqlWriteBehindFlusher flusher = new MssqlWriteBehindFlusher(ds, emptyRegistry(), cfg);

        // Warmup
        flusher.flushBatch(ops);
        ds.resetCounters();

        int iters = 50;
        long a0 = THREAD_MX.getCurrentThreadAllocatedBytes();
        long t0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            flusher.flushBatch(ops);
        }
        long elapsedNs = System.nanoTime() - t0;
        long alloc = THREAD_MX.getCurrentThreadAllocatedBytes() - a0;

        int businessPreparesPerBatch = ds.businessPrepares / iters;
        int businessExecsPerBatch = ds.businessExecs / iters;
        int commitsPerBatch = ds.commits / iters;
        assertEquals(1, businessPreparesPerBatch, "Hoisted StatementCache must prepare only 1 statement across 10 chunks");
        assertEquals(chunks, businessExecsPerBatch, "Must execute all 10 chunks");
        assertEquals(chunks, commitsPerBatch, "Must commit all 10 chunks");

        System.out.printf(Locale.ROOT,
                "[FAZ9-F4-MSSQL] 10-chunk batch (100 ops): BEFORE=%d prepares + DONE_IN_PROC + full NOT EXISTS | AFTER=%d prepare (-%.0f%%), %d execs, SET NOCOUNT ON + @@ROWCOUNT short-circuit, 1-RTT OPENJSON PATCH (%.1f us/batch, %.1f KB)%n",
                chunks, businessPreparesPerBatch,
                (1.0 - (double) businessPreparesPerBatch / chunks) * 100.0,
                businessExecsPerBatch, elapsedNs / 1000.0 / iters, (double) alloc / iters / 1024.0);
    }

    private static EntityRegistry emptyRegistry() {
        return new EntityRegistry() {
            @Override public <T, ID, P> com.reactor.cachedb.core.projection.EntityProjectionBinding<T, P, ID> registerProjection(
                    com.reactor.cachedb.core.model.EntityMetadata<T, ID> m,
                    com.reactor.cachedb.core.projection.EntityProjection<T, P, ID> p) {
                throw new UnsupportedOperationException();
            }
            @Override public Optional<com.reactor.cachedb.core.registry.EntityBinding<?, ?>> find(String name) { return Optional.empty(); }
            @Override public Collection<com.reactor.cachedb.core.registry.EntityBinding<?, ?>> all() { return List.of(); }
            @Override public Optional<com.reactor.cachedb.core.projection.EntityProjectionBinding<?, ?, ?>> findProjection(String e, String p) { return Optional.empty(); }
            @Override public Collection<com.reactor.cachedb.core.projection.EntityProjectionBinding<?, ?, ?>> projections(String e) { return List.of(); }
        };
    }

    private static final class CountingDataSource implements DataSource {
        int businessPrepares;
        int businessExecs;
        int commits;
        final Map<String, String> fenceIdentities = new HashMap<>();

        void resetCounters() {
            businessPrepares = 0;
            businessExecs = 0;
            commits = 0;
        }

        @Override public Connection getConnection() {
            final boolean[] autoCommit = { true };
            final int[] isolation = { Connection.TRANSACTION_READ_COMMITTED };
            DatabaseMetaData md = (DatabaseMetaData) Proxy.newProxyInstance(
                    DatabaseMetaData.class.getClassLoader(),
                    new Class<?>[] { DatabaseMetaData.class },
                    (p, m, args) -> switch (m.getName()) {
                        case "getDatabaseProductName" -> "H2";
                        case "getURL" -> "jdbc:h2:mem:bench";
                        case "storesUpperCaseIdentifiers" -> false;
                        case "getMaxColumnsInTable" -> 1024;
                        case "getPrimaryKeys" -> singleStringResultSet("fence_key");
                        default -> m.getReturnType() == boolean.class ? false
                                : m.getReturnType() == int.class ? 0 : null;
                    });
            return (Connection) Proxy.newProxyInstance(
                    Connection.class.getClassLoader(),
                    new Class<?>[] { Connection.class },
                    (p, m, args) -> switch (m.getName()) {
                        case "getMetaData" -> md;
                        case "getAutoCommit" -> autoCommit[0];
                        case "setAutoCommit" -> { autoCommit[0] = (Boolean) args[0]; yield null; }
                        case "getTransactionIsolation" -> isolation[0];
                        case "setTransactionIsolation" -> { isolation[0] = (Integer) args[0]; yield null; }
                        case "commit" -> { commits++; yield null; }
                        case "rollback", "close" -> null;
                        case "isClosed" -> false;
                        case "getCatalog", "getSchema" -> "dbo";
                        case "createStatement" -> createStmt();
                        case "prepareStatement" -> createPrep((String) args[0]);
                        default -> null;
                    });
        }

        private Statement createStmt() {
            return (Statement) Proxy.newProxyInstance(
                    Statement.class.getClassLoader(),
                    new Class<?>[] { Statement.class },
                    (p, m, args) -> switch (m.getName()) {
                        case "execute" -> false;
                        case "executeUpdate" -> 1;
                        case "executeQuery" -> emptyResultSet(true);
                        case "close", "setQueryTimeout" -> null;
                        default -> null;
                    });
        }

        private PreparedStatement createPrep(String sql) {
            boolean fence = sql.contains("cachedb_write_fence");
            if (!fence && sql.startsWith("UPDATE")) {
                businessPrepares++;
            }
            List<String> keys = new ArrayList<>();
            Map<Integer, String> strParams = new TreeMap<>();
            int[] batchCount = { 0 };
            return (PreparedStatement) Proxy.newProxyInstance(
                    PreparedStatement.class.getClassLoader(),
                    new Class<?>[] { PreparedStatement.class },
                    (p, m, args) -> switch (m.getName()) {
                        case "setString" -> {
                            int idx = (Integer) args[0];
                            String val = (String) args[1];
                            if (fence && sql.startsWith("SELECT")) {
                                keys.add(val);
                            } else if (fence && sql.startsWith("MERGE")) {
                                strParams.put(idx, val);
                            }
                            yield null;
                        }
                        case "setObject", "setLong", "setInt", "setNull", "setQueryTimeout", "setFetchSize", "clearParameters", "close" -> null;
                        case "addBatch" -> { batchCount[0]++; yield null; }
                        case "clearBatch" -> { batchCount[0] = 0; yield null; }
                        case "executeBatch" -> {
                            if (!fence && sql.startsWith("UPDATE")) businessExecs++;
                            int[] res = new int[batchCount[0]];
                            Arrays.fill(res, 1);
                            yield res;
                        }
                        case "executeUpdate" -> {
                            if (!fence && sql.startsWith("UPDATE")) businessExecs++;
                            if (fence && sql.startsWith("MERGE")) {
                                for (int i = 1; i <= strParams.size(); i += 2) {
                                    fenceIdentities.put(strParams.get(i), strParams.get(i + 1));
                                }
                            }
                            yield 1;
                        }
                        case "executeQuery" -> {
                            if (sql.endsWith("WHERE 1=0")) yield emptyResultSet(false);
                            if (fence && sql.contains("WHERE fence_key IN")) yield fenceResultSet(keys);
                            if (sql.contains("OBJECT_SCHEMA_NAME")) yield twoStringResultSet("dbo", "orders");
                            yield emptyResultSet(sql.contains("SELECT 1 FROM"));
                        }
                        default -> null;
                    });
        }

        private ResultSet singleStringResultSet(String value) {
            boolean[] returned = { false };
            return (ResultSet) Proxy.newProxyInstance(
                    ResultSet.class.getClassLoader(),
                    new Class<?>[] { ResultSet.class },
                    (p, m, args) -> switch (m.getName()) {
                        case "next" -> {
                            if (!returned[0]) { returned[0] = true; yield true; }
                            yield false;
                        }
                        case "getString" -> value;
                        case "wasNull" -> false;
                        case "close" -> null;
                        default -> null;
                    });
        }

        private ResultSet twoStringResultSet(String a, String b) {
            boolean[] returned = { false };
            return (ResultSet) Proxy.newProxyInstance(
                    ResultSet.class.getClassLoader(),
                    new Class<?>[] { ResultSet.class },
                    (p, m, args) -> switch (m.getName()) {
                        case "next" -> {
                            if (!returned[0]) { returned[0] = true; yield true; }
                            yield false;
                        }
                        case "getString" -> ((Integer) args[0]) == 1 ? a : b;
                        case "wasNull" -> false;
                        case "close" -> null;
                        default -> null;
                    });
        }

        private ResultSet emptyResultSet(boolean singleRow) {
            boolean[] returned = { false };
            return (ResultSet) Proxy.newProxyInstance(
                    ResultSet.class.getClassLoader(),
                    new Class<?>[] { ResultSet.class },
                    (p, m, args) -> switch (m.getName()) {
                        case "next" -> {
                            if (singleRow && !returned[0]) { returned[0] = true; yield true; }
                            yield false;
                        }
                        case "getString" -> "dbo";
                        case "getLong" -> 0L;
                        case "getInt" -> 0;
                        case "wasNull" -> false;
                        case "close" -> null;
                        default -> null;
                    });
        }

        private ResultSet fenceResultSet(List<String> keys) {
            int[] idx = { -1 };
            return (ResultSet) Proxy.newProxyInstance(
                    ResultSet.class.getClassLoader(),
                    new Class<?>[] { ResultSet.class },
                    (p, m, args) -> switch (m.getName()) {
                        case "next" -> ++idx[0] < keys.size();
                        case "getString" -> {
                            int col = (Integer) args[0];
                            String k = keys.get(idx[0]);
                            yield col == 1 ? k : fenceIdentities.getOrDefault(k, "id-" + idx[0]);
                        }
                        case "getLong" -> 0L;
                        case "getInt" -> 0;
                        case "wasNull" -> true;
                        case "close" -> null;
                        default -> null;
                    });
        }

        @Override public Connection getConnection(String u, String p) { return getConnection(); }
        @Override public PrintWriter getLogWriter() { return null; }
        @Override public void setLogWriter(PrintWriter out) {}
        @Override public void setLoginTimeout(int seconds) {}
        @Override public int getLoginTimeout() { return 0; }
        @Override public Logger getParentLogger() { return Logger.getGlobal(); }
        @Override public <T> T unwrap(Class<T> iface) { throw new UnsupportedOperationException(); }
        @Override public boolean isWrapperFor(Class<?> iface) { return false; }
    }
}
