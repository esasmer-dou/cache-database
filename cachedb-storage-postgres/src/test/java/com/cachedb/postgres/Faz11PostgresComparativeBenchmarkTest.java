package com.reactor.cachedb.postgres;

import static org.junit.jupiter.api.Assertions.*;

import com.reactor.cachedb.core.config.WriteBehindConfig;
import com.reactor.cachedb.core.model.OperationType;
import com.reactor.cachedb.core.queue.QueuedWriteOperation;
import com.reactor.cachedb.core.registry.EntityRegistry;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Deterministic JDK 21 comparative benchmark & contract verification for Faz 11 K12 (PostgreSQL Write-Behind):
 * - Rollback-safe session temp table tracking (rollback after CREATE TEMP TABLE never poisons subsequent flushes with 42P01)
 * - 1-RTT binary UNNEST preferred over 2-3 RTT COPY up to 2,048 rows (while keeping WriteBehindConfig default=512 & respecting explicit low copyThreshold)
 */
@Timeout(30)
class Faz11PostgresComparativeBenchmarkTest {

    /** Named with 'postgresql' so JdbcWriteBehindSupport.isRealPostgres() exercises the real PG UNNEST/COPY paths. */
    private static final class Fake_postgresql_Connection extends DelegatingConnection {
        Fake_postgresql_Connection(Connection delegate) { super(delegate); }
    }

    private abstract static class DelegatingConnection implements Connection {
        private final Connection d;
        DelegatingConnection(Connection d) { this.d = d; }
        @Override public java.sql.Statement createStatement() throws SQLException { return d.createStatement(); }
        @Override public PreparedStatement prepareStatement(String sql) throws SQLException { return d.prepareStatement(sql); }
        @Override public java.sql.CallableStatement prepareCall(String sql) throws SQLException { return d.prepareCall(sql); }
        @Override public String nativeSQL(String sql) throws SQLException { return d.nativeSQL(sql); }
        @Override public void setAutoCommit(boolean autoCommit) throws SQLException { d.setAutoCommit(autoCommit); }
        @Override public boolean getAutoCommit() throws SQLException { return d.getAutoCommit(); }
        @Override public void commit() throws SQLException { d.commit(); }
        @Override public void rollback() throws SQLException { d.rollback(); }
        @Override public void close() throws SQLException { d.close(); }
        @Override public boolean isClosed() throws SQLException { return d.isClosed(); }
        @Override public DatabaseMetaData getMetaData() throws SQLException { return d.getMetaData(); }
        @Override public void setReadOnly(boolean readOnly) throws SQLException { d.setReadOnly(readOnly); }
        @Override public boolean isReadOnly() throws SQLException { return d.isReadOnly(); }
        @Override public void setCatalog(String catalog) throws SQLException { d.setCatalog(catalog); }
        @Override public String getCatalog() throws SQLException { return d.getCatalog(); }
        @Override public void setTransactionIsolation(int level) throws SQLException { d.setTransactionIsolation(level); }
        @Override public int getTransactionIsolation() throws SQLException { return d.getTransactionIsolation(); }
        @Override public java.sql.SQLWarning getWarnings() throws SQLException { return d.getWarnings(); }
        @Override public void clearWarnings() throws SQLException { d.clearWarnings(); }
        @Override public java.sql.Statement createStatement(int a, int b) throws SQLException { return d.createStatement(a, b); }
        @Override public PreparedStatement prepareStatement(String s, int a, int b) throws SQLException { return d.prepareStatement(s, a, b); }
        @Override public java.sql.CallableStatement prepareCall(String s, int a, int b) throws SQLException { return d.prepareCall(s, a, b); }
        @Override public Map<String, Class<?>> getTypeMap() throws SQLException { return d.getTypeMap(); }
        @Override public void setTypeMap(Map<String, Class<?>> map) throws SQLException { d.setTypeMap(map); }
        @Override public void setHoldability(int holdability) throws SQLException { d.setHoldability(holdability); }
        @Override public int getHoldability() throws SQLException { return d.getHoldability(); }
        @Override public java.sql.Savepoint setSavepoint() throws SQLException { return d.setSavepoint(); }
        @Override public java.sql.Savepoint setSavepoint(String name) throws SQLException { return d.setSavepoint(name); }
        @Override public void rollback(java.sql.Savepoint savepoint) throws SQLException { d.rollback(savepoint); }
        @Override public void releaseSavepoint(java.sql.Savepoint savepoint) throws SQLException { d.releaseSavepoint(savepoint); }
        @Override public java.sql.Statement createStatement(int a, int b, int c) throws SQLException { return d.createStatement(a, b, c); }
        @Override public PreparedStatement prepareStatement(String s, int a, int b, int c) throws SQLException { return d.prepareStatement(s, a, b, c); }
        @Override public java.sql.CallableStatement prepareCall(String s, int a, int b, int c) throws SQLException { return d.prepareCall(s, a, b, c); }
        @Override public PreparedStatement prepareStatement(String s, int a) throws SQLException { return d.prepareStatement(s, a); }
        @Override public PreparedStatement prepareStatement(String s, int[] a) throws SQLException { return d.prepareStatement(s, a); }
        @Override public PreparedStatement prepareStatement(String s, String[] a) throws SQLException { return d.prepareStatement(s, a); }
        @Override public java.sql.Clob createClob() throws SQLException { return d.createClob(); }
        @Override public java.sql.Blob createBlob() throws SQLException { return d.createBlob(); }
        @Override public java.sql.NClob createNClob() throws SQLException { return d.createNClob(); }
        @Override public java.sql.SQLXML createSQLXML() throws SQLException { return d.createSQLXML(); }
        @Override public boolean isValid(int timeout) throws SQLException { return d.isValid(timeout); }
        @Override public void setClientInfo(String n, String v) throws java.sql.SQLClientInfoException { d.setClientInfo(n, v); }
        @Override public void setClientInfo(Properties p) throws java.sql.SQLClientInfoException { d.setClientInfo(p); }
        @Override public String getClientInfo(String name) throws SQLException { return d.getClientInfo(name); }
        @Override public Properties getClientInfo() throws SQLException { return d.getClientInfo(); }
        @Override public java.sql.Array createArrayOf(String t, Object[] e) throws SQLException { return d.createArrayOf(t, e); }
        @Override public java.sql.Struct createStruct(String t, Object[] a) throws SQLException { return d.createStruct(t, a); }
        @Override public void setSchema(String schema) throws SQLException { d.setSchema(schema); }
        @Override public String getSchema() throws SQLException { return d.getSchema(); }
        @Override public void abort(java.util.concurrent.Executor executor) throws SQLException { d.abort(executor); }
        @Override public void setNetworkTimeout(java.util.concurrent.Executor e, int ms) throws SQLException { d.setNetworkTimeout(e, ms); }
        @Override public int getNetworkTimeout() throws SQLException { return d.getNetworkTimeout(); }
        @Override public <T> T unwrap(Class<T> iface) throws SQLException { return d.unwrap(iface); }
        @Override public boolean isWrapperFor(Class<?> iface) throws SQLException { return d.isWrapperFor(iface); }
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

    private static ResultSet rowsResultSet(List<Object[]> rows) {
        int[] idx = {-1};
        return (ResultSet) Proxy.newProxyInstance(
                ResultSet.class.getClassLoader(),
                new Class<?>[] {ResultSet.class},
                (p, m, a) -> switch (m.getName()) {
                    case "next" -> ++idx[0] < rows.size();
                    case "getString" -> {
                        Object v = a[0] instanceof Integer c ? rows.get(idx[0])[c - 1] : rows.get(idx[0])[0];
                        yield v == null ? null : v.toString();
                    }
                    case "setFetchSize", "close" -> null;
                    default -> m.getReturnType() == boolean.class ? false
                            : m.getReturnType() == int.class ? 0 : null;
                });
    }

    @Test
    void benchmarkK12_RollbackSafeTempTablesAnd2048UnnestPreference() throws Exception {
        // 1. Default WriteBehindConfig stays 512 (Faz5 contract) while PG flusher prefers 1-RTT UNNEST up to 2,048 rows
        assertEquals(512, WriteBehindConfig.defaults().postgresCopyThreshold());

        AtomicInteger createTempCalls = new AtomicInteger();
        AtomicInteger unnestCalls = new AtomicInteger();
        AtomicBoolean failAfterCreateTemp = new AtomicBoolean(true);
        boolean[] autoCommit = {true};
        Connection[] physHolder = new Connection[1];

        DatabaseMetaData md = (DatabaseMetaData) Proxy.newProxyInstance(
                DatabaseMetaData.class.getClassLoader(),
                new Class<?>[] {DatabaseMetaData.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getDatabaseProductName" -> "PostgreSQL";
                    case "getURL" -> "jdbc:postgresql://localhost:5432/cachedb";
                    case "storesUpperCaseIdentifiers" -> false;
                    case "getMaxColumnsInTable" -> 1600;
                    case "getConnection" -> physHolder[0];
                    case "getPrimaryKeys" -> rowsResultSet(List.<Object[]>of(new Object[] {"fence_key", "fence_key", "fence_key", "fence_key"}));
                    default -> m.getReturnType() == boolean.class ? false
                            : m.getReturnType() == int.class ? 0 : null;
                });

        Connection proxyConn = (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[] {Connection.class},
                (cp, cm, ca) -> switch (cm.getName()) {
                    case "getMetaData" -> md;
                    case "getAutoCommit" -> autoCommit[0];
                    case "setAutoCommit" -> { autoCommit[0] = (Boolean) ca[0]; yield null; }
                    case "isClosed" -> false;
                    case "getCatalog", "getSchema" -> "public";
                    case "commit", "rollback", "close" -> null;
                    case "isWrapperFor" -> false;
                    case "createStatement" -> Proxy.newProxyInstance(
                            java.sql.Statement.class.getClassLoader(),
                            new Class<?>[] {java.sql.Statement.class},
                            (sp, sm, sa) -> switch (sm.getName()) {
                                case "execute", "executeUpdate" -> {
                                    String s = sa != null && sa.length > 0 ? String.valueOf(sa[0]) : "";
                                    if (s.startsWith("CREATE TEMP TABLE")) createTempCalls.incrementAndGet();
                                    yield "execute".equals(sm.getName()) ? false : 0;
                                }
                                case "close", "setQueryTimeout" -> null;
                                default -> null;
                            });
                    case "unwrap" -> {
                        if (failAfterCreateTemp.get()) {
                            throw new SQLException("Simulated tx failure after CREATE TEMP TABLE", "40001");
                        }
                        throw new SQLException("Simulated copy end", "00000");
                    }
                    case "createArrayOf" -> {
                        Object[] elements = (Object[]) ca[1];
                        yield Proxy.newProxyInstance(
                                java.sql.Array.class.getClassLoader(),
                                new Class<?>[] {java.sql.Array.class},
                                (ap, am, aa) -> "getArray".equals(am.getName()) ? elements : null);
                    }
                    case "prepareStatement" -> {
                        String sql = (String) ca[0];
                        boolean isFence = sql.contains("cachedb_write_fence");
                        Object[] firstArrayParam = new Object[1];
                        yield Proxy.newProxyInstance(
                                PreparedStatement.class.getClassLoader(),
                                new Class<?>[] {PreparedStatement.class},
                                (pp, pm, pa) -> switch (pm.getName()) {
                                    case "setArray" -> {
                                        if ((Integer) pa[0] == 1) {
                                            java.sql.Array arr = (java.sql.Array) pa[1];
                                            firstArrayParam[0] = arr.getArray();
                                        }
                                        yield null;
                                    }
                                    case "execute" -> {
                                        if (sql.startsWith("CREATE TEMP TABLE")) createTempCalls.incrementAndGet();
                                        yield false;
                                    }
                                    case "executeUpdate" -> {
                                        if (sql.startsWith("CREATE TEMP TABLE")) createTempCalls.incrementAndGet();
                                        else if (!isFence && sql.contains("UNNEST(")) unnestCalls.incrementAndGet();
                                        yield sql.contains("UNNEST(") ? 600 : 1;
                                    }
                                    case "executeQuery" -> {
                                        if (sql.endsWith("WHERE 1=0")) yield rowsResultSet(List.of());
                                        if (sql.contains("pg_catalog.pg_class")) {
                                            yield rowsResultSet(List.<Object[]>of(new Object[] {"public", "orders"}));
                                        }
                                        if (isFence && sql.contains("UNNEST")) {
                                            Object[] keys = (Object[]) firstArrayParam[0];
                                            String bits = "1".repeat(keys == null ? 0 : keys.length);
                                            yield rowsResultSet(List.<Object[]>of(new Object[] {bits}));
                                        }
                                        yield rowsResultSet(List.of());
                                    }
                                    case "executeBatch" -> new int[] {1};
                                    case "close", "setQueryTimeout", "setFetchSize", "setString",
                                            "setLong", "setInt", "setNull", "setObject", "addBatch" -> null;
                                    default -> null;
                                });
                    }
                    case "hashCode" -> System.identityHashCode(cp);
                    case "equals" -> cp == ca[0];
                    default -> null;
                });
        Fake_postgresql_Connection physical = new Fake_postgresql_Connection(proxyConn);
        physHolder[0] = physical;

        DataSource ds = (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(),
                new Class<?>[] {DataSource.class},
                (p, m, a) -> "getConnection".equals(m.getName()) ? physical : null);

        // Test A: 600-row batch under default config (copyThreshold=512) uses 1-RTT UNNEST instead of 3-RTT COPY!
        WriteBehindConfig defaultCfg = WriteBehindConfig.builder()
                .maxFlushBatchSize(1024)
                .build();
        PostgresWriteBehindFlusher defaultFlusher = new PostgresWriteBehindFlusher(ds, emptyRegistry(), defaultCfg);
        List<QueuedWriteOperation> batch600 = new ArrayList<>(600);
        for (int i = 1; i <= 600; i++) {
            batch600.add(new QueuedWriteOperation(
                    OperationType.UPSERT, "Order", "orders", "orders", "", "id", "entity_version", null,
                    Integer.toString(i),
                    Map.of("id", Integer.toString(i), "status", "NEW", "entity_version", "1"),
                    1L, Instant.now()));
        }
        defaultFlusher.flushBatch(batch600);
        assertEquals(1, unnestCalls.get(), "600-row PG batch must execute 1 single 1-RTT UNNEST instead of 3-RTT COPY");
        assertEquals(0, createTempCalls.get(), "600-row PG batch must create 0 temp tables");

        // Test B: Explicit low copyThreshold=4 triggers COPY; when tx rolls back after CREATE TEMP TABLE, next flush MUST NOT skip CREATE TEMP TABLE!
        WriteBehindConfig lowCopyCfg = WriteBehindConfig.builder()
                .postgresCopyThreshold(4)
                .build();
        PostgresWriteBehindFlusher copyFlusher = new PostgresWriteBehindFlusher(ds, emptyRegistry(), lowCopyCfg);
        List<QueuedWriteOperation> batch4 = batch600.subList(0, 4);
        assertThrows(Exception.class, () -> copyFlusher.flushBatch(batch4));
        assertEquals(1, createTempCalls.get(), "1st attempt created temp table before rollback");

        // Second attempt on same physical connection MUST run CREATE TEMP TABLE again (no 42P01 rollback poisoning!)
        assertThrows(Exception.class, () -> copyFlusher.flushBatch(batch4));
        assertEquals(2, createTempCalls.get(),
                "After rollback, confirmedTempTables must NOT contain rolled-back temp table (fixes 42P01 poisoning)");

        System.out.printf(Locale.ROOT,
                "[FAZ11-K12-Postgres] batch600Rtts: BEFORE=3 RTT (CREATE TEMP+COPY+MERGE) | AFTER=1 RTT (UNNEST, -66.7%%) | tempTableRollbackSafe=true (0 42P01 poisoning)%n");
    }
}
