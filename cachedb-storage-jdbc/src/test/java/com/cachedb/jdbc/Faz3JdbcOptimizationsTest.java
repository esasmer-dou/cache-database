package com.reactor.cachedb.jdbc;

import static org.junit.jupiter.api.Assertions.*;

import com.reactor.cachedb.core.model.EntityCodec;
import com.reactor.cachedb.core.model.EntityMetadata;
import com.reactor.cachedb.core.model.RelationDefinition;
import com.reactor.cachedb.core.protection.ProtectionKey;
import com.reactor.cachedb.core.protection.TenantPurgeProtocol.Generation;
import com.reactor.cachedb.core.tenant.CacheTenantContext;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

class Faz3JdbcOptimizationsTest {

    record OrderRow(long id, String name, BigDecimal amount) {}

    @Test
    void jdbcEntitySourceLoaderUsesDirectResultSetAndCaseInsensitiveRowSchemaForUppercaseColumns() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:faz3_rs_hydration;DB_CLOSE_DELAY=-1");
        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE faz3_orders (ID BIGINT PRIMARY KEY, NAME VARCHAR(128), AMOUNT DECIMAL(12,2), VERSION BIGINT)");
            st.execute("INSERT INTO faz3_orders VALUES (1, 'Alpha', 19.95, 3), (2, 'Beta', 42.00, 5)");
        }

        EntityMetadata<OrderRow, Long> metadata = orderMetadata();
        AtomicInteger directHits = new AtomicInteger();
        EntityCodec<OrderRow> directCodec = new EntityCodec<>() {
            @Override public boolean directResultSetAccess() { return true; }
            @Override public int[] resolveResultSetOrdinals(String[] labels) {
                int[] ord = {-1, -1, -1};
                for (int i = 0; i < labels.length; i++) {
                    switch (labels[i].toLowerCase(Locale.ROOT)) {
                        case "id" -> ord[0] = i + 1;
                        case "name" -> ord[1] = i + 1;
                        case "amount" -> ord[2] = i + 1;
                        default -> { }
                    }
                }
                return ord;
            }
            @Override public OrderRow fromResultSet(ResultSet rs, int[] ord) throws SQLException {
                directHits.incrementAndGet();
                return new OrderRow(rs.getLong(ord[0]), rs.getString(ord[1]), rs.getBigDecimal(ord[2]));
            }
            @Override public String toRedisValue(OrderRow e) { return e.id() + ":" + e.name(); }
            @Override public OrderRow fromRedisValue(String v) { throw new UnsupportedOperationException(); }
            @Override public Map<String, Object> toColumns(OrderRow e) {
                return Map.of("id", e.id(), "name", e.name(), "amount", e.amount());
            }
        };

        JdbcEntitySourceLoader<OrderRow, Long> directLoader = new JdbcEntitySourceLoader<>(
                ds, metadata, directCodec, 100, 5, JdbcQueryDialects.resolve(ds));
        var loaded = directLoader.loadVersionedById(1L).orElseThrow();
        assertEquals(new OrderRow(1L, "Alpha", new BigDecimal("19.95")), loaded.entity());
        assertEquals(3L, loaded.version());
        assertEquals(1, directHits.get());

        // Also verify fallback RowSchema / IndexedRowMap O(1) lookup with uppercase H2/Oracle labels.
        EntityCodec<OrderRow> mapCodec = new EntityCodec<>() {
            @Override public OrderRow fromColumns(Map<String, Object> columns) {
                return new OrderRow(
                        ((Number) columns.get("id")).longValue(),
                        (String) columns.get("name"),
                        (BigDecimal) columns.get("amount"));
            }
            @Override public String toRedisValue(OrderRow e) { return e.id() + ":" + e.name(); }
            @Override public OrderRow fromRedisValue(String v) { throw new UnsupportedOperationException(); }
            @Override public Map<String, Object> toColumns(OrderRow e) {
                return Map.of("id", e.id(), "name", e.name(), "amount", e.amount());
            }
        };
        JdbcEntitySourceLoader<OrderRow, Long> mapLoader = new JdbcEntitySourceLoader<>(
                ds, metadata, mapCodec, 100, 5, JdbcQueryDialects.resolve(ds));
        var fallbackLoaded = mapLoader.loadVersionedById(2L).orElseThrow();
        assertEquals(new OrderRow(2L, "Beta", new BigDecimal("42.00")), fallbackLoaded.entity());
        assertEquals(5L, fallbackLoaded.version());
    }

    @Test
    void jdbcTenantPurgeGuardBatchesMultiTenantAuthorizeWritesAndRejectsMismatchedGeneration() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:faz3_tenant_guard;MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE cachedb_tenant_guard (
                        scope_token CHAR(64) NOT NULL,
                        tenant_token CHAR(64) NOT NULL,
                        generation BIGINT NOT NULL,
                        gate_state VARCHAR(6) NOT NULL,
                        operation_id VARCHAR(36),
                        lease_epoch BIGINT DEFAULT 0 NOT NULL,
                        lease_owner VARCHAR(36),
                        lease_until TIMESTAMP WITH TIME ZONE,
                        PRIMARY KEY (scope_token, tenant_token)
                    )""");
            st.execute("""
                    CREATE TABLE cachedb_purge_progress (
                        scope_token CHAR(64) NOT NULL,
                        tenant_token CHAR(64) NOT NULL,
                        payload VARBINARY(32768) NOT NULL,
                        PRIMARY KEY (scope_token, tenant_token)
                    )""");
        }
        JdbcTenantPurgeGuard guard = new JdbcTenantPurgeGuard(ds, JdbcTenantPurgeDialect.POSTGRES, 2, 4);
        List<Generation> generations = new ArrayList<>();
        try (Connection conn = ds.getConnection();
                var insert = conn.prepareStatement(
                        "INSERT INTO cachedb_tenant_guard (scope_token, tenant_token, generation, gate_state, lease_epoch) VALUES (?, ?, ?, 'OPEN', 0)")) {
            for (int i = 0; i < 16; i++) {
                ProtectionKey key = ProtectionKey.of("orders", "tenant-" + i);
                insert.setString(1, key.scopeToken());
                insert.setString(2, key.tenantToken());
                insert.setLong(3, 1L);
                insert.executeUpdate();
                generations.add(new Generation(key, 1L));
            }
        }

        // Batched authorization across 16 tenants in one SQL statement succeeds.
        try (Connection conn = ds.getConnection()) {
            conn.setAutoCommit(false);
            guard.authorizeWrites(conn, generations);
            conn.commit();
        }

        // Wrong generation on one tenant inside the batch fails closed with CDBGG.
        List<Generation> withStale = new ArrayList<>(generations);
        withStale.set(7, new Generation(ProtectionKey.of("orders", "tenant-7"), 99L));
        try (Connection conn = ds.getConnection()) {
            conn.setAutoCommit(false);
            SQLException failure = assertThrows(SQLException.class, () -> guard.authorizeWrites(conn, withStale));
            assertEquals("CDBGG", failure.getSQLState());
            conn.rollback();
        }
    }

    @Test
    void jdbcPooledSequenceIdGeneratorIsLockFreeAndUniqueUnderConcurrency() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:faz3_seq;DB_CLOSE_DELAY=-1");
        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            st.execute("CREATE SEQUENCE faz3_order_seq START WITH 1000 INCREMENT BY 1");
        }
        JdbcPooledSequenceIdGenerator generator = new JdbcPooledSequenceIdGenerator(
                ds, "faz3_order_seq", 64);

        int threads = 8;
        int perThread = 500;
        Set<Long> seen = ConcurrentHashMap.newKeySet(threads * perThread);
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                futures.add(pool.submit(() -> {
                    for (int i = 0; i < perThread; i++) {
                        long id = generator.nextId();
                        assertTrue(id >= 1000L);
                        assertTrue(seen.add(id), "Duplicate generated ID: " + id);
                    }
                }));
            }
            for (Future<?> f : futures) {
                f.get(15, TimeUnit.SECONDS);
            }
        }
        assertEquals(threads * perThread, seen.size());
    }

    private static EntityMetadata<OrderRow, Long> orderMetadata() {
        return new EntityMetadata<>() {
            @Override public String entityName() { return "OrderRow"; }
            @Override public String tableName() { return "faz3_orders"; }
            @Override public String redisNamespace() { return "faz3_orders"; }
            @Override public String idColumn() { return "id"; }
            @Override public String versionColumn() { return "version"; }
            @Override public Class<OrderRow> entityType() { return OrderRow.class; }
            @Override public Function<OrderRow, Long> idAccessor() { return OrderRow::id; }
            @Override public List<String> columns() { return List.of("id", "name", "amount"); }
            @Override public List<RelationDefinition> relations() { return List.of(); }
        };
    }
}
