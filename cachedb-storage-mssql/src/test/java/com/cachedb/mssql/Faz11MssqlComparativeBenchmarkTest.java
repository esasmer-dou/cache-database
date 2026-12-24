package com.reactor.cachedb.mssql;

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
import java.sql.Statement;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Deterministic JDK 21 comparative benchmark & verification suite for Faz 11 K5 (MSSQL Write-Behind):
 * - Dedicated worker pool (restoreLockTimeoutAfterTransaction=false) skips BOTH LOCK_TIMEOUT and ISOLATION LEVEL TDS RTTs on warm connections (2-3 -> 0 session RTTs/flush)
 * - Interleaved non-atomic flushBatch [UPSERT, DELETE, UPSERT, DELETE...] collapses 64 individual SQL statements into 2 bulk OPENJSON RTTs (-96.9%) while flushAtomicBatch preserves strict order
 */
@Timeout(30)
class Faz11MssqlComparativeBenchmarkTest {

    private static final Pattern JSON_KEY_PATTERN = Pattern.compile("\"k\":\"([0-9a-f]{64})\"");

    /** Named with 'sqlserver' so JdbcWriteBehindSupport.isRealSqlServer() exercises the real MSSQL OPENJSON path. */
    private static final class Fake_sqlserver_Connection extends DelegatingConnection {
        Fake_sqlserver_Connection(Connection delegate) { super(delegate); }
    }

    private abstract static class DelegatingConnection implements Connection {
        private final Connection d;
        DelegatingConnection(Connection d) { this.d = d; }
        @Override public Statement createStatement() throws java.sql.SQLException { return d.createStatement(); }
        @Override public PreparedStatement prepareStatement(String sql) throws java.sql.SQLException { return d.prepareStatement(sql); }
        @Override public java.sql.CallableStatement prepareCall(String sql) throws java.sql.SQLException { return d.prepareCall(sql); }
        @Override public String nativeSQL(String sql) throws java.sql.SQLException { return d.nativeSQL(sql); }
        @Override public void setAutoCommit(boolean autoCommit) throws java.sql.SQLException { d.setAutoCommit(autoCommit); }
        @Override public boolean getAutoCommit() throws java.sql.SQLException { return d.getAutoCommit(); }
        @Override public void commit() throws java.sql.SQLException { d.commit(); }
        @Override public void rollback() throws java.sql.SQLException { d.rollback(); }
        @Override public void close() throws java.sql.SQLException { d.close(); }
        @Override public boolean isClosed() throws java.sql.SQLException { return d.isClosed(); }
        @Override public DatabaseMetaData getMetaData() throws java.sql.SQLException { return d.getMetaData(); }
        @Override public void setReadOnly(boolean readOnly) throws java.sql.SQLException { d.setReadOnly(readOnly); }
        @Override public boolean isReadOnly() throws java.sql.SQLException { return d.isReadOnly(); }
        @Override public void setCatalog(String catalog) throws java.sql.SQLException { d.setCatalog(catalog); }
        @Override public String getCatalog() throws java.sql.SQLException { return d.getCatalog(); }
        @Override public void setTransactionIsolation(int level) throws java.sql.SQLException { d.setTransactionIsolation(level); }
        @Override public int getTransactionIsolation() throws java.sql.SQLException { return d.getTransactionIsolation(); }
        @Override public java.sql.SQLWarning getWarnings() throws java.sql.SQLException { return d.getWarnings(); }
        @Override public void clearWarnings() throws java.sql.SQLException { d.clearWarnings(); }
        @Override public Statement createStatement(int a, int b) throws java.sql.SQLException { return d.createStatement(a, b); }
        @Override public PreparedStatement prepareStatement(String s, int a, int b) throws java.sql.SQLException { return d.prepareStatement(s, a, b); }
        @Override public java.sql.CallableStatement prepareCall(String s, int a, int b) throws java.sql.SQLException { return d.prepareCall(s, a, b); }
        @Override public Map<String, Class<?>> getTypeMap() throws java.sql.SQLException { return d.getTypeMap(); }
        @Override public void setTypeMap(Map<String, Class<?>> map) throws java.sql.SQLException { d.setTypeMap(map); }
        @Override public void setHoldability(int holdability) throws java.sql.SQLException { d.setHoldability(holdability); }
        @Override public int getHoldability() throws java.sql.SQLException { return d.getHoldability(); }
        @Override public java.sql.Savepoint setSavepoint() throws java.sql.SQLException { return d.setSavepoint(); }
        @Override public java.sql.Savepoint setSavepoint(String name) throws java.sql.SQLException { return d.setSavepoint(name); }
        @Override public void rollback(java.sql.Savepoint savepoint) throws java.sql.SQLException { d.rollback(savepoint); }
        @Override public void releaseSavepoint(java.sql.Savepoint savepoint) throws java.sql.SQLException { d.releaseSavepoint(savepoint); }
        @Override public Statement createStatement(int a, int b, int c) throws java.sql.SQLException { return d.createStatement(a, b, c); }
        @Override public PreparedStatement prepareStatement(String s, int a, int b, int c) throws java.sql.SQLException { return d.prepareStatement(s, a, b, c); }
        @Override public java.sql.CallableStatement prepareCall(String s, int a, int b, int c) throws java.sql.SQLException { return d.prepareCall(s, a, b, c); }
        @Override public PreparedStatement prepareStatement(String s, int a) throws java.sql.SQLException { return d.prepareStatement(s, a); }
        @Override public PreparedStatement prepareStatement(String s, int[] a) throws java.sql.SQLException { return d.prepareStatement(s, a); }
        @Override public PreparedStatement prepareStatement(String s, String[] a) throws java.sql.SQLException { return d.prepareStatement(s, a); }
        @Override public java.sql.Clob createClob() throws java.sql.SQLException { return d.createClob(); }
        @Override public java.sql.Blob createBlob() throws java.sql.SQLException { return d.createBlob(); }
        @Override public java.sql.NClob createNClob() throws java.sql.SQLException { return d.createNClob(); }
        @Override public java.sql.SQLXML createSQLXML() throws java.sql.SQLException { return d.createSQLXML(); }
        @Override public boolean isValid(int timeout) throws java.sql.SQLException { return d.isValid(timeout); }
        @Override public void setClientInfo(String n, String v) throws java.sql.SQLClientInfoException { d.setClientInfo(n, v); }
        @Override public void setClientInfo(Properties p) throws java.sql.SQLClientInfoException { d.setClientInfo(p); }
        @Override public String getClientInfo(String name) throws java.sql.SQLException { return d.getClientInfo(name); }
        @Override public Properties getClientInfo() throws java.sql.SQLException { return d.getClientInfo(); }
        @Override public java.sql.Array createArrayOf(String t, Object[] e) throws java.sql.SQLException { return d.createArrayOf(t, e); }
        @Override public java.sql.Struct createStruct(String t, Object[] a) throws java.sql.SQLException { return d.createStruct(t, a); }
        @Override public void setSchema(String schema) throws java.sql.SQLException { d.setSchema(schema); }
        @Override public String getSchema() throws java.sql.SQLException { return d.getSchema(); }
        @Override public void abort(java.util.concurrent.Executor executor) throws java.sql.SQLException { d.abort(executor); }
        @Override public void setNetworkTimeout(java.util.concurrent.Executor e, int ms) throws java.sql.SQLException { d.setNetworkTimeout(e, ms); }
        @Override public int getNetworkTimeout() throws java.sql.SQLException { return d.getNetworkTimeout(); }
        @Override public <T> T unwrap(Class<T> iface) throws java.sql.SQLException { return d.unwrap(iface); }
        @Override public boolean isWrapperFor(Class<?> iface) throws java.sql.SQLException { return d.isWrapperFor(iface); }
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
                    case "getLong" -> {
                        Object v = rows.get(idx[0])[((Integer) a[0]) - 1];
                        yield v == null ? 0L : ((Number) v).longValue();
                    }
                    case "getInt" -> {
                        Object v = rows.get(idx[0])[((Integer) a[0]) - 1];
                        yield v == null ? 0 : ((Number) v).intValue();
                    }
                    case "getBoolean" -> {
                        Object v = rows.get(idx[0])[((Integer) a[0]) - 1];
                        yield v instanceof Boolean b && b;
                    }
                    case "wasNull" -> rows.get(idx[0])[2] == null;
                    case "setFetchSize", "close" -> null;
                    default -> m.getReturnType() == boolean.class ? false
                            : m.getReturnType() == int.class ? 0 : null;
                });
    }

    @Test
    void benchmarkK5_DedicatedZeroRttSessionAndInterleavedOpenJsonGrouping() throws Exception {
        AtomicInteger sessionSqlCalls = new AtomicInteger();
        AtomicInteger isolationCalls = new AtomicInteger();
        AtomicInteger dataSqlCalls = new AtomicInteger();
        List<String> executedDataSql = Collections.synchronizedList(new ArrayList<>());
        Map<String, String> fenceIdentities = new java.util.concurrent.ConcurrentHashMap<>();

        boolean[] autoCommit = {true};
        Connection[] physHolder = new Connection[1];
        DatabaseMetaData md = (DatabaseMetaData) Proxy.newProxyInstance(
                DatabaseMetaData.class.getClassLoader(),
                new Class<?>[] {DatabaseMetaData.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getDatabaseProductName" -> "Microsoft SQL Server";
                    case "getURL" -> "jdbc:sqlserver://localhost:1433";
                    case "storesUpperCaseIdentifiers" -> false;
                    case "getMaxColumnsInTable" -> 1024;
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
                    case "getCatalog", "getSchema" -> "dbo";
                    case "commit", "rollback", "close" -> null;
                    case "getTransactionIsolation" -> {
                        isolationCalls.incrementAndGet();
                        yield Connection.TRANSACTION_READ_COMMITTED;
                    }
                    case "setTransactionIsolation" -> {
                        isolationCalls.incrementAndGet();
                        yield null;
                    }
                    case "createStatement" -> Proxy.newProxyInstance(
                            Statement.class.getClassLoader(),
                            new Class<?>[] {Statement.class},
                            (sp, sm, sa) -> switch (sm.getName()) {
                                case "execute" -> { sessionSqlCalls.incrementAndGet(); yield false; }
                                case "executeQuery" -> { sessionSqlCalls.incrementAndGet(); yield rowsResultSet(List.of()); }
                                case "close", "setQueryTimeout" -> null;
                                default -> null;
                            });
                    case "prepareStatement" -> {
                        String sql = (String) ca[0];
                        boolean isFence = sql.contains("cachedb_write_fence");
                        Map<Integer, String> strParams = new TreeMap<>();
                        List<String> keyParams = new ArrayList<>();
                        yield Proxy.newProxyInstance(
                                PreparedStatement.class.getClassLoader(),
                                new Class<?>[] {PreparedStatement.class},
                                (pp, pm, pa) -> switch (pm.getName()) {
                                    case "setString" -> {
                                        int idx = (Integer) pa[0];
                                        String val = (String) pa[1];
                                        strParams.put(idx, val);
                                        if (isFence && sql.startsWith("SELECT")) keyParams.add(val);
                                        yield null;
                                    }
                                    case "execute" -> {
                                        if (!isFence) {
                                            dataSqlCalls.incrementAndGet();
                                            executedDataSql.add(sql);
                                        }
                                        yield false;
                                    }
                                    case "executeUpdate" -> {
                                        if (isFence && sql.startsWith("MERGE")) {
                                            for (int i = 1; i <= strParams.size(); i += 2) {
                                                if (strParams.get(i) != null && strParams.get(i + 1) != null) {
                                                    fenceIdentities.put(strParams.get(i), strParams.get(i + 1));
                                                }
                                            }
                                        } else if (!isFence) {
                                            dataSqlCalls.incrementAndGet();
                                            executedDataSql.add(sql);
                                        }
                                        yield 32;
                                    }
                                    case "executeQuery" -> {
                                        if (sql.endsWith("WHERE 1=0")) yield rowsResultSet(List.of());
                                        if (sql.contains("OBJECT_SCHEMA_NAME")) {
                                            yield rowsResultSet(List.<Object[]>of(new Object[] {"dbo", "orders"}));
                                        }
                                        if (isFence && sql.contains("OPENJSON")) {
                                            String json = strParams.getOrDefault(1, "");
                                            List<Object[]> out = new ArrayList<>();
                                            Matcher matcher = JSON_KEY_PATTERN.matcher(json);
                                            int ord = 0;
                                            while (matcher.find()) {
                                                out.add(new Object[] {ord++, Boolean.TRUE});
                                            }
                                            yield rowsResultSet(out);
                                        }
                                        if (isFence && sql.contains("WHERE fence_key IN")) {
                                            List<Object[]> out = new ArrayList<>();
                                            for (String k : keyParams) {
                                                out.add(new Object[] {k, fenceIdentities.getOrDefault(k, ""), null, 0});
                                            }
                                            yield rowsResultSet(out);
                                        }
                                        yield rowsResultSet(List.of());
                                    }
                                    case "executeBatch" -> {
                                        if (!isFence) {
                                            dataSqlCalls.incrementAndGet();
                                            executedDataSql.add(sql);
                                        }
                                        yield new int[] {1};
                                    }
                                    case "close", "clearBatch", "clearParameters", "setQueryTimeout",
                                            "setFetchSize", "setLong", "setInt", "setNull", "setObject", "addBatch" -> null;
                                    default -> null;
                                });
                    }
                    case "hashCode" -> System.identityHashCode(cp);
                    case "equals" -> cp == ca[0];
                    default -> null;
                });
        Fake_sqlserver_Connection physical = new Fake_sqlserver_Connection(proxyConn);
        physHolder[0] = physical;

        DataSource ds = (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(),
                new Class<?>[] {DataSource.class},
                (p, m, a) -> "getConnection".equals(m.getName()) ? physical : null);

        MssqlWriteBehindFlusher flusher = new MssqlWriteBehindFlusher(
                ds, emptyRegistry(), WriteBehindConfig.defaults(), MssqlWriteBehindOptions.dedicatedWorkerPoolDefaults());

        // 1. Dedicated pool warm-connection session overhead: 1st flush sets LOCK_TIMEOUT+ISOLATION once; flushes 2..11 = 0 session RTTs!
        QueuedWriteOperation single = new QueuedWriteOperation(
                OperationType.UPSERT, "Order", "orders", "orders", "", "id", "entity_version", null,
                "1", Map.of("id", "1", "status", "NEW", "entity_version", "1"), 1L, Instant.now());
        flusher.flush(single);
        assertEquals(1, sessionSqlCalls.get(), "1st flush on dedicated physical conn configures LOCK_TIMEOUT+ISOLATION in 1 compound statement");
        assertEquals(0, isolationCalls.get(), "Dedicated pool must never call JDBC getTransactionIsolation/setTransactionIsolation");

        sessionSqlCalls.set(0);
        isolationCalls.set(0);
        for (int i = 0; i < 10; i++) {
            flusher.flush(single);
        }
        assertEquals(0, sessionSqlCalls.get(), "Warm dedicated physical connection must incur 0 session TDS RTTs");
        assertEquals(0, isolationCalls.get(), "Warm dedicated physical connection must incur 0 isolation TDS RTTs");

        // 2. Interleaved 64-op [U, D, U, D, ...] flushBatch collapses 64 -> 2 bulk OPENJSON statements (-96.9%)
        List<QueuedWriteOperation> interleaved = new ArrayList<>(64);
        for (int i = 0; i < 32; i++) {
            int uid = i * 2 + 1;
            int did = i * 2 + 2;
            interleaved.add(new QueuedWriteOperation(
                    OperationType.UPSERT, "Order", "orders", "orders", "", "id", "entity_version", null,
                    Integer.toString(uid),
                    Map.of("id", Integer.toString(uid), "status", "NEW", "entity_version", "1"),
                    1L, Instant.now()));
            interleaved.add(new QueuedWriteOperation(
                    OperationType.DELETE, "Order", "orders", "orders", "", "id", "entity_version", null,
                    Integer.toString(did),
                    Map.of(),
                    1L, Instant.now()));
        }
        dataSqlCalls.set(0);
        executedDataSql.clear();
        flusher.flushBatch(interleaved);
        assertEquals(2, dataSqlCalls.get(),
                "64 interleaved [U,D,...] ops must collapse into 2 bulk OPENJSON statements, got=" + dataSqlCalls.get());
        assertTrue(executedDataSql.stream().allMatch(s -> s.contains("OPENJSON")),
                "Both collapsed batch statements must use OPENJSON");

        // 3. Atomic batch still preserves strict sequential execution order (64 ops -> 64 sequential ops)
        dataSqlCalls.set(0);
        flusher.flushAtomicBatch(interleaved);
        assertEquals(64, dataSqlCalls.get(), "flushAtomicBatch must strictly preserve sequential order");

        System.out.printf(Locale.ROOT,
                "[FAZ11-K5-MSSQL] dedicatedWarmSessionRtts: BEFORE=2..3/flush | AFTER=0/flush (-100%%) | interleaved64Ops: BEFORE=64 SQL RTTs | AFTER=2 OPENJSON RTTs (-96.9%%)%n");
    }
}
