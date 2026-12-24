package com.reactor.cachedb.redis;

import com.reactor.cachedb.core.cache.CachePolicy;
import com.reactor.cachedb.core.config.QueryIndexConfig;
import com.reactor.cachedb.core.config.ReadShapeGuardrailConfig;
import com.reactor.cachedb.core.config.RedisFunctionsConfig;
import com.reactor.cachedb.core.config.RedisGuardrailConfig;
import com.reactor.cachedb.core.config.RedisWriteCoalescingConfig;
import com.reactor.cachedb.core.config.RelationConfig;
import com.reactor.cachedb.core.config.WriteBehindConfig;
import com.reactor.cachedb.core.model.EntityCodec;
import com.reactor.cachedb.core.model.EntityMetadata;
import com.reactor.cachedb.core.model.OperationType;
import com.reactor.cachedb.core.model.RelationDefinition;
import com.reactor.cachedb.core.model.WriteOperation;
import com.reactor.cachedb.core.model.WriteReceipt;
import com.reactor.cachedb.core.queue.QueuedWriteOperation;
import com.reactor.cachedb.core.registry.DefaultEntityRegistry;
import com.reactor.cachedb.core.registry.EntityBinding;
import org.junit.jupiter.api.Test;
import redis.clients.jedis.AbstractPipeline;
import redis.clients.jedis.CommandObject;
import redis.clients.jedis.Response;
import redis.clients.jedis.UnifiedJedis;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies Faz 7 Proposal 2 (Öneri A):
 * - Single-FCALL entity_upsert_v019_batch + piggybacked HGETALL (RTT #1)
 * - Key-grouped RedisIndexMutationPlanner.applyBatch + fused hot-set ZADD (RTT #2)
 * - Total 4 -> 2 RTTs on saveAll(64)
 * - O(1) intrusive-list RedisWriteCoalescer preserving per-ID order & tenant isolation
 * - ~SC2: OrdinalColumnMap stream codec round-trip
 */
class Faz7Proposal2BatchUpsertWriteFusionTest {

    record OrderRow(long id, String status, String region, String tier, double amount, long version) {}

    private static EntityMetadata<OrderRow, Long> orderMeta() {
        return new EntityMetadata<>() {
            @Override public String entityName() { return "OrderRow"; }
            @Override public String tableName() { return "orders"; }
            @Override public String redisNamespace() { return "orders"; }
            @Override public String idColumn() { return "id"; }
            @Override public String versionColumn() { return "version"; }
            @Override public Class<OrderRow> entityType() { return OrderRow.class; }
            @Override public Function<OrderRow, Long> idAccessor() { return OrderRow::id; }
            @Override public List<String> columns() { return List.of("id", "status", "region", "tier", "amount", "version"); }
            @Override public Map<String, String> columnTypes() {
                return Map.of(
                        "id", "long",
                        "status", "java.lang.String",
                        "region", "java.lang.String",
                        "tier", "java.lang.String",
                        "amount", "double",
                        "version", "long");
            }
            @Override public Set<String> indexedColumns() { return Set.of("status", "region", "tier", "amount"); }
            @Override public List<RelationDefinition> relations() { return List.of(); }
        };
    }

    private static EntityCodec<OrderRow> orderCodec() {
        return new EntityCodec<>() {
            @Override public boolean binaryWireCodec() { return true; }
            @Override public byte[] toWireBytes(OrderRow e) { return toRedisValue(e).getBytes(StandardCharsets.UTF_8); }
            @Override public OrderRow fromWireBytes(byte[] w) { return fromRedisValue(new String(w, StandardCharsets.UTF_8)); }
            @Override public String toRedisValue(OrderRow e) {
                return e.id() + "|" + e.status() + "|" + e.region() + "|" + e.tier() + "|" + e.amount() + "|" + e.version();
            }
            @Override public OrderRow fromRedisValue(String s) {
                String[] p = s.split("\\|");
                return new OrderRow(Long.parseLong(p[0]), p[1], p[2], p[3], Double.parseDouble(p[4]), Long.parseLong(p[5]));
            }
            @Override public Map<String, Object> toColumns(OrderRow e) {
                LinkedHashMap<String, Object> m = new LinkedHashMap<>();
                m.put("id", e.id());
                m.put("status", e.status());
                m.put("region", e.region());
                m.put("tier", e.tier());
                m.put("amount", e.amount());
                m.put("version", e.version());
                return m;
            }
            @Override public OrderRow fromColumns(Map<String, Object> c) {
                return new OrderRow(
                        ((Number) c.get("id")).longValue(),
                        (String) c.get("status"),
                        (String) c.get("region"),
                        (String) c.get("tier"),
                        ((Number) c.get("amount")).doubleValue(),
                        ((Number) c.get("version")).longValue());
            }
        };
    }

    @Test
    void luaLibraryRendersBatchUpsertFunctionWithVersion0199() {
        RedisFunctionsConfig cfg = RedisFunctionsConfig.defaults();
        assertTrue(cfg.libraryVersion().startsWith("0.19.") || cfg.libraryVersion().startsWith("1."),
                "Expected 0.19.x or 1.x libraryVersion, got " + cfg.libraryVersion());
        String source = new RedisFunctionLibrarySource().render(cfg);
        assertTrue(source.contains("redis.register_function('entity_upsert_v019_batch'"));
        assertTrue(source.contains("cachedb_upsert_slice(keys, kOffs[i], kcs[i], args, aOffs[i], acs[i], batchCtx)"));
    }

    @Test
    void applyBatchGroupsIdenticalIndexKeysIntoSingleVariadicCommands() {
        EntityMetadata<OrderRow, Long> meta = orderMeta();
        RedisKeyStrategy keys = new RedisKeyStrategy("t");
        QueryIndexConfig cfg = QueryIndexConfig.builder()
                .exactIndexEnabled(true)
                .rangeIndexEnabled(true)
                .prefixIndexEnabled(false)
                .textIndexEnabled(false)
                .build();
        int n = 64;
        String[] statuses = {"ACTIVE", "PENDING", "SHIPPED"};
        String[] regions = {"EU", "US"};
        String[] tiers = {"GOLD", "SILVER"};

        List<String> ids = new ArrayList<>(n);
        List<Map<String, Object>> cols = new ArrayList<>(n);
        List<RedisIndexMutationPlanner.Plan> plans = new ArrayList<>(n);
        EntityCodec<OrderRow> codec = orderCodec();

        for (int i = 0; i < n; i++) {
            OrderRow row = new OrderRow(i + 1L, statuses[i % 3], regions[i % 2], tiers[i % 2], 10.0 + (i % 4), 1L);
            ids.add(String.valueOf(row.id()));
            Map<String, Object> c = codec.toColumns(row);
            cols.add(c);
            Map<String, String> next = new LinkedHashMap<>();
            next.put("status", row.status());
            next.put("region", row.region());
            next.put("tier", row.tier());
            next.put("amount", String.valueOf(row.amount()));
            plans.add(RedisIndexMutationPlanner.plan(Map.of(), next, false));
        }

        // Measure row-by-row commands vs applyBatch commands
        AtomicInteger legacyCmds = new AtomicInteger();
        RecordingPipeline legacyPipe = new RecordingPipeline(legacyCmds, new AtomicInteger(), new AtomicInteger(), new AtomicInteger(), 0);
        for (int i = 0; i < n; i++) {
            RedisIndexMutationPlanner.apply(legacyPipe, keys, meta, cfg, ids.get(i), cols.get(i), plans.get(i), Map.of());
        }

        AtomicInteger batchCmds = new AtomicInteger();
        RecordingPipeline batchPipe = new RecordingPipeline(batchCmds, new AtomicInteger(), new AtomicInteger(), new AtomicInteger(), 0);
        RedisIndexMutationPlanner.applyBatch(batchPipe, keys, meta, cfg, ids, cols, plans, Map.of());

        // Legacy: 64 * (4 exact SADD + 1 sort ZADD + 1 all SADD + 1 meta HSET) = 448 commands
        // Grouped: 3 status + 2 region + 2 tier + 4 amount exact + 1 amount ZADD + 1 all SADD + 64 meta HSET = 77 commands!
        assertEquals(448, legacyCmds.get());
        assertEquals(77, batchCmds.get());
        assertTrue(batchCmds.get() < legacyCmds.get() / 5, "Grouped batch must cut Redis commands by >5x");
    }

    @Test
    void fusedBatchWriteUsesSingleBatchFcallAndTwoPipelineSyncsTotal() {
        EntityMetadata<OrderRow, Long> meta = orderMeta();
        EntityCodec<OrderRow> codec = orderCodec();
        RedisKeyStrategy keys = new RedisKeyStrategy("app");
        int n = 32;

        AtomicInteger pipelineSyncs = new AtomicInteger();
        AtomicInteger batchFcallCount = new AtomicInteger();
        AtomicInteger hgetAllCount = new AtomicInteger();
        AtomicInteger totalCmds = new AtomicInteger();
        AtomicInteger directZaddCount = new AtomicInteger();

        UnifiedJedis stubCommands = new UnifiedJedis() {
            @Override public long zadd(String key, Map<String, Double> sm) { directZaddCount.incrementAndGet(); return sm.size(); }
            @Override public long zadd(String key, double score, String member) { directZaddCount.incrementAndGet(); return 1L; }
            @Override public boolean exists(String key) { return false; }
        };
        RedisClientOperations fakeClient = new RedisClientOperations() {
            @Override public UnifiedJedis commands() { return stubCommands; }
            @Override public boolean supportsBinaryTransport() { return true; }
            @Override public boolean supportsDirectHotSetZadd() { return true; }
            @Override public boolean supportsBatchUpsertPipeline() { return true; }
            @Override public AbstractPipeline pipeline() {
                return new RecordingPipeline(totalCmds, pipelineSyncs, batchFcallCount, hgetAllCount, n);
            }
            @Override public void close() {}
        };

        RedisFunctionsConfig fnCfg = RedisFunctionsConfig.defaults();
        RedisFunctionArgsMapper argsMapper = new RedisFunctionArgsMapper().withCompactBinaryStream(true, true);
        RedisFunctionExecutor executor = new RedisFunctionExecutor(
                fakeClient, fnCfg, RedisGuardrailConfig.defaults(), WriteBehindConfig.defaults(), argsMapper);

        // Execute RTT #1: single batch FCALL + piggybacked HGETALL
        List<RedisFunctionExecutor.BinaryUpsertRequest> reqs = new ArrayList<>(n);
        List<String> metaKeys = new ArrayList<>(n);
        Map<Long, OrderRow> entities = new LinkedHashMap<>();
        Map<Long, Map<String, Object>> cols = new LinkedHashMap<>();
        CachePolicy policy = CachePolicy.builder().hotEntityLimit(10_000).lruEvictionEnabled(false).build();
        for (int i = 0; i < n; i++) {
            OrderRow row = new OrderRow(i + 1L, "ACTIVE", "EU", "GOLD", 50.0 + i, 1L);
            entities.put(row.id(), row);
            Map<String, Object> c = codec.toColumns(row);
            cols.put(row.id(), c);
            WriteOperation<OrderRow, Long> op = new WriteOperation<>(
                    OperationType.UPSERT, meta, row.id(), c, "", 0L, Instant.now());
            List<byte[]> rk = List.of(
                    ("app:entity:orders:" + row.id()).getBytes(StandardCharsets.UTF_8),
                    ("app:version:orders:" + row.id()).getBytes(StandardCharsets.UTF_8),
                    ("app:tombstone:orders:" + row.id()).getBytes(StandardCharsets.UTF_8),
                    "app:stream".getBytes(StandardCharsets.UTF_8),
                    ("app:cp:" + row.id()).getBytes(StandardCharsets.UTF_8),
                    ("app:cpend:" + row.id()).getBytes(StandardCharsets.UTF_8),
                    "app:cstream".getBytes(StandardCharsets.UTF_8),
                    "app:cstats".getBytes(StandardCharsets.UTF_8));
            reqs.add(new RedisFunctionExecutor.BinaryUpsertRequest(rk, codec.toWireBytes(row), op, policy, true));
            metaKeys.add(keys.indexMetaKey("orders", row.id()));
        }

        var rtt1 = executor.upsertBatchBinaryWithMeta(reqs, metaKeys);
        assertEquals(n, rtt1.versions().size());
        assertTrue(rtt1.metaLoaded());
        assertEquals(1, batchFcallCount.get(), "Must execute ONE single entity_upsert_v019_batch FCALL for 32 rows");
        assertEquals(n, hgetAllCount.get(), "Must piggyback 32 HGETALLs into RTT #1 pipeline");
        assertEquals(1, pipelineSyncs.get(), "RTT #1 must be exactly 1 pipeline.sync()");

        // Execute RTT #2: key-grouped index write + fused hot-set ZADD in the SAME pipeline
        RedisHotSetManager hotSet = new RedisHotSetManager(fakeClient, keys);
        RedisQueryIndexManager<OrderRow, Long> idxMgr = new RedisQueryIndexManager<>(
                fakeClient, meta, codec, keys,
                new DefaultEntityRegistry(com.reactor.cachedb.core.config.ResourceLimits.defaults()),
                QueryIndexConfig.builder().prefixIndexEnabled(false).textIndexEnabled(false).build(),
                RelationConfig.defaults(),
                new com.reactor.cachedb.core.query.QueryEvaluator(), null);
        RedisPageCacheManager<OrderRow, Long> pageMgr = new RedisPageCacheManager<>(
                fakeClient, meta, codec, policy, keys, hotSet, idxMgr, null,
                ReadShapeGuardrailConfig.defaults(), null);

        Map<Long, Map<String, String>> priorMap = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) priorMap.put(i + 1L, rtt1.priorMetas().get(i));

        assertTrue(pageMgr.canFuseWriteAccess(policy));
        boolean fused = idxMgr.reindexBatchWithPriorMeta(
                entities, cols, priorMap,
                pipe -> pageMgr.appendFusedWriteAccess(pipe, cols.keySet(), policy));
        assertTrue(fused, "Hot-set ZADD must fuse into index write pipeline");
        assertEquals(2, pipelineSyncs.get(), "Total write flow must execute in exactly 2 pipeline RTTs (4 -> 2)");
        assertEquals(0, directZaddCount.get(), "No extra standalone hot-set RTT may occur");
    }

    @Test
    void writeCoalescerO1IntrusiveListPreservesPerIdOrderingAndTenantIsolation() throws Exception {
        Map<Long, List<Integer>> observedPerId = new ConcurrentHashMap<>();
        AtomicInteger batchCalls = new AtomicInteger();

        record Item(long id, int seq, String tenant) {}
        RedisWriteCoalescer<Item, Long> coalescer = new RedisWriteCoalescer<>(
                RedisWriteCoalescingConfig.builder()
                        .enabled(true)
                        .maxBatchSize(16)
                        .maxLingerMicros(1500)
                        .maxQueuedRequests(1024)
                        .timeoutMillis(5000)
                        .build(),
                Item::id,
                items -> {
                    batchCalls.incrementAndGet();
                    java.util.concurrent.locks.LockSupport.parkNanos(250_000L);
                    // Verify all items in one batch belong to the exact same tenant and have unique IDs
                    String t0 = items.get(0).tenant();
                    Set<Long> seen = new HashSet<>();
                    List<WriteReceipt<Item, Long>> out = new ArrayList<>(items.size());
                    for (Item it : items) {
                        assertEquals(t0, it.tenant(), "Batch must isolate tenants strictly");
                        assertTrue(seen.add(it.id()), "Batch must never contain duplicate IDs");
                        observedPerId.computeIfAbsent(it.id(), k -> new CopyOnWriteArrayList<>()).add(it.seq());
                        out.add(new WriteReceipt<>(it, it.id(), "items", OperationType.UPSERT, it.seq(), Instant.now()));
                    }
                    return out;
                });

        int workers = 16;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(workers);
        AtomicReference<Throwable> error = new AtomicReference<>();
        for (int w = 0; w < workers; w++) {
            int wid = w;
            String tenant = (wid % 2 == 0) ? "tenant-A" : "tenant-B";
            long id = (wid % 10) + 1L;
            Thread.startVirtualThread(() -> {
                try {
                    start.await();
                    for (int s = 1; s <= 25; s++) {
                        WriteReceipt<Item, Long> r = coalescer.submit(new Item(id, wid * 100 + s, tenant), tenant);
                        assertEquals(wid * 100 + s, r.version());
                    }
                } catch (Throwable ex) {
                    error.compareAndSet(null, ex);
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(15, TimeUnit.SECONDS));
        assertNull(error.get());
        assertEquals(10, observedPerId.size());
        int totalWrites = observedPerId.values().stream().mapToInt(List::size).sum();
        assertEquals(workers * 25, totalWrites);
        assertTrue(batchCalls.get() < totalWrites, "Writes must coalesce across concurrent callers");
    }

    @Test
    void compactStreamOrdinalModeDecodesIntoCompactOrdinalColumnMap() {
        EntityMetadata<OrderRow, Long> meta = orderMeta();
        EntityCodec<OrderRow> codec = orderCodec();
        DefaultEntityRegistry registry = new DefaultEntityRegistry(com.reactor.cachedb.core.config.ResourceLimits.defaults());
        registry.register(meta, codec, CachePolicy.defaults(), null, null);

        OrderRow row = new OrderRow(77L, "ACTIVE", null, "GOLD", 199.5, 5L);
        WriteOperation<OrderRow, Long> op = new WriteOperation<>(
                OperationType.UPSERT, meta, row.id(), codec.toColumns(row), "", 5L, Instant.now());

        byte[] encoded = RedisCompactStreamCodec.encodeBytesForFcall(op, "", true);
        String packed = new String(encoded, StandardCharsets.UTF_8);
        assertTrue(packed.startsWith("~SC3:") || packed.startsWith("~SC2:"),
                "Ordinal mode must emit ~SC3: or ~SC2: envelope");

        QueuedWriteOperation decoded = RedisCompactStreamCodec.decode(
                packed, Map.of("version", "9"), registry, List.of());
        assertInstanceOf(RedisCompactStreamCodec.OrdinalColumnMap.class, decoded.columns());
        assertEquals("77", decoded.columns().get("id"));
        assertEquals("ACTIVE", decoded.columns().get("status"));
        assertNull(decoded.columns().get("region"));
        assertTrue(decoded.columns().containsKey("region"));
        assertEquals("GOLD", decoded.columns().get("tier"));
        assertEquals("199.5", decoded.columns().get("amount"));
        assertEquals("9", decoded.columns().get("version"));
        assertEquals(6, decoded.columns().size());
        assertEquals(6, decoded.columns().entrySet().size());
    }

    private static final class RecordingPipeline extends AbstractPipeline {
        private final AtomicInteger cmdCounter;
        private final AtomicInteger syncCounter;
        private final AtomicInteger batchFcallCounter;
        private final AtomicInteger hgetAllCounter;
        private final int batchSize;

        RecordingPipeline(
                AtomicInteger cmdCounter,
                AtomicInteger syncCounter,
                AtomicInteger batchFcallCounter,
                AtomicInteger hgetAllCounter,
                int batchSize) {
            super(new redis.clients.jedis.CommandObjects());
            this.cmdCounter = cmdCounter;
            this.syncCounter = syncCounter;
            this.batchFcallCounter = batchFcallCounter;
            this.hgetAllCounter = hgetAllCounter;
            this.batchSize = batchSize;
        }

        @Override public void sync() { syncCounter.incrementAndGet(); }
        @Override public void close() {}

        @Override
        public Response<Object> fcall(byte[] name, List<byte[]> keys, List<byte[]> args) {
            cmdCounter.incrementAndGet();
            String fnName = new String(name, StandardCharsets.UTF_8);
            if (fnName.endsWith("_batch")) {
                batchFcallCounter.incrementAndGet();
                List<Long> vers = new ArrayList<>(batchSize);
                for (int i = 0; i < batchSize; i++) vers.add((long) (i + 1));
                return completedResponse(vers);
            }
            return completedResponse(1L);
        }

        @Override
        public Response<Map<String, String>> hgetAll(String key) {
            cmdCounter.incrementAndGet();
            hgetAllCounter.incrementAndGet();
            return completedResponse(Map.of());
        }

        @Override public Response<Long> sadd(String key, String... members) { cmdCounter.incrementAndGet(); return completedResponse((long) members.length); }
        @Override public Response<Long> srem(String key, String... members) { cmdCounter.incrementAndGet(); return completedResponse((long) members.length); }
        @Override public Response<Long> zadd(String key, double score, String member) { cmdCounter.incrementAndGet(); return completedResponse(1L); }
        @Override public Response<Long> zadd(String key, Map<String, Double> scoreMembers) { cmdCounter.incrementAndGet(); return completedResponse((long) scoreMembers.size()); }
        @Override public Response<Long> zrem(String key, String... members) { cmdCounter.incrementAndGet(); return completedResponse((long) members.length); }
        @Override public Response<Long> hset(String key, Map<String, String> hash) { cmdCounter.incrementAndGet(); return completedResponse((long) hash.size()); }
        @Override public Response<Long> hdel(String key, String... fields) { cmdCounter.incrementAndGet(); return completedResponse((long) fields.length); }
        @Override public Response<Long> del(String key) { cmdCounter.incrementAndGet(); return completedResponse(1L); }
        @Override public Response<Long> incr(String key) { cmdCounter.incrementAndGet(); return completedResponse(1L); }

        @Override
        public <R> Response<R> appendCommand(CommandObject<R> commandObject) {
            cmdCounter.incrementAndGet();
            return new Response<>(commandObject.getBuilder());
        }

        private static <R> Response<R> completedResponse(R value) {
            return new Response<>(null) {
                @Override public R get() { return value; }
            };
        }
    }
}
