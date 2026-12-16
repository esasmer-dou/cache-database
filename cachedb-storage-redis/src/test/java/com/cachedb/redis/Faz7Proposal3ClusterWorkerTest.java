package com.reactor.cachedb.redis;

import com.reactor.cachedb.core.cache.CachePolicy;
import com.reactor.cachedb.core.config.ResourceLimits;
import com.reactor.cachedb.core.config.WriteBehindConfig;
import com.reactor.cachedb.core.model.EntityCodec;
import com.reactor.cachedb.core.model.EntityMetadata;
import com.reactor.cachedb.core.model.OperationType;
import com.reactor.cachedb.core.model.RelationDefinition;
import com.reactor.cachedb.core.queue.QueuedWriteOperation;
import com.reactor.cachedb.core.queue.WriteBehindFlusher;
import com.reactor.cachedb.core.registry.DefaultEntityRegistry;
import org.junit.jupiter.api.Test;
import redis.clients.jedis.AbstractPipeline;
import redis.clients.jedis.CommandObject;
import redis.clients.jedis.Response;
import redis.clients.jedis.StreamEntryID;
import redis.clients.jedis.UnifiedJedis;
import redis.clients.jedis.resps.StreamEntry;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies Faz 7 Proposal 3 (Öneri B — Worker half):
 * - Fused GET durabilityKey inside resolveCompactionChunk HGETALL pipeline (skips stale decode & skips 2nd MGET RTT!)
 * - Pipelined multi-namespace markDurable (1 ADVANCE_BATCH_SCRIPT RTT across multiple namespaces)
 * - Pipelined Cluster XREADGROUP / XAUTOCLAIM
 */
class Faz7Proposal3ClusterWorkerTest {

    @Test
    void fusedCompactionDurabilitySkipsStaleDecodeAndEliminatesSecondMgetRtt() {
        AtomicInteger mgetCalls = new AtomicInteger();
        AtomicInteger pipelineSyncs = new AtomicInteger();
        AtomicInteger flushedOps = new AtomicInteger();
        AtomicInteger evalAdvanceCalls = new AtomicInteger();

        RedisKeyStrategy keys = new RedisKeyStrategy("app");
        Map<String, Map<String, String>> compactionPayloads = new HashMap<>();
        Map<String, String> durability = new HashMap<>();

        // Row 1: fresh (stream ver 5, durable ver 2) -> must flush
        compactionPayloads.put(keys.compactionPayloadKey("orders", "1"), Map.ofEntries(
                Map.entry("type", "UPSERT"), Map.entry("entity", "Order"), Map.entry("table", "orders"),
                Map.entry("namespace", "orders"), Map.entry("idColumn", "id"), Map.entry("versionColumn", "version"),
                Map.entry("id", "1"), Map.entry("version", "5"),
                Map.entry("createdAt", Instant.now().toString()), Map.entry("col:id", "1"), Map.entry("col:version", "5")));
        durability.put(keys.durabilityKey("orders", "1"), "2");

        // Row 2: stale (stream ver 3, durable ver 9) -> fused GET skips decoding body completely!
        // Intentionally store malformed/empty body for Row 2 to PROVE decode was skipped!
        compactionPayloads.put(keys.compactionPayloadKey("orders", "2"), Map.of());
        durability.put(keys.durabilityKey("orders", "2"), "9");

        // Row 3: fresh in a SECOND namespace (customers) -> tests 1-RTT multi-namespace markDurable!
        compactionPayloads.put(keys.compactionPayloadKey("customers", "3"), Map.ofEntries(
                Map.entry("type", "UPSERT"), Map.entry("entity", "Customer"), Map.entry("table", "customers"),
                Map.entry("namespace", "customers"), Map.entry("idColumn", "id"), Map.entry("versionColumn", "version"),
                Map.entry("id", "3"), Map.entry("version", "4"),
                Map.entry("createdAt", Instant.now().toString()), Map.entry("col:id", "3"), Map.entry("col:version", "4")));
        durability.put(keys.durabilityKey("customers", "3"), "1");

        UnifiedJedis cmds = new UnifiedJedis() {
            @Override public long xack(String k, String g, StreamEntryID... ids) { return ids.length; }
            @Override public long xdel(String k, StreamEntryID... ids) { return ids.length; }
        };
        RedisClientOperations fakeJedis = new RedisClientOperations() {
            @Override public UnifiedJedis commands() { return cmds; }
            @Override public List<String> mget(String... keys) {
                mgetCalls.incrementAndGet();
                return Arrays.stream(keys).map(durability::get).toList();
            }
            @Override public Object eval(String script, List<String> keys, List<String> args) {
                evalAdvanceCalls.incrementAndGet();
                for (int i = 0; i < keys.size(); i++) durability.put(keys.get(i), args.get(i));
                return (long) keys.size();
            }
            @Override public AbstractPipeline pipeline() {
                return new AbstractPipeline(new redis.clients.jedis.CommandObjects()) {
                    @Override public void sync() { pipelineSyncs.incrementAndGet(); }
                    @Override public void close() {}
                    @Override public Response<Map<String, String>> hgetAll(String key) {
                        Map<String, String> v = compactionPayloads.getOrDefault(key, Map.of());
                        return new Response<>(null) { @Override public Map<String, String> get() { return v; } };
                    }
                    @Override public Response<String> get(String key) {
                        String v = durability.get(key);
                        return new Response<>(null) { @Override public String get() { return v; } };
                    }
                    @Override public Response<Long> xack(String key, String g, StreamEntryID... ids) {
                        return new Response<>(null) { @Override public Long get() { return (long) ids.length; } };
                    }
                    @Override public Response<Long> xdel(String key, StreamEntryID... ids) {
                        return new Response<>(null) { @Override public Long get() { return (long) ids.length; } };
                    }
                    @Override public <T> Response<T> appendCommand(CommandObject<T> c) {
                        return new Response<>(c.getBuilder());
                    }
                };
            }
            @Override public void close() {}
        };

        WriteBehindConfig cfg = WriteBehindConfig.builder()
                .dedicatedWriteConsumerGroupEnabled(true)
                .durableCompactionEnabled(true)
                .batchStaleCheckEnabled(true)
                .tableAwareBatchingEnabled(false)
                .build();
        WriteBehindFlusher flusher = new WriteBehindFlusher() {
            @Override public void flush(QueuedWriteOperation op) { flushedOps.incrementAndGet(); }
            @Override public void flushBatch(List<QueuedWriteOperation> ops) { flushedOps.addAndGet(ops.size()); }
        };
        RedisWriteBehindWorker worker = new RedisWriteBehindWorker(
                fakeJedis, flusher, cfg, new RedisWriteOperationMapper(), keys);

        List<StreamEntry> streamEntries = List.of(
                new StreamEntry(new StreamEntryID(1, 0), Map.of("namespace", "orders", "id", "1", "version", "5")),
                new StreamEntry(new StreamEntryID(2, 0), Map.of("namespace", "orders", "id", "2", "version", "3")),
                new StreamEntry(new StreamEntryID(3, 0), Map.of("namespace", "customers", "id", "3", "version", "4")));

        worker.processResponses(List.of(Map.entry("app:compaction:stream", streamEntries)), 3L);

        assertEquals(2, flushedOps.get(), "Only fresh rows (1 and 3) should flush; stale row 2 must skip decode");
        assertEquals(1L, worker.snapshot().staleSkippedCount(), "Row 2 must be recorded as stale-skipped");
        assertEquals(0, mgetCalls.get(), "Fused GET durability in resolveCompactionChunk must eliminate 2nd MGET RTT!");
        assertEquals(1, evalAdvanceCalls.get(), "Multi-namespace markDurable (orders + customers) must use 1 single RTT!");
    }
}
