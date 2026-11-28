package com.reactor.cachedb.starter;

import static org.junit.jupiter.api.Assertions.*;
import com.reactor.cachedb.core.api.EntityRepository;
import com.reactor.cachedb.core.async.*;
import com.reactor.cachedb.core.cache.CachePolicy;
import com.reactor.cachedb.core.causal.CacheCausalContext;
import com.reactor.cachedb.core.codec.LengthPrefixedPayloadCodec;
import com.reactor.cachedb.core.config.*;
import com.reactor.cachedb.core.exception.CacheTenantAccessDeniedException;
import com.reactor.cachedb.core.model.*;
import com.reactor.cachedb.core.tenant.CacheTenantContext;
import com.reactor.cachedb.core.trace.TraceContexts;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.parallel.Isolated;
import redis.clients.jedis.JedisPooled;
import redis.clients.jedis.params.ScanParams;

/** Native gate deliberately remains red until parent T-1/Redis direct-enqueue integration is present. */
@EnabledIfSystemProperty(named = "cachedb.snapshot.redis", matches = "true")
@Timeout(60)
@Isolated("ZERO-threshold JFR must not overlap J0 20 ms recordings")
class CacheAsyncRedisTest {
    record Row(Long id, String tenant, String value) {}
    private static final EntityMetadata<Row, Long> METADATA = new EntityMetadata<>() {
        public String entityName() { return "AsyncRow"; }
        public String tableName() { return "async_rows"; }
        public String redisNamespace() { return "async_rows"; }
        public String idColumn() { return "id"; }
        public Class<Row> entityType() { return Row.class; }
        public Function<Row, Long> idAccessor() { return Row::id; }
        public List<String> columns() { return List.of("id", "tenant", "value"); }
        public String tenantFieldName() { return "tenant"; }
        public String extractTenantId(Row row) { return row.tenant(); }
        public List<RelationDefinition> relations() { return List.of(); }
    };
    private static final EntityCodec<Row> CODEC = new EntityCodec<>() {
        public String toRedisValue(Row row) {
            return LengthPrefixedPayloadCodec.encode(Map.of("id", row.id().toString(), "tenant", row.tenant(), "value", row.value()));
        }
        public Row fromRedisValue(String payload) {
            var fields = LengthPrefixedPayloadCodec.decode(payload);
            return new Row(Long.valueOf(fields.get("id")), fields.get("tenant"), fields.get("value"));
        }
        public Map<String, Object> toColumns(Row row) {
            return Map.of("id", row.id(), "tenant", row.tenant(), "value", row.value());
        }
    };

    @Test void realRedisFallbackPreservesTenantAndCausalRequirements() throws Exception {
        try (var fixture = new Fixture(); var executor = new CacheAsyncExecutor(8, TraceContexts.threadLocal())) {
            var async = new OffloadingAsyncEntityRepository<>(fixture.repository, executor);
            Row row = new Row(1L, "a", "value");
            com.reactor.cachedb.core.model.WriteReceipt<Row, Long> receipt;
            try (var tenant = CacheTenantContext.withTenant("a")) {
                receipt = fixture.repository.saveWithReceipt(row);
                try (var causal = CacheCausalContext.withReceipt("async_rows", receipt)) {
                    assertEquals(row, async.findByIdAsync(1L).get(5, TimeUnit.SECONDS).orElseThrow());
                    assertEquals(List.of(row, row), async.findAllAsync(List.of(1L, 1L)).get(5, TimeUnit.SECONDS));
                }
                try (var causal = CacheCausalContext.withMinVersion("async_rows", 1L, receipt.version() + 1)) {
                    var failure = assertThrows(ExecutionException.class, () -> async.findByIdAsync(1L).get(5, TimeUnit.SECONDS));
                    assertInstanceOf(IllegalStateException.class, failure.getCause());
                }
            }
            try (var foreign = CacheTenantContext.withTenant("b")) {
                var failure = assertThrows(ExecutionException.class, () -> async.findByIdAsync(1L).get(5, TimeUnit.SECONDS));
                assertInstanceOf(CacheTenantAccessDeniedException.class, failure.getCause());
            }
            assertTrue(executor.awaitIdle(java.time.Duration.ofSeconds(5)));
            assertEquals(8, executor.snapshot().availablePermits());
        }
    }

    @Test void thousandNativePointMissesAndBulkReadNeverEnterOffloadingExecutor() throws Exception {
        var offloads = new AtomicInteger();
        Executor forbiddenOffload = command -> {
            offloads.incrementAndGet();
            throw new RejectedExecutionException("Native T-1 reads must not offload a parked waiter");
        };
        try (var fixture = new Fixture();
                var executor = new CacheAsyncExecutor(1024, forbiddenOffload, TraceContexts.threadLocal());
                var tenant = CacheTenantContext.withTenant("a");
                var recording = JfrPinningRecorder.startZeroThreshold(Duration.ofSeconds(60), 64L * 1024 * 1024)) {
            var rows = new ArrayList<Row>(1000);
            for (long id = 1; id <= 1000; id++) rows.add(new Row(id, "a", "v" + id));
            fixture.repository.saveAll(rows);
            // Near cache is disabled: each point read must use the actual Redis miss path.
            var async = fixture.database.asyncEntityRepository(METADATA, CODEC, executor);
            var window = new ReadWindow();
            window.begin();
            var reads = new ArrayList<CompletableFuture<Optional<Row>>>(1000);
            for (long id = 1; id <= 1000; id++) {
                reads.add(async.findByIdAsync(id));
                window.submitted++;
            }
            CompletableFuture.allOf(reads.toArray(CompletableFuture<?>[]::new)).get(20, TimeUnit.SECONDS);
            for (int i = 0; i < reads.size(); i++) {
                assertEquals(rows.get(i), reads.get(i).join().orElseThrow());
                window.completed++;
            }
            var bulk = async.findAllAsync(List.of(3L, 1L, 3L)).get(10, TimeUnit.SECONDS);
            assertEquals(List.of(rows.get(2), rows.get(0), rows.get(2)), bulk);
            window.bulkCompleted++;
            window.bulkRows = bulk.size();
            assertEquals(0, offloads.get());
            assertEquals(0, executor.snapshot().accepted());
            window.end();
            verifyPinningRecording(recording, window, Path.of("target/t3-async-jfr/thousand-native-reads.jfr"));
        }
    }

    static final class ReadWindow {
        Instant startedAt;
        Instant endedAt;
        long startedNanos;
        long endedNanos;
        int submitted;
        int completed;
        int bulkCompleted;
        int bulkRows;

        void begin() {
            startedAt = Instant.now();
            startedNanos = System.nanoTime();
        }

        void end() {
            endedNanos = System.nanoTime();
            endedAt = Instant.now();
        }
    }

    private static void verifyPinningRecording(JfrPinningRecorder recording, ReadWindow window, Path output) throws Exception {
        var summary = recording.stopAndInspect(output, "0\\s*(ns|us|ms|s)", true);
        assertEquals(1000, window.submitted);
        assertEquals(1000, window.completed);
        assertEquals(1, window.bulkCompleted);
        assertEquals(3, window.bulkRows);
        assertTrue(window.endedNanos - window.startedNanos > 0);
        if (summary.recorded()) {
            assertFalse(window.startedAt.isBefore(summary.startTime()));
            assertFalse(window.endedAt.isAfter(summary.stopTime()));
            assertEquals(0, summary.cachedbPins());
            assertEquals(0, summary.dataLoss());
        }
    }

    private static final class Fixture implements AutoCloseable {
        final String prefix = "t3-" + UUID.randomUUID();
        final JedisPooled redis = new JedisPooled("redis://"
                + System.getProperty("cachedb.snapshot.redis.host", "127.0.0.1") + ":"
                + Integer.getInteger("cachedb.snapshot.redis.port", 16383));
        final CacheDatabase database;
        final EntityRepository<Row, Long> repository;

        Fixture() {
            var sql = new JdbcDataSource();
            sql.setURL("jdbc:h2:mem:" + prefix);
            var config = CacheDatabaseConfig.builder().runtimeRole(CacheRuntimeRole.CLIENT_ONLY)
                    .keyspace(KeyspaceConfig.builder().keyPrefix(prefix).build())
                    // CLIENT_ONLY backlog must not change retention in this transport fixture.
                    .redisGuardrail(RedisGuardrailConfig.builder()
                            .automaticRuntimeProfileSwitchingEnabled(false).build())
                    .writeBehind(WriteBehindConfig.builder().streamKey(prefix + ":writes")
                            .compactionStreamKey(prefix + ":compact").deadLetterStreamKey(prefix + ":dlq").build())
                    .build();
            database = new CacheDatabase(redis, sql, config, CacheRuntimeOptions.builder()
                    .redisReadCoalescing(RedisReadCoalescingConfig.builder().enabled(true).build()).build());
            class EmptySource implements com.reactor.cachedb.core.page.EntityByIdLoader<Row, Long>,
                    com.reactor.cachedb.core.page.EntityOwnershipLoader<Long> {
                public Optional<Row> load(Long id) { return Optional.empty(); }
                public Map<Long, String> loadTenantOwners(Collection<Long> ids) { return Map.of(); }
            }
            database.register(METADATA, CODEC, CachePolicy.defaults(), null, null, new EmptySource(), null);
            repository = database.repository(METADATA, CODEC);
            database.start();
        }

        @Override public void close() {
            try { database.close(); }
            finally {
                try {
                    String cursor = "0";
                    boolean complete = false;
                    for (int i = 0; i < 256; i++) {
                        var batch = redis.scan(cursor, new ScanParams().match(prefix + ":*").count(512));
                        if (!batch.getResult().isEmpty()) redis.del(batch.getResult().toArray(String[]::new));
                        cursor = batch.getCursor();
                        if ("0".equals(cursor)) { complete = true; break; }
                    }
                    if (!complete) throw new IllegalStateException("Test cleanup exceeded bounded scan budget");
                } finally { redis.close(); }
            }
        }
    }
}
