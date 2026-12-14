package com.reactor.cachedb.redis;

import static org.junit.jupiter.api.Assertions.*;

import com.reactor.cachedb.core.cache.CachePolicy;
import com.reactor.cachedb.core.config.KeyspaceConfig;
import com.reactor.cachedb.core.config.RedisFunctionsConfig;
import com.reactor.cachedb.core.config.RedisGuardrailConfig;
import com.reactor.cachedb.core.config.WriteBehindConfig;
import com.reactor.cachedb.core.model.DirectEntityColumnMap;
import com.reactor.cachedb.core.model.EntityCodec;
import com.reactor.cachedb.core.model.EntityMetadata;
import com.reactor.cachedb.core.model.OperationType;
import com.reactor.cachedb.core.model.RelationDefinition;
import com.reactor.cachedb.core.model.WriteOperation;
import com.reactor.cachedb.core.queue.QueuedWriteOperation;
import com.reactor.cachedb.core.queue.WriteBehindFlusher;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import redis.clients.jedis.AbstractPipeline;
import redis.clients.jedis.BuilderFactory;
import redis.clients.jedis.CommandObject;
import redis.clients.jedis.Response;
import redis.clients.jedis.StreamEntryID;
import redis.clients.jedis.UnifiedJedis;
import redis.clients.jedis.resps.StreamEntry;

/**
 * Verifies v0.19.6 Step 5 (Proposal #1):
 * 1) End-to-end compact _b FCALL (upsertArgs & upsertBinaryArgs) shrinks wire size & args dramatically,
 *    never calls toColumns(), preserves trailer offsets, and round-trips Lua-injected version + deletedColumn.
 * 2) Lua function library registers compaction_complete_v019_batch (MGET + variadic DEL + aggregated HINCRBY),
 *    supports '1C'/'0C' compact upsert, uses SET...GET, and hoists bulkRunId in __DELETE_FUNCTION___bulk.
 * 3) Redis Cluster worker collapses 128 compaction completions into 1 batched FCALL (not 128 serial RTTs).
 * 4) Standalone worker combines multi-shard compaction entries into 1 SQL flushBatch + 1 batched FCALL pipeline.
 */
class Faz5Proposal5CompactFcallAndClusterCompactionTest {

    record WideOrder(
            Long id, String orderNo, String status, String currency, Long customerId,
            String region, String channel, String warehouse, String shippingTier,
            String note, Long totalCents, Long version) {}

    private static final List<String> COLS = List.of(
            "id", "order_no", "status", "currency", "customer_id",
            "region", "channel", "warehouse", "shipping_tier",
            "note", "total_cents", "version", "deleted");

    private static EntityMetadata<WideOrder, Long> metadata() {
        return new EntityMetadata<>() {
            @Override public String entityName() { return "WideOrder"; }
            @Override public String tableName() { return "wide_orders"; }
            @Override public String redisNamespace() { return "wide_orders"; }
            @Override public String idColumn() { return "id"; }
            @Override public String versionColumn() { return "version"; }
            @Override public String deletedColumn() { return "deleted"; }
            @Override public String activeMarkerValue() { return "0"; }
            @Override public String deletedMarkerValue() { return "1"; }
            @Override public Class<WideOrder> entityType() { return WideOrder.class; }
            @Override public Function<WideOrder, Long> idAccessor() { return WideOrder::id; }
            @Override public List<String> columns() { return COLS; }
            @Override public Map<String, String> columnTypes() {
                Map<String, String> t = new LinkedHashMap<>();
                for (String c : COLS) t.put(c, "java.lang.String");
                return Map.copyOf(t);
            }
            @Override public List<RelationDefinition> relations() { return List.of(); }
        };
    }

    private static EntityCodec<WideOrder> codec(AtomicInteger toColumnsCalls) {
        return new EntityCodec<>() {
            @Override public String toRedisValue(WideOrder e) { return "row:" + e.id(); }
            @Override public WideOrder fromRedisValue(String s) { throw new UnsupportedOperationException(); }
            @Override public Map<String, Object> toColumns(WideOrder e) {
                toColumnsCalls.incrementAndGet();
                Map<String, Object> m = new LinkedHashMap<>();
                for (String c : COLS) m.put(c, entityColumnValue(e, c));
                return m;
            }
            @Override public boolean directColumnAccess() { return true; }
            @Override public Object entityColumnValue(WideOrder e, String col) {
                return switch (col) {
                    case "id" -> e.id();
                    case "order_no" -> e.orderNo();
                    case "status" -> e.status();
                    case "currency" -> e.currency();
                    case "customer_id" -> e.customerId();
                    case "region" -> e.region();
                    case "channel" -> e.channel();
                    case "warehouse" -> e.warehouse();
                    case "shipping_tier" -> e.shippingTier();
                    case "note" -> e.note();
                    case "total_cents" -> e.totalCents();
                    case "version" -> e.version();
                    case "deleted" -> "0";
                    default -> null;
                };
            }
        };
    }

    @Test
    void compactFcallArgsShrinkWireSizeAndRoundTripWithLuaInjectedVersionAndZeroToColumns() {
        AtomicInteger toColumnsCalls = new AtomicInteger();
        EntityMetadata<WideOrder, Long> meta = metadata();
        EntityCodec<WideOrder> codec = codec(toColumnsCalls);
        WideOrder order = new WideOrder(
                501L, "ORD-2026-501", "CONFIRMED", "EUR", 88123L,
                "EU-CENTRAL", "API", "WH-FRA-01", "EXPRESS",
                null, 42500L, 0L);
        Map<String, Object> directCols = DirectEntityColumnMap.viewOrColumns(order, meta, codec);
        WriteOperation<WideOrder, Long> op = new WriteOperation<>(
                OperationType.UPSERT, meta, order.id(), directCols, "payload", 0L,
                Instant.parse("2026-12-13T10:00:00Z"),
                null, Map.of("traceparent", "00-abc-def-01"));

        RedisFunctionArgsMapper legacyMapper = new RedisFunctionArgsMapper();
        RedisFunctionArgsMapper compactMapper = new RedisFunctionArgsMapper().withCompactBinaryStream(true);

        List<String> legacyArgs = legacyMapper.upsertArgs(
                op, CachePolicy.defaults(), RedisGuardrailConfig.defaults(), WriteBehindConfig.defaults(), true, -1L);
        List<String> compactArgs = compactMapper.upsertArgs(
                op, CachePolicy.defaults(), RedisGuardrailConfig.defaults(), WriteBehindConfig.defaults(), true, -1L);
        List<byte[]> compactBinArgs = compactMapper.upsertBinaryArgs(
                new byte[]{1, 2, 3}, op, CachePolicy.defaults(), RedisGuardrailConfig.defaults(),
                WriteBehindConfig.defaults(), true, -1L);

        assertEquals(0, toColumnsCalls.get(), "Compact FCALL must never materialize toColumns() Map");
        assertEquals("1C", compactArgs.get(7), "Compact durable compaction flag must be 1C");
        assertEquals("1", compactArgs.get(19), "Compact FCALL columnCount must be 1");
        assertEquals("_b", compactArgs.get(20));
        assertTrue(compactArgs.size() < legacyArgs.size(),
                () -> "Compact arg count (" + compactArgs.size() + ") must be strictly smaller than legacy (" + legacyArgs.size() + ")");
        assertEquals(compactArgs.size(), compactBinArgs.size());
        assertEquals("1C", new String(compactBinArgs.get(7), StandardCharsets.UTF_8));

        // Simulate Lua writing compact compaction hash with dynamically assigned version=77 and col:deleted=0
        Map<String, String> luaHash = new LinkedHashMap<>();
        luaHash.put("_b", compactArgs.get(21));
        luaHash.put("namespace", meta.redisNamespace());
        luaHash.put("id", "501");
        luaHash.put("entity", meta.entityName());
        luaHash.put("version", "77");
        luaHash.put("col:deleted", "0");

        // Decode with registry-less mapper (self-describing ~SC1:)
        QueuedWriteOperation decoded = new RedisWriteOperationMapper().fromBody(luaHash);
        assertEquals(OperationType.UPSERT, decoded.type());
        assertEquals("WideOrder", decoded.entityName());
        assertEquals("wide_orders", decoded.tableName());
        assertEquals("501", decoded.id());
        assertEquals(77L, decoded.version());
        assertEquals("77", decoded.columns().get("version"));
        assertEquals("0", decoded.columns().get("deleted"));
        assertEquals("ORD-2026-501", decoded.columns().get("order_no"));
        assertEquals("WH-FRA-01", decoded.columns().get("warehouse"));
        assertNull(decoded.columns().get("note"));
        assertEquals("00-abc-def-01", decoded.traceMetadata().get("traceparent"));

        // Compare simulated Redis Hash footprint (legacy fields vs compact 6-field hash)
        int legacyHashBytes = 0;
        for (int i = 0; i < legacyArgs.size(); i++) legacyHashBytes += legacyArgs.get(i).length() + 12;
        final int legacyBytesTotal = legacyHashBytes;
        int compactHashBytes = luaHash.entrySet().stream()
                .mapToInt(e -> e.getKey().length() + e.getValue().length() + 8)
                .sum();
        assertTrue(compactHashBytes < legacyBytesTotal * 0.65,
                () -> "Compact hash (" + compactHashBytes + "B) should shrink significantly vs legacy (" + legacyBytesTotal + "B)");
    }

    @Test
    void luaLibraryRegistersBatchedCompactionCompleteAndOptimizedLuaPrimitives() {
        String rendered = new RedisFunctionLibrarySource().render(RedisFunctionsConfig.defaults());
        assertTrue(rendered.contains("redis.register_function('compaction_complete_v019_batch'"),
                "Rendered library must register compaction_complete_v019_batch");
        assertTrue(rendered.contains("redis.call('MGET', unpack(pendingKeys))"),
                "Batched compaction complete must use single MGET");
        assertTrue(rendered.contains("compactFlag == '1C' or compactFlag == '0C'"),
                "Upsert body must support compact '1C'/'0C' flags");
        assertTrue(rendered.contains("redis.call('SET', compactionPendingKey, versionText, 'GET')"),
                "Upsert and delete must use single SET ... GET instead of SETNX + SET");
        assertTrue(rendered.contains("local output, stopped, bulkRunId={},false,nil"),
                "Bulk delete must hoist run_id lookup once across rows");
    }

    @Test
    void clusterCompactionCompletionCollapses128RowsIntoSingleBatchFcall() {
        AtomicInteger batchFcallCount = new AtomicInteger();
        AtomicInteger singleFcallCount = new AtomicInteger();
        AtomicInteger batchKeyCount = new AtomicInteger();
        AtomicInteger xackCalls = new AtomicInteger();
        AtomicInteger flushBatchCalls = new AtomicInteger();
        AtomicInteger flushedRows = new AtomicInteger();

        ClusterHashTagKeyStrategy keyStrategy = new ClusterHashTagKeyStrategy(KeyspaceConfig.defaults());
        WriteBehindConfig wbConfig = WriteBehindConfig.builder()
                .dedicatedWriteConsumerGroupEnabled(true)
                .durableCompactionEnabled(true)
                .compactionShardCount(4)
                .batchStaleCheckEnabled(false)
                .build();

        Map<String, Map<String, String>> compactionPayloads = new HashMap<>();
        List<StreamEntry> streamEntries = new ArrayList<>(128);
        String streamKey = keyStrategy.compactionStreamKey(wbConfig.compactionStreamKey(), "orders", "1", 4);
        RedisWriteOperationMapper compactMapper = new RedisWriteOperationMapper().withCompactBinaryStream(true);
        EntityMetadata<WideOrder, Long> meta = metadata();

        for (int i = 1; i <= 128; i++) {
            String id = String.valueOf(i);
            String payloadKey = keyStrategy.compactionPayloadKey("orders", id);
            Map<String, String> body = new LinkedHashMap<>();
            body.put("type", "UPSERT");
            body.put("entity", "WideOrder");
            body.put("table", "wide_orders");
            body.put("namespace", "orders");
            body.put("idColumn", "id");
            body.put("versionColumn", "version");
            body.put("id", id);
            body.put("version", "1");
            body.put("createdAt", Instant.EPOCH.toString());
            body.put("col:id", id);
            body.put("col:version", "1");
            compactionPayloads.put(payloadKey, body);
            streamEntries.add(new StreamEntry(
                    new StreamEntryID(1000L + i, 0L),
                    Map.of("namespace", "orders", "id", id, "version", "1", "entity", "WideOrder")));
        }

        UnifiedJedis fakeCommands = new UnifiedJedis() {
            @Override public Map<String, String> hgetAll(String key) {
                return compactionPayloads.getOrDefault(key, Map.of());
            }
            @Override public long xack(String key, String group, StreamEntryID... ids) {
                xackCalls.incrementAndGet();
                return ids.length;
            }
            @Override public long xdel(String key, StreamEntryID... ids) {
                return ids.length;
            }
            @Override public String get(String key) { return "0"; }
            @Override public String set(String key, String value) { return "OK"; }
            @Override public Object eval(String script, List<String> keys, List<String> args) { return (long) keys.size(); }
        };

        RedisClientOperations clusterClient = new RedisClientOperations() {
            @Override public boolean clustered() { return true; }
            @Override public UnifiedJedis commands() { return fakeCommands; }
            @Override public Object eval(String script, List<String> keys, List<String> args) { return (long) keys.size(); }
            @Override public AbstractPipeline pipeline() {
                return new AbstractPipeline((redis.clients.jedis.CommandObjects) null) {
                    @Override public <T> Response<T> appendCommand(CommandObject<T> commandObject) { return null; }
                    @Override public Response<Map<String, String>> hgetAll(String key) {
                        Map<String, String> body = compactionPayloads.getOrDefault(key, Map.of());
                        List<byte[]> raw = new ArrayList<>(body.size() * 2);
                        body.forEach((k, v) -> {
                            raw.add(k.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                            raw.add(v.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        });
                        Response<Map<String, String>> r = new Response<>(BuilderFactory.STRING_MAP);
                        r.set(raw);
                        return r;
                    }
                    @Override public Response<Long> xack(String key, String group, StreamEntryID... ids) {
                        xackCalls.incrementAndGet();
                        Response<Long> r = new Response<>(BuilderFactory.LONG);
                        r.set((long) ids.length);
                        return r;
                    }
                    @Override public Response<Long> xdel(String key, StreamEntryID... ids) {
                        Response<Long> r = new Response<>(BuilderFactory.LONG);
                        r.set((long) ids.length);
                        return r;
                    }
                    @Override public Response<Object> fcall(String name, List<String> keys, List<String> args) {
                        Response<Object> r = new Response<>(BuilderFactory.RAW_OBJECT);
                        if (name.endsWith("_batch")) {
                            batchFcallCount.incrementAndGet();
                            batchKeyCount.set(keys.size());
                            int n = Integer.parseInt(args.get(0));
                            r.set(Collections.nCopies(n, "CLEARED"));
                        } else {
                            singleFcallCount.incrementAndGet();
                            r.set("CLEARED");
                        }
                        return r;
                    }
                    @Override public Response<Object> eval(String script, List<String> keys, List<String> args) {
                        Response<Object> r = new Response<>(BuilderFactory.RAW_OBJECT);
                        r.set(1L);
                        return r;
                    }
                    @Override public void sync() {}
                    @Override public void close() {}
                };
            }
            @Override public Object fcall(String name, List<String> keys, List<String> args) {
                if (name.endsWith("_batch")) {
                    batchFcallCount.incrementAndGet();
                    batchKeyCount.set(keys.size());
                    int n = Integer.parseInt(args.get(0));
                    return Collections.nCopies(n, "CLEARED");
                }
                singleFcallCount.incrementAndGet();
                return "CLEARED";
            }
            @Override public void close() {}
        };

        WriteBehindFlusher flusher = new WriteBehindFlusher() {
            @Override public void flush(QueuedWriteOperation operation) { flushedRows.incrementAndGet(); }
            @Override public void flushBatch(List<QueuedWriteOperation> operations) {
                flushBatchCalls.incrementAndGet();
                flushedRows.addAndGet(operations.size());
            }
        };

        RedisFunctionExecutor fnExecutor = new RedisFunctionExecutor(
                clusterClient, RedisFunctionsConfig.defaults(), RedisGuardrailConfig.defaults(),
                wbConfig, new RedisFunctionArgsMapper());

        try (RedisWriteBehindWorker worker = new RedisWriteBehindWorker(
                clusterClient, flusher, wbConfig, compactMapper, keyStrategy, fnExecutor)) {
            worker.processResponses(List.of(Map.entry(streamKey, streamEntries)), 128L);
        }

        assertEquals(1, flushBatchCalls.get());
        assertEquals(128, flushedRows.get());
        assertEquals(1, batchFcallCount.get(),
                "Cluster mode must collapse 128 compaction completions into 1 batched FCALL RTT");
        assertEquals(0, singleFcallCount.get(),
                "Cluster mode must NOT fall back to 128 serial single compaction_complete FCALLs");
        assertEquals(1 + 128 * 3, batchKeyCount.get());
        assertEquals(1, xackCalls.get());
    }

    @Test
    void multiShardStandaloneResponsesMergeIntoSingleSqlBatchAndSingleBatchedFcallPipeline() {
        AtomicInteger payloadPipelines = new AtomicInteger();
        AtomicInteger ackPipelines = new AtomicInteger();
        AtomicInteger batchFcallCount = new AtomicInteger();
        AtomicInteger singleFcallCount = new AtomicInteger();
        AtomicInteger flushBatchCalls = new AtomicInteger();
        AtomicInteger flushedRows = new AtomicInteger();
        Set<String> ackedStreams = new LinkedHashSet<>();

        RedisKeyStrategy keyStrategy = new RedisKeyStrategy("test");
        WriteBehindConfig wbConfig = WriteBehindConfig.builder()
                .dedicatedWriteConsumerGroupEnabled(true)
                .durableCompactionEnabled(true)
                .compactionShardCount(4)
                .batchStaleCheckEnabled(false)
                .build();

        Map<String, Map<String, String>> compactionPayloads = new HashMap<>();
        List<Map.Entry<String, List<StreamEntry>>> shardResponses = new ArrayList<>(4);
        int seq = 1;
        for (int shard = 0; shard < 4; shard++) {
            String shardStream = wbConfig.compactionStreamKey() + ":" + shard;
            List<StreamEntry> entries = new ArrayList<>(8);
            for (int j = 0; j < 8; j++) {
                String id = String.valueOf(seq++);
                Map<String, String> body = new LinkedHashMap<>();
                body.put("type", "UPSERT");
                body.put("entity", "WideOrder");
                body.put("table", "wide_orders");
                body.put("namespace", "orders");
                body.put("idColumn", "id");
                body.put("versionColumn", "version");
                body.put("id", id);
                body.put("version", "1");
                body.put("createdAt", Instant.EPOCH.toString());
                body.put("col:id", id);
                body.put("col:version", "1");
                compactionPayloads.put(keyStrategy.compactionPayloadKey("orders", id), body);
                entries.add(new StreamEntry(
                        new StreamEntryID(2000L + seq, 0L),
                        Map.of("namespace", "orders", "id", id, "version", "1", "entity", "WideOrder")));
            }
            shardResponses.add(Map.entry(shardStream, entries));
        }

        UnifiedJedis fakeCommands = new UnifiedJedis() {
            @Override public String get(String key) { return "0"; }
            @Override public Object eval(String script, List<String> keys, List<String> args) { return (long) keys.size(); }
            @Override public String set(String key, String value) { return "OK"; }
        };

        RedisClientOperations standaloneClient = new RedisClientOperations() {
            @Override public UnifiedJedis commands() { return fakeCommands; }
            @Override public Object eval(String script, List<String> keys, List<String> args) { return (long) keys.size(); }
            @Override public AbstractPipeline pipeline() {
                return new AbstractPipeline((redis.clients.jedis.CommandObjects) null) {
                    boolean hasHgetAll;
                    boolean hasAckOrFcall;
                    final List<Runnable> queued = new ArrayList<>();

                    @Override public <T> Response<T> appendCommand(CommandObject<T> commandObject) { return null; }

                    @Override public Response<Map<String, String>> hgetAll(String key) {
                        hasHgetAll = true;
                        Map<String, String> value = compactionPayloads.getOrDefault(key, Map.of());
                        List<byte[]> rawPairs = new ArrayList<>(value.size() * 2);
                        value.forEach((k, v) -> {
                            rawPairs.add(k.getBytes(StandardCharsets.UTF_8));
                            rawPairs.add(v.getBytes(StandardCharsets.UTF_8));
                        });
                        Response<Map<String, String>> r = new Response<>(BuilderFactory.STRING_MAP);
                        queued.add(() -> r.set(rawPairs));
                        return r;
                    }

                    @Override public Response<Object> fcall(String name, List<String> keys, List<String> args) {
                        hasAckOrFcall = true;
                        Response<Object> r = new Response<>(BuilderFactory.RAW_OBJECT);
                        queued.add(() -> {
                            if (name.endsWith("_batch")) {
                                batchFcallCount.incrementAndGet();
                                r.set(Collections.nCopies(Integer.parseInt(args.get(0)), "CLEARED"));
                            } else {
                                singleFcallCount.incrementAndGet();
                                r.set("CLEARED");
                            }
                        });
                        return r;
                    }

                    @Override public Response<Long> xack(String key, String group, StreamEntryID... ids) {
                        hasAckOrFcall = true;
                        Response<Long> r = new Response<>(BuilderFactory.LONG);
                        queued.add(() -> {
                            ackedStreams.add(key);
                            r.set((long) ids.length);
                        });
                        return r;
                    }

                    @Override public Response<Long> xdel(String key, StreamEntryID... ids) {
                        hasAckOrFcall = true;
                        Response<Long> r = new Response<>(BuilderFactory.LONG);
                        queued.add(() -> r.set((long) ids.length));
                        return r;
                    }

                    @Override public Response<Object> eval(String script, List<String> keys, List<String> args) {
                        Response<Object> r = new Response<>(BuilderFactory.RAW_OBJECT);
                        queued.add(() -> r.set(1L));
                        return r;
                    }

                    @Override public void sync() {
                        if (hasHgetAll) payloadPipelines.incrementAndGet();
                        if (hasAckOrFcall) ackPipelines.incrementAndGet();
                        for (Runnable r : queued) r.run();
                    }

                    @Override public void close() {}
                };
            }
            @Override public void close() {}
        };

        WriteBehindFlusher flusher = new WriteBehindFlusher() {
            @Override public void flush(QueuedWriteOperation operation) { flushedRows.incrementAndGet(); }
            @Override public void flushBatch(List<QueuedWriteOperation> operations) {
                flushBatchCalls.incrementAndGet();
                flushedRows.addAndGet(operations.size());
            }
        };

        RedisFunctionExecutor fnExecutor = new RedisFunctionExecutor(
                standaloneClient, RedisFunctionsConfig.defaults(), RedisGuardrailConfig.defaults(),
                wbConfig, new RedisFunctionArgsMapper());

        try (RedisWriteBehindWorker worker = new RedisWriteBehindWorker(
                standaloneClient, flusher, wbConfig, new RedisWriteOperationMapper(), keyStrategy, fnExecutor)) {
            worker.processResponses(shardResponses, 32L);
        }

        assertEquals(1, payloadPipelines.get(), "All 4 shards must fetch compaction payloads in 1 combined pipeline");
        assertEquals(1, flushBatchCalls.get(), "All 4 shards (32 rows) must flush in 1 SQL batch instead of 4");
        assertEquals(32, flushedRows.get());
        assertEquals(1, ackPipelines.get(), "Batched compaction complete + all 4 XACK/XDEL must execute in 1 pipeline RTT");
        assertEquals(1, batchFcallCount.get(), "32 completions must issue 1 batched FCALL (not 32)");
        assertEquals(0, singleFcallCount.get());
        assertEquals(4, ackedStreams.size(), "All 4 source shard streams must be acknowledged");
    }
}
