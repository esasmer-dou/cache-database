package com.reactor.cachedb.jdbc;

import static org.junit.jupiter.api.Assertions.*;

import com.reactor.cachedb.core.model.EntityCodec;
import com.reactor.cachedb.core.model.EntityMetadata;
import com.reactor.cachedb.core.model.OperationType;
import com.reactor.cachedb.core.model.RelationDefinition;
import com.reactor.cachedb.core.query.QueryFilter;
import com.reactor.cachedb.core.query.QuerySpec;
import com.reactor.cachedb.core.queue.QueuedWriteOperation;
import com.reactor.cachedb.core.repository.SourceSqlQuery;
import java.lang.reflect.Proxy;
import java.sql.CallableStatement;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import javax.sql.DataSource;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

class Faz6Proposal5SqlProvidersTest {

    record Row(Long id, String name, Long entityVersion) {}

    private static EntityMetadata<Row, Long> rowMetadata() {
        return new EntityMetadata<>() {
            @Override public String entityName() { return "Row"; }
            @Override public String tableName() { return "f6_rows"; }
            @Override public String redisNamespace() { return "f6_rows"; }
            @Override public String idColumn() { return "id"; }
            @Override public String versionColumn() { return "entity_version"; }
            @Override public Class<Row> entityType() { return Row.class; }
            @Override public Function<Row, Long> idAccessor() { return Row::id; }
            @Override public List<String> columns() { return List.of("id", "name", "entity_version"); }
            @Override public Map<String, String> columnTypes() {
                return Map.of("id", "java.lang.Long", "name", "java.lang.String", "entity_version", "java.lang.Long");
            }
            @Override public List<RelationDefinition> relations() { return List.of(); }
        };
    }

    private static EntityCodec<Row> rowCodec() {
        return new EntityCodec<>() {
            @Override public String toRedisValue(Row e) { return e.id() + "|" + e.name() + "|" + e.entityVersion(); }
            @Override public Row fromRedisValue(String s) {
                String[] p = s.split("\\|");
                return new Row(Long.parseLong(p[0]), p[1], Long.parseLong(p[2]));
            }
            @Override public Map<String, Object> toColumns(Row e) {
                return Map.of("id", e.id(), "name", e.name(), "entity_version", e.entityVersion());
            }
            @Override public Row fromColumns(Map<String, Object> c) {
                return new Row(((Number) c.get("id")).longValue(), String.valueOf(c.get("name")), ((Number) c.get("entity_version")).longValue());
            }
            @Override public boolean directResultSetAccess() { return true; }
            @Override public int[] resolveResultSetOrdinals(String[] labels) { return new int[] {1, 2, 3}; }
            @Override public Row fromResultSet(ResultSet rs, int[] o) throws SQLException {
                return new Row(rs.getLong(o[0]), rs.getString(o[1]), rs.getLong(o[2]));
            }
        };
    }

    @Test
    void loaderUsesDirectPkSqlAndPowerOfTwoInPaddingAndPrimitiveVersion() throws Exception {
        JdbcDataSource h2 = new JdbcDataSource();
        h2.setURL("jdbc:h2:mem:f6p5-" + UUID.randomUUID() + ";MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1");
        try (Connection c = h2.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE f6_rows (id BIGINT PRIMARY KEY, name VARCHAR(64), entity_version BIGINT)");
            for (long i = 1; i <= 10; i++) {
                st.execute("INSERT INTO f6_rows VALUES (" + i + ", 'row-" + i + "', " + (i * 10) + ")");
            }
        }

        List<String> capturedSql = new ArrayList<>();
        DataSource observing = (DataSource) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] {DataSource.class},
                (proxy, method, args) -> {
                    if ("getConnection".equals(method.getName())) {
                        Connection real = h2.getConnection();
                        return Proxy.newProxyInstance(
                                getClass().getClassLoader(),
                                new Class<?>[] {Connection.class},
                                (cp, cm, ca) -> {
                                    if ("prepareStatement".equals(cm.getName()) && ca != null && ca.length >= 1) {
                                        capturedSql.add((String) ca[0]);
                                    }
                                    return cm.invoke(real, ca);
                                });
                    }
                    return method.invoke(h2, args);
                });

        JdbcEntitySourceLoader<Row, Long> loader = new JdbcEntitySourceLoader<>(
                observing, rowMetadata(), rowCodec(), 100, 30, JdbcQueryDialects.resolve(h2));

        // 1. loadVersionedById must avoid ORDER BY / OFFSET pagination on direct PK lookup
        var single = loader.loadVersionedById(3L).orElseThrow();
        assertEquals(3L, single.entity().id());
        assertEquals(30L, single.version());
        assertFalse(capturedSql.get(0).contains("ORDER BY"),
                "PK lookup should not pay ORDER BY / OFFSET overhead: " + capturedSql.get(0));

        // 2. IN (3 items) and IN (4 items) must generate the EXACT same power-of-2 padded SQL plan!
        capturedSql.clear();
        var in3 = loader.load(QuerySpec.where(QueryFilter.in("id", List.of(1L, 2L, 3L))).limitTo(10));
        var in4 = loader.load(QuerySpec.where(QueryFilter.in("id", List.of(1L, 2L, 3L, 4L))).limitTo(10));
        assertEquals(3, in3.size());
        assertEquals(4, in4.size());
        assertEquals(capturedSql.get(0), capturedSql.get(1),
                "IN(3) and IN(4) must share the identical 4-placeholder padded SQL plan");
    }

    @Test
    void sourceSqlRepositoryRestoresReadOnlyFlagOnNonPostgresConnections() throws Exception {
        JdbcDataSource h2 = new JdbcDataSource();
        h2.setURL("jdbc:h2:mem:f6ro-" + UUID.randomUUID() + ";MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1");
        try (Connection c = h2.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE f6_rows (id BIGINT PRIMARY KEY, name VARCHAR(64), entity_version BIGINT)");
            st.execute("INSERT INTO f6_rows VALUES (1, 'ok', 5)");
        }
        AtomicBoolean readOnlyState = new AtomicBoolean(false);
        AtomicInteger setReadOnlyCalls = new AtomicInteger();
        DataSource tracking = (DataSource) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] {DataSource.class},
                (proxy, method, args) -> {
                    if ("getConnection".equals(method.getName())) {
                        Connection real = h2.getConnection();
                        return Proxy.newProxyInstance(
                                getClass().getClassLoader(),
                                new Class<?>[] {Connection.class},
                                (cp, cm, ca) -> {
                                    if ("isReadOnly".equals(cm.getName())) return readOnlyState.get();
                                    if ("setReadOnly".equals(cm.getName())) {
                                        setReadOnlyCalls.incrementAndGet();
                                        readOnlyState.set((Boolean) ca[0]);
                                        return null;
                                    }
                                    return cm.invoke(real, ca);
                                });
                    }
                    return method.invoke(h2, args);
                });

        JdbcSourceSqlRepository<Row> repo = new JdbcSourceSqlRepository<>(tracking, rowCodec());
        List<Row> rows = repo.query(SourceSqlQuery.of("SELECT id, name, entity_version FROM f6_rows", List.of(), 10));
        assertEquals(1, rows.size());
        assertFalse(readOnlyState.get(), "Connection readOnly flag must be restored to false in finally on non-PG DBs");
        assertEquals(2, setReadOnlyCalls.get(), "Expected setReadOnly(true) then setReadOnly(false)");
    }

    @Test
    void outboxAdapterSkipsRedundantIsolationRestoreWhenUnchanged() throws Exception {
        JdbcDataSource h2 = new JdbcDataSource();
        h2.setURL("jdbc:h2:mem:f6ob-" + UUID.randomUUID() + ";MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1");
        try (Connection c = h2.getConnection(); Statement st = c.createStatement()) {
            st.execute("""
                    CREATE TABLE outbox_events (
                        id BIGINT PRIMARY KEY,
                        entity_name VARCHAR(64),
                        entity_id VARCHAR(64),
                        event_type VARCHAR(16),
                        payload_json VARCHAR(256),
                        entity_version BIGINT,
                        occurred_at TIMESTAMP,
                        event_source VARCHAR(64)
                    )
                    """);
        }
        AtomicInteger setIsolationCalls = new AtomicInteger();
        DataSource tracking = (DataSource) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] {DataSource.class},
                (proxy, method, args) -> {
                    if ("getConnection".equals(method.getName())) {
                        Connection real = h2.getConnection();
                        return Proxy.newProxyInstance(
                                getClass().getClassLoader(),
                                new Class<?>[] {Connection.class},
                                (cp, cm, ca) -> {
                                    if ("getTransactionIsolation".equals(cm.getName())) {
                                        return Connection.TRANSACTION_READ_COMMITTED;
                                    }
                                    if ("setTransactionIsolation".equals(cm.getName())) {
                                        setIsolationCalls.incrementAndGet();
                                        return null;
                                    }
                                    return cm.invoke(real, ca);
                                });
                    }
                    return method.invoke(h2, args);
                });

        JdbcOutboxDialect h2Dialect = new JdbcOutboxDialect() {
            @Override public String name() { return "h2"; }
            @Override public String createCheckpointTableSql(String t) {
                return "CREATE TABLE IF NOT EXISTS " + t
                        + " (adapter_name VARCHAR(128) PRIMARY KEY, last_event_id BIGINT NOT NULL, updated_at TIMESTAMP NOT NULL)";
            }
            @Override public String readBatchSql(JdbcOutboxMapping m, int batchSize) {
                return "SELECT " + m.idColumn() + ", " + m.entityColumn() + ", " + m.entityIdColumn() + ", "
                        + m.typeColumn() + ", " + m.payloadColumn() + ", " + m.versionColumn() + ", "
                        + m.occurredAtColumn() + ", " + m.sourceColumn() + " FROM " + m.outboxTable()
                        + " WHERE " + m.idColumn() + " > ? ORDER BY " + m.idColumn() + " ASC LIMIT ?";
            }
            @Override public void bindReadBatch(PreparedStatement st, long cp, int bs) throws SQLException {
                st.setLong(1, cp);
                st.setInt(2, bs);
            }
            @Override public String writeCheckpointSql(String t) {
                return "UPDATE " + t + " SET last_event_id = ?, updated_at = CURRENT_TIMESTAMP WHERE adapter_name = ?";
            }
            @Override public void bindWriteCheckpoint(PreparedStatement st, String a, long id) throws SQLException {
                st.setLong(1, id);
                st.setString(2, a);
            }
        };

        try (JdbcOutboxExternalChangeFeedAdapter adapter = JdbcOutboxExternalChangeFeedAdapter
                .builder(tracking, h2Dialect)
                .outboxTable("outbox_events")
                .adapterName("test")
                .transactionIsolation(Connection.TRANSACTION_READ_COMMITTED)
                .build()) {
            assertEquals(0, adapter.pollOnce(event -> {}));
            assertEquals(0, adapter.pollOnce(event -> {}));
            assertEquals(0, setIsolationCalls.get(),
                    "Outbox polling must fire 0 setTransactionIsolation calls when isolation is already matched");
        }
    }
}
