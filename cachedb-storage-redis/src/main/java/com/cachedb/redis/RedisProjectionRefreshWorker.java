package com.reactor.cachedb.redis;

import com.reactor.cachedb.core.config.ProjectionRefreshConfig;
import com.reactor.cachedb.core.config.QueryIndexConfig;
import com.reactor.cachedb.core.config.RelationConfig;
import com.reactor.cachedb.core.model.EntityCodec;
import com.reactor.cachedb.core.model.EntityMetadata;
import com.reactor.cachedb.core.projection.EntityProjectionBinding;
import com.reactor.cachedb.core.projection.ProjectionEntityCodec;
import com.reactor.cachedb.core.projection.ProjectionEntityMetadata;
import com.reactor.cachedb.core.query.QueryEvaluator;
import com.reactor.cachedb.core.queue.ProjectionRefreshFailureEntry;
import com.reactor.cachedb.core.queue.ProjectionRefreshReplayResult;
import com.reactor.cachedb.core.queue.ProjectionRefreshSnapshot;
import com.reactor.cachedb.core.queue.WorkerErrorCapture;
import com.reactor.cachedb.core.queue.WorkerErrorDetails;
import com.reactor.cachedb.core.registry.EntityBinding;
import com.reactor.cachedb.core.registry.EntityRegistry;

import redis.clients.jedis.JedisPooled;
import redis.clients.jedis.StreamEntryID;
import redis.clients.jedis.exceptions.JedisDataException;
import redis.clients.jedis.params.XAddParams;
import redis.clients.jedis.params.XAutoClaimParams;
import redis.clients.jedis.params.XReadGroupParams;
import redis.clients.jedis.resps.StreamEntry;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

public final class RedisProjectionRefreshWorker implements AutoCloseable {

    private static final long SNAPSHOT_CACHE_TTL_NANOS = 1_000_000_000L;

    private final RedisClientOperations jedis;
    private final ProjectionRefreshConfig config;
    private final RedisProjectionRefreshQueue queue;
    private final RedisKeyStrategy keyStrategy;
    private final EntityRegistry entityRegistry;
    private final QueryIndexConfig queryIndexConfig;
    private final RelationConfig relationConfig;
    private final QueryEvaluator queryEvaluator;
    private final RedisProducerGuard producerGuard;
    private final ExecutorService executorService;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Map<String, ProjectionHandler<?, ?>> handlers = new ConcurrentHashMap<>();
    private final AtomicLong processedCount = new AtomicLong();
    private final AtomicLong retriedCount = new AtomicLong();
    private final AtomicLong failedCount = new AtomicLong();
    private final AtomicLong replayedCount = new AtomicLong();
    private final AtomicLong claimedCount = new AtomicLong();
    private final AtomicLong lastProcessedAtEpochMillis = new AtomicLong();
    private final AtomicLong lastErrorAtEpochMillis = new AtomicLong();
    private final AtomicReference<String> lastErrorType = new AtomicReference<>("");
    private final AtomicReference<String> lastErrorMessage = new AtomicReference<>("");
    private final AtomicReference<String> lastErrorRootType = new AtomicReference<>("");
    private final AtomicReference<String> lastErrorRootMessage = new AtomicReference<>("");
    private final AtomicReference<String> lastErrorOrigin = new AtomicReference<>("");
    private final AtomicReference<String> lastPoisonEntryId = new AtomicReference<>("");
    private volatile ProjectionRefreshSnapshot cachedSnapshot = ProjectionRefreshSnapshot.empty();
    private volatile long cachedSnapshotAtNanos;
    private final AtomicBoolean snapshotRefreshInProgress = new AtomicBoolean(false);

    public RedisProjectionRefreshWorker(
            JedisPooled jedis,
            ProjectionRefreshConfig config,
            RedisProjectionRefreshQueue queue,
            RedisKeyStrategy keyStrategy,
            EntityRegistry entityRegistry,
            QueryIndexConfig queryIndexConfig,
            RelationConfig relationConfig,
            QueryEvaluator queryEvaluator,
            RedisProducerGuard producerGuard) {
        this(
                JedisPooledOperations.of(jedis),
                config,
                queue,
                keyStrategy,
                entityRegistry,
                queryIndexConfig,
                relationConfig,
                queryEvaluator,
                producerGuard);
    }

    public RedisProjectionRefreshWorker(
            RedisClientOperations jedis,
            ProjectionRefreshConfig config,
            RedisProjectionRefreshQueue queue,
            RedisKeyStrategy keyStrategy,
            EntityRegistry entityRegistry,
            QueryIndexConfig queryIndexConfig,
            RelationConfig relationConfig,
            QueryEvaluator queryEvaluator,
            RedisProducerGuard producerGuard) {
        this.jedis = jedis;
        this.config = config;
        this.queue = queue;
        this.keyStrategy = keyStrategy;
        this.entityRegistry = entityRegistry;
        this.queryIndexConfig = queryIndexConfig;
        this.relationConfig = relationConfig;
        this.queryEvaluator = queryEvaluator;
        this.producerGuard = producerGuard;
        this.executorService =
                Executors.newSingleThreadExecutor(
                        runnable -> {
                            Thread thread =
                                    new Thread(runnable, config.consumerNamePrefix() + "-0");
                            thread.setDaemon(config.daemonThreads());
                            return thread;
                        });
    }

    public void start() {
        if (!config.enabled() || !running.compareAndSet(false, true)) {
            return;
        }
        ensureConsumerGroup();
        executorService.submit(this::runLoop);
    }

    public ProjectionRefreshSnapshot snapshot() {
        long streamLength;
        long deadLetterStreamLength;
        String mainKey = config.streamKey();
        String dlqKey = config.deadLetterStreamKey();
        boolean hasMain = mainKey != null && !mainKey.isBlank();
        boolean hasDlq = dlqKey != null && !dlqKey.isBlank();
        if (hasMain && hasDlq) {
            long[] lengths = pipelinedStreamLengths(mainKey, dlqKey);
            streamLength = lengths[0];
            deadLetterStreamLength = lengths[1];
        } else {
            streamLength = hasMain ? streamLength(mainKey) : 0L;
            deadLetterStreamLength = hasDlq ? streamLength(dlqKey) : 0L;
        }
        long pendingCount = pendingCount();
        ProjectionRefreshSnapshot current = buildSnapshot(streamLength, deadLetterStreamLength, pendingCount);
        cachedSnapshot = current;
        cachedSnapshotAtNanos = System.nanoTime();
        return current;
    }

    /**
     * Non-blocking snapshot for Prometheus / Micrometer scrape threads: avoids issuing synchronous
     * XLEN / XPENDING Redis RTTs on scrape threads by serving a 1-second TTL snapshot refreshed
     * asynchronously when the worker is active, or fresh local counters when stopped.
     */
    public ProjectionRefreshSnapshot cachedSnapshot() {
        ProjectionRefreshSnapshot previous = cachedSnapshot;
        long lastRefreshed = cachedSnapshotAtNanos;
        long nowNanos = System.nanoTime();
        if (!running.get()) {
            return buildSnapshot(
                    previous.streamLength(),
                    previous.deadLetterStreamLength(),
                    previous.pendingCount());
        }
        if ((lastRefreshed == 0L || nowNanos - lastRefreshed >= SNAPSHOT_CACHE_TTL_NANOS)
                && snapshotRefreshInProgress.compareAndSet(false, true)) {
            Thread.ofVirtual()
                    .name("cachedb-projection-refresh-scrape")
                    .start(() -> {
                        try {
                            snapshot();
                        } catch (RuntimeException ignored) {
                            // Never let background metric refresh disrupt the runtime.
                        } finally {
                            snapshotRefreshInProgress.set(false);
                        }
                    });
        }
        return previous;
    }

    private ProjectionRefreshSnapshot buildSnapshot(
            long streamLength, long deadLetterStreamLength, long pendingCount) {
        return new ProjectionRefreshSnapshot(
                streamLength,
                deadLetterStreamLength,
                processedCount.get(),
                retriedCount.get(),
                failedCount.get(),
                replayedCount.get(),
                claimedCount.get(),
                pendingCount,
                lagEstimateMillis(streamLength, deadLetterStreamLength, pendingCount),
                streamLength > 0L || deadLetterStreamLength > 0L || pendingCount > 0L,
                lastProcessedAtEpochMillis.get(),
                lastErrorAtEpochMillis.get(),
                lastErrorType.get(),
                lastErrorMessage.get(),
                lastErrorRootType.get(),
                lastErrorRootMessage.get(),
                lastErrorOrigin.get(),
                lastPoisonEntryId.get());
    }

    private long[] pipelinedStreamLengths(String firstKey, String secondKey) {
        redis.clients.jedis.AbstractPipeline pipeline = null;
        try {
            pipeline = jedis.pipeline();
        } catch (UnsupportedOperationException ignored) {
            pipeline = null;
        } catch (RuntimeException ignored) {
            pipeline = null;
        }
        if (pipeline == null) {
            return new long[] { streamLength(firstKey), streamLength(secondKey) };
        }
        try (redis.clients.jedis.AbstractPipeline open = pipeline) {
            var first = open.xlen(firstKey);
            var second = open.xlen(secondKey);
            open.sync();
            Long firstVal = first.get();
            Long secondVal = second.get();
            return new long[] {
                    firstVal == null ? 0L : firstVal,
                    secondVal == null ? 0L : secondVal
            };
        } catch (RuntimeException ignored) {
            return new long[] { streamLength(firstKey), streamLength(secondKey) };
        }
    }

    public List<ProjectionRefreshFailureEntry> failures(int limit) {
        if (!config.deadLetterEnabled()) {
            return List.of();
        }
        int safeLimit = Math.max(1, limit);
        return jedis
                .commands()
                .xrevrange(config.deadLetterStreamKey(), "+", "-", safeLimit)
                .stream()
                .map(this::toFailureEntry)
                .toList();
    }

    public ProjectionRefreshReplayResult replayFailure(String entryId) {
        if (!config.deadLetterEnabled()) {
            return new ProjectionRefreshReplayResult(
                    defaultString(entryId),
                    false,
                    "",
                    "Projection refresh dead-letter queue is disabled.");
        }
        if (queue == null) {
            return new ProjectionRefreshReplayResult(
                    defaultString(entryId),
                    false,
                    "",
                    "Projection refresh queue is not available.");
        }
        String trimmedEntryId = defaultString(entryId).trim();
        if (trimmedEntryId.isEmpty()) {
            return new ProjectionRefreshReplayResult(
                    "", false, "", "Projection refresh replay requires a dead-letter entry id.");
        }
        List<StreamEntry> entries =
                jedis.commands()
                        .xrange(config.deadLetterStreamKey(), trimmedEntryId, trimmedEntryId, 1);
        if (entries == null || entries.isEmpty()) {
            return new ProjectionRefreshReplayResult(
                    trimmedEntryId,
                    false,
                    "",
                    "Projection refresh dead-letter entry was not found.");
        }
        StreamEntry entry = entries.get(0);
        String operation = entry.getFields().get("operation");
        String entityName = entry.getFields().get("entity");
        String projectionName = entry.getFields().get("projection");
        String rawId = entry.getFields().get("id");
        if (operation == null || entityName == null || projectionName == null || rawId == null) {
            return new ProjectionRefreshReplayResult(
                    trimmedEntryId,
                    false,
                    "",
                    "Projection refresh dead-letter entry is missing required fields.");
        }
        var protectedBinding=entityRegistry.find(entityName);
        if(protectedBinding.isPresent() && protectedBinding.get().metadata().tenantPurgeEnabled())
            return new ProjectionRefreshReplayResult(trimmedEntryId,false,"","Original generation and projection ownership are required");
        String originalEntryId = defaultString(entry.getFields().get("originalEntryId"));
        String enqueuedEntryId =
                queue.enqueueReplay(
                        operation,
                        entityName,
                        projectionName,
                        rawId,
                        originalEntryId.isBlank() ? trimmedEntryId : originalEntryId,
                        trimmedEntryId);
        jedis.commands().xdel(config.deadLetterStreamKey(), entry.getID());
        replayedCount.incrementAndGet();
        return new ProjectionRefreshReplayResult(
                trimmedEntryId, true, enqueuedEntryId, "Projection refresh entry was re-enqueued.");
    }

    private void ensureConsumerGroup() {
        if (!config.autoCreateConsumerGroup()) {
            return;
        }
        try {
            jedis.commands()
                    .xgroupCreate(
                            config.streamKey(),
                            config.consumerGroup(),
                            new StreamEntryID("0-0"),
                            true);
        } catch (JedisDataException exception) {
            if (!exception.getMessage().contains("BUSYGROUP")) {
                throw exception;
            }
        }
    }

    private void runLoop() {
        String consumerName = config.consumerNamePrefix() + "-0";
        XReadGroupParams params =
                new XReadGroupParams()
                        .count(config.batchSize())
                        .block((int) config.blockTimeoutMillis());
        while (running.get() && !Thread.currentThread().isInterrupted()) {
            try {
                List<Entry<String, List<StreamEntry>>> responses =
                        jedis.commands()
                                .xreadGroup(
                                        config.consumerGroup(),
                                        consumerName,
                                        params,
                                        Map.of(config.streamKey(), StreamEntryID.UNRECEIVED_ENTRY));
                if (!hasEntries(responses) && config.recoverPendingEntries()) {
                    responses = claimAbandonedEntries(consumerName);
                }
                if (!hasEntries(responses)) {
                    sleepQuietly(config.idleSleepMillis());
                    continue;
                }
                for (Entry<String, List<StreamEntry>> response : responses) {
                    processEntries(response.getValue());
                }
            } catch (RuntimeException exception) {
                sleepQuietly(config.idleSleepMillis());
            }
        }
    }

    private List<Entry<String, List<StreamEntry>>> claimAbandonedEntries(String consumerName) {
        try {
            var response =
                    jedis.commands()
                            .xautoclaim(
                                    config.streamKey(),
                                    config.consumerGroup(),
                                    consumerName,
                                    config.claimIdleMillis(),
                                    StreamEntryID.MINIMUM_ID,
                                    XAutoClaimParams.xAutoClaimParams()
                                            .count(config.claimBatchSize()));
            List<StreamEntry> entries = response.getValue();
            if (entries == null || entries.isEmpty()) {
                return List.of();
            }
            claimedCount.addAndGet(entries.size());
            return List.of(Map.entry(config.streamKey(), entries));
        } catch (JedisDataException exception) {
            return List.of();
        }
    }

    private void processEntries(List<StreamEntry> entries) {
        if (entries == null || entries.isEmpty()) {
            return;
        }
        // Coalesce duplicate (entity, projection, id) events within the polled batch so bursts
        // reconcile once while acknowledging all superseded stream entries together.
        record CoalesceKey(String entity, String projection, String id) {}
        ArrayList<StreamEntry> uncoalesced = new ArrayList<>();
        LinkedHashMap<CoalesceKey, CoalescedEntry> coalesced = LinkedHashMap.newLinkedHashMap(entries.size());
        for (StreamEntry entry : entries) {
            Map<String, String> f = entry.getFields();
            String entity = f.get("entity");
            String proj = f.get("projection");
            String rawId = f.get("id");
            String op = f.get("operation");
            if (entity == null || proj == null || rawId == null || op == null) {
                uncoalesced.add(entry);
                continue;
            }
            CoalesceKey key = new CoalesceKey(entity, proj, rawId);
            long reqVer = "SOURCE_UPSERT".equals(op) ? parseLong(f.get("requiredVersion"), 0L) : 0L;
            CoalescedEntry prev = coalesced.get(key);
            if (prev == null) {
                ArrayList<StreamEntryID> ids = new ArrayList<>(2);
                ids.add(entry.getID());
                coalesced.put(key, new CoalescedEntry(entry, reqVer, ids));
            } else {
                prev.allIds().add(entry.getID());
                StreamEntry winner = (reqVer > 0 && reqVer < prev.maxRequiredVersion()) ? prev.latest() : entry;
                long winnerVer = Math.max(prev.maxRequiredVersion(), reqVer);
                coalesced.put(key, new CoalescedEntry(winner, winnerVer, prev.allIds()));
            }
        }
        ArrayList<StreamEntryID> ackIds = new ArrayList<>(entries.size());
        for (StreamEntry entry : uncoalesced) {
            if (processEntry(entry)) {
                ackIds.add(entry.getID());
            }
        }
        // Group coalesced UPSERT/DELETE entries by (entity, projection) so refresh bursts
        // reconcile in 2 pipelined RTTs per chunk (1 readBatchWithPriorMeta + 1 commitBatch)
        // instead of 3 sequential RTTs per ID.
        record HandlerGroupKey(String entity, String projection) {}
        LinkedHashMap<HandlerGroupKey, ArrayList<CoalescedEntry>> grouped =
                LinkedHashMap.newLinkedHashMap(Math.min(coalesced.size(), 16));
        ArrayList<CoalescedEntry> sequentialItems = null;
        for (CoalescedEntry item : coalesced.values()) {
            Map<String, String> f = item.latest().getFields();
            String op = f.get("operation");
            if ("UPSERT".equalsIgnoreCase(op) || "DELETE".equalsIgnoreCase(op)) {
                HandlerGroupKey gk = new HandlerGroupKey(f.get("entity"), f.get("projection"));
                grouped.computeIfAbsent(gk, ignored -> new ArrayList<>()).add(item);
            } else {
                if (sequentialItems == null) sequentialItems = new ArrayList<>();
                sequentialItems.add(item);
            }
        }
        if (sequentialItems != null) {
            for (CoalescedEntry item : sequentialItems) {
                if (processEntry(item.latest())) {
                    ackIds.addAll(item.allIds());
                }
            }
        }
        for (var groupEntry : grouped.entrySet()) {
            ArrayList<CoalescedEntry> groupItems = groupEntry.getValue();
            if (groupItems.size() <= 1) {
                CoalescedEntry single = groupItems.get(0);
                if (processEntry(single.latest())) {
                    ackIds.addAll(single.allIds());
                }
                continue;
            }
            HandlerGroupKey gk = groupEntry.getKey();
            ProjectionHandler<?, ?> rawHandler;
            try {
                rawHandler = handler(gk.entity(), gk.projection());
            } catch (RuntimeException failure) {
                for (CoalescedEntry item : groupItems) {
                    if (handleProcessingFailure(item.latest(), failure)) {
                        ackIds.addAll(item.allIds());
                    }
                }
                continue;
            }
            if (rawHandler == null) {
                IllegalStateException missing = new IllegalStateException(
                        "Projection refresh handler not found for " + gk.entity() + "#" + gk.projection());
                for (CoalescedEntry item : groupItems) {
                    if (handleProcessingFailure(item.latest(), missing)) {
                        ackIds.addAll(item.allIds());
                    }
                }
                continue;
            }
            processGroupBatch(rawHandler, groupItems, ackIds);
        }
        if (!ackIds.isEmpty()) {
            StreamEntryID[] idArray = ackIds.toArray(StreamEntryID[]::new);
            redis.clients.jedis.AbstractPipeline pipe = null;
            try {
                pipe = jedis.pipeline();
            } catch (RuntimeException ignored) {
                pipe = null;
            }
            if (pipe != null) {
                try (var activePipe = pipe) {
                    activePipe.xack(config.streamKey(), config.consumerGroup(), idArray);
                    activePipe.xdel(config.streamKey(), idArray);
                    activePipe.sync();
                }
            } else {
                jedis.commands().xack(config.streamKey(), config.consumerGroup(), idArray);
                jedis.commands().xdel(config.streamKey(), idArray);
            }
        }
    }

    private record CoalescedEntry(StreamEntry latest, long maxRequiredVersion, List<StreamEntryID> allIds) {}

    @SuppressWarnings("unchecked")
    private <T, ID> void processGroupBatch(
            ProjectionHandler<?, ?> rawHandler,
            ArrayList<CoalescedEntry> groupItems,
            ArrayList<StreamEntryID> ackIds) {
        ProjectionHandler<T, ID> handler = (ProjectionHandler<T, ID>) rawHandler;
        try {
            com.reactor.cachedb.core.protection.TenantProtectionGate.requireLegacy(handler.baseMetadata());
        } catch (RuntimeException failure) {
            for (CoalescedEntry item : groupItems) {
                if (handleProcessingFailure(item.latest(), failure)) {
                    ackIds.addAll(item.allIds());
                }
            }
            return;
        }
        String projNamespace = handler.runtime().metadata().redisNamespace();
        final int chunkSize = 64;
        for (int start = 0; start < groupItems.size(); start += chunkSize) {
            int end = Math.min(groupItems.size(), start + chunkSize);
            List<CoalescedEntry> chunk = groupItems.subList(start, end);
            ArrayList<String> chunkIds = new ArrayList<>(chunk.size());
            for (int i = 0; i < chunk.size(); i++) {
                chunkIds.add(chunk.get(i).latest().getFields().get("id"));
            }
            List<RedisProjectionMutationFence.ReadWithMeta> reads;
            try {
                reads = RedisProjectionMutationFence.readBatchWithPriorMeta(
                        jedis, keyStrategy, handler.baseMetadata(), projNamespace, chunkIds);
            } catch (RuntimeException batchReadFailure) {
                for (CoalescedEntry item : chunk) {
                    if (processEntry(item.latest())) {
                        ackIds.addAll(item.allIds());
                    }
                }
                continue;
            }
            ArrayList<Integer> readyChunkPositions = new ArrayList<>(chunk.size());
            ArrayList<RedisProjectionRuntime.ReconcileItem<Object>> reconcileItems = new ArrayList<>(chunk.size());
            boolean tenanted = handler.baseMetadata().tenantFieldName() != null;
            for (int i = 0; i < chunk.size(); i++) {
                CoalescedEntry item = chunk.get(i);
                RedisProjectionMutationFence.ReadWithMeta read = reads.get(i);
                if (read.error() != null) {
                    if (handleProcessingFailure(item.latest(), read.error())) {
                        ackIds.addAll(item.allIds());
                    }
                    continue;
                }
                RedisProjectionMutationFence.Parent parent = read.parent();
                try (var scope = tenanted
                        ? com.reactor.cachedb.core.tenant.CacheTenantContext.withTenant(parent.owner())
                        : null) {
                    Object projection = null;
                    if (parent.tombstone() == null && parent.payload() != null) {
                        T entity = handler.codec().fromRedisValue(parent.payload());
                        com.reactor.cachedb.core.tenant.TenantAccess.verify(handler.baseMetadata(), entity);
                        projection = handler.binding().projection().projector().apply(entity);
                    }
                    readyChunkPositions.add(i);
                    reconcileItems.add(new RedisProjectionRuntime.ReconcileItem<>(
                            chunkIds.get(i), parent, read.priorMeta(), projection));
                } catch (RuntimeException decodeFailure) {
                    if (handleProcessingFailure(item.latest(), decodeFailure)) {
                        ackIds.addAll(item.allIds());
                    }
                }
            }
            if (reconcileItems.isEmpty()) continue;
            List<RedisProjectionMutationFence.CommitOutcome> outcomes;
            try {
                outcomes = ((RedisProjectionRuntime<Object, ID>) handler.runtime())
                        .reconcileBatch(handler.baseMetadata(), reconcileItems);
            } catch (RuntimeException commitFailure) {
                for (int pos : readyChunkPositions) {
                    CoalescedEntry item = chunk.get(pos);
                    if (handleProcessingFailure(item.latest(), commitFailure)) {
                        ackIds.addAll(item.allIds());
                    }
                }
                continue;
            }
            for (int k = 0; k < readyChunkPositions.size(); k++) {
                CoalescedEntry item = chunk.get(readyChunkPositions.get(k));
                RedisProjectionMutationFence.CommitOutcome outcome = outcomes.get(k);
                if (outcome.error() != null) {
                    if (handleProcessingFailure(item.latest(), outcome.error())) {
                        ackIds.addAll(item.allIds());
                    }
                } else if (outcome.applied()) {
                    markProcessed();
                    ackIds.addAll(item.allIds());
                }
            }
        }
    }

    private boolean processEntry(StreamEntry entry) {
        try {
            String entityName = entry.getFields().get("entity");
            String projectionName = entry.getFields().get("projection");
            String rawId = entry.getFields().get("id");
            String operation = entry.getFields().get("operation");
            if (entityName == null
                    || projectionName == null
                    || rawId == null
                    || operation == null) {
                return handleProcessingFailure(
                        entry,
                        new IllegalStateException(
                                "Projection refresh entry is missing required fields."));
            }
            ProjectionHandler<?, ?> rawHandler = handler(entityName, projectionName);
            if (rawHandler == null) {
                return handleProcessingFailure(
                        entry,
                        new IllegalStateException(
                                "Projection refresh handler not found for "
                                        + entityName
                                        + "#"
                                        + projectionName));
            }
            return processWithHandler(entry, rawHandler, rawId, operation);
        } catch (RuntimeException exception) {
            return handleProcessingFailure(entry, exception);
        }
    }

    @SuppressWarnings("unchecked")
    private <T, ID> boolean processWithHandler(
            StreamEntry entry, ProjectionHandler<?, ?> rawHandler, String rawId, String operation) {
        ProjectionHandler<T, ID> handler = (ProjectionHandler<T, ID>) rawHandler;
        com.reactor.cachedb.core.protection.TenantProtectionGate.requireLegacy(handler.baseMetadata());
        if (!"UPSERT".equalsIgnoreCase(operation) && !"DELETE".equalsIgnoreCase(operation) && !"SOURCE_UPSERT".equals(operation))
            throw new IllegalArgumentException("Unsupported projection refresh operation");
        if ("SOURCE_UPSERT".equals(operation)
                && Long.parseLong(entry.getFields().getOrDefault("requiredVersion","0"))<=0)
            throw new IllegalArgumentException("Source refresh requires a durable version");
        var parent=RedisProjectionMutationFence.read(jedis,keyStrategy,handler.baseMetadata(),rawId);
        try (var scope=handler.baseMetadata().tenantFieldName()==null?null:
                com.reactor.cachedb.core.tenant.CacheTenantContext.withTenant(parent.owner())) {
            Object projection=null;
            if ("SOURCE_UPSERT".equals(operation) && parent.tombstone()==null) {
                long required=Long.parseLong(entry.getFields().getOrDefault("requiredVersion","0"));
                if (required<=0) throw new IllegalArgumentException("Source refresh requires a durable version");
                var durable=RedisAsyncBoundedValues.read(jedis,java.util.List.of(
                        keyStrategy.durabilityKey(handler.baseMetadata().redisNamespace(),rawId)),19);
                if (parseLong(durable.get(0),0)<Math.max(parent.version(),required)) return false;
                var entityBinding=entityRegistry.find(handler.baseMetadata().entityName()).orElseThrow();
                var source=(com.reactor.cachedb.core.page.EntityByIdLoader<T,ID>)entityBinding.byIdLoader();
                var loaded=source.load(handler.parseId(rawId));
                if (loaded.isPresent()) {
                    com.reactor.cachedb.core.tenant.TenantAccess.verify(handler.baseMetadata(),loaded.get());
                    projection=handler.binding().projection().projector().apply(loaded.get());
                }
            } else if (parent.tombstone()==null && parent.payload()!=null) {
                T entity=handler.codec().fromRedisValue(parent.payload());
                com.reactor.cachedb.core.tenant.TenantAccess.verify(handler.baseMetadata(),entity);
                projection=handler.binding().projection().projector().apply(entity);
            }
            // A legacy DELETE job reconciles current state too: it must not erase a later recreation.
            if (!((RedisProjectionRuntime<Object,ID>)handler.runtime()).reconcile(rawId,handler.baseMetadata(),parent,projection))
                return false; // Keep the original event pending; never relabel a stale result with a newer version.
            markProcessed();return true;
        }
    }

    @SuppressWarnings("unchecked")
    private <ID> void upsertProjection(ProjectionHandler<?, ID> handler, Object projection) {
        ((RedisProjectionRuntime<Object, ID>) handler.runtime()).upsert(projection);
    }

    private ProjectionHandler<?, ?> handler(String entityName, String projectionName) {
        var binding=entityRegistry.find(entityName);
        if(binding.isPresent())com.reactor.cachedb.core.protection.TenantProtectionGate.requireLegacy(binding.get().metadata());
        return handlers.computeIfAbsent(
                entityName + "#" + projectionName,
                ignored -> createHandler(entityName, projectionName));
    }

    @SuppressWarnings("unchecked")
    private <T, ID, P> ProjectionHandler<T, ID> createHandler(
            String entityName, String projectionName) {
        Optional<EntityBinding<?, ?>> entityBindingOptional = entityRegistry.find(entityName);
        Optional<EntityProjectionBinding<?, ?, ?>> projectionBindingOptional =
                entityRegistry.findProjection(entityName, projectionName);
        if (entityBindingOptional.isEmpty() || projectionBindingOptional.isEmpty()) {
            return null;
        }
        EntityBinding<T, ID> entityBinding = (EntityBinding<T, ID>) entityBindingOptional.get();
        EntityProjectionBinding<T, P, ID> projectionBinding =
                (EntityProjectionBinding<T, P, ID>) projectionBindingOptional.get();
        ProjectionEntityMetadata<P, ID> projectionMetadata =
                new ProjectionEntityMetadata<>(
                        entityBinding.metadata(), projectionBinding.projection());
        ProjectionEntityCodec<P, ID> projectionCodec =
                new ProjectionEntityCodec<>(projectionBinding.projection());
        RedisQueryIndexManager<P, ID> queryIndexManager =
                new RedisQueryIndexManager<>(
                        jedis,
                        projectionMetadata,
                        projectionCodec,
                        keyStrategy,
                        entityRegistry,
                        queryIndexConfig,
                        relationConfig,
                        queryEvaluator,
                        producerGuard);
        RedisProjectionRuntime<P, ID> runtime =
                new RedisProjectionRuntime<>(
                        jedis,
                        projectionMetadata,
                        projectionCodec,
                        keyStrategy,
                        entityBinding.cachePolicy(),
                        queryIndexManager,
                        projectionBinding);
        return new ProjectionHandler<>(
                entityBinding.metadata(), entityBinding.codec(), projectionBinding, runtime);
    }

    private boolean handleProcessingFailure(StreamEntry entry, RuntimeException exception) {
        var binding=entityRegistry.find(entry.getFields().get("entity"));
        if(binding.isPresent() && binding.get().metadata().tenantPurgeEnabled())return false;
        captureError(exception);
        int attempt = parsePositiveInt(entry.getFields().get("attempt"), 1);
        if (!config.deadLetterEnabled()) {
            return false;
        }
        if (queue == null) {
            return false;
        }
        if (attempt >= Math.max(1, config.maxAttempts())) {
            return moveToDeadLetter(entry, attempt, exception);
        }
        return requeue(entry, attempt + 1);
    }

    private boolean requeue(StreamEntry entry, int nextAttempt) {
        String operation = entry.getFields().get("operation");
        String entityName = entry.getFields().get("entity");
        String projectionName = entry.getFields().get("projection");
        String rawId = entry.getFields().get("id");
        if (operation == null || entityName == null || projectionName == null || rawId == null) {
            return false;
        }
        String originalEntryId = defaultString(entry.getFields().get("originalEntryId"));
        if ("SOURCE_UPSERT".equals(operation)) {
            queue.enqueueSourceRetry(entry.getFields(), nextAttempt,
                    originalEntryId.isBlank() ? entry.getID().toString() : originalEntryId);
        } else queue.enqueueRetry(
                operation,
                entityName,
                projectionName,
                rawId,
                nextAttempt,
                originalEntryId.isBlank() ? entry.getID().toString() : originalEntryId);
        retriedCount.incrementAndGet();
        return true;
    }

    private boolean moveToDeadLetter(StreamEntry entry, int attempt, RuntimeException exception) {
        WorkerErrorDetails error = WorkerErrorCapture.capture(exception);
        LinkedHashMap<String, String> fields = new LinkedHashMap<>();
        fields.put("operation", defaultString(entry.getFields().get("operation")));
        fields.put("entity", defaultString(entry.getFields().get("entity")));
        fields.put("projection", defaultString(entry.getFields().get("projection")));
        fields.put("id", defaultString(entry.getFields().get("id")));
        fields.put("attempt", String.valueOf(Math.max(1, attempt)));
        fields.put("failedAtEpochMillis", String.valueOf(System.currentTimeMillis()));
        fields.put(
                "originalEntryId",
                defaultString(entry.getFields().get("originalEntryId")).isBlank()
                        ? entry.getID().toString()
                        : defaultString(entry.getFields().get("originalEntryId")));
        fields.put("errorType", defaultString(error.errorType()));
        fields.put("errorMessage", defaultString(error.errorMessage()));
        fields.put("errorRootType", defaultString(error.rootErrorType()));
        fields.put("errorRootMessage", defaultString(error.rootErrorMessage()));
        fields.put("errorOrigin", defaultString(error.origin()));
        XAddParams dlqParams = XAddParams.xAddParams();
        if (config.deadLetterMaxLength() > 0) {
            dlqParams.maxLen(config.deadLetterMaxLength()).approximateTrimming();
        }
        String deadLetterEntryId =
                jedis.commands()
                        .xadd(config.deadLetterStreamKey(), dlqParams, fields)
                        .toString();
        failedCount.incrementAndGet();
        lastPoisonEntryId.set(deadLetterEntryId);
        return true;
    }

    private ProjectionRefreshFailureEntry toFailureEntry(StreamEntry entry) {
        Map<String, String> fields = entry.getFields();
        return new ProjectionRefreshFailureEntry(
                entry.getID().toString(),
                defaultString(fields.get("originalEntryId")),
                defaultString(fields.get("entity")),
                defaultString(fields.get("projection")),
                defaultString(fields.get("id")),
                defaultString(fields.get("operation")),
                parsePositiveInt(fields.get("attempt"), 1),
                parseLong(fields.get("failedAtEpochMillis"), 0L),
                defaultString(fields.get("errorType")),
                defaultString(fields.get("errorMessage")),
                defaultString(fields.get("errorRootType")),
                defaultString(fields.get("errorRootMessage")),
                defaultString(fields.get("errorOrigin")));
    }

    private void markProcessed() {
        processedCount.incrementAndGet();
        lastProcessedAtEpochMillis.set(System.currentTimeMillis());
    }

    private void captureError(RuntimeException exception) {
        WorkerErrorDetails error = WorkerErrorCapture.capture(exception);
        lastErrorAtEpochMillis.set(System.currentTimeMillis());
        lastErrorType.set(defaultString(error.errorType()));
        lastErrorMessage.set(defaultString(error.errorMessage()));
        lastErrorRootType.set(defaultString(error.rootErrorType()));
        lastErrorRootMessage.set(defaultString(error.rootErrorMessage()));
        lastErrorOrigin.set(defaultString(error.origin()));
    }

    private long streamLength(String streamKey) {
        if (streamKey == null || streamKey.isBlank()) {
            return 0L;
        }
        try {
            return jedis.commands().xlen(streamKey);
        } catch (RuntimeException exception) {
            return 0L;
        }
    }

    private long pendingCount() {
        if (!config.recoverPendingEntries()) {
            return 0L;
        }
        try {
            return jedis.commands().xpending(config.streamKey(), config.consumerGroup()).getTotal();
        } catch (RuntimeException exception) {
            return 0L;
        }
    }

    private long lagEstimateMillis(
            long streamLength, long deadLetterStreamLength, long pendingCount) {
        if (streamLength <= 0L && deadLetterStreamLength <= 0L && pendingCount <= 0L) {
            return 0L;
        }
        long lastProcessedAt = lastProcessedAtEpochMillis.get();
        if (lastProcessedAt <= 0L) {
            return 0L;
        }
        return Math.max(0L, System.currentTimeMillis() - lastProcessedAt);
    }

    private int parsePositiveInt(String value, int fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Math.max(1, Integer.parseInt(value.trim()));
        } catch (NumberFormatException exception) {
            return fallback;
        }
    }

    private long parseLong(String value, long fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException exception) {
            return fallback;
        }
    }

    private String defaultString(String value) {
        return value == null ? "" : value;
    }

    private boolean hasEntries(List<Entry<String, List<StreamEntry>>> responses) {
        if (responses == null || responses.isEmpty()) {
            return false;
        }
        for (Entry<String, List<StreamEntry>> response : responses) {
            if (response.getValue() != null && !response.getValue().isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private void sleepQuietly(long millis) {
        try {
            Thread.sleep(Math.max(1L, millis));
        } catch (InterruptedException interruptedException) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        running.set(false);
        executorService.shutdownNow();
        try {
            executorService.awaitTermination(config.shutdownAwaitMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException interruptedException) {
            Thread.currentThread().interrupt();
        }
    }

    private record ProjectionHandler<T, ID>(
            EntityMetadata<T, ID> baseMetadata,
            EntityCodec<T> codec,
            EntityProjectionBinding<T, ?, ID> binding,
            RedisProjectionRuntime<?, ID> runtime) {
        @SuppressWarnings("unchecked")
        ID parseId(String rawId) {
            Object parsed = rawId;
            if (rawId.matches("-?\\d+")) {
                try {
                    parsed = Long.valueOf(rawId);
                } catch (NumberFormatException ignored) {
                    parsed = rawId;
                }
            }
            return (ID) parsed;
        }
    }
}
