package com.reactor.cachedb.redis;

import static org.junit.jupiter.api.Assertions.*;

import com.reactor.cachedb.core.config.RedisGuardrailConfig;
import com.reactor.cachedb.core.config.WriteBehindConfig;
import com.reactor.cachedb.core.model.EntityMetadata;
import com.reactor.cachedb.core.model.OperationType;
import com.reactor.cachedb.core.model.RelationDefinition;
import com.reactor.cachedb.core.model.WriteOperation;
import com.reactor.cachedb.core.queue.QueuedWriteOperation;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import redis.clients.jedis.AbstractPipeline;
import redis.clients.jedis.BuilderFactory;
import redis.clients.jedis.CommandObject;
import redis.clients.jedis.CommandObjects;
import redis.clients.jedis.Response;
import redis.clients.jedis.StreamEntryID;
import redis.clients.jedis.UnifiedJedis;
import redis.clients.jedis.executors.CommandExecutor;
import redis.clients.jedis.params.XAddParams;
import redis.clients.jedis.resps.StreamEntry;

class Faz6Proposal5ClusterWriteBehindTest {

    @Test
    void durabilityTrackerBatchesSameClusterSlotIntoSingleMgetMsetEval() {
        AtomicInteger evalCalls = new AtomicInteger();
        List<Integer> observedKeyCounts = new ArrayList<>();
        List<String> observedScripts = new ArrayList<>();

        UnifiedJedis fakeCmds = new UnifiedJedis();
        RedisClientOperations clusterClient = new RedisClientOperations() {
            @Override public UnifiedJedis commands() { return fakeCmds; }
            @Override public boolean clustered() { return true; }
            @Override public Object eval(String script, List<String> keys, List<String> args) {
                evalCalls.incrementAndGet();
                observedKeyCounts.add(keys.size());
                observedScripts.add(script);
                return (long) keys.size();
            }
            @Override public void close() {}
        };

        // ClusterHashTagKeyStrategy places all durability keys for "orders" in the SAME {orders} slot.
        RedisKeyStrategy strategy = new ClusterHashTagKeyStrategy("app");
        RedisDurabilityTracker tracker = new RedisDurabilityTracker(clusterClient, strategy);

        List<String> ids = new ArrayList<>();
        List<Long> versions = new ArrayList<>();
        for (int i = 1; i <= 50; i++) {
            ids.add("id-" + i);
            versions.add((long) i);
        }
        tracker.advanceBatch("orders", ids, versions);

        assertEquals(1, evalCalls.get(),
                "50 same-slot Cluster durability keys must execute as 1 batched MGET/MSET eval instead of 50 EVALSHAs");
        assertEquals(List.of(50), observedKeyCounts);
        assertTrue(observedScripts.get(0).contains("MGET") && observedScripts.get(0).contains("MSET"));
    }

    @Test
    void writeBehindQueuePipelinesCompactionEnqueueIntoTwoSyncs() {
        AtomicInteger pipelineSyncs = new AtomicInteger();
        AtomicInteger directCmdCalls = new AtomicInteger();

        UnifiedJedis failOnDirect = new UnifiedJedis(new CommandExecutor() {
            @Override public <T> T executeCommand(CommandObject<T> c) {
                directCmdCalls.incrementAndGet();
                throw new AssertionError("Should use pipeline instead of direct serial commands: " + c);
            }
            @Override public void close() {}
        });

        RedisClientOperations client = new RedisClientOperations() {
            @Override public UnifiedJedis commands() { return failOnDirect; }
            @Override public Object eval(String script, List<String> keys, List<String> args) {
                throw new UnsupportedOperationException("Simulate ACL-blocked Lua to test pipeline fallback");
            }
            @Override public AbstractPipeline pipeline() {
                return new AbstractPipeline(new CommandObjects()) {
                    @Override public void sync() { pipelineSyncs.incrementAndGet(); }
                    @Override public void close() {}
                    @Override protected <T> Response<T> appendCommand(CommandObject<T> commandObject) {
                        throw new UnsupportedOperationException();
                    }
                    @Override public Response<Boolean> exists(String key) {
                        Response<Boolean> r = new Response<>(BuilderFactory.BOOLEAN);
                        r.set(0L);
                        return r;
                    }
                    @Override public Response<Long> hset(String key, Map<String, String> hash) {
                        Response<Long> r = new Response<>(BuilderFactory.LONG);
                        r.set((long) hash.size());
                        return r;
                    }
                    @Override public Response<Long> setnx(String key, String value) {
                        Response<Long> r = new Response<>(BuilderFactory.LONG);
                        r.set(1L);
                        return r;
                    }
                    @Override public Response<Long> hincrBy(String key, String field, long value) {
                        Response<Long> r = new Response<>(BuilderFactory.LONG);
                        r.set(1L);
                        return r;
                    }
                    @Override public Response<StreamEntryID> xadd(String key, XAddParams params, Map<String, String> hash) {
                        Response<StreamEntryID> r = new Response<>(BuilderFactory.STREAM_ENTRY_ID);
                        r.set("1-0".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        return r;
                    }
                };
            }
            @Override public void close() {}
        };

        WriteBehindConfig cfg = WriteBehindConfig.builder()
                .dedicatedWriteConsumerGroupEnabled(true)
                .durableCompactionEnabled(true)
                .streamKey("wb")
                .compactionStreamKey("wb:c")
                .build();
        RedisWriteBehindQueue queue = new RedisWriteBehindQueue(
                client, "wb", "wb:c", new RedisWriteOperationMapper(), 64, cfg,
                RedisGuardrailConfig.builder().enabled(false).build(), new RedisKeyStrategy("app"));

        EntityMetadata<String, String> meta = new EntityMetadata<>() {
            @Override public String entityName() { return "Item"; }
            @Override public String tableName() { return "items"; }
            @Override public String redisNamespace() { return "items"; }
            @Override public String idColumn() { return "id"; }
            @Override public String versionColumn() { return "version"; }
            @Override public Class<String> entityType() { return String.class; }
            @Override public Function<String, String> idAccessor() { return s -> s; }
            @Override public List<String> columns() { return List.of("id", "name", "version"); }
            @Override public Map<String, String> columnTypes() {
                return Map.of("id", "java.lang.String", "name", "java.lang.String", "version", "java.lang.Long");
            }
            @Override public List<RelationDefinition> relations() { return List.of(); }
        };
        WriteOperation<String, String> op = new WriteOperation<>(
                OperationType.UPSERT, meta, "k1", Map.of("id", "k1", "name", "n1", "version", "1"), "p", 1L, Instant.EPOCH);
        queue.enqueue(op);

        assertEquals(2, pipelineSyncs.get(), "Compaction enqueue must collapse 6 serial RTTs into 2 pipeline syncs");
        assertEquals(0, directCmdCalls.get());
    }

    @Test
    void workerPipelinesClusterCompactionResolveAndDeduplicatesDependencyMget() {
        AtomicInteger clusterPipelineSyncs = new AtomicInteger();
        AtomicInteger directHgetAllCalls = new AtomicInteger();
        List<Integer> mgetKeyCounts = new ArrayList<>();
        List<QueuedWriteOperation> flushedOps = new ArrayList<>();

        UnifiedJedis fakeCmds = new UnifiedJedis() {
            @Override public Map<String, String> hgetAll(String key) {
                directHgetAllCalls.incrementAndGet();
                return Map.of();
            }
        };

        RedisClientOperations clusterOps = new RedisClientOperations() {
            @Override public UnifiedJedis commands() { return fakeCmds; }
            @Override public boolean clustered() { return true; }
            @Override public List<String> mget(String... keys) {
                mgetKeyCounts.add(keys.length);
                return Collections.nCopies(keys.length, "10");
            }
            @Override public Object eval(String script, List<String> keys, List<String> args) {
                return (long) keys.size();
            }
            @Override public AbstractPipeline pipeline() {
                return new AbstractPipeline(new CommandObjects()) {
                    @Override public void sync() { clusterPipelineSyncs.incrementAndGet(); }
                    @Override public void close() {}
                    @Override protected <T> Response<T> appendCommand(CommandObject<T> commandObject) {
                        throw new UnsupportedOperationException();
                    }
                    @Override public Response<Map<String, String>> hgetAll(String key) {
                        String id = key.substring(key.lastIndexOf(':') + 1);
                        Response<Map<String, String>> r = new Response<>(BuilderFactory.STRING_MAP);
                        Map<String, String> body = new LinkedHashMap<>();
                        body.put("type", "UPSERT");
                        body.put("entity", "OrderItem");
                        body.put("table", "order_items");
                        body.put("namespace", "items");
                        body.put("idColumn", "id");
                        body.put("versionColumn", "version");
                        body.put("id", id);
                        body.put("version", "1");
                        body.put("createdAt", Instant.EPOCH.toString());
                        body.put("dependencyNamespace", "orders");
                        body.put("dependencyId", "parent-1");
                        body.put("dependencyVersion", "5");
                        body.put("col:id", id);
                        body.put("col:version", "1");
                        List<byte[]> raw = new ArrayList<>();
                        body.forEach((k, v) -> {
                            raw.add(k.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                            raw.add(v.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        });
                        r.set(raw);
                        return r;
                    }
                    @Override public Response<Long> xack(String key, String group, StreamEntryID... ids) {
                        Response<Long> r = new Response<>(BuilderFactory.LONG);
                        r.set((long) ids.length);
                        return r;
                    }
                    @Override public Response<Long> xdel(String key, StreamEntryID... ids) {
                        Response<Long> r = new Response<>(BuilderFactory.LONG);
                        r.set((long) ids.length);
                        return r;
                    }
                };
            }
            @Override public void close() {}
        };

        WriteBehindConfig cfg = WriteBehindConfig.builder()
                .durableCompactionEnabled(true)
                .batchFlushEnabled(true)
                .batchStaleCheckEnabled(false)
                .build();
        try (RedisWriteBehindWorker worker = new RedisWriteBehindWorker(
                clusterOps,
                new com.reactor.cachedb.core.queue.WriteBehindFlusher() {
                    @Override public void flush(QueuedWriteOperation op) { flushedOps.add(op); }
                    @Override public void flushBatch(List<QueuedWriteOperation> ops) { flushedOps.addAll(ops); }
                },
                cfg,
                new RedisWriteOperationMapper(),
                new ClusterHashTagKeyStrategy("app"))) {

            List<StreamEntry> entries = new ArrayList<>();
            for (int i = 1; i <= 10; i++) {
                entries.add(new StreamEntry(
                        new StreamEntryID(i, 0),
                        Map.of("namespace", "items", "id", "row-" + i, "version", "1", "entity", "OrderItem")));
            }
            worker.processResponses(List.of(Map.entry("app:{items}:wb:c:0", entries)), 10L);
        }

        assertEquals(0, directHgetAllCalls.get(), "Cluster compaction resolve must use jedis.pipeline(), not serial HGETALL");
        assertTrue(clusterPipelineSyncs.get() >= 1, "Cluster worker must pipeline HGETALL and XACK/XDEL");
        assertEquals(List.of(1), mgetKeyCounts,
                "10 operations sharing the same parent dependency must issue a 1-key deduplicated MGET");
        assertEquals(10, flushedOps.size());
    }
}
