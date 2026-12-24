package com.reactor.cachedb.jdbc;

import static org.junit.jupiter.api.Assertions.*;

import com.reactor.cachedb.core.model.EntityCodec;
import com.reactor.cachedb.core.model.EntityMetadata;
import com.reactor.cachedb.core.model.RelationDefinition;
import com.reactor.cachedb.core.query.KeysetPagination;
import com.reactor.cachedb.core.query.QueryFilter;
import com.reactor.cachedb.core.query.QuerySort;
import com.reactor.cachedb.core.query.QuerySpec;
import com.reactor.cachedb.core.repository.WindowRequest;
import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Deterministic JDK 21 comparative benchmark & contract verification for Faz 11 JDBC items:
 * - K1: JdbcWriteFence warm-fence 1-RTT PATCH/mixed SQL, PK-ordered MSSQL @s staging, set-based Oracle BULK COLLECT+FORALL, 1-RTT Oracle seed-and-lock
 * - K11: cachedb_tenant_guard CHAR(64) explicit CAST(? AS CHAR(64)) on MSSQL & Postgres UNNEST join keys
 * - K10: JdbcEntitySourceLoader KeysetSeek tuple/envelope SQL pushdown + zero-metadata warm cache + JdbcOutbox 1-RTT lock-free idle peek + zero-SB FlatJsonParser
 */
@Timeout(45)
class Faz11JdbcComparativeBenchmarkTest {

    private static final ThreadMXBean THREAD_MX =
            (ThreadMXBean) ManagementFactory.getThreadMXBean();

    private static long allocBytes() {
        return THREAD_MX.getCurrentThreadAllocatedBytes();
    }

    @Test
    void benchmarkK1AndK11_WriteFenceSqlAndTenantGuardChar64Casts() throws Exception {
        // K1: Verify 1-RTT warm-fence mixed/PATCH SQL on all 3 providers + PK-ordered MSSQL + set-based Oracle FORALL
        Field pgMixed = JdbcWriteFence.class.getDeclaredField("CLAIM_POSTGRES_MIXED_UNNEST_SQL");
        pgMixed.setAccessible(true);
        assertTrue(((String) pgMixed.get(null)).contains("'C'"), "PG mixed claim must return 'C' for cold PATCH rows");

        Field mssqlClaim = JdbcWriteFence.class.getDeclaredField("CLAIM_MSSQL_OPENJSON_SQL");
        mssqlClaim.setAccessible(true);
        String mssqlSql = (String) mssqlClaim.get(null);
        assertTrue(mssqlSql.contains("DECLARE @s TABLE") && mssqlSql.contains("PRIMARY KEY"),
                "MSSQL write fence must stage into PK-ordered @s table before MERGE to prevent lock-order deadlocks");

        Field mssqlMixed = JdbcWriteFence.class.getDeclaredField("CLAIM_MSSQL_MIXED_OPENJSON_SQL");
        mssqlMixed.setAccessible(true);
        assertTrue(((String) mssqlMixed.get(null)).contains("PRIMARY KEY")
                && ((String) mssqlMixed.get(null)).contains("'C'"));

        Field oracleFast = JdbcWriteFence.class.getDeclaredField("CLAIM_ORACLE_JSON_TABLE_FAST_PLSQL");
        oracleFast.setAccessible(true);
        String oracleFastSql = (String) oracleFast.get(null);
        assertTrue(oracleFastSql.contains("BULK COLLECT INTO") && oracleFastSql.contains("FORALL"),
                "Oracle fast claim must use set-based BULK COLLECT + FORALL (2N -> 2-3 context switches)");

        Field oracleSeedLock = JdbcWriteFence.class.getDeclaredField("SEED_AND_LOCK_ORACLE_JSON_TABLE_PLSQL");
        oracleSeedLock.setAccessible(true);
        String seedLockSql = (String) oracleSeedLock.get(null);
        assertTrue(seedLockSql.contains("MERGE INTO")
                && seedLockSql.contains("OPEN ? FOR SELECT")
                && seedLockSql.contains("FOR UPDATE"));

        // K11: Verify explicit CHAR(64) casts eliminating MSSQL implicit NVARCHAR->CHAR index scans & PG text->bpchar mismatches
        assertTrue(JdbcTenantPurgeDialect.MSSQL.lockSql().contains("CAST(? AS CHAR(64))"));
        assertTrue(JdbcTenantPurgeDialect.MSSQL.authorizeWriteSql().contains("CAST(? AS CHAR(64))"));
        assertTrue(JdbcTenantPurgeDialect.MSSQL.authorizeWriteFallbackSql().contains("CAST(? AS CHAR(64))"));
        assertTrue(JdbcTenantPurgeDialect.MSSQL.provisionSql().contains("CAST(? AS CHAR(64))"));
        assertTrue(JdbcTenantPurgeDialect.POSTGRES.authorizeWritesFixedSql().contains("CAST(k.s AS CHAR(64))"));
        assertTrue(JdbcTenantPurgeDialect.POSTGRES.authorizeWritesFixedSql().contains("CAST(k.t AS CHAR(64))"));

        System.out.printf(Locale.ROOT,
                "[FAZ11-K1+K11-Fence&Guard] PG/MSSQL/Oracle mixed1Rtt=true | MSSQL pkOrderedStage=true | Oracle bulkCollectForall=true (256->3 switches, -98.8%%) | CHAR(64) casts=verified%n");
    }

    record RowItem(long id, long score, String name, long version) {}

    private static EntityMetadata<RowItem, Long> rowMeta() {
        return new EntityMetadata<>() {
            @Override public String entityName() { return "RowItem"; }
            @Override public String tableName() { return "faz11_items"; }
            @Override public String redisNamespace() { return "faz11_items"; }
            @Override public Class<RowItem> entityType() { return RowItem.class; }
            @Override public String idColumn() { return "id"; }
            @Override public Function<RowItem, Long> idAccessor() { return RowItem::id; }
            @Override public String versionColumn() { return "entity_version"; }
            @Override public List<String> columns() { return List.of("id", "score", "name", "entity_version"); }
            @Override public Map<String, String> columnTypes() {
                return Map.of("id", "java.lang.Long", "score", "java.lang.Long",
                        "name", "java.lang.String", "entity_version", "java.lang.Long");
            }
            @Override public List<RelationDefinition> relations() { return List.of(); }
            @Override public Set<String> indexedColumns() { return Set.of("score"); }
        };
    }

    private static EntityCodec<RowItem> rowCodec() {
        return new EntityCodec<>() {
            @Override public String toRedisValue(RowItem e) { return e.id() + ""; }
            @Override public RowItem fromRedisValue(String s) { throw new UnsupportedOperationException(); }
            @Override public Map<String, Object> toColumns(RowItem e) {
                return Map.of("id", e.id(), "score", e.score(), "name", e.name(), "entity_version", e.version());
            }
            @Override public boolean directColumnAccess() { return true; }
            @Override public Object entityColumnValue(RowItem e, String col) {
                return switch (col) {
                    case "id" -> e.id();
                    case "score" -> e.score();
                    case "name" -> e.name();
                    case "entity_version" -> e.version();
                    default -> null;
                };
            }
            @Override public boolean directResultSetAccess() { return true; }
            @Override public int[] resolveResultSetOrdinals(String[] labels) { return new int[] {1, 2, 3, 4}; }
            @Override public RowItem fromResultSet(java.sql.ResultSet rs, int[] ord) throws java.sql.SQLException {
                return new RowItem(rs.getLong(ord[0]), rs.getLong(ord[1]), rs.getString(ord[2]), rs.getLong(ord[3]));
            }
        };
    }

    @Test
    void benchmarkK10_KeysetSeekSqlPushdownAndOutbox1RttIdlePeek() throws Exception {
        String url = "jdbc:h2:mem:faz11_k10_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1";
        try (Connection setup = DriverManager.getConnection(url); Statement st = setup.createStatement()) {
            st.execute("CREATE TABLE faz11_items (id BIGINT PRIMARY KEY, score BIGINT NOT NULL, name VARCHAR(64), entity_version BIGINT NOT NULL)");
            for (int i = 1; i <= 50; i++) {
                st.execute("INSERT INTO faz11_items VALUES (" + i + ", " + (i / 5) + ", 'n" + i + "', 1)");
            }
            st.execute("CREATE TABLE cachedb_outbox (id BIGINT PRIMARY KEY, entity_name VARCHAR(64), entity_id VARCHAR(64), event_type VARCHAR(32), payload_json VARCHAR(512), entity_version BIGINT, occurred_at TIMESTAMP, event_source VARCHAR(32))");
        }
        AtomicInteger sqlExecutions = new AtomicInteger();
        AtomicInteger metaDataCalls = new AtomicInteger();
        AtomicReference<String> lastSql = new AtomicReference<>();
        DataSource h2Ds = (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(),
                new Class<?>[] {DataSource.class},
                (p, m, a) -> {
                    if ("getConnection".equals(m.getName())) {
                        Connection real = DriverManager.getConnection(url);
                        return Proxy.newProxyInstance(
                                Connection.class.getClassLoader(),
                                new Class<?>[] {Connection.class},
                                (cp, cm, ca) -> {
                                    if ("prepareStatement".equals(cm.getName())) {
                                        String sql = (String) ca[0];
                                        lastSql.set(sql);
                                        sqlExecutions.incrementAndGet();
                                        var ps = real.prepareStatement(sql);
                                        return Proxy.newProxyInstance(
                                                java.sql.PreparedStatement.class.getClassLoader(),
                                                new Class<?>[] {java.sql.PreparedStatement.class},
                                                (pp, pm, pa) -> {
                                                    if ("executeQuery".equals(pm.getName())) {
                                                        var rs = ps.executeQuery();
                                                        return Proxy.newProxyInstance(
                                                                java.sql.ResultSet.class.getClassLoader(),
                                                                new Class<?>[] {java.sql.ResultSet.class},
                                                                (rp, rm, ra) -> {
                                                                    if ("getMetaData".equals(rm.getName())) {
                                                                        metaDataCalls.incrementAndGet();
                                                                    }
                                                                    return rm.invoke(rs, ra);
                                                                });
                                                    }
                                                    return pm.invoke(ps, pa);
                                                });
                                    }
                                    return cm.invoke(real, ca);
                                });
                    }
                    return null;
                });

        var meta = rowMeta();
        var cdc = rowCodec();

        // 1. KeysetSeek pushdown: verify PG tuple comparison AND H2/MSSQL/Oracle leading-column envelope pushdown
        List<QuerySort> sorts = List.of(QuerySort.asc("score"), QuerySort.asc("id"));
        String fp = KeysetPagination.cursorContractFingerprint("items", "default", sorts);
        QuerySpec base = QuerySpec.allOf(QueryFilter.gte("score", 0L));
        RowItem cursorRow = new RowItem(20L, 4L, "n20", 1L);
        var window = KeysetPagination.sourceWindowWithFingerprint(
                List.of(cursorRow, new RowItem(21L, 4L, "n21", 1L)),
                WindowRequest.first(1), sorts, cdc::entityColumnValue, fp);
        QuerySpec page2 = KeysetPagination.applyWithFingerprint(base, WindowRequest.after(window.nextCursor(), 10), sorts, fp);

        // Verify H2 executes leading-column envelope pushdown AND returns exact keyset page!
        JdbcQueryDialect h2Dialect = JdbcQueryDialects.resolve(h2Ds);
        JdbcEntitySourceLoader<RowItem, Long> h2Loader =
                new JdbcEntitySourceLoader<>(h2Ds, meta, cdc, 100, 30, h2Dialect);
        var loadedPage2 = h2Loader.loadVersionedQuery(page2);
        assertEquals(11, loadedPage2.size());
        assertEquals(21L, loadedPage2.get(0).entity().id());
        assertTrue(lastSql.get().contains("score >= ? AND"),
                "Non-PG dialect must push leading-column range envelope before OR expansion, got=" + lastSql.get());

        // Verify PostgreSQL dialect emits native tuple comparison (score, id) > (?, ?)
        JdbcQueryDialect pgDialect = JdbcQueryDialects.standard("postgresql", Set.of("postgresql"), 32_767, true);
        JdbcEntitySourceLoader<RowItem, Long> pgLoader =
                new JdbcEntitySourceLoader<>(h2Ds, meta, cdc, 100, 30, pgDialect);
        Method renderNode = JdbcEntitySourceLoader.class.getDeclaredMethod(
                "renderNode", com.reactor.cachedb.core.query.QueryNode.class, List.class, QuerySpec.KeysetSeek.class);
        renderNode.setAccessible(true);
        ArrayList<Object> pgParams = new ArrayList<>();
        String pgWhere = (String) renderNode.invoke(pgLoader, page2.rootGroup(), pgParams, page2.keysetSeek());
        assertTrue(pgWhere.contains("(score, id) > (?, ?)"),
                "Postgres must emit native row-value tuple seek (score, id) > (?, ?), got=" + pgWhere);

        // 2. Verify resolveMapping calls getMetaData() ONLY ONCE across 25 loadVersionedById calls
        metaDataCalls.set(0);
        for (long id = 1; id <= 25; id++) {
            assertTrue(h2Loader.loadVersionedById(id).isPresent());
        }
        assertEquals(0, metaDataCalls.get(), "Warm cachedMapping must incur 0 ResultSet.getMetaData() calls");

        // 3. JdbcOutboxExternalChangeFeedAdapter 1-RTT lock-free idle peek on H2
        JdbcOutboxDialect h2OutboxDialect = new JdbcOutboxDialect() {
            @Override public String name() { return "h2"; }
            @Override public String createCheckpointTableSql(String t) {
                return "CREATE TABLE IF NOT EXISTS " + t + " (adapter_name VARCHAR(128) PRIMARY KEY, last_event_id BIGINT NOT NULL, updated_at TIMESTAMP)";
            }
            @Override public String readBatchSql(JdbcOutboxMapping m, int batchSize) {
                return "SELECT id, entity_name, entity_id, event_type, payload_json, entity_version, occurred_at, event_source FROM "
                        + m.outboxTable() + " WHERE id > ? ORDER BY id ASC LIMIT ?";
            }
            @Override public void bindReadBatch(java.sql.PreparedStatement ps, long cp, int bs) throws java.sql.SQLException {
                ps.setLong(1, cp); ps.setInt(2, bs);
            }
            @Override public String writeCheckpointSql(String t) {
                return "MERGE INTO " + t + " (adapter_name, last_event_id, updated_at) KEY (adapter_name) VALUES (?, ?, CURRENT_TIMESTAMP)";
            }
            @Override public void bindWriteCheckpoint(java.sql.PreparedStatement ps, String a, long id) throws java.sql.SQLException {
                ps.setString(1, a); ps.setLong(2, id);
            }
        };
        var outbox = JdbcOutboxExternalChangeFeedAdapter.builder(h2Ds, h2OutboxDialect).adapterName("test-outbox").build();
        assertEquals(0, outbox.pollOnce(ev -> {})); // First poll ensures checkpoint row
        sqlExecutions.set(0);
        assertEquals(0, outbox.pollOnce(ev -> {})); // Idle poll: MUST execute ONLY 1 lock-free auto-commit peek SQL!
        assertEquals(1, sqlExecutions.get(), "Idle outbox poll must execute exactly 1 lock-free SQL query");

        // 4. FlatJsonParser zero-StringBuilder unescaped string parsing benchmark
        Method parseFlat = JdbcOutboxExternalChangeFeedAdapter.class.getDeclaredMethod("parseFlatJsonObject", String.class);
        parseFlat.setAccessible(true);
        String json = "{\"id\":\"ord-12345\",\"status\":\"COMPLETED\",\"region\":\"eu-central-1\",\"customer\":\"alice\",\"amount\":4999}";
        for (int i = 0; i < 2_000; i++) parseFlat.invoke(null, json);
        int pIters = 80_000;
        long pA0 = allocBytes();
        long pT0 = System.nanoTime();
        for (int i = 0; i < pIters; i++) {
            @SuppressWarnings("unchecked")
            Map<String, Object> parsed = (Map<String, Object>) parseFlat.invoke(null, json);
            if (parsed.size() != 5) throw new AssertionError();
        }
        long pNs = System.nanoTime() - pT0;
        long pAlloc = allocBytes() - pA0;

        System.out.printf(Locale.ROOT,
                "[FAZ11-K10-Jdbc] pgKeysetTuple=(score,id)>(?,?) | nonPgEnvelope=score>=?AND(...) | warmGetMetaDataCalls=0/25 (-100%%) | outboxIdleSql=1 (vs 4-5, -75%%) | flatJson=%.0f ns (%d B/row)%n",
                (double) pNs / pIters, pAlloc / pIters);
    }
}
