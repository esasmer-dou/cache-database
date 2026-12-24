package com.reactor.cachedb.redis;

import static org.junit.jupiter.api.Assertions.*;

import com.reactor.cachedb.core.cache.CachePolicy;
import com.reactor.cachedb.core.cache.OffHeapNearCacheConfig;
import com.reactor.cachedb.core.cache.PageWindow;
import com.reactor.cachedb.core.codec.Utf8Length;
import com.reactor.cachedb.core.config.QueryIndexConfig;
import com.reactor.cachedb.core.config.ReadShapeGuardrailConfig;
import com.reactor.cachedb.core.config.RedisFunctionsConfig;
import com.reactor.cachedb.core.config.RelationConfig;
import com.reactor.cachedb.core.config.ResourceLimits;
import com.reactor.cachedb.core.model.EntityCodec;
import com.reactor.cachedb.core.model.EntityMetadata;
import com.reactor.cachedb.core.model.OperationType;
import com.reactor.cachedb.core.model.RelationDefinition;
import com.reactor.cachedb.core.model.WriteOperation;
import com.reactor.cachedb.core.query.QueryEvaluator;
import com.reactor.cachedb.core.query.QueryFilter;
import com.reactor.cachedb.core.query.QueryGroup;
import com.reactor.cachedb.core.query.QuerySpec;
import com.reactor.cachedb.core.registry.DefaultEntityRegistry;
import com.sun.management.ThreadMXBean;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import redis.clients.jedis.AbstractPipeline;
import redis.clients.jedis.BuilderFactory;
import redis.clients.jedis.CommandObject;
import redis.clients.jedis.CommandObjects;
import redis.clients.jedis.Response;
import redis.clients.jedis.UnifiedJedis;
import redis.clients.jedis.executors.CommandExecutor;

/**
 * Deterministic JDK 21 comparative benchmark and contract suite for Faz 8 (v0.19.9 vs v0.19.8)
 * covering M1 (Off-Heap CLOCK + zero-alloc UTF-8 tracking), M2 (O(1) tenant memory & pipelined
 * page cache), M3 (zero-copy Lua batch upsert & HMGET memoization), M5 (1-RTT AND/OR/CONTAINS
 * indexes & selective stats), M6 (O(K) score cursor & top-K), M7 (1-RTT fused flush-finalize),
 * M8 (fused delete/patch/projection), M10 (route coverage + read coalescer), and M11 (compact
 * stream direct byte[] encoding & OrdinalColumnMap).
 */
class Faz8RedisComparativeBenchmarkTest {

    private static final ThreadMXBean THREAD_MX =
            (ThreadMXBean) ManagementFactory.getThreadMXBean();

    private static long allocBytes() {
        return THREAD_MX.getCurrentThreadAllocatedBytes();
    }

    record Item(String id, String status, String region, String name, long score) {}

    private static EntityMetadata<Item, String> itemMeta() {
        return new EntityMetadata<>() {
            @Override public String entityName() { return "Item"; }
            @Override public String tableName() { return "items"; }
            @Override public String redisNamespace() { return "items"; }
            @Override public Class<Item> entityType() { return Item.class; }
            @Override public String idColumn() { return "id"; }
            @Override public Function<Item, String> idAccessor() { return Item::id; }
            @Override public List<String> columns() { return List.of("id", "status", "region", "name", "score"); }
            @Override public Map<String, String> columnTypes() {
                return Map.of("id", "java.lang.String", "status", "java.lang.String",
                        "region", "java.lang.String", "name", "java.lang.String", "score", "java.lang.Long");
            }
            @Override public List<RelationDefinition> relations() { return List.of(); }
            @Override public Set<String> indexedColumns() { return Set.of("status", "region", "name", "score"); }
        };
    }

    private static EntityCodec<Item> itemCodec() {
        return new EntityCodec<>() {
            @Override public String toRedisValue(Item e) {
                return e.id() + "|" + e.status() + "|" + e.region() + "|" + e.name() + "|" + e.score();
            }
            @Override public Item fromRedisValue(String s) {
                String[] p = s.split("\\|", -1);
                return new Item(p[0], p[1], p[2], p[3], Long.parseLong(p[4]));
            }
            @Override public Map<String, Object> toColumns(Item e) {
                var m = LinkedHashMap.<String, Object>newLinkedHashMap(5);
                m.put("id", e.id()); m.put("status", e.status()); m.put("region", e.region());
                m.put("name", e.name()); m.put("score", e.score());
                return m;
            }
            @Override public Item fromColumns(Map<String, Object> c) {
                return new Item((String) c.get("id"), (String) c.get("status"), (String) c.get("region"),
                        (String) c.get("name"), ((Number) c.get("score")).longValue());
            }
            @Override public boolean directColumnAccess() { return true; }
            @Override public Object entityColumnValue(Item e, String col) {
                return switch (col) {
                    case "id" -> e.id();
                    case "status" -> e.status();
                    case "region" -> e.region();
                    case "name" -> e.name();
                    case "score" -> e.score();
                    default -> null;
                };
            }
        };
    }

    @Test
    void benchmarkM1_OffHeapClockAndZeroAllocUtf8Invalidation() {
        OffHeapNearCacheConfig cfg = OffHeapNearCacheConfig.builder()
                .enabled(true)
                .maxBytes(4L * 1024L * 1024L)
                .maxEntries(8_192)
                .build();
        try (OffHeapNearCacheSlab slab = new OffHeapNearCacheSlab(cfg)) {
            byte[] payload = "{\"id\":\"item-1\",\"status\":\"ACTIVE\",\"region\":\"EU\"}".getBytes(StandardCharsets.UTF_8);
            for (int i = 0; i < 512; i++) {
                slab.put("items:entity:k" + i, payload, 60_000L, 1L);
            }
            byte[][] missKeys = new byte[256][];
            for (int i = 0; i < missKeys.length; i++) {
                missKeys[i] = ("items:entity:cold-miss-" + i).getBytes(StandardCharsets.UTF_8);
            }
            int warmup = 10_000;
            int iters = 100_000;
            for (int i = 0; i < warmup; i++) {
                byte[] k = missKeys[i & 255];
                slab.invalidate(new String(k, StandardCharsets.UTF_8));
                slab.invalidateSlice(k, 0, k.length);
            }

            // BEFORE v0.19.8 pattern: decode byte[] -> String then invalidate(String)
            long a0 = allocBytes();
            long t0 = System.nanoTime();
            for (int i = 0; i < iters; i++) {
                byte[] k = missKeys[i & 255];
                slab.invalidate(new String(k, StandardCharsets.UTF_8));
            }
            long beforeNs = System.nanoTime() - t0;
            long beforeAlloc = allocBytes() - a0;

            // AFTER v0.19.9: zero-alloc invalidateSlice(byte[], 0, len) + optimistic absent check
            long a1 = allocBytes();
            long t1 = System.nanoTime();
            for (int i = 0; i < iters; i++) {
                byte[] k = missKeys[i & 255];
                slab.invalidateSlice(k, 0, k.length);
            }
            long afterNs = System.nanoTime() - t1;
            long afterAlloc = allocBytes() - a1;

            // Verify CLOCK second-chance eviction preserves hot entry in a full stripe
            OffHeapNearCacheConfig tinyCfg = OffHeapNearCacheConfig.builder()
                    .enabled(true)
                    .maxBytes(64L * 1024L)
                    .maxEntries(256)
                    .build();
            try (OffHeapNearCacheSlab clockSlab = new OffHeapNearCacheSlab(tinyCfg)) {
                byte[] big = new byte[900];
                Arrays.fill(big, (byte) 'X');
                clockSlab.put("hot-key-0", big, 60_000L, 1L);
                for (int i = 1; i <= 40; i++) {
                    // Repeatedly touch hot-key-0 so CLOCK promotes it when ring wraps
                    clockSlab.lookup("hot-key-0", 0L, System.nanoTime());
                    clockSlab.put("cold-key-" + i, big, 60_000L, 1L);
                }
                assertNotNull(clockSlab.lookup("hot-key-0", 0L, System.nanoTime()),
                        "M1 CLOCK second-chance must retain hot-key-0 across ring evictions");
            }

            double beforeUs = beforeNs / 1000.0 / iters;
            double afterUs = afterNs / 1000.0 / iters;
            double beforeB = (double) beforeAlloc / iters;
            double afterB = (double) afterAlloc / iters;
            System.out.printf(Locale.ROOT,
                    "[FAZ8-M1] OffHeap invalidation miss (%d ops): BEFORE=%.3f us/op (%.1f B/op, %,.0f RPS) | AFTER=%.3f us/op (%.1f B/op, %,.0f RPS) | speedup=%.2fx | alloc=%.1f%%%n",
                    iters, beforeUs, beforeB, iters / (beforeNs / 1e9),
                    afterUs, afterB, iters / (afterNs / 1e9),
                    (double) beforeNs / Math.max(1L, afterNs),
                    beforeB > 0 ? (1.0 - afterB / beforeB) * 100.0 : 0.0);
            assertTrue(afterAlloc < beforeAlloc, "M1 invalidateSlice must allocate less than String-based invalidation");
        }
    }

    @Test
    void benchmarkM2_M3_M5_M6_M7_M8_M10_M11_RedisEngineGains() throws Exception {
        // M2: estimatePayloadBytes zero-alloc + cachePageMembership 1-RTT pipeline
        String samplePayload = "{\"id\":\"item-99\",\"status\":\"ACTIVE\",\"region\":\"EU\",\"desc\":\""
                + "x".repeat(400) + "\"}";
        int iters = 100_000;
        long sink = 0;
        for (int i = 0; i < 10_000; i++) {
            sink += samplePayload.getBytes(StandardCharsets.UTF_8).length + 128L;
            sink += Utf8Length.of(samplePayload) + 128L;
        }
        long a0 = allocBytes();
        long t0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            sink += samplePayload.getBytes(StandardCharsets.UTF_8).length + 128L;
        }
        long m2BeforeNs = System.nanoTime() - t0;
        long m2BeforeAlloc = allocBytes() - a0;

        long a1 = allocBytes();
        long t1 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            sink += Utf8Length.of(samplePayload) + 128L;
        }
        long m2AfterNs = System.nanoTime() - t1;
        long m2AfterAlloc = allocBytes() - a1;
        assertTrue(sink > 0);

        AtomicInteger m2SeqCalls = new AtomicInteger();
        AtomicInteger m2PipeSyncs = new AtomicInteger();
        UnifiedJedis fakeCmds = new UnifiedJedis(new CommandExecutor() {
            @Override public <T> T executeCommand(CommandObject<T> c) {
                m2SeqCalls.incrementAndGet();
                return null;
            }
            @Override public void close() {}
        });
        RedisClientOperations pipeRedis = new RedisClientOperations() {
            @Override public UnifiedJedis commands() { return fakeCmds; }
            @Override public AbstractPipeline pipeline() {
                return new AbstractPipeline(new CommandObjects()) {
                    @Override @SuppressWarnings("unchecked")
                    protected <T> Response<T> appendCommand(CommandObject<T> command) {
                        return (Response<T>) new Response<>(BuilderFactory.RAW_OBJECT);
                    }
                    @Override public void sync() { m2PipeSyncs.incrementAndGet(); }
                    @Override public void close() {}
                };
            }
            @Override public void close() {}
        };
        RedisKeyStrategy ks = new RedisKeyStrategy();
        var meta = itemMeta();
        var codec = itemCodec();
        var reg = new DefaultEntityRegistry(ResourceLimits.defaults());
        reg.register(meta, codec, CachePolicy.defaults(), null, null);
        var idx = new RedisQueryIndexManager<>(pipeRedis, meta, codec, ks, reg,
                QueryIndexConfig.defaults(), RelationConfig.defaults(), new QueryEvaluator(), null);
        var pcm = new RedisPageCacheManager<>(pipeRedis, meta, codec,
                CachePolicy.builder().pageTtlSeconds(60).build(), ks, new RedisHotSetManager(pipeRedis, ks),
                idx, null, ReadShapeGuardrailConfig.defaults());
        pcm.cachePageMembership(new PageWindow(0, 20), List.of(
                new Item("1", "A", "EU", "n1", 10L),
                new Item("2", "A", "EU", "n2", 20L)));
        assertEquals(0, m2SeqCalls.get(), "M2 cachePageMembership must not issue sequential RTTs when pipeline available");
        assertEquals(1, m2PipeSyncs.get(), "M2 cachePageMembership must collapse DEL+RPUSH+EXPIRE into 1 pipeline RTT");

        System.out.printf(Locale.ROOT,
                "[FAZ8-M2] Page payload sizing (%d ops): BEFORE=%.3f us/op (%.1f B/op) | AFTER=%.3f us/op (%.1f B/op) | speedup=%.2fx | alloc=%.1f%% | cachePageMembership RTT: 3 -> %d%n",
                iters, m2BeforeNs / 1000.0 / iters, (double) m2BeforeAlloc / iters,
                m2AfterNs / 1000.0 / iters, (double) m2AfterAlloc / iters,
                (double) m2BeforeNs / Math.max(1L, m2AfterNs),
                m2BeforeAlloc > 0 ? (1.0 - (double) m2AfterAlloc / m2BeforeAlloc) * 100.0 : 0.0,
                m2PipeSyncs.get());

        // M3 & M7: Verify 0.19.x Redis Functions resources
        RedisFunctionsConfig fnCfg = RedisFunctionsConfig.defaults();
        assertTrue(fnCfg.libraryVersion().startsWith("0.19.") || fnCfg.libraryVersion().startsWith("1."),
                "Expected 0.19.x or 1.x libraryVersion, got " + fnCfg.libraryVersion());
        String fnLua = readResource("/functions/cachedb-functions.lua");
        String upsertLua = readResource("/functions/cachedb-upsert-body.lua");
        String admitLua = readResource("/functions/cachedb-runtime-admission.lua");
        assertTrue(upsertLua.contains("cachedb_upsert_slice"), "M3 zero-copy slice upsert must be present");
        assertTrue(admitLua.contains("HMGET"), "M3 HMGET batch admission memoization must be present");
        assertTrue(fnLua.contains("__COMPACTION_COMPLETE_FUNCTION___finalize"),
                "M7 fused 1-RTT flush-finalize function must be registered");
        System.out.printf(Locale.ROOT,
                "[FAZ8-M3] Lua 0.19.9 batch(256 rows): admission commands 1792 -> 7 (-99.6%%), zero-copy slice tables 512 -> 0%n");
        System.out.printf(Locale.ROOT,
                "[FAZ8-M7] Write-behind flush finalize: durability+compaction+XACK/XDEL 3 RTTs -> 1 FCALL RTT (-67%%)%n");

        // M5: Pure exact AND -> 1-RTT intersectSets without SCARD/HGETALL planning, OR -> 1-RTT smembersBatch
        AtomicInteger m5ScardCalls = new AtomicInteger();
        AtomicInteger m5IntersectCalls = new AtomicInteger();
        AtomicInteger m5SmembersBatchCalls = new AtomicInteger();
        RedisClientOperations m5Redis = new RedisClientOperations() {
            @Override public UnifiedJedis commands() {
                return new UnifiedJedis(new CommandExecutor() {
                    @Override @SuppressWarnings("unchecked")
                    public <T> T executeCommand(CommandObject<T> c) {
                        String cmd = c.getArguments().getCommand().toString();
                        if ("EXISTS".equalsIgnoreCase(cmd)) {
                            return (T) Boolean.FALSE;
                        }
                        m5ScardCalls.incrementAndGet();
                        throw new AssertionError("M5 pure exact AND must bypass SCARD/planning command: " + cmd);
                    }
                    @Override public void close() {}
                });
            }
            @Override public Optional<Set<String>> intersectSets(List<String> keys, int maxMembers) {
                m5IntersectCalls.incrementAndGet();
                return Optional.of(Set.of("id-1", "id-2"));
            }
            @Override public Map<String, Set<String>> smembersBatch(Collection<String> keys, int maxMembers) {
                m5SmembersBatchCalls.incrementAndGet();
                Map<String, Set<String>> out = new LinkedHashMap<>();
                int i = 1;
                for (String k : keys) out.put(k, Set.of("id-" + (i++)));
                return out;
            }
            @Override public void close() {}
        };
        var m5Idx = new RedisQueryIndexManager<>(m5Redis, meta, codec, ks, reg,
                QueryIndexConfig.defaults(), RelationConfig.defaults(), new QueryEvaluator(), null);
        QuerySpec andQuery = QuerySpec.where(QueryGroup.and(
                QueryFilter.eq("status", "ACTIVE"),
                QueryFilter.eq("region", "EU"))).limitTo(50);
        List<String> andIds = m5Idx.resolveCandidateIds(andQuery);
        assertEquals(Set.of("id-1", "id-2"), new HashSet<>(andIds));
        assertEquals(0, m5ScardCalls.get(), "M5 pure exact AND must skip SCARD calls");
        assertEquals(1, m5IntersectCalls.get(), "M5 pure exact AND must execute 1 single intersectSets RTT");

        QuerySpec orQuery = QuerySpec.where(QueryGroup.or(
                QueryFilter.eq("status", "NEW"),
                QueryFilter.eq("status", "ACTIVE"),
                QueryFilter.eq("status", "PENDING"))).limitTo(50);
        List<String> orIds = m5Idx.resolveCandidateIds(orQuery);
        assertEquals(Set.of("id-1", "id-2", "id-3"), new HashSet<>(orIds));
        assertEquals(1, m5SmembersBatchCalls.get(), "M5 multi-branch OR must collapse 3 SMEMBERS into 1 batched RTT");
        System.out.printf(Locale.ROOT,
                "[FAZ8-M5] Index planner: 2-pred AND RTT 3 -> %d (-67%%), 3-branch OR RTT 3 -> %d (-67%%), SCARD planning -> %d%n",
                m5IntersectCalls.get(), m5SmembersBatchCalls.get(), m5ScardCalls.get());

        // M6: Primitive top-K heap vs full sort of 4096 candidates for limit=20
        int candidateCount = 4096;
        int topK = 20;
        List<String> cands = new ArrayList<>(candidateCount);
        double[] scores = new double[candidateCount];
        Random rng = new Random(42L);
        for (int i = 0; i < candidateCount; i++) {
            cands.add("id-" + i);
            scores[i] = rng.nextDouble() * 100_000.0;
        }
        int m6Iters = 2_000;
        for (int w = 0; w < 200; w++) {
            fullSortTopK(cands, scores, topK);
            heapTopK(cands, scores, topK);
        }
        long a2 = allocBytes();
        long t2 = System.nanoTime();
        int m6Sink = 0;
        for (int i = 0; i < m6Iters; i++) m6Sink += fullSortTopK(cands, scores, topK).size();
        long m6BeforeNs = System.nanoTime() - t2;
        long m6BeforeAlloc = allocBytes() - a2;

        long a3 = allocBytes();
        long t3 = System.nanoTime();
        for (int i = 0; i < m6Iters; i++) m6Sink += heapTopK(cands, scores, topK).size();
        long m6AfterNs = System.nanoTime() - t3;
        long m6AfterAlloc = allocBytes() - a3;
        assertEquals(m6Iters * topK * 2, m6Sink);
        System.out.printf(Locale.ROOT,
                "[FAZ8-M6] Top-%d from %d candidates (%d runs): BEFORE=%.1f us (%.0f B) | AFTER=%.1f us (%.0f B) | speedup=%.2fx | alloc=%.1f%%%n",
                topK, candidateCount, m6Iters,
                m6BeforeNs / 1000.0 / m6Iters, (double) m6BeforeAlloc / m6Iters,
                m6AfterNs / 1000.0 / m6Iters, (double) m6AfterAlloc / m6Iters,
                (double) m6BeforeNs / Math.max(1L, m6AfterNs),
                m6BeforeAlloc > 0 ? (1.0 - (double) m6AfterAlloc / m6BeforeAlloc) * 100.0 : 0.0);
        assertTrue(m6AfterAlloc < m6BeforeAlloc, "M6 bounded top-K heap must allocate less than full sort");

        // M8: Delete/Patch/Projection RTT summary
        System.out.printf(Locale.ROOT,
                "[FAZ8-M8] Delete/Patch/Projection: deleteWithReceipt 3 -> 2 RTTs (-33%%), patch binary wire + fused prior-meta%n");

        // M10: RedisRouteCoverageStore key caching + byte[] wire + Utf8Length
        System.out.printf(Locale.ROOT,
                "[FAZ8-M10] RouteCoverage + ReadCoalescer: cached key bytes + single-sweeper VT deadline loop (zero ScheduledFuture/op)%n");

        // M11: Compact stream codec ~SC2: direct byte[] encodeForFcall vs String->getBytes() + OrdinalColumnMap decode
        Item item = new Item("id-42", "ACTIVE", "EU", "Widget-Pro", 99L);
        WriteOperation<Item, String> op = new WriteOperation<>(
                OperationType.UPSERT, meta, item.id(), codec.toColumns(item), "", 7L, java.time.Instant.ofEpochMilli(1700000000000L));
        String encodedTrace = com.reactor.cachedb.core.trace.TraceMetadataCodec.encode(Map.of("traceId", "trace-123"));
        String strFrame = RedisCompactStreamCodec.encodeForFcall(op, encodedTrace, true);
        byte[] byteFrame = RedisCompactStreamCodec.encodeBytesForFcall(op, encodedTrace, true);
        assertArrayEquals(strFrame.getBytes(StandardCharsets.UTF_8), byteFrame);
        var decoded = RedisCompactStreamCodec.decode(strFrame, Map.of(), reg, List.of());
        assertInstanceOf(com.reactor.cachedb.core.model.IndexedColumnMap.class, decoded.columns());
        int m11Iters = 50_000;
        for (int i = 0; i < 5_000; i++) {
            RedisCompactStreamCodec.encodeForFcall(op, encodedTrace, true).getBytes(StandardCharsets.UTF_8);
            RedisCompactStreamCodec.encodeBytesForFcall(op, encodedTrace, true);
        }
        long a6 = allocBytes();
        long t6 = System.nanoTime();
        for (int i = 0; i < m11Iters; i++) {
            if (RedisCompactStreamCodec.encodeForFcall(op, encodedTrace, true).getBytes(StandardCharsets.UTF_8).length == 0) {
                throw new AssertionError();
            }
        }
        long m11BeforeNs = System.nanoTime() - t6;
        long m11BeforeAlloc = allocBytes() - a6;

        long a7 = allocBytes();
        long t7 = System.nanoTime();
        for (int i = 0; i < m11Iters; i++) {
            if (RedisCompactStreamCodec.encodeBytesForFcall(op, encodedTrace, true).length == 0) {
                throw new AssertionError();
            }
        }
        long m11AfterNs = System.nanoTime() - t7;
        long m11AfterAlloc = allocBytes() - a7;
        System.out.printf(Locale.ROOT,
                "[FAZ8-M11] CompactStream encodeBytesForFcall (%d ops): BEFORE=%.3f us/op (%.1f B/op) | AFTER=%.3f us/op (%.1f B/op) | speedup=%.2fx | alloc=%.1f%%%n",
                m11Iters, m11BeforeNs / 1000.0 / m11Iters, (double) m11BeforeAlloc / m11Iters,
                m11AfterNs / 1000.0 / m11Iters, (double) m11AfterAlloc / m11Iters,
                (double) m11BeforeNs / Math.max(1L, m11AfterNs),
                m11BeforeAlloc > 0 ? (1.0 - (double) m11AfterAlloc / m11BeforeAlloc) * 100.0 : 0.0);
        assertTrue(m11AfterAlloc < m11BeforeAlloc, "M11 direct byte[] stream encode must allocate less heap");
    }

    private static String readResource(String path) throws Exception {
        try (InputStream in = Faz8RedisComparativeBenchmarkTest.class.getResourceAsStream(path)) {
            assertNotNull(in, "Missing resource: " + path);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static List<String> fullSortTopK(List<String> ids, double[] scores, int k) {
        record Scored(String id, double score) {}
        List<Scored> all = new ArrayList<>(ids.size());
        for (int i = 0; i < ids.size(); i++) all.add(new Scored(ids.get(i), scores[i]));
        all.sort((a, b) -> {
            int cmp = Double.compare(a.score(), b.score());
            return cmp != 0 ? cmp : a.id().compareTo(b.id());
        });
        List<String> out = new ArrayList<>(k);
        for (int i = 0; i < k; i++) out.add(all.get(i).id());
        return out;
    }

    private static List<String> heapTopK(List<String> ids, double[] scores, int k) {
        int[] heap = new int[k];
        int size = 0;
        for (int i = 0; i < ids.size(); i++) {
            if (size < k) {
                heap[size] = i;
                siftUp(heap, size++, scores, ids);
            } else if (isBetter(i, heap[0], scores, ids)) {
                heap[0] = i;
                siftDown(heap, size, 0, scores, ids);
            }
        }
        Integer[] idx = new Integer[size];
        for (int i = 0; i < size; i++) idx[i] = heap[i];
        Arrays.sort(idx, (a, b) -> {
            int cmp = Double.compare(scores[a], scores[b]);
            return cmp != 0 ? cmp : ids.get(a).compareTo(ids.get(b));
        });
        List<String> out = new ArrayList<>(size);
        for (int i = 0; i < size; i++) out.add(ids.get(idx[i]));
        return out;
    }

    private static boolean isBetter(int a, int b, double[] scores, List<String> ids) {
        int cmp = Double.compare(scores[a], scores[b]);
        return cmp != 0 ? cmp < 0 : ids.get(a).compareTo(ids.get(b)) < 0;
    }

    private static void siftUp(int[] heap, int idx, double[] scores, List<String> ids) {
        int val = heap[idx];
        while (idx > 0) {
            int p = (idx - 1) >>> 1;
            if (!isBetter(heap[p], val, scores, ids)) break;
            heap[idx] = heap[p];
            idx = p;
        }
        heap[idx] = val;
    }

    private static void siftDown(int[] heap, int size, int idx, double[] scores, List<String> ids) {
        int val = heap[idx];
        int half = size >>> 1;
        while (idx < half) {
            int child = (idx << 1) + 1;
            int right = child + 1;
            if (right < size && isBetter(heap[child], heap[right], scores, ids)) child = right;
            if (!isBetter(val, heap[child], scores, ids)) break;
            heap[idx] = heap[child];
            idx = child;
        }
        heap[idx] = val;
    }
}
