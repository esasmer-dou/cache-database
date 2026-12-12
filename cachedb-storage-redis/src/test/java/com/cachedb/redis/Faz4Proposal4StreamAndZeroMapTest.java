package com.reactor.cachedb.redis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.reactor.cachedb.core.cache.CacheAdmissionSource;
import com.reactor.cachedb.core.cache.CachePolicy;
import com.reactor.cachedb.core.cache.EntityHotPolicy;
import com.reactor.cachedb.core.config.RedisGuardrailConfig;
import com.reactor.cachedb.core.config.ResourceLimits;
import com.reactor.cachedb.core.config.WriteBehindConfig;
import com.reactor.cachedb.core.model.DirectEntityColumnMap;
import com.reactor.cachedb.core.model.EntityCodec;
import com.reactor.cachedb.core.model.EntityMetadata;
import com.reactor.cachedb.core.model.OperationType;
import com.reactor.cachedb.core.model.RelationDefinition;
import com.reactor.cachedb.core.model.WriteOperation;
import com.reactor.cachedb.core.queue.QueuedWriteOperation;
import com.reactor.cachedb.core.registry.DefaultEntityRegistry;
import com.reactor.cachedb.core.registry.EntityBinding;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

final class Faz4Proposal4StreamAndZeroMapTest {

    record OrderRow(
            Long id, String orderNo, String status, String currency, Long customerId,
            String region, String channel, String note, Long totalCents, Long version) {}

    private static final List<String> COLS = List.of(
            "id", "order_no", "status", "currency", "customer_id",
            "region", "channel", "note", "total_cents", "version");

    private static EntityMetadata<OrderRow, Long> metadata() {
        return new EntityMetadata<>() {
            @Override public String entityName() { return "OrderRow"; }
            @Override public String tableName() { return "orders"; }
            @Override public String redisNamespace() { return "orders"; }
            @Override public String idColumn() { return "id"; }
            @Override public String versionColumn() { return "version"; }
            @Override public Class<OrderRow> entityType() { return OrderRow.class; }
            @Override public Function<OrderRow, Long> idAccessor() { return OrderRow::id; }
            @Override public List<String> columns() { return COLS; }
            @Override public Map<String, String> columnTypes() {
                Map<String, String> t = new LinkedHashMap<>();
                for (String c : COLS) t.put(c, "java.lang.String");
                return Map.copyOf(t);
            }
            @Override public List<RelationDefinition> relations() { return List.of(); }
        };
    }

    private static EntityCodec<OrderRow> countingCodec(AtomicInteger toColumnsCalls) {
        return new EntityCodec<>() {
            @Override public String toRedisValue(OrderRow e) { return String.valueOf(e.id()); }
            @Override public OrderRow fromRedisValue(String s) { throw new UnsupportedOperationException(); }
            @Override public Map<String, Object> toColumns(OrderRow e) {
                toColumnsCalls.incrementAndGet();
                Map<String, Object> m = new LinkedHashMap<>();
                for (String c : COLS) m.put(c, entityColumnValue(e, c));
                return m;
            }
            @Override public boolean directColumnAccess() { return true; }
            @Override public Object entityColumnValue(OrderRow e, String col) {
                return switch (col) {
                    case "id" -> e.id();
                    case "order_no" -> e.orderNo();
                    case "status" -> e.status();
                    case "currency" -> e.currency();
                    case "customer_id" -> e.customerId();
                    case "region" -> e.region();
                    case "channel" -> e.channel();
                    case "note" -> e.note();
                    case "total_cents" -> e.totalCents();
                    case "version" -> e.version();
                    default -> null;
                };
            }
        };
    }

    @Test
    void zeroMapHotPolicyAndDirectColumnMapAvoidToColumnsAllocations() {
        AtomicInteger toColumnsCalls = new AtomicInteger();
        EntityMetadata<OrderRow, Long> meta = metadata();
        EntityCodec<OrderRow> codec = countingCodec(toColumnsCalls);
        OrderRow active = new OrderRow(10L, "ORD-10", "ACTIVE", "USD", 99L, "EU", "WEB", null, 4500L, 1L);
        OrderRow closed = new OrderRow(11L, "ORD-11", "CLOSED", "USD", 99L, "EU", "WEB", "done", 4500L, 1L);

        CachePolicy policy = CachePolicy.builder()
                .hotPolicy(EntityHotPolicy.stateWindow("status", List.of("ACTIVE")))
                .build();

        assertTrue(policy.shouldAdmit(active, codec, CacheAdmissionSource.SERVE));
        assertFalse(policy.shouldAdmit(closed, codec, CacheAdmissionSource.SERVE));

        Map<String, Object> view = DirectEntityColumnMap.viewOrColumns(active, meta, codec);
        assertEquals("ORD-10", view.get("order_no"));
        assertNull(view.get("note"));
        assertTrue(view.containsKey("status"));
        assertFalse(view.containsKey("missing"));

        WriteOperation<OrderRow, Long> op = new WriteOperation<>(
                OperationType.UPSERT, meta, active.id(), view, "payload", 1L, Instant.EPOCH);
        List<String> args = new RedisFunctionArgsMapper().upsertArgs(
                op, policy, RedisGuardrailConfig.defaults(), WriteBehindConfig.defaults(), true, -1L);
        assertTrue(args.contains("order_no"));
        assertTrue(args.contains("ORD-10"));
        assertEquals(0, toColumnsCalls.get(), "Direct hot-policy + DirectEntityColumnMap + upsertArgs must never call toColumns()");
    }

    @Test
    void compactBinaryStreamRoundTripsAndShrinksWireFootprintDramatically() {
        EntityMetadata<OrderRow, Long> meta = metadata();
        EntityCodec<OrderRow> codec = countingCodec(new AtomicInteger());
        DefaultEntityRegistry registry = new DefaultEntityRegistry(ResourceLimits.defaults());
        registry.register(meta, codec, CachePolicy.defaults(), null, null);

        OrderRow row = new OrderRow(101L, "ORD-2026-000101", "ACTIVE", "USD", 778899L, "EU-WEST", "MOBILE", null, 19950L, 5L);
        Map<String, Object> cols = DirectEntityColumnMap.viewOrColumns(row, meta, codec);
        WriteOperation<OrderRow, Long> op = new WriteOperation<>(
                OperationType.UPSERT, meta, row.id(), cols, "p", 5L, Instant.parse("2026-12-12T10:00:00Z"));

        RedisWriteOperationMapper legacyMapper = new RedisWriteOperationMapper(
                com.reactor.cachedb.core.trace.TraceContexts.threadLocal(), registry);
        RedisWriteOperationMapper compactMapper = new RedisWriteOperationMapper(
                com.reactor.cachedb.core.trace.TraceContexts.threadLocal(), registry)
                .withCompactBinaryStream(true);

        Map<String, String> legacyBody = legacyMapper.toBody(op);
        Map<String, String> compactBody = compactMapper.toBody(op);

        // Compact stream has only 3 fields vs 21+ legacy fields and dramatically fewer total wire bytes!
        assertEquals(3, compactBody.size());
        assertTrue(legacyBody.size() >= 20);
        int legacyBytes = mapWireBytes(legacyBody);
        int compactBytes = mapWireBytes(compactBody);
        assertTrue(compactBytes < legacyBytes * 0.5,
                () -> "Expected >50% reduction, got legacy=" + legacyBytes + " compact=" + compactBytes);

        // Both legacy and compact mappers decode BOTH formats transparently!
        QueuedWriteOperation decodedFromCompact = legacyMapper.fromBody(compactBody);
        QueuedWriteOperation decodedFromLegacy = compactMapper.fromBody(legacyBody);
        assertEquals(decodedFromLegacy.type(), decodedFromCompact.type());
        assertEquals(decodedFromLegacy.entityName(), decodedFromCompact.entityName());
        assertEquals(decodedFromLegacy.id(), decodedFromCompact.id());
        assertEquals(decodedFromLegacy.version(), decodedFromCompact.version());
        assertEquals(decodedFromLegacy.columns(), decodedFromCompact.columns());
    }

    @Test
    void atomicBatchSinglePassDecoderHandlesLargeBatchCleanly() {
        RedisWriteOperationMapper mapper = new RedisWriteOperationMapper();
        int batchSize = 64;
        List<QueuedWriteOperation> members = new ArrayList<>(batchSize);
        for (int i = 0; i < batchSize; i++) {
            members.add(new QueuedWriteOperation(
                    OperationType.UPSERT, "OrderRow", "orders", "orders", "tag",
                    "id", "version", null, String.valueOf(i),
                    Map.of("id", String.valueOf(i), "status", "ACTIVE", "version", "1"),
                    1L, Instant.EPOCH, null, null, 0L, "tx-1", List.of()));
        }
        QueuedWriteOperation envelope = new QueuedWriteOperation(
                OperationType.UPSERT, "OrderRow", "orders", "orders", "tag",
                "id", "version", null, "0", Map.of("id", "0"), 1L, Instant.EPOCH,
                null, null, 0L, "tx-1", members);

        Map<String, String> legacy = mapper.toBody(envelope);
        QueuedWriteOperation decoded = mapper.fromBody(legacy);
        assertEquals(batchSize, decoded.batchOperations().size());
        for (int i = 0; i < batchSize; i++) {
            assertEquals(String.valueOf(i), decoded.batchOperations().get(i).id());
            assertEquals("ACTIVE", decoded.batchOperations().get(i).columns().get("status"));
        }
    }

    private static int mapWireBytes(Map<String, String> map) {
        int sum = 0;
        for (var e : map.entrySet()) {
            sum += e.getKey().length() + (e.getValue() == null ? 0 : e.getValue().length()) + 4;
        }
        return sum;
    }
}
