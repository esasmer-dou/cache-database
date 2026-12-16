package com.reactor.cachedb.jdbc;

import com.reactor.cachedb.core.config.ResourceLimits;
import com.reactor.cachedb.core.model.OperationType;
import com.reactor.cachedb.core.queue.QueuedWriteOperation;
import com.reactor.cachedb.core.registry.DefaultEntityRegistry;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies Faz 7 Proposal 3 (Öneri B — JDBC Write Fence & PATCH half):
 * - Batched cold-fence PATCH baseline SELECT id, ver FROM t WHERE id IN (...) (16 rows -> 1 SELECT instead of 16!)
 * - Oracle 1-RTT UPDATE-first VARCHAR2(4000) bit-vector claim (0 CLOB allocations / 0 extra LOB RTTs)
 */
class Faz7Proposal3JdbcPatchAndFenceTest {

    @Test
    void coldFencePatchBatchUsesSingleBatchedSelectInInsteadOfNPerRowQueries() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:faz7_patch_fence_" + UUID.randomUUID() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");

        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE items (id BIGINT PRIMARY KEY, name VARCHAR(64), version BIGINT)");
            for (long i = 1; i <= 16; i++) {
                st.execute("INSERT INTO items (id, name, version) VALUES (" + i + ", 'init-" + i + "', 1)");
            }
        }

        JdbcWriteFence fence = new JdbcWriteFence(ds, new DefaultEntityRegistry(ResourceLimits.defaults()),
                JdbcWriteFence.Provider.POSTGRES, 5);
        fence.initialize();

        List<QueuedWriteOperation> ops = new ArrayList<>();
        for (long i = 1; i <= 16; i++) {
            Map<String, String> cols = new LinkedHashMap<>();
            cols.put("id", Long.toString(i));
            cols.put("name", "patched-" + i);
            cols.put("version", "2");
            ops.add(new QueuedWriteOperation(
                    OperationType.PATCH, "Item", "items", "items", "",
                    "id", "version", null, Long.toString(i), cols, 2L,
                    Instant.now(), "items", Long.toString(i), 1L));
        }

        AtomicInteger baselineSelectCount = new AtomicInteger();
        try (Connection real = ds.getConnection()) {
            real.setAutoCommit(false);
            Connection countingConn = (Connection) Proxy.newProxyInstance(
                    Connection.class.getClassLoader(),
                    new Class<?>[]{Connection.class},
                    (proxy, method, args) -> {
                        if ("prepareStatement".equals(method.getName()) && args != null && args.length >= 1
                                && args[0] instanceof String sql) {
                            if (sql.contains("to_regclass")) {
                                return stubResolveTableStatement("public", "items");
                            }
                            if (sql.contains("ON CONFLICT (fence_key) DO NOTHING")) {
                                String h2Sql = sql.replace(
                                                "INSERT INTO cachedb_write_fence (fence_key,identity_value,entity_version,deleted)",
                                                "MERGE INTO cachedb_write_fence (fence_key,identity_value,entity_version,deleted) KEY (fence_key)")
                                        .replace(" ON CONFLICT (fence_key) DO NOTHING", "");
                                return real.prepareStatement(h2Sql);
                            }
                            if (sql.startsWith("SELECT ") && sql.contains(" FROM items WHERE id")) {
                                baselineSelectCount.incrementAndGet();
                                assertTrue(sql.contains(" IN ("), "Expected batched SELECT ... WHERE id IN (...), got: " + sql);
                            }
                        }
                        try {
                            return method.invoke(real, args);
                        } catch (java.lang.reflect.InvocationTargetException ite) {
                            throw ite.getCause();
                        }
                    });

            List<QueuedWriteOperation> accepted = fence.filter(countingConn, ops, false);
            assertEquals(16, accepted.size());
            assertEquals(1, baselineSelectCount.get(), "16 cold PATCH baselines must execute in 1 single SELECT IN query");
            real.commit();
        }
    }

    @Test
    void oracleClaimUsesDirectVarcharBitVectorWithZeroClobRtts() throws Exception {
        assertTrue(JdbcWriteFence.CLAIM_ORACLE_JSON_TABLE_PLSQL.contains("l_bits VARCHAR2(4000)"),
                "Oracle claim PL/SQL must return compact VARCHAR2(4000) bit-vector");
        assertTrue(JdbcWriteFence.CLAIM_ORACLE_JSON_TABLE_PLSQL.contains("ORDER BY idx"),
                "Oracle claim PL/SQL must preserve deterministic Java-sorted ordinality independent of NLS_SORT");
        assertTrue(JdbcWriteFence.CLAIM_ORACLE_JSON_TABLE_PLSQL.indexOf("FOR UPDATE;")
                        < JdbcWriteFence.CLAIM_ORACLE_JSON_TABLE_PLSQL.indexOf("INSERT INTO "),
                "Oracle claim PL/SQL must be UPDATE-first to avoid steady-state DUP_VAL_ON_INDEX exceptions");
        assertFalse(JdbcWriteFence.CLAIM_ORACLE_JSON_TABLE_PLSQL.contains("CREATETEMPORARY"),
                "Oracle claim PL/SQL must never create temporary CLOBs");

        AtomicInteger createClobCalls = new AtomicInteger();
        AtomicInteger registeredOutType = new AtomicInteger(-999);
        AtomicReference<String> boundJson = new AtomicReference<>();

        CallableStatement callable = (CallableStatement) Proxy.newProxyInstance(
                CallableStatement.class.getClassLoader(),
                new Class<?>[]{CallableStatement.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "setQueryTimeout" -> null;
                    case "setString" -> { boundJson.set((String) args[1]); yield null; }
                    case "registerOutParameter" -> { registeredOutType.set((int) args[1]); yield null; }
                    case "execute" -> true;
                    case "getString" -> "101";
                    case "close" -> null;
                    default -> throw new UnsupportedOperationException(method.getName());
                });

        Connection conn = (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "prepareCall" -> callable;
                    case "createClob" -> { createClobCalls.incrementAndGet(); throw new AssertionError("CLOB must not be used"); }
                    default -> throw new UnsupportedOperationException(method.getName());
                });

        JdbcWriteFence fence = new JdbcWriteFence(
                (javax.sql.DataSource) Proxy.newProxyInstance(
                        javax.sql.DataSource.class.getClassLoader(),
                        new Class<?>[]{javax.sql.DataSource.class},
                        (p, m, a) -> { throw new UnsupportedOperationException(m.getName()); }),
                null, JdbcWriteFence.Provider.ORACLE, 5);

        List<JdbcWriteFence.Entry> entries = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            JdbcWriteFence.Entry e = new JdbcWriteFence.Entry(
                    String.format("%064x", i + 1), "12:publicitems1:" + i);
            e.candidate = new QueuedWriteOperation(
                    OperationType.UPSERT, "Item", "items", "items", "",
                    "id", "version", null, Integer.toString(i), Map.of("id", Integer.toString(i)), i + 1L, Instant.EPOCH);
            entries.add(e);
        }

        fence.claimOracleJsonTable(conn, entries);

        assertEquals(0, createClobCalls.get(), "Oracle 1-RTT claim must allocate 0 CLOBs");
        assertEquals(Types.VARCHAR, registeredOutType.get(), "OUT parameter must be Types.VARCHAR");
        assertNotNull(boundJson.get());
        assertTrue(entries.get(0).changed);
        assertFalse(entries.get(1).changed);
        assertTrue(entries.get(2).changed);
    }

    private static PreparedStatement stubResolveTableStatement(String schema, String table) {
        return (PreparedStatement) Proxy.newProxyInstance(
                PreparedStatement.class.getClassLoader(),
                new Class<?>[]{PreparedStatement.class},
                (p, m, a) -> switch (m.getName()) {
                    case "setQueryTimeout", "setString", "close" -> null;
                    case "executeQuery" -> {
                        boolean[] consumed = {false};
                        yield Proxy.newProxyInstance(
                                ResultSet.class.getClassLoader(),
                                new Class<?>[]{ResultSet.class},
                                (rp, rm, ra) -> switch (rm.getName()) {
                                    case "next" -> {
                                        if (!consumed[0]) { consumed[0] = true; yield true; }
                                        yield false;
                                    }
                                    case "getString" -> ((int) ra[0] == 1) ? schema : table;
                                    case "close" -> null;
                                    default -> throw new UnsupportedOperationException(rm.getName());
                                });
                    }
                    default -> throw new UnsupportedOperationException(m.getName());
                });
    }
}
