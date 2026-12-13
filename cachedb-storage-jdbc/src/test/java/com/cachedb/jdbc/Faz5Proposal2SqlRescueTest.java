package com.reactor.cachedb.jdbc;

import static org.junit.jupiter.api.Assertions.*;

import com.reactor.cachedb.core.config.ResourceLimits;
import com.reactor.cachedb.core.config.WriteBehindConfig;
import com.reactor.cachedb.core.model.EntityCodec;
import com.reactor.cachedb.core.model.EntityMetadata;
import com.reactor.cachedb.core.model.OperationType;
import com.reactor.cachedb.core.model.RelationDefinition;
import com.reactor.cachedb.core.protection.ProtectionException;
import com.reactor.cachedb.core.protection.ProtectionKey;
import com.reactor.cachedb.core.protection.QueuedGenerationEnvelope;
import com.reactor.cachedb.core.protection.TenantPurgeProtocol;
import com.reactor.cachedb.core.protection.TenantWriteStampContext;
import com.reactor.cachedb.core.queue.QueuedWriteOperation;
import com.reactor.cachedb.core.registry.DefaultEntityRegistry;
import com.reactor.cachedb.core.registry.EntityBinding;
import java.lang.reflect.Proxy;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

/**
 * Verifies v0.19.6 Step 2:
 * 1) ProtectionKey zero-regex + pooled SHA-256 exactness & strict surrogate rejection
 * 2) AbstractJdbcWriteBehindFlusher wired batch authorizeWrites (T SQL RTTs -> 1 SQL RTT)
 * 3) Default WriteBehindConfig postgresCopyThreshold=512 (keeps 128-row PG batches on 1-RTT UNNEST)
 */
class Faz5Proposal2SqlRescueTest {

    @Test
    void protectionKeyZeroRegexAndStripedSha256PreserveStrictValidation() {
        ProtectionKey k1 = ProtectionKey.of("orders.v1:prod-eu", "tenant-42");
        ProtectionKey k2 = ProtectionKey.of("orders.v1:prod-eu", "tenant-42");
        assertEquals(k1, k2);
        assertEquals(64, k1.scopeToken().length());
        assertEquals(64, k1.tenantToken().length());
        assertEquals(ProtectionKey.hash("orders.v1:prod-eu"), k1.scopeToken());

        // Strict validation still rejects invalid scope / hex / lone surrogates
        assertThrows(ProtectionException.class, () -> ProtectionKey.of("bad scope!", "t1"));
        assertThrows(ProtectionException.class, () -> ProtectionKey.token("ZZZZ" + "0".repeat(60)));
        assertThrows(ProtectionException.class, () -> ProtectionKey.hash("bad\uD800surrogate"));
    }

    @Test
    void defaultPostgresCopyThresholdAvoidsCatalogBloatAtDefaultBatchSize() {
        WriteBehindConfig defaults = WriteBehindConfig.defaults();
        assertTrue(
                defaults.postgresCopyThreshold() > defaults.batchSize(),
                "Default postgresCopyThreshold must exceed default batchSize(128) so steady batches use 1-RTT UNNEST");
        assertEquals(512, defaults.postgresCopyThreshold());
    }

    @Test
    void multiTenantFlushAuthorizesAllDistinctTenantsInSingleSqlRoundTrip() throws Exception {
        AtomicInteger tenantGuardQueries = new AtomicInteger();
        int tenantCount = 16;
        List<QueuedWriteOperation> ops = new ArrayList<>(tenantCount);
        Map<ProtectionKey, Long> expectedGen = new HashMap<>();
        List<QueuedGenerationEnvelope> envelopes = new ArrayList<>(tenantCount);
        for (int i = 0; i < tenantCount; i++) {
            String tenant = "tenant-" + i;
            ProtectionKey pk = ProtectionKey.of("orders", tenant);
            expectedGen.put(pk, 1L);
            QueuedWriteOperation op = new QueuedWriteOperation(
                    OperationType.UPSERT, "Order", "orders", "orders", "",
                    "id", "version", null, "id-" + i,
                    Map.of("id", "id-" + i, "tenant_id", tenant, "version", "1"), 1L, Instant.EPOCH);
            ops.add(op);
            envelopes.add(new QueuedGenerationEnvelope(
                    op, Map.of(QueuedGenerationEnvelope.identity(op), new TenantPurgeProtocol.Generation(pk, 1L))));
        }

        DefaultEntityRegistry registry = new DefaultEntityRegistry(ResourceLimits.defaults());
        EntityMetadata<String, String> meta = new EntityMetadata<>() {
            @Override public String entityName() { return "Order"; }
            @Override public String tableName() { return "orders"; }
            @Override public String redisNamespace() { return "orders"; }
            @Override public String idColumn() { return "id"; }
            @Override public String versionColumn() { return "version"; }
            @Override public String tenantFieldName() { return "tenant_id"; }
            @Override public boolean tenantPurgeEnabled() { return true; }
            @Override public Class<String> entityType() { return String.class; }
            @Override public Function<String, String> idAccessor() { return s -> s; }
            @Override public List<String> columns() { return List.of("id", "tenant_id", "version"); }
            @Override public Map<String, String> columnTypes() {
                return Map.of("id", "java.lang.String", "tenant_id", "java.lang.String", "version", "java.lang.Long");
            }
            @Override public List<RelationDefinition> relations() { return List.of(); }
        };
        EntityCodec<String> codec = new EntityCodec<>() {
            @Override public String toRedisValue(String e) { return e; }
            @Override public String fromRedisValue(String s) { return s; }
            @Override public Map<String, Object> toColumns(String e) { return Map.of("id", e); }
            @Override public String fromColumns(Map<String, Object> c) { return String.valueOf(c.get("id")); }
        };
        registry.register(
                meta,
                codec,
                com.reactor.cachedb.core.cache.CachePolicy.defaults(),
                new com.reactor.cachedb.core.relation.NoOpRelationBatchLoader<>(),
                new com.reactor.cachedb.core.page.NoOpEntityPageLoader<>());

        Map<String, String> seededIdentities = new HashMap<>();
        DataSource ds = proxy(DataSource.class, (p, m, a) -> {
            if ("getConnection".equals(m.getName())) {
                return recordingConnection(tenantGuardQueries, expectedGen, seededIdentities);
            }
            throw new UnsupportedOperationException(m.getName());
        });

        AbstractJdbcWriteBehindFlusher flusher = new AbstractJdbcWriteBehindFlusher(
                ds, registry, JdbcWriteFence.Provider.POSTGRES, 5, WriteBehindConfig.defaults()) {
            @Override public void flush(QueuedWriteOperation operation) throws SQLException {
                flushBatch(List.of(operation));
            }
            @Override public void flushBatch(List<QueuedWriteOperation> operations) throws SQLException {
                var prepared = prepareWrites(operations);
                initializeWriteFence(prepared);
                try (Connection c = ds.getConnection()) {
                    inTransaction(c, prepared, null, null, accepted -> {});
                }
            }
            @Override public com.reactor.cachedb.core.queue.WriteFailureDetails classify(Exception exception) {
                return null;
            }
        };

        try (var ignored = TenantWriteStampContext.restore(envelopes)) {
            flusher.flushBatch(ops);
        }

        assertEquals(
                1,
                tenantGuardQueries.get(),
                "16 distinct tenants must be authorized in 1 batched SELECT ... FOR UPDATE RTT (not 16 sequential RTTs)");
    }

    private static Connection recordingConnection(
            AtomicInteger tenantGuardQueries,
            Map<ProtectionKey, Long> expectedGen,
            Map<String, String> seededIdentities) {
        boolean[] autoCommit = {true};
        return proxy(Connection.class, (p, m, a) -> switch (m.getName()) {
            case "getAutoCommit" -> autoCommit[0];
            case "setAutoCommit" -> { autoCommit[0] = (Boolean) a[0]; yield null; }
            case "getTransactionIsolation" -> Connection.TRANSACTION_READ_COMMITTED;
            case "commit", "rollback", "close" -> null;
            case "getCatalog" -> "test";
            case "getSchema" -> "public";
            case "getMetaData" -> proxy(DatabaseMetaData.class, (q, n, b) -> switch (n.getName()) {
                case "storesUpperCaseIdentifiers" -> false;
                case "getMaxColumnsInTable" -> 1600;
                case "getDatabaseProductName" -> "PostgreSQL";
                case "getConnection" -> null;
                case "getPrimaryKeys" -> rows(Collections.singletonList(new Object[]{"fence_key"}));
                default -> throw new UnsupportedOperationException(n.getName());
            });
            case "prepareStatement" -> recordingStatement((String) a[0], tenantGuardQueries, expectedGen, seededIdentities);
            default -> throw new UnsupportedOperationException(m.getName());
        });
    }

    private static PreparedStatement recordingStatement(
            String sql,
            AtomicInteger tenantGuardQueries,
            Map<ProtectionKey, Long> expectedGen,
            Map<String, String> seededIdentities) {
        Map<Integer, Object> params = new TreeMap<>();
        int[] batchCount = {0};
        return proxy(PreparedStatement.class, (p, m, a) -> switch (m.getName()) {
            case "setQueryTimeout", "setFetchSize", "clearBatch", "close" -> null;
            case "setString", "setLong", "setInt" -> { params.put((Integer) a[0], a[1]); yield null; }
            case "addBatch" -> { batchCount[0]++; yield null; }
            case "executeBatch" -> {
                int[] res = new int[batchCount[0]];
                Arrays.fill(res, 1);
                batchCount[0] = 0;
                yield res;
            }
            case "executeUpdate" -> {
                for (int i = 1; i <= params.size(); i += 2) {
                    seededIdentities.put((String) params.get(i), (String) params.get(i + 1));
                }
                yield params.size() / 2;
            }
            case "executeQuery" -> {
                if (sql.contains("cachedb_tenant_guard")) {
                    tenantGuardQueries.incrementAndGet();
                    List<Object[]> out = new ArrayList<>();
                    for (int i = 1; i <= params.size(); i += 2) {
                        String scope = (String) params.get(i);
                        String tenant = (String) params.get(i + 1);
                        Long gen = expectedGen.get(new ProtectionKey(scope, tenant));
                        if (gen != null) {
                            out.add(new Object[]{scope, tenant, gen, "OPEN", 0L});
                        }
                    }
                    yield rows(out);
                }
                if (sql.endsWith("WHERE 1=0")) yield rows(List.of());
                if (sql.contains("WHERE fence_key IN")) {
                    List<Object[]> out = new ArrayList<>();
                    for (Object k : params.values()) {
                        out.add(new Object[]{k, seededIdentities.get(k), null, 0});
                    }
                    yield rows(out);
                }
                yield rows(Collections.singletonList(new Object[]{"public", "orders"}));
            }
            default -> throw new UnsupportedOperationException(m.getName());
        });
    }

    private static ResultSet rows(List<Object[]> data) {
        int[] idx = {-1};
        boolean[] wasNull = {false};
        return proxy(ResultSet.class, (p, m, a) -> switch (m.getName()) {
            case "next" -> ++idx[0] < data.size();
            case "getString" -> {
                int colIdx = a[0] instanceof Integer i ? i - 1 : 0;
                Object v = data.get(idx[0])[colIdx];
                wasNull[0] = v == null;
                yield v == null ? null : v.toString();
            }
            case "getLong" -> {
                Object v = data.get(idx[0])[(Integer) a[0] - 1];
                wasNull[0] = v == null;
                yield v == null ? 0L : ((Number) v).longValue();
            }
            case "getInt" -> {
                Object v = data.get(idx[0])[(Integer) a[0] - 1];
                wasNull[0] = v == null;
                yield v == null ? 0 : ((Number) v).intValue();
            }
            case "wasNull" -> wasNull[0];
            case "close" -> null;
            default -> throw new UnsupportedOperationException(m.getName());
        });
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> iface, java.lang.reflect.InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[]{iface}, handler);
    }
}
