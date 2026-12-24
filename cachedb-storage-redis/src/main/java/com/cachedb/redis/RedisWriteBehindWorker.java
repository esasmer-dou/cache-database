package com.reactor.cachedb.redis;

import com.reactor.cachedb.core.config.WriteBehindConfig;
import com.reactor.cachedb.core.config.WriteRetryPolicy;
import com.reactor.cachedb.core.queue.FailureClassifyingFlusher;
import com.reactor.cachedb.core.queue.QueuedWriteOperation;
import com.reactor.cachedb.core.queue.WorkerErrorCapture;
import com.reactor.cachedb.core.queue.WorkerErrorDetails;
import com.reactor.cachedb.core.queue.WriteBehindFlusher;
import com.reactor.cachedb.core.queue.WriteBehindWorkerSnapshot;
import com.reactor.cachedb.core.queue.WriteFailureDetails;

import redis.clients.jedis.AbstractPipeline;
import redis.clients.jedis.JedisPooled;
import redis.clients.jedis.Response;
import redis.clients.jedis.StreamEntryID;
import redis.clients.jedis.exceptions.JedisDataException;
import redis.clients.jedis.params.XAutoClaimParams;
import redis.clients.jedis.params.XReadGroupParams;
import redis.clients.jedis.resps.StreamEntry;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

public final class RedisWriteBehindWorker implements AutoCloseable {

    private final RedisClientOperations jedis;
    private final WriteBehindFlusher flusher;
    private final WriteBehindConfig config;
    private final RedisWriteOperationMapper mapper;
    private final RedisKeyStrategy keyStrategy;
    private final RedisFunctionExecutor functionExecutor;
    private final RedisDurabilityTracker durabilityTracker;
    private com.reactor.cachedb.core.trace.TraceContextPropagator trace = com.reactor.cachedb.core.trace.TraceContexts.threadLocal();
    private java.util.function.Consumer<QueuedWriteOperation> durableListener = operation -> {};

    public RedisWriteBehindWorker withDurableListener(java.util.function.Consumer<QueuedWriteOperation> listener) {
        durableListener = java.util.Objects.requireNonNull(listener);
        return this;
    }

    public RedisWriteBehindWorker withTraceContextPropagator(com.reactor.cachedb.core.trace.TraceContextPropagator value) {
        trace = java.util.Objects.requireNonNull(value);
        return this;
    }
    private final ExecutorService executorService;
    private final ExecutorService flushExecutorService;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicLong flushedCount = new AtomicLong();
    private final AtomicLong batchFlushCount = new AtomicLong();
    private final AtomicLong batchFlushedOperationCount = new AtomicLong();
    private final AtomicLong lastObservedBacklog = new AtomicLong();
    private final AtomicInteger lastAdaptiveBatchSize = new AtomicInteger();
    private final AtomicLong coalescedCount = new AtomicLong();
    private final AtomicInteger lastInFlightFlushGroups = new AtomicInteger();
    private final AtomicLong staleSkippedCount = new AtomicLong();
    private final AtomicLong retriedCount = new AtomicLong();
    private final AtomicLong deadLetterCount = new AtomicLong();
    private final AtomicLong claimedCount = new AtomicLong();
    private final AtomicLong pendingRecoveryCount = new AtomicLong();
    private final AtomicLong lastClaimAttemptAtEpochMillis = new AtomicLong();
    private final AtomicLong lastProgressAtEpochMillis = new AtomicLong();
    private final AtomicLong lastBacklogSampleAtEpochMillis = new AtomicLong();
    private final AtomicLong cachedBacklogLength = new AtomicLong();
    private final AtomicBoolean backlogRefreshInFlight = new AtomicBoolean();
    private final AtomicLong lastErrorAtEpochMillis = new AtomicLong();
    private final AtomicReference<String> lastErrorType = new AtomicReference<>();
    private final AtomicReference<String> lastErrorMessage = new AtomicReference<>();
    private final AtomicReference<String> lastErrorRootType = new AtomicReference<>();
    private final AtomicReference<String> lastErrorRootMessage = new AtomicReference<>();
    private final AtomicReference<String> lastErrorOrigin = new AtomicReference<>();
    private final AtomicReference<String> lastErrorStackTrace = new AtomicReference<>();
    private final ConcurrentLinkedQueue<PendingEntry> deferredAcknowledgements =
            new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<PendingEntry> deferredDependencies =
            new ConcurrentLinkedQueue<>();
    private final Set<PendingEntryIdentity> deferredDependencyKeys = ConcurrentHashMap.newKeySet();
    private final AtomicLong nextDependencyRetryAtEpochMillis = new AtomicLong();
    private final int deferredDependencyCapacity;
    private final AtomicInteger streamRoundRobin = new AtomicInteger();
    private final List<String> cachedActiveStreamKeys;
    private final List<Map<String, StreamEntryID>> clusteredSlotStreamGroups;
    private final Map<String, StreamEntryID> standaloneStreamMap;
    private final XReadGroupParams blockingReadParams;
    private final XReadGroupParams blockingReadParamsHigh;
    private final XReadGroupParams blockingReadParamsCritical;
    private final XReadGroupParams nonBlockingReadParams;
    private final XReadGroupParams nonBlockingReadParamsHigh;
    private final XReadGroupParams nonBlockingReadParamsCritical;
    private final XReadGroupParams clusterNonBlockingReadParams;
    private final XReadGroupParams clusterNonBlockingReadParamsHigh;
    private final XReadGroupParams clusterNonBlockingReadParamsCritical;
    private final int maxCompactionChunkCeiling;
    private final XAutoClaimParams claimParams;
    private static final StreamEntryID ZERO_STREAM_ID = new StreamEntryID("0-0");

    private List<String> activeStreamKeys() {
        return cachedActiveStreamKeys;
    }

    private static List<Map<String, StreamEntryID>> buildClusterSlotStreamGroups(List<String> keys) {
        LinkedHashMap<Integer, LinkedHashMap<String, StreamEntryID>> bySlot = new LinkedHashMap<>();
        for (int i = 0; i < keys.size(); i++) {
            String key = keys.get(i);
            int slot = redis.clients.jedis.util.JedisClusterCRC16.getSlot(key);
            bySlot.computeIfAbsent(slot, ignored -> new LinkedHashMap<>())
                    .put(key, StreamEntryID.UNRECEIVED_ENTRY);
        }
        ArrayList<Map<String, StreamEntryID>> groups = new ArrayList<>(bySlot.size());
        for (LinkedHashMap<String, StreamEntryID> group : bySlot.values()) {
            groups.add(java.util.Collections.unmodifiableMap(group));
        }
        return List.copyOf(groups);
    }

    public RedisWriteBehindWorker(
            JedisPooled jedis,
            WriteBehindFlusher flusher,
            WriteBehindConfig config,
            RedisWriteOperationMapper mapper,
            RedisKeyStrategy keyStrategy,
            RedisFunctionExecutor functionExecutor) {
        this(
                JedisPooledOperations.of(jedis),
                flusher,
                config,
                mapper,
                keyStrategy,
                functionExecutor);
    }

    public RedisWriteBehindWorker(
            RedisClientOperations jedis,
            WriteBehindFlusher flusher,
            WriteBehindConfig config,
            RedisWriteOperationMapper mapper,
            RedisKeyStrategy keyStrategy,
            RedisFunctionExecutor functionExecutor) {
        this.jedis = jedis;
        this.flusher = flusher;
        this.config = config;
        this.mapper = mapper;
        this.keyStrategy = keyStrategy;
        this.functionExecutor = functionExecutor;
        this.durabilityTracker = new RedisDurabilityTracker(jedis, keyStrategy);
        this.cachedActiveStreamKeys = List.copyOf(
                keyStrategy instanceof ClusterHashTagKeyStrategy clusterKeys
                        ? clusterKeys.activeStreamKeys(config) : config.activeStreamKeys());
        this.clusteredSlotStreamGroups = buildClusterSlotStreamGroups(this.cachedActiveStreamKeys);
        LinkedHashMap<String, StreamEntryID> standaloneMap = LinkedHashMap.newLinkedHashMap(this.cachedActiveStreamKeys.size());
        for (String streamKey : this.cachedActiveStreamKeys) {
            standaloneMap.put(streamKey, StreamEntryID.UNRECEIVED_ENTRY);
        }
        this.standaloneStreamMap = java.util.Collections.unmodifiableMap(standaloneMap);
        int normalCount = Math.max(1, config.batchSize());
        int highCount = Math.max(normalCount, config.adaptiveHighFlushBatchSize());
        int criticalCount = Math.max(highCount, config.adaptiveCriticalFlushBatchSize());
        int blockTimeout = (int) config.blockTimeoutMillis();
        this.blockingReadParams = new XReadGroupParams().count(normalCount).block(blockTimeout);
        this.blockingReadParamsHigh = new XReadGroupParams().count(highCount).block(blockTimeout);
        this.blockingReadParamsCritical = new XReadGroupParams().count(criticalCount).block(blockTimeout);
        this.nonBlockingReadParams = new XReadGroupParams().count(normalCount);
        this.nonBlockingReadParamsHigh = new XReadGroupParams().count(highCount);
        this.nonBlockingReadParamsCritical = new XReadGroupParams().count(criticalCount);
        int clusterProbes = Math.max(1, Math.min(32, this.clusteredSlotStreamGroups.size()));
        this.clusterNonBlockingReadParams = new XReadGroupParams()
                .count(Math.max(16, (normalCount + clusterProbes - 1) / clusterProbes));
        this.clusterNonBlockingReadParamsHigh = new XReadGroupParams()
                .count(Math.max(16, (highCount + clusterProbes - 1) / clusterProbes));
        this.clusterNonBlockingReadParamsCritical = new XReadGroupParams()
                .count(Math.max(16, (criticalCount + clusterProbes - 1) / clusterProbes));
        this.maxCompactionChunkCeiling = Math.min(512, criticalCount);
        this.claimParams = new XAutoClaimParams().count(config.claimBatchSize());
        long requestedDependencyCapacity =
                (long) config.batchSize() * Math.max(1, config.workerThreads()) * 4L;
        this.deferredDependencyCapacity =
                (int) Math.max(128L, Math.min(100_000L, requestedDependencyCapacity));
        this.executorService =
                Executors.newFixedThreadPool(config.workerThreads(), threadFactory(config));
        this.flushExecutorService =
                Executors.newFixedThreadPool(
                        Math.max(1, config.flushGroupParallelism()), flushThreadFactory(config));
    }

    public RedisWriteBehindWorker(
            JedisPooled jedis,
            WriteBehindFlusher flusher,
            WriteBehindConfig config,
            RedisWriteOperationMapper mapper,
            RedisKeyStrategy keyStrategy) {
        this(JedisPooledOperations.of(jedis), flusher, config, mapper, keyStrategy);
    }

    public RedisWriteBehindWorker(
            RedisClientOperations jedis,
            WriteBehindFlusher flusher,
            WriteBehindConfig config,
            RedisWriteOperationMapper mapper,
            RedisKeyStrategy keyStrategy) {
        this(jedis, flusher, config, mapper, keyStrategy, null);
    }

    public void start() {
        if (!config.enabled() || !running.compareAndSet(false, true)) {
            return;
        }
        ensureConsumerGroup();
        for (int i = 0; i < config.workerThreads(); i++) {
            String consumerName = config.activeConsumerNamePrefix() + "-" + i;
            executorService.submit(() -> runLoop(consumerName));
        }
    }

    private void ensureConsumerGroup() {
        if (!config.autoCreateConsumerGroup()) {
            return;
        }

        for (String streamKey : activeStreamKeys()) {
            try {
                jedis.commands()
                        .xgroupCreate(
                                streamKey,
                                config.activeConsumerGroup(),
                                new StreamEntryID("0-0"),
                                true);
            } catch (JedisDataException exception) {
                if (!exception.getMessage().contains("BUSYGROUP")) {
                    throw exception;
                }
            }
        }
    }

    private XReadGroupParams selectBlockingReadParams() {
        long backlog = cachedBacklogLength.get();
        if (backlog >= config.adaptiveBacklogCriticalWatermark()) {
            return blockingReadParamsCritical;
        }
        if (backlog >= config.adaptiveBacklogHighWatermark()) {
            return blockingReadParamsHigh;
        }
        return blockingReadParams;
    }

    private XReadGroupParams selectClusterNonBlockingReadParams() {
        long backlog = cachedBacklogLength.get();
        if (backlog >= config.adaptiveBacklogCriticalWatermark()) {
            return clusterNonBlockingReadParamsCritical;
        }
        if (backlog >= config.adaptiveBacklogHighWatermark()) {
            return clusterNonBlockingReadParamsHigh;
        }
        return clusterNonBlockingReadParams;
    }

    private XReadGroupParams selectNonBlockingReadParams() {
        long backlog = cachedBacklogLength.get();
        if (backlog >= config.adaptiveBacklogCriticalWatermark()) {
            return nonBlockingReadParamsCritical;
        }
        if (backlog >= config.adaptiveBacklogHighWatermark()) {
            return nonBlockingReadParamsHigh;
        }
        return nonBlockingReadParams;
    }

    private void runLoop(String consumerName) {
        long clusterIdleBackoffMillis = 1L;
        while (running.get() && !Thread.currentThread().isInterrupted()) {
            try {
                XReadGroupParams params = selectBlockingReadParams();
                drainDeferredAcknowledgements();
                long now = System.currentTimeMillis();
                if (drainDeferredDependencies(now)) {
                    markProgress(now);
                }
                List<Entry<String, List<StreamEntry>>> responses = List.of();
                boolean claimedRecoveryEntries = false;
                if (!hasEntries(responses)) {
                    responses = readNewEntries(consumerName, params);
                }
                if (hasEntries(responses)) {
                    markProgress(now);
                    clusterIdleBackoffMillis = 1L;
                }
                if (!hasEntries(responses)
                        && config.recoverPendingEntries()
                        && shouldAttemptClaim(now)) {
                    try {
                        responses = claimAbandonedEntries(consumerName);
                        claimedRecoveryEntries = hasEntries(responses);
                    } catch (RuntimeException exception) {
                        if (isTransientRedisTimeout(exception)) {
                            sleepQuietly(
                                    Math.max(
                                            config.retryBackoffMillis(), config.claimIdleMillis()));
                            continue;
                        }
                        throw exception;
                    }
                }

                if (!hasEntries(responses)) {
                    long maxIdle = Math.max(1L, config.idleSleepMillis());
                    if (jedis.clustered() && clusteredSlotStreamGroups.size() > 1) {
                        long sleepMs = Math.min(clusterIdleBackoffMillis, maxIdle);
                        clusterIdleBackoffMillis = Math.min(maxIdle, clusterIdleBackoffMillis << 1);
                        sleepQuietly(sleepMs);
                    } else {
                        sleepQuietly(maxIdle);
                    }
                    continue;
                }

                if (claimedRecoveryEntries) {
                    markProgress(now);
                    clusterIdleBackoffMillis = 1L;
                }

                long currentBacklog = backlogLength(now);
                lastObservedBacklog.set(currentBacklog);
                processResponses(responses, currentBacklog);
            } catch (RuntimeException exception) {
                captureError(exception);
                sleepQuietly(config.retryBackoffMillis());
            }
        }
    }

    void processResponses(List<Entry<String, List<StreamEntry>>> responses, long currentBacklog) {
        if (responses == null || responses.isEmpty()) {
            return;
        }
        Entry<String, List<StreamEntry>> singleNonEmpty = null;
        int nonEmptyCount = 0;
        for (Entry<String, List<StreamEntry>> response : responses) {
            if (response.getValue() != null && !response.getValue().isEmpty()) {
                singleNonEmpty = response;
                nonEmptyCount++;
            }
        }
        if (nonEmptyCount == 0) {
            return;
        }
        if (nonEmptyCount == 1) {
            processEntries(singleNonEmpty.getKey(), singleNonEmpty.getValue(), currentBacklog);
            return;
        }
        List<PendingEntry> candidates =
                config.compactionActive()
                        ? resolveCompactionEntriesMultiStream(responses)
                        : rawEntriesMultiStream(responses);
        processCandidates(candidates, currentBacklog);
    }

    private void processEntries(
            String sourceStreamKey, List<StreamEntry> entries, long currentBacklog) {
        if (entries == null || entries.isEmpty()) {
            return;
        }

        List<PendingEntry> candidates =
                config.compactionActive()
                        ? resolveCompactionEntries(sourceStreamKey, entries)
                        : rawEntries(sourceStreamKey, entries);
        processCandidates(candidates, currentBacklog);
    }

    private void processCandidates(List<PendingEntry> candidates, long currentBacklog) {
        if (candidates == null || candidates.isEmpty()) {
            return;
        }

        List<PendingEntry> ordinary = new ArrayList<>(candidates.size());
        for (var candidate : candidates) {
            if (candidate.operation().atomicBatch()) processOperationWithRetry(candidate);
            else ordinary.add(candidate);
        }
        candidates = ordinary;

        if (config.batchFlushEnabled() && candidates.size() > 1 && config.coalescingEnabled()) {
            candidates = coalesceEntries(candidates);
        }

        if (config.batchStaleCheckEnabled()) {
            candidates = filterFreshEntries(candidates);
        }

        DependencyPartition dependencyPartition = partitionDependencyReady(candidates);
        deferDependencies(dependencyPartition.blocked());
        flushReadyEntries(dependencyPartition.ready(), currentBacklog);
    }

    private void flushReadyEntries(List<PendingEntry> candidates, long currentBacklog) {
        if (candidates == null || candidates.isEmpty()) {
            return;
        }

        if (!config.batchFlushEnabled() || candidates.size() == 1) {
            for (PendingEntry pendingEntry : candidates) {
                processOperationWithRetry(pendingEntry);
            }
            return;
        }

        LinkedHashMap<FlushGroupKey, List<PendingEntry>> groups = groupEntries(candidates);
        int maxInFlightGroups =
                Math.max(1, Math.min(config.flushGroupParallelism(), config.flushPipelineDepth()));
        if (groups.size() <= 1 || maxInFlightGroups <= 1) {
            for (List<PendingEntry> group : groups.values()) {
                flushGroup(group, currentBacklog);
            }
            lastInFlightFlushGroups.set(1);
            return;
        }

        // Sliding-window concurrency: keep up to maxInFlightGroups active without waiting for wave barriers.
        java.util.concurrent.Semaphore window = new java.util.concurrent.Semaphore(maxInFlightGroups);
        AtomicInteger inFlight = new AtomicInteger();
        ArrayList<Future<?>> futures = new ArrayList<>(groups.size());
        for (List<PendingEntry> group : groups.values()) {
            try {
                window.acquire();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            }
            int activeNow = inFlight.incrementAndGet();
            lastInFlightFlushGroups.accumulateAndGet(activeNow, Math::max);
            try {
                futures.add(flushExecutorService.submit(() -> {
                    try {
                        flushGroup(group, currentBacklog);
                    } finally {
                        inFlight.decrementAndGet();
                        window.release();
                    }
                }));
            } catch (RuntimeException submitFailure) {
                inFlight.decrementAndGet();
                window.release();
                throw submitFailure;
            }
        }
        waitForFutures(futures);
    }

    private PendingEntry stampedEntry(StreamEntry entry,Map<String,String> body,List<StreamEntryID> ackIds,boolean compacted,String source) {
        var envelope=mapper.fromStampedBody(body);
        return new PendingEntry(entry,envelope.operation(),ackIds,compacted,source,envelope);
    }
    private List<PendingEntry> rawEntries(String sourceStreamKey, List<StreamEntry> entries) {
        List<PendingEntry> candidates = new ArrayList<>(entries.size());
        for (StreamEntry entry : entries) {
            candidates.add(
                    stampedEntry(entry,entry.getFields(),List.of(entry.getID()),false,sourceStreamKey));
        }
        return candidates;
    }

    private List<PendingEntry> rawEntriesMultiStream(List<Entry<String, List<StreamEntry>>> responses) {
        int total = 0;
        for (Entry<String, List<StreamEntry>> response : responses) {
            if (response.getValue() != null) total += response.getValue().size();
        }
        List<PendingEntry> candidates = new ArrayList<>(total);
        for (Entry<String, List<StreamEntry>> response : responses) {
            List<StreamEntry> entries = response.getValue();
            if (entries == null || entries.isEmpty()) continue;
            String sourceStreamKey = response.getKey();
            for (StreamEntry entry : entries) {
                candidates.add(
                        stampedEntry(entry, entry.getFields(), List.of(entry.getID()), false, sourceStreamKey));
            }
        }
        return candidates;
    }

    private List<PendingEntry> resolveCompactionEntriesMultiStream(
            List<Entry<String, List<StreamEntry>>> responses) {
        LinkedHashMap<CompactionStreamGenerationKey, CompactionTokenGroup> tokenGroups = new LinkedHashMap<>();
        ArrayList<PendingEntry> atomic = new ArrayList<>();
        for (Entry<String, List<StreamEntry>> response : responses) {
            List<StreamEntry> entries = response.getValue();
            if (entries == null || entries.isEmpty()) continue;
            String sourceStreamKey = response.getKey();
            for (StreamEntry entry : entries) {
                if (entry.getFields().containsKey("batchCount")
                        || "PATCH".equals(entry.getFields().get("type"))) {
                    atomic.add(
                            stampedEntry(entry, entry.getFields(), List.of(entry.getID()), false, sourceStreamKey));
                    continue;
                }
                mapper.validateGenerationNotice(entry.getFields());
                String namespace = entry.getFields().get("namespace");
                String id = entry.getFields().get("id");
                if (namespace == null || id == null) {
                    ackToken(sourceStreamKey, entry.getID());
                    continue;
                }
                tokenGroups.compute(
                        CompactionStreamGenerationKey.of(sourceStreamKey, namespace, id, entry.getFields()),
                        (ignored, currentGroup) ->
                                currentGroup == null
                                        ? CompactionTokenGroup.initial(sourceStreamKey, entry, namespace, id)
                                        : currentGroup.merge(entry));
            }
        }
        if (tokenGroups.isEmpty()) {
            return atomic;
        }
        ArrayList<CompactionTokenGroup> orderedGroups = new ArrayList<>(tokenGroups.values());
        ArrayList<PendingEntry> candidates = new ArrayList<>(orderedGroups.size());
        int chunkSize = compactionPayloadFetchChunkSize(orderedGroups.size());
        for (int start = 0; start < orderedGroups.size(); start += chunkSize) {
            int end = Math.min(orderedGroups.size(), start + chunkSize);
            candidates.addAll(resolveCompactionChunk(orderedGroups.subList(start, end)));
        }
        atomic.addAll(candidates);
        return atomic;
    }

    private List<PendingEntry> resolveCompactionEntries(
            String sourceStreamKey, List<StreamEntry> entries) {
        LinkedHashMap<CompactionGenerationKey, CompactionTokenGroup> tokenGroups = new LinkedHashMap<>();
        ArrayList<PendingEntry> atomic = new ArrayList<>();
        for (StreamEntry entry : entries) {
            if (entry.getFields().containsKey("batchCount")
                    || "PATCH".equals(entry.getFields().get("type"))) {
                atomic.add(
                        stampedEntry(entry,entry.getFields(),List.of(entry.getID()),false,sourceStreamKey));
                continue;
            }
            mapper.validateGenerationNotice(entry.getFields());
            String namespace = entry.getFields().get("namespace");
            String id = entry.getFields().get("id");
            if (namespace == null || id == null) {
                ackToken(sourceStreamKey, entry.getID());
                continue;
            }
            tokenGroups.compute(
                    CompactionGenerationKey.of(namespace,id,entry.getFields()),
                    (ignored, currentGroup) ->
                            currentGroup == null
                                    ? CompactionTokenGroup.initial(sourceStreamKey, entry, namespace, id)
                                    : currentGroup.merge(entry));
        }
        if (tokenGroups.isEmpty()) {
            return atomic;
        }

        ArrayList<CompactionTokenGroup> orderedGroups = new ArrayList<>(tokenGroups.values());
        ArrayList<PendingEntry> candidates = new ArrayList<>(orderedGroups.size());
        int chunkSize = compactionPayloadFetchChunkSize(orderedGroups.size());
        for (int start = 0; start < orderedGroups.size(); start += chunkSize) {
            int end = Math.min(orderedGroups.size(), start + chunkSize);
            candidates.addAll(resolveCompactionChunk(orderedGroups.subList(start, end)));
        }
        atomic.addAll(candidates);
        return atomic;
    }

    private static final String[] COMPACT_HMGET_UNPROTECTED_FIELDS = {
        RedisCompactStreamCodec.FIELD_NAME,
        "namespace",
        "id",
        "entity",
        "version",
        "type"
    };

    private static final String[] COMPACT_HMGET_BASE_FIELDS = {
        RedisCompactStreamCodec.FIELD_NAME,
        "namespace",
        "id",
        "entity",
        "version",
        "type",
        "tenantGeneration",
        "tenantToken",
        "generationScope"
    };

    private List<PendingEntry> resolveCompactionChunk(List<CompactionTokenGroup> tokenGroups) {
        AbstractPipeline pipeline = null;
        try {
            pipeline = jedis.pipeline();
        } catch (UnsupportedOperationException ignored) {
            pipeline = null;
        }
        if (pipeline == null) {
            return resolveCompactionChunkSequential(tokenGroups);
        }
        int groupCount = tokenGroups.size();
        boolean compactCandidate = mapper.compactBinaryStream();
        String[][] hmgetFields = compactCandidate ? new String[groupCount][] : null;
        if (compactCandidate) {
            for (int i = 0; i < groupCount; i++) {
                CompactionTokenGroup tg = tokenGroups.get(i);
                String delCol = mapper.deletedColumnForNamespace(tg.namespace());
                if (delCol == null) {
                    hmgetFields[i] = null;
                } else {
                    boolean hasGen = tg.entry().getFields().containsKey("tenantGeneration");
                    String[] base = hasGen ? COMPACT_HMGET_BASE_FIELDS : COMPACT_HMGET_UNPROTECTED_FIELDS;
                    if (delCol.isEmpty()) {
                        hmgetFields[i] = base;
                    } else {
                        String[] withDel = java.util.Arrays.copyOf(base, base.length + 1);
                        withDel[base.length] = "col:" + delCol;
                        hmgetFields[i] = withDel;
                    }
                }
            }
        }
        ArrayList<Response<Map<String, String>>> fullResponses = new ArrayList<>(groupCount);
        ArrayList<Response<List<String>>> compactResponses = compactCandidate ? new ArrayList<>(groupCount) : null;
        boolean fuseStaleCheck = config.batchStaleCheckEnabled();
        ArrayList<Response<String>> durabilityResponses = fuseStaleCheck ? new ArrayList<>(groupCount) : null;
        try (AbstractPipeline activePipe = pipeline) {
            for (int i = 0; i < groupCount; i++) {
                CompactionTokenGroup tokenGroup = tokenGroups.get(i);
                String payloadKey = keyStrategy.compactionPayloadKey(
                        tokenGroup.namespace(), tokenGroup.id());
                if (compactCandidate && hmgetFields[i] != null) {
                    compactResponses.add(activePipe.hmget(payloadKey, hmgetFields[i]));
                    fullResponses.add(null);
                } else {
                    if (compactCandidate) compactResponses.add(null);
                    fullResponses.add(activePipe.hgetAll(payloadKey));
                }
                if (fuseStaleCheck) {
                    durabilityResponses.add(
                            activePipe.get(
                                    keyStrategy.durabilityKey(
                                            tokenGroup.namespace(), tokenGroup.id())));
                }
            }
            activePipe.sync();
        } catch (UnsupportedOperationException unsupported) {
            return resolveCompactionChunkSequential(tokenGroups);
        } catch (RuntimeException exception) {
            if (!isTransientRedisTimeout(exception)) {
                throw exception;
            }
            return resolveCompactionChunkSequential(tokenGroups);
        }

        // If any compact HMGET row lacked `_b` (e.g., legacy hash, DELETE hash, or missing key),
        // fetch full HGETALL only for those rows in one fallback pipeline RTT.
        @SuppressWarnings("unchecked")
        Map<String, String>[] resolvedBodies = new Map[groupCount];
        ArrayList<Integer> fallbackIndices = null;
        for (int i = 0; i < groupCount; i++) {
            CompactionTokenGroup tokenGroup = tokenGroups.get(i);
            long durableVer = fuseStaleCheck ? parseVersion(durabilityResponses.get(i).get()) : 0L;
            boolean unprotected = !tokenGroup.entry().getFields().containsKey("tenantGeneration");
            if (fuseStaleCheck && unprotected && tokenGroup.streamVersion() > 0L
                    && durableVer > tokenGroup.streamVersion()) {
                continue;
            }
            if (compactCandidate && hmgetFields[i] != null) {
                List<String> vals = compactResponses.get(i).get();
                if (vals != null && !vals.isEmpty() && vals.get(0) != null) {
                    String[] fieldNames = hmgetFields[i];
                    Map<String, String> body = LinkedHashMap.newLinkedHashMap(fieldNames.length);
                    for (int f = 0; f < fieldNames.length && f < vals.size(); f++) {
                        String v = vals.get(f);
                        if (v != null) {
                            body.put(fieldNames[f], v);
                        }
                    }
                    resolvedBodies[i] = body;
                } else {
                    if (fallbackIndices == null) fallbackIndices = new ArrayList<>();
                    fallbackIndices.add(i);
                }
            } else {
                resolvedBodies[i] = fullResponses.get(i).get();
            }
        }
        if (fallbackIndices != null) {
            ArrayList<Response<Map<String, String>>> fbResps = new ArrayList<>(fallbackIndices.size());
            try (AbstractPipeline fbPipe = jedis.pipeline()) {
                for (int idx : fallbackIndices) {
                    CompactionTokenGroup tg = tokenGroups.get(idx);
                    fbResps.add(fbPipe.hgetAll(keyStrategy.compactionPayloadKey(tg.namespace(), tg.id())));
                }
                fbPipe.sync();
            }
            for (int j = 0; j < fallbackIndices.size(); j++) {
                resolvedBodies[fallbackIndices.get(j)] = fbResps.get(j).get();
            }
        }

        ArrayList<PendingEntry> candidates = new ArrayList<>(groupCount);
        ArrayList<CompactionTokenGroup> staleTokens = null;
        for (int i = 0; i < groupCount; i++) {
            CompactionTokenGroup tokenGroup = tokenGroups.get(i);
            long durableVer = fuseStaleCheck ? parseVersion(durabilityResponses.get(i).get()) : 0L;
            boolean unprotected = !tokenGroup.entry().getFields().containsKey("tenantGeneration");
            // Skip decoding payload body completely when fused GET durability proves the token is already stale!
            if (fuseStaleCheck && unprotected && tokenGroup.streamVersion() > 0L
                    && durableVer > tokenGroup.streamVersion()) {
                if (staleTokens == null) staleTokens = new ArrayList<>();
                staleTokens.add(tokenGroup);
                staleSkippedCount.incrementAndGet();
                continue;
            }
            Map<String, String> body = resolvedBodies[i];
            PendingEntry pendingEntry = resolveCompactionEntry(tokenGroup.sourceStreamKey(), tokenGroup, body);
            if (pendingEntry != null) {
                if (fuseStaleCheck && durableVer > pendingEntry.operation().version()) {
                    if (staleTokens == null) staleTokens = new ArrayList<>();
                    staleTokens.add(tokenGroup);
                    staleSkippedCount.incrementAndGet();
                } else {
                    candidates.add(fuseStaleCheck ? pendingEntry.withDurabilityChecked() : pendingEntry);
                }
            }
        }
        if (staleTokens != null) {
            ackStaleTokenGroups(staleTokens);
        }
        return candidates;
    }

    private void ackStaleTokenGroups(List<CompactionTokenGroup> staleTokens) {
        LinkedHashMap<String, ArrayList<StreamEntryID>> byStream = new LinkedHashMap<>();
        for (CompactionTokenGroup group : staleTokens) {
            byStream.computeIfAbsent(group.sourceStreamKey(), ignored -> new ArrayList<>())
                    .addAll(group.ackIds());
        }
        AbstractPipeline pipe = null;
        try { pipe = jedis.pipeline(); } catch (UnsupportedOperationException ignored) { pipe = null; }
        if (pipe != null) {
            try (AbstractPipeline activePipe = pipe) {
                for (Entry<String, ArrayList<StreamEntryID>> entry : byStream.entrySet()) {
                    StreamEntryID[] ids = entry.getValue().toArray(StreamEntryID[]::new);
                    activePipe.xack(entry.getKey(), config.activeConsumerGroup(), ids);
                    activePipe.xdel(entry.getKey(), ids);
                }
                activePipe.sync();
                return;
            }
        }
        for (Entry<String, ArrayList<StreamEntryID>> entry : byStream.entrySet()) {
            StreamEntryID[] ids = entry.getValue().toArray(StreamEntryID[]::new);
            jedis.commands().xack(entry.getKey(), config.activeConsumerGroup(), ids);
            jedis.commands().xdel(entry.getKey(), ids);
        }
    }

    private List<PendingEntry> resolveCompactionChunkSequential(List<CompactionTokenGroup> tokenGroups) {
        ArrayList<PendingEntry> candidates = new ArrayList<>(tokenGroups.size());
        for (CompactionTokenGroup tokenGroup : tokenGroups) {
            Map<String, String> body;
            try {
                body =
                        jedis.commands()
                                .hgetAll(
                                        keyStrategy.compactionPayloadKey(
                                                tokenGroup.namespace(), tokenGroup.id()));
            } catch (RuntimeException exception) {
                if (isTransientRedisTimeout(exception)) {
                    continue;
                }
                throw exception;
            }
            PendingEntry pendingEntry = resolveCompactionEntry(tokenGroup.sourceStreamKey(), tokenGroup, body);
            if (pendingEntry != null) {
                candidates.add(pendingEntry);
            }
        }
        return candidates;
    }

    private PendingEntry resolveCompactionEntry(
            String sourceStreamKey, CompactionTokenGroup tokenGroup, Map<String, String> body) {
        if(body!=null && !body.isEmpty()){
            if(!java.util.Objects.equals(tokenGroup.namespace(),body.get("namespace"))
                    || !java.util.Objects.equals(tokenGroup.id(),body.get("id")))
                throw new com.reactor.cachedb.core.protection.ProtectionException(
                        com.reactor.cachedb.core.protection.ProtectionException.Code.GENERATION_MISMATCH);
            for(String field:java.util.List.of("tenantGeneration","tenantToken","generationScope"))
                if(!java.util.Objects.equals(tokenGroup.entry().getFields().get(field),body.get(field)))
                    throw new com.reactor.cachedb.core.protection.ProtectionException(
                            com.reactor.cachedb.core.protection.ProtectionException.Code.GENERATION_MISMATCH);
        }
        if (body == null || body.isEmpty()) {
            if(tokenGroup.entry().getFields().containsKey("tenantGeneration"))
                throw new com.reactor.cachedb.core.protection.ProtectionException(
                        com.reactor.cachedb.core.protection.ProtectionException.Code.MIGRATION_REQUIRED);
            throw new IllegalStateException(
                    "Durable compaction payload is missing for namespace="
                            + tokenGroup.namespace()
                            + ", id="
                            + tokenGroup.id()
                            + ", stream="
                            + sourceStreamKey);
        }
        return stampedEntry(tokenGroup.entry(),body,tokenGroup.ackIds(),true,sourceStreamKey);
    }

    private int compactionPayloadFetchChunkSize(int entryCount) {
        return Math.max(16, Math.min(entryCount, maxCompactionChunkCeiling));
    }

    private long backlogLength(long now) {
        long lastSampleAt = lastBacklogSampleAtEpochMillis.get();
        if (lastSampleAt > 0 && (now - lastSampleAt) < 500L) {
            return cachedBacklogLength.get();
        }
        if (!backlogRefreshInFlight.compareAndSet(false, true)) {
            return cachedBacklogLength.get();
        }
        try {
            long total = 0L;
            List<String> keys = cachedActiveStreamKeys;
            if (keys.size() > 1) {
                AbstractPipeline pipe = null;
                try {
                    pipe = jedis.pipeline();
                } catch (UnsupportedOperationException ignored) {
                    pipe = null;
                }
                if (pipe != null) {
                    ArrayList<Response<Long>> responses = new ArrayList<>(keys.size());
                    try (AbstractPipeline activePipe = pipe) {
                        for (int i = 0; i < keys.size(); i++) {
                            responses.add(activePipe.xlen(keys.get(i)));
                        }
                        activePipe.sync();
                    }
                    for (int i = 0; i < responses.size(); i++) {
                        Long len = responses.get(i).get();
                        if (len != null) total += len;
                    }
                    cachedBacklogLength.set(total);
                    lastBacklogSampleAtEpochMillis.set(now);
                    return total;
                }
            }
            for (int i = 0; i < keys.size(); i++) {
                total += jedis.commands().xlen(keys.get(i));
            }
            cachedBacklogLength.set(total);
            lastBacklogSampleAtEpochMillis.set(now);
            return total;
        } finally {
            backlogRefreshInFlight.set(false);
        }
    }

    private void waitForFutures(List<Future<?>> futures) {
        for (Future<?> future : futures) {
            try {
                future.get();
            } catch (Exception exception) {
                captureError(
                        exception instanceof RuntimeException runtimeException
                                ? runtimeException
                                : new RuntimeException(exception));
            }
        }
    }

    private LinkedHashMap<FlushGroupKey, List<PendingEntry>> groupEntries(
            List<PendingEntry> entries) {
        if (!config.tableAwareBatchingEnabled()) {
            LinkedHashMap<FlushGroupKey, List<PendingEntry>> singleGroup = new LinkedHashMap<>();
            singleGroup.put(FlushGroupKey.singleGroup(), entries);
            return singleGroup;
        }
        // Isolate PATCH causal ordering per table instead of collapsing all unrelated tables into 1 serial group.
        java.util.HashSet<String> patchTables = null;
        for (int i = 0, n = entries.size(); i < n; i++) {
            QueuedWriteOperation op = entries.get(i).operation();
            if (op.type() == com.reactor.cachedb.core.model.OperationType.PATCH) {
                if (patchTables == null) patchTables = new java.util.HashSet<>(4);
                patchTables.add(op.tableName());
            }
        }
        LinkedHashMap<FlushGroupKey, List<PendingEntry>> groups = new LinkedHashMap<>();
        for (int i = 0, n = entries.size(); i < n; i++) {
            PendingEntry entry = entries.get(i);
            QueuedWriteOperation op = entry.operation();
            FlushGroupKey key = patchTables != null && patchTables.contains(op.tableName())
                    ? FlushGroupKey.tableOrdered(op.tableName())
                    : FlushGroupKey.of(op);
            groups.computeIfAbsent(key, ignored -> new ArrayList<>()).add(entry);
        }
        return groups;
    }

    private List<PendingEntry> coalesceEntries(List<PendingEntry> entries) {
        for (int i = 0, n = entries.size(); i < n; i++) {
            if (entries.get(i).generationEnvelope().protectedEnvelope()) {
                return entries;
            }
        }
        // Identify tables containing PATCH operations; only those tables must preserve predecessor states.
        java.util.HashSet<String> patchTables = null;
        for (int i = 0, n = entries.size(); i < n; i++) {
            QueuedWriteOperation op = entries.get(i).operation();
            if (op.type() == com.reactor.cachedb.core.model.OperationType.PATCH) {
                if (patchTables == null) patchTables = new java.util.HashSet<>(4);
                patchTables.add(op.tableName());
            }
        }
        if (patchTables == null) {
            LinkedHashMap<StreamEntityKey, PendingEntry> latestEntries = LinkedHashMap.newLinkedHashMap(entries.size());
            for (int i = 0, n = entries.size(); i < n; i++) {
                PendingEntry entry = entries.get(i);
                StreamEntityKey key = StreamEntityKey.of(entry.sourceStreamKey(), entry.operation());
                PendingEntry current = latestEntries.get(key);
                if (current == null) {
                    latestEntries.put(key, entry);
                    continue;
                }
                latestEntries.put(key, current.merge(entry));
                coalescedCount.incrementAndGet();
            }
            return new ArrayList<>(latestEntries.values());
        }
        ArrayList<PendingEntry> patchTableEntries = new ArrayList<>(entries.size());
        LinkedHashMap<StreamEntityKey, PendingEntry> otherLatest = null;
        for (int i = 0, n = entries.size(); i < n; i++) {
            PendingEntry entry = entries.get(i);
            if (patchTables.contains(entry.operation().tableName())) {
                patchTableEntries.add(entry);
            } else {
                if (otherLatest == null) otherLatest = LinkedHashMap.newLinkedHashMap(entries.size());
                StreamEntityKey key = StreamEntityKey.of(entry.sourceStreamKey(), entry.operation());
                PendingEntry current = otherLatest.get(key);
                if (current == null) {
                    otherLatest.put(key, entry);
                } else {
                    otherLatest.put(key, current.merge(entry));
                    coalescedCount.incrementAndGet();
                }
            }
        }
        List<PendingEntry> coalescedPatch = coalesceUnversionedPatches(patchTableEntries);
        if (otherLatest == null || otherLatest.isEmpty()) {
            return coalescedPatch;
        }
        ArrayList<PendingEntry> combined = new ArrayList<>(coalescedPatch.size() + otherLatest.size());
        combined.addAll(coalescedPatch);
        combined.addAll(otherLatest.values());
        return combined;
    }

    private List<PendingEntry> coalesceUnversionedPatches(List<PendingEntry> entries) {
        if(entries.stream().anyMatch(e->e.generationEnvelope().protectedEnvelope()))return entries;
        var result = new ArrayList<PendingEntry>(entries.size());
        for (var entry : entries) {
            PendingEntry previous = result.isEmpty() ? null : result.get(result.size() - 1);
            var next = entry.operation();
            var prior = previous == null ? null : previous.operation();
            if (prior == null || prior.versionColumn() != null || next.versionColumn() != null
                    || next.type() != com.reactor.cachedb.core.model.OperationType.PATCH
                    || prior.type() == com.reactor.cachedb.core.model.OperationType.DELETE
                    || prior.atomicBatch() || next.atomicBatch() || prior.hasDependency() || next.hasDependency()
                    || next.version() <= prior.version() || !EntityKey.of(prior).equals(EntityKey.of(next))
                    || !prior.tableName().equals(next.tableName())) {
                result.add(entry); continue;
            }
            var columns = new LinkedHashMap<>(prior.columns()); columns.putAll(next.columns());
            var operation = new QueuedWriteOperation(prior.type(), next.entityName(), next.tableName(), next.redisNamespace(),
                    next.observationTag(), next.idColumn(), null, next.deletedColumn(), next.id(),
                    java.util.Collections.unmodifiableMap(columns), next.version(), next.createdAt(), null, null, 0,
                    next.transactionGroupId(), List.of(), next.traceMetadata());
            var merged = previous.merge(entry);
            result.set(result.size() - 1, new PendingEntry(merged.entry(), operation, merged.ackIds(), merged.compacted(), merged.sourceStreamKey()));
            coalescedCount.incrementAndGet();
        }
        return result;
    }

    private void flushGroup(List<PendingEntry> entries, long currentBacklog) {
        int batchSize = resolveAdaptiveBatchSize(currentBacklog);
        lastAdaptiveBatchSize.set(batchSize);
        for (int start = 0; start < entries.size(); start += batchSize) {
            int end = Math.min(entries.size(), start + batchSize);
            List<PendingEntry> chunk = entries.subList(start, end);
            if (!flushChunk(chunk, batchSize)) {
                for (PendingEntry pendingEntry : chunk) {
                    processOperationWithRetry(pendingEntry);
                }
            }
        }
    }

    private boolean flushChunk(List<PendingEntry> chunk, int targetBatchSize) {
        try(var generations=com.reactor.cachedb.core.protection.TenantWriteStampContext.restore(
                chunk.stream().map(PendingEntry::generationEnvelope).toList())){
            return flushStampedChunk(chunk, targetBatchSize);
        }
    }

    private boolean flushStampedChunk(List<PendingEntry> chunk, int targetBatchSize) {
        if (chunk.size() == 1) {
            processOperationWithRetry(chunk.get(0));
            return true;
        }

        List<QueuedWriteOperation> operations =
                chunk.stream().map(PendingEntry::operation).toList();
        try (var scope = trace.restore(operations.get(0).traceMetadata())) {
            flusher.flushBatch(operations, targetBatchSize);
            if (!tryFusedFlushFinalize(chunk)) {
                markDurable(chunk);
                acknowledgeOrDefer(chunk);
            }
            batchFlushCount.incrementAndGet();
            batchFlushedOperationCount.addAndGet(chunk.size());
            flushedCount.addAndGet(chunk.size());
            return true;
        } catch (SQLException | RuntimeException exception) {
            captureError(com.reactor.cachedb.core.crypto.EncryptedQueuedWrites.safeFailure(
                    operations.stream().anyMatch(mapper::protectedOperation), exception));
            return false;
        }
    }

    private List<PendingEntry> filterFreshEntries(List<PendingEntry> entries) {
        if (entries.isEmpty()) {
            return List.of();
        }
        // Fast path: skip redundant MGET RTT when every entry was already durability-checked in resolveCompactionChunk.
        boolean anyUnchecked = false;
        for (int i = 0; i < entries.size(); i++) {
            if (!entries.get(i).durabilityChecked()) {
                anyUnchecked = true;
                break;
            }
        }
        if (!anyUnchecked) {
            return entries;
        }
        ArrayList<PendingEntry> freshEntries = new ArrayList<>(entries.size());
        ArrayList<PendingEntry> unchecked = new ArrayList<>(entries.size());
        for (int i = 0; i < entries.size(); i++) {
            PendingEntry e = entries.get(i);
            if (e.durabilityChecked()) freshEntries.add(e);
            else unchecked.add(e);
        }
        int chunkSize = staleCheckChunkSize(unchecked.size());
        for (int start = 0; start < unchecked.size(); start += chunkSize) {
            int end = Math.min(unchecked.size(), start + chunkSize);
            List<PendingEntry> chunk = unchecked.subList(start, end);
            try {
                freshEntries.addAll(filterFreshEntriesChunk(chunk));
            } catch (RuntimeException exception) {
                if (!isTransientRedisTimeout(exception)) {
                    throw exception;
                }
                freshEntries.addAll(chunk);
            }
        }
        return freshEntries;
    }

    private List<PendingEntry> filterFreshEntriesChunk(List<PendingEntry> entries) {
        List<String> versionKeys =
                entries.stream()
                        .map(
                                entry ->
                                        keyStrategy.durabilityKey(
                                                entry.operation().redisNamespace(),
                                                entry.operation().id()))
                        .toList();
        List<String> currentVersions = jedis.mget(versionKeys.toArray(String[]::new));
        ArrayList<PendingEntry> freshEntries = new ArrayList<>(entries.size());
        ArrayList<PendingEntry> staleEntries = new ArrayList<>();
        for (int index = 0; index < entries.size(); index++) {
            PendingEntry pendingEntry = entries.get(index);
            long latestVersion = parseVersion(currentVersions.get(index));
            if (latestVersion > pendingEntry.operation().version()) {
                staleEntries.add(pendingEntry);
                staleSkippedCount.incrementAndGet();
                continue;
            }
            freshEntries.add(pendingEntry);
        }
        ackPendingEntries(staleEntries);
        return freshEntries;
    }

    private int staleCheckChunkSize(int entryCount) {
        return Math.max(32, Math.min(entryCount, maxCompactionChunkCeiling));
    }

    private int resolveAdaptiveBatchSize(long currentBacklog) {
        if (currentBacklog >= config.adaptiveBacklogCriticalWatermark()) {
            return Math.max(1, config.adaptiveCriticalFlushBatchSize());
        }
        if (currentBacklog >= config.adaptiveBacklogHighWatermark()) {
            return Math.max(1, config.adaptiveHighFlushBatchSize());
        }
        return Math.max(1, config.maxFlushBatchSize());
    }

    private void processOperationWithRetry(PendingEntry pendingEntry) {
        try(var generations=com.reactor.cachedb.core.protection.TenantWriteStampContext.restore(
                java.util.List.of(pendingEntry.generationEnvelope()))){
            processStampedOperationWithRetry(pendingEntry);
        }
    }

    private void processStampedOperationWithRetry(PendingEntry pendingEntry) {
        WriteRetryPolicy retryPolicy = resolveRetryPolicy(pendingEntry.operation());
        if (!config.batchStaleCheckEnabled() && isStale(pendingEntry.operation())) {
            acknowledgeOrDefer(pendingEntry);
            staleSkippedCount.incrementAndGet();
            return;
        }
        int attempts = 0;
        while (attempts <= retryPolicy.maxRetries()) {
            try (var scope = trace.restore(pendingEntry.operation().traceMetadata())) {
                flusher.flush(pendingEntry.operation());
                if (!tryFusedFlushFinalize(List.of(pendingEntry))) {
                    markDurable(pendingEntry.operation());
                    acknowledgeOrDefer(pendingEntry);
                }
                flushedCount.incrementAndGet();
                return;
            } catch (SQLException | RuntimeException exception) {
                Exception safe = mapper.safeFailure(pendingEntry.operation(), exception);
                captureError(safe);
                if (safe instanceof com.reactor.cachedb.core.crypto.CacheEncryptionException) attempts = retryPolicy.maxRetries();
                attempts++;
                retriedCount.incrementAndGet();
                if (attempts > retryPolicy.maxRetries()) {
                    publishDeadLetter(
                            pendingEntry.entry(), pendingEntry.operation(), safe, attempts);
                    acknowledgeOrDefer(pendingEntry);
                    return;
                }
                sleepQuietly(retryPolicy.backoffMillis());
            }
        }
    }

    private DependencyPartition partitionDependencyReady(List<PendingEntry> entries) {
        if (entries == null || entries.isEmpty()) {
            return DependencyPartition.empty();
        }
        ArrayList<PendingEntry> dependent = new ArrayList<>();
        LinkedHashMap<String, Integer> uniqueKeyIndex = new LinkedHashMap<>();
        ArrayList<String> uniqueKeys = new ArrayList<>();
        int[] entryKeyOrdinals = new int[entries.size()];
        for (PendingEntry entry : entries) {
            if (!entry.operation().hasDependency()) {
                continue;
            }
            String depKey = keyStrategy.durabilityKey(
                    entry.operation().dependencyNamespace(),
                    entry.operation().dependencyId());
            Integer existingIdx = uniqueKeyIndex.get(depKey);
            int keyIdx;
            if (existingIdx == null) {
                keyIdx = uniqueKeys.size();
                uniqueKeyIndex.put(depKey, keyIdx);
                uniqueKeys.add(depKey);
            } else {
                keyIdx = existingIdx;
            }
            entryKeyOrdinals[dependent.size()] = keyIdx;
            dependent.add(entry);
        }
        if (dependent.isEmpty()) {
            return new DependencyPartition(entries, List.of());
        }
        List<String> durableVersions = jedis.mget(uniqueKeys.toArray(String[]::new));
        long[] parsedVersions = new long[uniqueKeys.size()];
        for (int i = 0; i < parsedVersions.length; i++) {
            parsedVersions[i] = parseVersion(durableVersions.get(i));
        }
        LinkedHashMap<PendingEntry, Boolean> ready = LinkedHashMap.newLinkedHashMap(dependent.size());
        for (int index = 0; index < dependent.size(); index++) {
            PendingEntry entry = dependent.get(index);
            ready.put(
                    entry,
                    parsedVersions[entryKeyOrdinals[index]]
                            >= entry.operation().dependencyVersion());
        }
        ArrayList<PendingEntry> readyEntries = new ArrayList<>(entries.size());
        ArrayList<PendingEntry> blockedEntries = new ArrayList<>();
        Map<EntityKey, Long> orderedPredecessors = new java.util.HashMap<>();
        for (PendingEntry entry : entries) {
            var operation = entry.operation();
            boolean orderedPatch = operation.type() == com.reactor.cachedb.core.model.OperationType.PATCH
                    && operation.redisNamespace().equals(operation.dependencyNamespace())
                    && operation.id().equals(operation.dependencyId())
                    && orderedPredecessors.getOrDefault(EntityKey.of(operation), 0L) >= operation.dependencyVersion();
            if (!operation.hasDependency() || Boolean.TRUE.equals(ready.get(entry)) || orderedPatch) {
                readyEntries.add(entry);
                orderedPredecessors.merge(EntityKey.of(operation), operation.version(), Math::max);
            } else {
                blockedEntries.add(entry);
            }
        }
        return new DependencyPartition(List.copyOf(readyEntries), List.copyOf(blockedEntries));
    }

    private void deferDependencies(List<PendingEntry> blockedEntries) {
        if (blockedEntries == null || blockedEntries.isEmpty()) {
            return;
        }
        for (PendingEntry blockedEntry : blockedEntries) {
            if (deferredDependencyKeys.size() >= deferredDependencyCapacity) {
                break;
            }
            PendingEntryIdentity identity = PendingEntryIdentity.of(blockedEntry);
            if (deferredDependencyKeys.add(identity)) {
                deferredDependencies.offer(blockedEntry);
            }
        }
        scheduleDependencyRetry(System.currentTimeMillis());
    }

    private boolean drainDeferredDependencies(long now) {
        long scheduledAt = nextDependencyRetryAtEpochMillis.get();
        if (scheduledAt == 0L
                || now < scheduledAt
                || !nextDependencyRetryAtEpochMillis.compareAndSet(
                        scheduledAt, now + dependencyRetryMillis())) {
            return false;
        }

        ArrayList<PendingEntry> candidates = new ArrayList<>(Math.max(1, config.batchSize()));
        for (int processed = 0; processed < Math.max(1, config.batchSize()); processed++) {
            PendingEntry pendingEntry = deferredDependencies.poll();
            if (pendingEntry == null) {
                break;
            }
            deferredDependencyKeys.remove(PendingEntryIdentity.of(pendingEntry));
            candidates.add(pendingEntry);
        }
        if (candidates.isEmpty()) {
            nextDependencyRetryAtEpochMillis.compareAndSet(now + dependencyRetryMillis(), 0L);
            return false;
        }

        int originalSize = candidates.size();
        if (config.batchStaleCheckEnabled()) {
            candidates = new ArrayList<>(filterFreshEntries(candidates));
        }
        DependencyPartition dependencyPartition = partitionDependencyReady(candidates);
        deferDependencies(dependencyPartition.blocked());
        if (!dependencyPartition.ready().isEmpty()) {
            flushReadyEntries(dependencyPartition.ready(), backlogLength(now));
        }
        if (deferredDependencies.isEmpty()) {
            nextDependencyRetryAtEpochMillis.set(0L);
        }
        return !dependencyPartition.ready().isEmpty() || candidates.size() < originalSize;
    }

    private void scheduleDependencyRetry(long now) {
        long candidate = now + dependencyRetryMillis();
        nextDependencyRetryAtEpochMillis.accumulateAndGet(
                candidate,
                (current, requested) -> current == 0L ? requested : Math.min(current, requested));
    }

    private long dependencyRetryMillis() {
        return Math.max(50L, Math.min(1_000L, config.retryBackoffMillis()));
    }

    private record FinalizeGroupKey(String statsKey, int slot) {}

    private boolean tryFusedFlushFinalize(List<PendingEntry> chunk) {
        if (chunk.isEmpty()
                || functionExecutor == null
                || !functionExecutor.supportsBatchCompactionComplete()
                || !jedis.supportsBatchUpsertPipeline()
                || com.reactor.cachedb.core.protection.TenantWriteStampContext.hasStamps()) {
            return false;
        }
        boolean clustered = jedis.clustered();
        int n = chunk.size();
        LinkedHashMap<FinalizeGroupKey, ArrayList<PendingEntry>> groups = new LinkedHashMap<>(4);
        ArrayList<String> allDurKeys = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            PendingEntry entry = chunk.get(i);
            var env = entry.generationEnvelope();
            if (env != null && env.protectedEnvelope()) {
                return false;
            }
            QueuedWriteOperation op = entry.operation();
            if (op.atomicBatch() || op.version() <= 0) {
                return false;
            }
            String durKey = keyStrategy.durabilityKey(op.redisNamespace(), op.id());
            allDurKeys.add(durKey);
            int slot = clustered ? redis.clients.jedis.util.JedisClusterCRC16.getSlot(durKey) : 0;
            String statsKey = "";
            if (entry.compacted() && !entry.ackIds().isEmpty()) {
                statsKey = keyStrategy.compactionStatsKey(op.redisNamespace());
                if (clustered) {
                    String pendKey = keyStrategy.compactionPendingKey(op.redisNamespace(), op.id());
                    String payKey = keyStrategy.compactionPayloadKey(op.redisNamespace(), op.id());
                    String cStream = keyStrategy.compactionStreamKey(
                            config.compactionStreamKey(), op.redisNamespace(), op.id(), config.compactionShardCount());
                    if (redis.clients.jedis.util.JedisClusterCRC16.getSlot(statsKey) != slot
                            || redis.clients.jedis.util.JedisClusterCRC16.getSlot(pendKey) != slot
                            || redis.clients.jedis.util.JedisClusterCRC16.getSlot(payKey) != slot
                            || redis.clients.jedis.util.JedisClusterCRC16.getSlot(cStream) != slot) {
                        return false;
                    }
                }
            }
            groups.computeIfAbsent(new FinalizeGroupKey(statsKey, slot), ignored -> new ArrayList<>())
                    .add(entry);
        }

        ArrayList<RedisFunctionExecutor.FinalizeSlice> slices = new ArrayList<>(groups.size());
        LinkedHashMap<String, List<StreamEntryID>> extraAcks = null;
        String groupName = config.activeConsumerGroup();
        for (Entry<FinalizeGroupKey, ArrayList<PendingEntry>> groupEntry : groups.entrySet()) {
            FinalizeGroupKey gk = groupEntry.getKey();
            ArrayList<PendingEntry> entries = groupEntry.getValue();
            int groupSize = entries.size();
            for (int start = 0; start < groupSize; start += 128) {
                int end = Math.min(groupSize, start + 128);
                int sliceLen = end - start;
                int compCount = 0;
                LinkedHashMap<String, ArrayList<StreamEntryID>> sliceAcks = new LinkedHashMap<>();
                for (int i = start; i < end; i++) {
                    PendingEntry entry = entries.get(i);
                    if (entry.compacted() && !entry.ackIds().isEmpty()) {
                        compCount++;
                    }
                    if (!entry.ackIds().isEmpty()) {
                        String stream = entry.sourceStreamKey();
                        boolean sameSlotStream = !clustered
                                || redis.clients.jedis.util.JedisClusterCRC16.getSlot(stream) == gk.slot();
                        ArrayList<StreamEntryID> existing = sameSlotStream ? sliceAcks.get(stream) : null;
                        boolean fitsInSlice = sameSlotStream
                                && (existing != null
                                        ? existing.size() + entry.ackIds().size() <= 512
                                        : sliceAcks.size() < 32 && entry.ackIds().size() <= 512);
                        if (fitsInSlice) {
                            if (existing == null) {
                                existing = new ArrayList<>(entry.ackIds().size());
                                sliceAcks.put(stream, existing);
                            }
                            existing.addAll(entry.ackIds());
                        } else {
                            if (extraAcks == null) extraAcks = new LinkedHashMap<>();
                            extraAcks.computeIfAbsent(stream, ignored -> new ArrayList<>())
                                    .addAll(entry.ackIds());
                        }
                    }
                }
                int totalKeys = sliceLen + (compCount > 0 ? 1 + compCount * 3 : 0) + sliceAcks.size();
                ArrayList<String> keys = new ArrayList<>(totalKeys);
                ArrayList<String> args = new ArrayList<>(4 + sliceLen + compCount * 3 + sliceAcks.size() * 4);
                args.add(Integer.toString(sliceLen));
                args.add(Integer.toString(compCount));
                args.add(Integer.toString(sliceAcks.size()));
                args.add(groupName);
                for (int i = start; i < end; i++) {
                    QueuedWriteOperation op = entries.get(i).operation();
                    keys.add(keyStrategy.durabilityKey(op.redisNamespace(), op.id()));
                    args.add(Long.toString(op.version()));
                }
                if (compCount > 0) {
                    keys.add(gk.statsKey());
                    for (int i = start; i < end; i++) {
                        PendingEntry entry = entries.get(i);
                        if (!entry.compacted() || entry.ackIds().isEmpty()) continue;
                        QueuedWriteOperation op = entry.operation();
                        keys.add(keyStrategy.compactionPendingKey(op.redisNamespace(), op.id()));
                        keys.add(keyStrategy.compactionPayloadKey(op.redisNamespace(), op.id()));
                        keys.add(keyStrategy.compactionStreamKey(
                                config.compactionStreamKey(), op.redisNamespace(), op.id(), config.compactionShardCount()));
                        args.add(op.redisNamespace());
                        args.add(op.id());
                        args.add(Long.toString(op.version()));
                    }
                }
                for (Entry<String, ArrayList<StreamEntryID>> ackEntry : sliceAcks.entrySet()) {
                    keys.add(ackEntry.getKey());
                    ArrayList<StreamEntryID> ids = ackEntry.getValue();
                    args.add(Integer.toString(ids.size()));
                    for (int j = 0, m = ids.size(); j < m; j++) {
                        args.add(ids.get(j).toString());
                    }
                }
                slices.add(new RedisFunctionExecutor.FinalizeSlice(keys, args));
            }
        }
        try {
            if (!functionExecutor.flushFinalizePipelined(slices, extraAcks, groupName)) {
                return false;
            }
        } catch (RuntimeException failure) {
            return false;
        }
        for (int i = 0; i < n; i++) {
            QueuedWriteOperation op = chunk.get(i).operation();
            LocalDurabilitySignals.advance(jedis.commands(), allDurKeys.get(i), op.version());
            durableListener.accept(op);
        }
        if (!deferredDependencies.isEmpty()) {
            nextDependencyRetryAtEpochMillis.set(System.currentTimeMillis());
        }
        return true;
    }

    private void markDurable(List<PendingEntry> entries) {
        if(entries.stream().anyMatch(e->e.generationEnvelope().protectedEnvelope())){
            var advanced=RedisGuardedDurability.advance(jedis,keyStrategy,entries.stream().map(PendingEntry::generationEnvelope).toList());
            for(var entry:entries) {
                var members=entry.operation().atomicBatch()?entry.operation().batchOperations():List.of(entry.operation());
                for(var operation:members){
                    if(entry.generationEnvelope().generation(operation)==null)markDurable(operation);
                    else if(advanced.contains(com.reactor.cachedb.core.protection.QueuedGenerationEnvelope.identity(operation)))durableListener.accept(operation);
                }
            }
            return;
        }
        ArrayList<String> allKeys = new ArrayList<>(entries.size());
        ArrayList<Long> allVersions = new ArrayList<>(entries.size());
        for (PendingEntry entry : entries) {
            QueuedWriteOperation op = entry.operation();
            allKeys.add(keyStrategy.durabilityKey(op.redisNamespace(), op.id()));
            allVersions.add(op.version());
        }
        durabilityTracker.advanceBatchKeys(allKeys, allVersions);
        for (PendingEntry entry : entries) {
            durableListener.accept(entry.operation());
        }
        if (!deferredDependencies.isEmpty()) nextDependencyRetryAtEpochMillis.set(System.currentTimeMillis());
    }

    private void markDurable(QueuedWriteOperation operation) {
        if (operation.atomicBatch()) {
            for (var member : operation.batchOperations()) markDurable(member);
        }
        var stamp=com.reactor.cachedb.core.protection.TenantWriteStampContext.current(operation);
        if(stamp!=null){
            if(RedisGuardedDurability.advanceOne(jedis,keyStrategy,operation,stamp)>0 && !operation.atomicBatch())durableListener.accept(operation);
            return;
        }
        durabilityTracker.advance(operation.redisNamespace(), operation.id(), operation.version());
        if (!operation.atomicBatch()) durableListener.accept(operation);
    }

    private void acknowledgeOrDefer(PendingEntry pendingEntry) {
        try {
            ackPendingEntry(pendingEntry);
        } catch (RuntimeException exception) {
            deferAcknowledgement(pendingEntry, exception);
        }
    }

    private void acknowledgeOrDefer(List<PendingEntry> pendingEntries) {
        if (pendingEntries == null || pendingEntries.isEmpty()) {
            return;
        }
        try {
            ackPendingEntries(pendingEntries);
        } catch (RuntimeException exception) {
            deferAcknowledgements(pendingEntries, exception);
        }
    }

    private void ackPendingEntry(PendingEntry pendingEntry) {
        if (pendingEntry.ackIds().isEmpty()) {
            return;
        }
        StreamEntryID[] ackIds = pendingEntry.ackIds().toArray(StreamEntryID[]::new);
        boolean canPipelineCompaction = pendingEntry.compacted()
                && functionExecutor != null
                && functionExecutor.enabled()
                && (pendingEntry.generationEnvelope() == null || !pendingEntry.generationEnvelope().protectedEnvelope())
                && !com.reactor.cachedb.core.protection.TenantWriteStampContext.hasStamps();
        if (pendingEntry.compacted() && !canPipelineCompaction) {
            try (var original = com.reactor.cachedb.core.protection.TenantWriteStampContext.restore(
                    List.of(pendingEntry.generationEnvelope()))) {
                completeCompaction(pendingEntry.operation());
            }
        }
        AbstractPipeline pipe = null;
        try {
            pipe = jedis.pipeline();
        } catch (UnsupportedOperationException ignored) {
            pipe = null;
        }
        if (pipe != null) {
            try (AbstractPipeline activePipe = pipe) {
                Response<Object> compResp = null;
                if (canPipelineCompaction) {
                    QueuedWriteOperation op = pendingEntry.operation();
                    compResp = activePipe.fcall(
                            functionExecutor.compactionCompleteFunctionName(),
                            List.of(
                                    keyStrategy.compactionPendingKey(op.redisNamespace(), op.id()),
                                    keyStrategy.compactionPayloadKey(op.redisNamespace(), op.id()),
                                    keyStrategy.compactionStreamKey(
                                            config.compactionStreamKey(),
                                            op.redisNamespace(),
                                            op.id(),
                                            config.compactionShardCount()),
                                    keyStrategy.compactionStatsKey(op.redisNamespace())),
                            List.of(op.redisNamespace(), op.id(), String.valueOf(op.version())));
                }
                activePipe.xack(pendingEntry.sourceStreamKey(), config.activeConsumerGroup(), ackIds);
                activePipe.xdel(pendingEntry.sourceStreamKey(), ackIds);
                activePipe.sync();
                if (compResp != null) {
                    try {
                        compResp.get();
                    } catch (RuntimeException compError) {
                        completeCompaction(pendingEntry.operation());
                    }
                }
                return;
            } catch (UnsupportedOperationException ignored) {
                // Fall back to direct commands below.
            }
        }
        if (canPipelineCompaction) {
            completeCompaction(pendingEntry.operation());
        }
        jedis.commands().xack(pendingEntry.sourceStreamKey(), config.activeConsumerGroup(), ackIds);
        jedis.commands().xdel(pendingEntry.sourceStreamKey(), ackIds);
    }

    void ackPendingEntries(List<PendingEntry> pendingEntries) {
        if (pendingEntries == null || pendingEntries.isEmpty()) {
            return;
        }
        LinkedHashMap<String, ArrayList<StreamEntryID>> ackIdsByStream = new LinkedHashMap<>();
        ArrayList<QueuedWriteOperation> batchableCompactions = null;
        ArrayList<RedisGuardedCompaction.GuardedItem> guardedCompactions = null;
        String compactionFnName =
                functionExecutor != null && functionExecutor.enabled()
                        ? functionExecutor.compactionCompleteFunctionName()
                        : null;
        boolean batchCompactionSupported =
                functionExecutor != null && functionExecutor.supportsBatchCompactionComplete();
        boolean canBatchCompaction = compactionFnName != null;
        boolean hasGlobalStamps = com.reactor.cachedb.core.protection.TenantWriteStampContext.hasStamps();
        for (PendingEntry pendingEntry : pendingEntries) {
            if (pendingEntry.ackIds().isEmpty()) {
                continue;
            }
            if (pendingEntry.compacted()) {
                var envelope = pendingEntry.generationEnvelope();
                boolean unprotectedEnvelope = envelope == null || !envelope.protectedEnvelope();
                if (canBatchCompaction && unprotectedEnvelope && !hasGlobalStamps) {
                    if (batchableCompactions == null) {
                        batchableCompactions = new ArrayList<>(pendingEntries.size());
                    }
                    batchableCompactions.add(pendingEntry.operation());
                } else {
                    var stamp = envelope == null ? null : envelope.generation(pendingEntry.operation());
                    if (stamp != null) {
                        if (guardedCompactions == null) {
                            guardedCompactions = new ArrayList<>(pendingEntries.size());
                        }
                        guardedCompactions.add(new RedisGuardedCompaction.GuardedItem(pendingEntry.operation(), stamp));
                    } else {
                        try(var original=com.reactor.cachedb.core.protection.TenantWriteStampContext.restore(
                                List.of(pendingEntry.generationEnvelope()))){
                            completeCompaction(pendingEntry.operation());
                        }
                    }
                }
            }
            ackIdsByStream
                    .computeIfAbsent(pendingEntry.sourceStreamKey(), ignored -> new ArrayList<>())
                    .addAll(pendingEntry.ackIds());
        }
        if (guardedCompactions != null) {
            RedisGuardedCompaction.completeBatch(jedis, keyStrategy, config, guardedCompactions);
        }

        if (batchableCompactions != null || !ackIdsByStream.isEmpty()) {
            AbstractPipeline pipe = null;
            try {
                pipe = jedis.pipeline();
            } catch (UnsupportedOperationException ignored) {
                pipe = null;
            }
            if (pipe != null) {
                try (AbstractPipeline activePipe = pipe) {
                    if (batchableCompactions != null && batchCompactionSupported && batchableCompactions.size() > 1) {
                        String batchFnName = functionExecutor.compactionCompleteBatchFunctionName();
                        ArrayList<QueuedWriteOperation> crossSlotFallback = jedis.clustered() ? new ArrayList<>() : null;
                        LinkedHashMap<String, ArrayList<QueuedWriteOperation>> byStats =
                                groupCompactionsByStatsKey(batchableCompactions, jedis.clustered(), crossSlotFallback);
                        ArrayList<List<QueuedWriteOperation>> dispatchedChunks = new ArrayList<>(byStats.size());
                        ArrayList<redis.clients.jedis.Response<Object>> chunkResponses = new ArrayList<>(byStats.size());
                        for (Entry<String, ArrayList<QueuedWriteOperation>> group : byStats.entrySet()) {
                            String statsKey = group.getKey();
                            ArrayList<QueuedWriteOperation> ops = group.getValue();
                            for (int start = 0; start < ops.size(); start += 128) {
                                int end = Math.min(ops.size(), start + 128);
                                List<QueuedWriteOperation> chunk = ops.subList(start, end);
                                ArrayList<String> keys = new ArrayList<>(1 + (chunk.size() * 3));
                                ArrayList<String> args = new ArrayList<>(1 + (chunk.size() * 3));
                                keys.add(statsKey);
                                args.add(Integer.toString(chunk.size()));
                                for (QueuedWriteOperation op : chunk) {
                                    keys.add(keyStrategy.compactionPendingKey(op.redisNamespace(), op.id()));
                                    keys.add(keyStrategy.compactionPayloadKey(op.redisNamespace(), op.id()));
                                    keys.add(keyStrategy.compactionStreamKey(
                                            config.compactionStreamKey(),
                                            op.redisNamespace(),
                                            op.id(),
                                            config.compactionShardCount()));
                                    args.add(op.redisNamespace());
                                    args.add(op.id());
                                    args.add(String.valueOf(op.version()));
                                }
                                dispatchedChunks.add(chunk);
                                chunkResponses.add(activePipe.fcall(batchFnName, keys, args));
                            }
                        }
                        for (Entry<String, ArrayList<StreamEntryID>> entry : ackIdsByStream.entrySet()) {
                            StreamEntryID[] ackIds = entry.getValue().toArray(StreamEntryID[]::new);
                            activePipe.xack(entry.getKey(), config.activeConsumerGroup(), ackIds);
                            activePipe.xdel(entry.getKey(), ackIds);
                        }
                        activePipe.sync();
                        for (int i = 0; i < chunkResponses.size(); i++) {
                            try {
                                chunkResponses.get(i).get();
                            } catch (RuntimeException compError) {
                                for (QueuedWriteOperation op : dispatchedChunks.get(i)) {
                                    completeCompaction(op);
                                }
                            }
                        }
                        if (crossSlotFallback != null) {
                            for (QueuedWriteOperation op : crossSlotFallback) {
                                completeCompaction(op);
                            }
                        }
                        return;
                    }
                    ArrayList<redis.clients.jedis.Response<Object>> compResponses = null;
                    if (batchableCompactions != null) {
                        compResponses = new ArrayList<>(batchableCompactions.size());
                        for (QueuedWriteOperation op : batchableCompactions) {
                            compResponses.add(
                                    activePipe.fcall(
                                            compactionFnName,
                                            List.of(
                                                    keyStrategy.compactionPendingKey(op.redisNamespace(), op.id()),
                                                    keyStrategy.compactionPayloadKey(op.redisNamespace(), op.id()),
                                                    keyStrategy.compactionStreamKey(
                                                            config.compactionStreamKey(),
                                                            op.redisNamespace(),
                                                            op.id(),
                                                            config.compactionShardCount()),
                                                    keyStrategy.compactionStatsKey(op.redisNamespace())),
                                            List.of(op.redisNamespace(), op.id(), String.valueOf(op.version()))));
                        }
                    }
                    for (Entry<String, ArrayList<StreamEntryID>> entry : ackIdsByStream.entrySet()) {
                        StreamEntryID[] ackIds = entry.getValue().toArray(StreamEntryID[]::new);
                        activePipe.xack(entry.getKey(), config.activeConsumerGroup(), ackIds);
                        activePipe.xdel(entry.getKey(), ackIds);
                    }
                    activePipe.sync();
                    if (compResponses != null) {
                        for (int i = 0; i < compResponses.size(); i++) {
                            try {
                                compResponses.get(i).get();
                            } catch (RuntimeException compError) {
                                completeCompaction(batchableCompactions.get(i));
                            }
                        }
                    }
                    return;
                }
            }
        }
        if (batchableCompactions != null) {
            if (batchCompactionSupported && batchableCompactions.size() > 1) {
                ArrayList<QueuedWriteOperation> fallbackOps = new ArrayList<>();
                LinkedHashMap<String, ArrayList<QueuedWriteOperation>> byStats =
                        groupCompactionsByStatsKey(batchableCompactions, jedis.clustered(), fallbackOps);
                for (Entry<String, ArrayList<QueuedWriteOperation>> group : byStats.entrySet()) {
                    String statsKey = group.getKey();
                    ArrayList<QueuedWriteOperation> ops = group.getValue();
                    for (int start = 0; start < ops.size(); start += 128) {
                        int end = Math.min(ops.size(), start + 128);
                        List<QueuedWriteOperation> chunk = ops.subList(start, end);
                        if (chunk.size() == 1) {
                            completeCompaction(chunk.get(0));
                            continue;
                        }
                        ArrayList<RedisFunctionExecutor.CompactionCompletion> items = new ArrayList<>(chunk.size());
                        for (QueuedWriteOperation op : chunk) {
                            items.add(new RedisFunctionExecutor.CompactionCompletion(
                                    keyStrategy.compactionPendingKey(op.redisNamespace(), op.id()),
                                    keyStrategy.compactionPayloadKey(op.redisNamespace(), op.id()),
                                    keyStrategy.compactionStreamKey(
                                            config.compactionStreamKey(),
                                            op.redisNamespace(),
                                            op.id(),
                                            config.compactionShardCount()),
                                    op.redisNamespace(),
                                    op.id(),
                                    op.version()));
                        }
                        try {
                            functionExecutor.compactionCompleteBatch(statsKey, items);
                        } catch (RuntimeException batchError) {
                            for (QueuedWriteOperation op : chunk) {
                                completeCompaction(op);
                            }
                        }
                    }
                }
                for (QueuedWriteOperation op : fallbackOps) {
                    completeCompaction(op);
                }
            } else {
                for (QueuedWriteOperation op : batchableCompactions) {
                    completeCompaction(op);
                }
            }
        }
        for (Entry<String, ArrayList<StreamEntryID>> entry : ackIdsByStream.entrySet()) {
            StreamEntryID[] ackIds = entry.getValue().toArray(StreamEntryID[]::new);
            jedis.commands().xack(entry.getKey(), config.activeConsumerGroup(), ackIds);
            jedis.commands().xdel(entry.getKey(), ackIds);
        }
    }

    private LinkedHashMap<String, ArrayList<QueuedWriteOperation>> groupCompactionsByStatsKey(
            List<QueuedWriteOperation> operations, boolean enforceSameSlot) {
        return groupCompactionsByStatsKey(operations, enforceSameSlot, null);
    }

    private LinkedHashMap<String, ArrayList<QueuedWriteOperation>> groupCompactionsByStatsKey(
            List<QueuedWriteOperation> operations,
            boolean enforceSameSlot,
            List<QueuedWriteOperation> crossSlotFallback) {
        LinkedHashMap<String, ArrayList<QueuedWriteOperation>> byStats = new LinkedHashMap<>();
        for (QueuedWriteOperation op : operations) {
            String statsKey = keyStrategy.compactionStatsKey(op.redisNamespace());
            if (enforceSameSlot) {
                int slot = redis.clients.jedis.util.JedisClusterCRC16.getSlot(statsKey);
                String pendingKey = keyStrategy.compactionPendingKey(op.redisNamespace(), op.id());
                String payloadKey = keyStrategy.compactionPayloadKey(op.redisNamespace(), op.id());
                String streamKey = keyStrategy.compactionStreamKey(
                        config.compactionStreamKey(), op.redisNamespace(), op.id(), config.compactionShardCount());
                if (redis.clients.jedis.util.JedisClusterCRC16.getSlot(pendingKey) != slot
                        || redis.clients.jedis.util.JedisClusterCRC16.getSlot(payloadKey) != slot
                        || redis.clients.jedis.util.JedisClusterCRC16.getSlot(streamKey) != slot) {
                    if (crossSlotFallback != null) {
                        crossSlotFallback.add(op);
                    }
                    continue;
                }
            }
            byStats.computeIfAbsent(statsKey, ignored -> new ArrayList<>()).add(op);
        }
        return byStats;
    }

    private void ackToken(String sourceStreamKey, StreamEntryID streamEntryID) {
        jedis.commands().xack(sourceStreamKey, config.activeConsumerGroup(), streamEntryID);
        jedis.commands().xdel(sourceStreamKey, streamEntryID);
    }

    private void completeCompaction(QueuedWriteOperation operation) {
        var generation=com.reactor.cachedb.core.protection.TenantWriteStampContext.current(operation);
        if(generation!=null){
            RedisGuardedCompaction.complete(jedis,keyStrategy,config,operation,generation);
            return;
        }
        String pendingKey =
                keyStrategy.compactionPendingKey(operation.redisNamespace(), operation.id());
        String payloadKey =
                keyStrategy.compactionPayloadKey(operation.redisNamespace(), operation.id());
        if (functionExecutor != null && functionExecutor.enabled()) {
            try {
                functionExecutor.compactionComplete(
                        pendingKey,
                        payloadKey,
                        keyStrategy.compactionStreamKey(
                                config.compactionStreamKey(),
                                operation.redisNamespace(),
                                operation.id(),
                                config.compactionShardCount()),
                        keyStrategy.compactionStatsKey(operation.redisNamespace()),
                        operation.redisNamespace(),
                        operation.id(),
                        operation.version());
                return;
            } catch (RuntimeException exception) {
                handleCompactionCompletionFailure(operation, exception);
                return;
            }
        }
        try {
            completeCompactionLocally(operation, pendingKey, payloadKey);
        } catch (RuntimeException exception) {
            handleCompactionCompletionFailure(operation, exception);
        }
    }

    private void handleCompactionCompletionFailure(
            QueuedWriteOperation operation, RuntimeException exception) {
        if (tryRequeueCompaction(operation, exception)) {
            return;
        }
        throw exception;
    }

    private void completeCompactionLocally(
            QueuedWriteOperation operation, String pendingKey, String payloadKey) {
        String pendingVersion = jedis.commands().get(pendingKey);
        if (pendingVersion == null) {
            long payloadRemoved = jedis.commands().del(payloadKey);
            if (payloadRemoved > 0) {
                jedis.commands()
                        .hincrBy(keyStrategy.compactionStatsKey(operation.redisNamespace()), "payloadCount", -payloadRemoved);
            }
            return;
        }
        long currentVersion = Long.parseLong(pendingVersion);
        if (currentVersion <= operation.version()) {
            long pendingRemoved = jedis.commands().del(pendingKey);
            long payloadRemoved = jedis.commands().del(payloadKey);
            if (pendingRemoved > 0) {
                jedis.commands()
                        .hincrBy(keyStrategy.compactionStatsKey(operation.redisNamespace()), "pendingCount", -pendingRemoved);
            }
            if (payloadRemoved > 0) {
                jedis.commands()
                        .hincrBy(keyStrategy.compactionStatsKey(operation.redisNamespace()), "payloadCount", -payloadRemoved);
            }
            return;
        }
        String targetCompactionStreamKey =
                keyStrategy.compactionStreamKey(
                        config.compactionStreamKey(),
                        operation.redisNamespace(),
                        operation.id(),
                        config.compactionShardCount());
        jedis.commands()
                .xadd(
                        targetCompactionStreamKey,
                        redis.clients.jedis.params.XAddParams.xAddParams(),
                        Map.of(
                                "namespace", operation.redisNamespace(),
                                "id", operation.id(),
                                "version", String.valueOf(currentVersion),
                                "entity", operation.entityName()));
    }

    private void requeueCompaction(QueuedWriteOperation operation) {
        String targetCompactionStreamKey =
                keyStrategy.compactionStreamKey(
                        config.compactionStreamKey(),
                        operation.redisNamespace(),
                        operation.id(),
                        config.compactionShardCount());
        jedis.commands()
                .xadd(
                        targetCompactionStreamKey,
                        redis.clients.jedis.params.XAddParams.xAddParams(),
                        Map.of(
                                "namespace", operation.redisNamespace(),
                                "id", operation.id(),
                                "version", String.valueOf(operation.version()),
                                "entity", operation.entityName()));
        retriedCount.incrementAndGet();
    }

    private boolean tryRequeueCompaction(QueuedWriteOperation operation, RuntimeException cause) {
        try {
            requeueCompaction(operation);
            return true;
        } catch (RuntimeException requeueFailure) {
            if (isTransientRedisTimeout(cause) || isTransientRedisTimeout(requeueFailure)) {
                return false;
            }
            captureError(requeueFailure);
            return false;
        }
    }

    private void deferAcknowledgement(PendingEntry pendingEntry, RuntimeException exception) {
        deferAcknowledgements(List.of(pendingEntry), exception);
    }

    private void deferAcknowledgements(
            List<PendingEntry> pendingEntries, RuntimeException exception) {
        if (!isTransientRedisTimeout(exception)) {
            captureError(exception);
        }
        for (PendingEntry pendingEntry : pendingEntries) {
            deferredAcknowledgements.offer(pendingEntry);
        }
    }

    private void drainDeferredAcknowledgements() {
        int budget = Math.max(1, config.batchSize());
        ArrayList<PendingEntry> batch = null;
        for (int processed = 0; processed < budget; processed++) {
            PendingEntry pendingEntry = deferredAcknowledgements.poll();
            if (pendingEntry == null) {
                break;
            }
            if (batch == null) {
                batch = new ArrayList<>(Math.min(budget, 64));
            }
            batch.add(pendingEntry);
        }
        if (batch == null || batch.isEmpty()) {
            return;
        }
        try {
            ackPendingEntries(batch);
        } catch (RuntimeException batchFailure) {
            for (int index = 0; index < batch.size(); index++) {
                PendingEntry pendingEntry = batch.get(index);
                try {
                    ackPendingEntry(pendingEntry);
                } catch (RuntimeException exception) {
                    for (int remaining = index; remaining < batch.size(); remaining++) {
                        deferredAcknowledgements.offer(batch.get(remaining));
                    }
                    if (!isTransientRedisTimeout(exception)) {
                        captureError(exception);
                    }
                    sleepQuietly(Math.max(50L, config.retryBackoffMillis()));
                    return;
                }
            }
        }
    }

    private WriteRetryPolicy resolveRetryPolicy(QueuedWriteOperation operation) {
        return RedisRetryPolicyResolver.resolve(
                config.maxFlushRetries(),
                config.retryBackoffMillis(),
                config.retryOverrides(),
                operation);
    }

    private void captureError(Exception exception) {
        WorkerErrorDetails details = WorkerErrorCapture.capture(exception);
        lastErrorAtEpochMillis.set(System.currentTimeMillis());
        lastErrorType.set(details.errorType());
        lastErrorMessage.set(details.errorMessage());
        lastErrorRootType.set(details.rootErrorType());
        lastErrorRootMessage.set(details.rootErrorMessage());
        lastErrorOrigin.set(details.origin());
        lastErrorStackTrace.set(details.stackTrace());
    }

    private boolean isStale(QueuedWriteOperation operation) {
        if (operation.atomicBatch()) return false;
        // Accepted Redis state is not a SQL checkpoint; PATCH depends on prior writes.
        long currentVersion =
                parseVersion(
                        jedis.commands()
                                .get(
                                        keyStrategy.durabilityKey(
                                                operation.redisNamespace(), operation.id())));
        return currentVersion > operation.version();
    }

    private long parseVersion(String rawVersion) {
        if (rawVersion == null || rawVersion.isBlank()) {
            return 0L;
        }
        try {
            return Long.parseLong(rawVersion);
        } catch (NumberFormatException exception) {
            return 0L;
        }
    }

    private List<Entry<String, List<StreamEntry>>> claimAbandonedEntries(String consumerName) {
        lastClaimAttemptAtEpochMillis.set(System.currentTimeMillis());
        List<String> keys = activeStreamKeys();
        if (keys.size() > 1) {
            AbstractPipeline pipe = null;
            try { pipe = jedis.pipeline(); } catch (UnsupportedOperationException ignored) { pipe = null; }
            if (pipe != null) {
                ArrayList<Response<Entry<StreamEntryID, List<StreamEntry>>>> resps = new ArrayList<>(keys.size());
                try (AbstractPipeline activePipe = pipe) {
                    for (int i = 0; i < keys.size(); i++) {
                        resps.add(activePipe.xautoclaim(
                                keys.get(i),
                                config.activeConsumerGroup(),
                                consumerName,
                                config.claimIdleMillis(),
                                ZERO_STREAM_ID,
                                claimParams));
                    }
                    activePipe.sync();
                } catch (UnsupportedOperationException ignored) {
                    resps = null;
                }
                if (resps != null) {
                    ArrayList<Entry<String, List<StreamEntry>>> responses = new ArrayList<>(keys.size());
                    for (int i = 0; i < keys.size(); i++) {
                        Entry<StreamEntryID, List<StreamEntry>> claimed;
                        try {
                            claimed = resps.get(i).get();
                        } catch (JedisDataException exception) {
                            if (isMissingConsumerGroup(exception)) {
                                ensureConsumerGroup();
                                return List.of();
                            }
                            throw exception;
                        }
                        List<StreamEntry> claimedEntries = claimed == null ? List.of() : claimed.getValue();
                        responses.add(Map.entry(keys.get(i), claimedEntries));
                        if (!claimedEntries.isEmpty()) {
                            claimedCount.addAndGet(claimedEntries.size());
                            pendingRecoveryCount.incrementAndGet();
                        }
                    }
                    return responses;
                }
            }
        }
        ArrayList<Entry<String, List<StreamEntry>>> responses = new ArrayList<>(keys.size());
        for (String streamKey : keys) {
            Entry<StreamEntryID, List<StreamEntry>> claimed;
            try {
                claimed =
                        jedis.commands()
                                .xautoclaim(
                                        streamKey,
                                        config.activeConsumerGroup(),
                                        consumerName,
                                        config.claimIdleMillis(),
                                        ZERO_STREAM_ID,
                                        claimParams);
            } catch (JedisDataException exception) {
                if (isMissingConsumerGroup(exception)) {
                    ensureConsumerGroup();
                    return List.of();
                }
                throw exception;
            }
            List<StreamEntry> claimedEntries = claimed == null ? List.of() : claimed.getValue();
            responses.add(Map.entry(streamKey, claimedEntries));
            if (!claimedEntries.isEmpty()) {
                claimedCount.addAndGet(claimedEntries.size());
                pendingRecoveryCount.incrementAndGet();
            }
        }
        return responses;
    }

    private boolean shouldAttemptClaim(long now) {
        long lastAttemptAt = lastClaimAttemptAtEpochMillis.get();
        long lastProgressAt = lastProgressAtEpochMillis.get();
        if (lastProgressAt > 0L && (now - lastProgressAt) < config.claimIdleMillis()) {
            return false;
        }
        if (lastAttemptAt == 0L) {
            return true;
        }
        // A startup claim can legitimately find entries that have not reached the
        // configured idle threshold yet. Retry when that threshold elapses instead
        // of imposing an unrelated 30-second recovery gap.
        long minimumInterval = Math.max(1L, config.claimIdleMillis());
        return (now - lastAttemptAt) >= minimumInterval;
    }

    private void markProgress(long now) {
        lastProgressAtEpochMillis.set(now);
    }

    private List<Entry<String, List<StreamEntry>>> readNewEntries(
            String consumerName, XReadGroupParams params) {
        if (jedis.clustered()) {
            List<Map<String, StreamEntryID>> slotGroups = clusteredSlotStreamGroups;
            if (slotGroups.isEmpty()) {
                return List.of();
            }
            // Single Cluster slot group: use blocking XREADGROUP directly (zero busy-polling).
            if (slotGroups.size() == 1) {
                try {
                    return jedis.commands().xreadGroup(
                            config.activeConsumerGroup(), consumerName, params, slotGroups.get(0));
                } catch (JedisDataException failure) {
                    if (!isMissingConsumerGroup(failure)) throw failure;
                    ensureConsumerGroup();
                    return List.of();
                }
            }
            int probes = Math.min(32, slotGroups.size());
            int startSlot = Math.floorMod(streamRoundRobin.getAndAdd(probes), slotGroups.size());
            XReadGroupParams slotReadParams = selectClusterNonBlockingReadParams();
            AbstractPipeline pipe = null;
            try { pipe = jedis.pipeline(); } catch (UnsupportedOperationException ignored) { pipe = null; }
            if (pipe != null) {
                ArrayList<Response<List<Entry<String, List<StreamEntry>>>>> resps = new ArrayList<>(probes);
                try (AbstractPipeline activePipe = pipe) {
                    for (int i = 0; i < probes; i++) {
                        Map<String, StreamEntryID> slotStreams = slotGroups.get((startSlot + i) % slotGroups.size());
                        resps.add(activePipe.xreadGroup(
                                config.activeConsumerGroup(), consumerName, slotReadParams, slotStreams));
                    }
                    activePipe.sync();
                } catch (UnsupportedOperationException ignored) {
                    resps = null;
                }
                if (resps != null) {
                    ArrayList<Entry<String, List<StreamEntry>>> combined = null;
                    boolean missingGroup = false;
                    for (int i = 0; i < resps.size(); i++) {
                        try {
                            List<Entry<String, List<StreamEntry>>> part = resps.get(i).get();
                            if (hasEntries(part)) {
                                if (combined == null) combined = new ArrayList<>(part.size());
                                combined.addAll(part);
                            }
                        } catch (JedisDataException failure) {
                            if (!isMissingConsumerGroup(failure)) throw failure;
                            missingGroup = true;
                        }
                    }
                    if (missingGroup) {
                        ensureConsumerGroup();
                    }
                    return combined == null ? List.of() : combined;
                }
            }
            // Fallback for transports without pipelined xreadGroup
            XReadGroupParams fallbackParams = selectNonBlockingReadParams();
            for (int i = 0; i < probes; i++) {
                Map<String, StreamEntryID> slotStreams = slotGroups.get((startSlot + i) % slotGroups.size());
                try {
                    var result = jedis.commands().xreadGroup(
                            config.activeConsumerGroup(), consumerName, fallbackParams, slotStreams);
                    if (hasEntries(result)) return result;
                } catch (JedisDataException failure) {
                    if (!isMissingConsumerGroup(failure)) throw failure;
                    ensureConsumerGroup();
                }
            }
            return List.of();
        }
        try {
            return jedis.commands()
                    .xreadGroup(config.activeConsumerGroup(), consumerName, params, standaloneStreamMap);
        } catch (JedisDataException exception) {
            if (isMissingConsumerGroup(exception)) {
                ensureConsumerGroup();
                return List.of();
            }
            throw exception;
        }
    }

    private boolean isMissingConsumerGroup(JedisDataException exception) {
        String message = exception.getMessage();
        return message != null && message.contains("NOGROUP");
    }

    private boolean isTransientRedisTimeout(RuntimeException exception) {
        return RedisTransientConnectionFailures.isTransient(exception);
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

    private void publishDeadLetter(
            StreamEntry entry, QueuedWriteOperation operation, Exception exception, int attempts) {
        boolean protectedWrite = mapper.protectedOperation(operation);
        exception = com.reactor.cachedb.core.crypto.EncryptedQueuedWrites.safeFailure(protectedWrite, exception);
        Map<String, String> fields = new java.util.LinkedHashMap<>(mapper.toBody(operation));
        if (!protectedWrite) for (Map.Entry<String, String> entryField : entry.getFields().entrySet()) {
            fields.putIfAbsent(entryField.getKey(), entryField.getValue());
        }
        WriteFailureDetails failureDetails = mapper.classifyFailure(operation, flusher, exception);
        fields.put("deadLetterReason", exception.getClass().getName());
        fields.put(
                "deadLetterMessage", exception.getMessage() == null ? "" : exception.getMessage());
        fields.put("deadLetterFailureCategory", failureDetails.category().name());
        fields.put("deadLetterSqlState", failureDetails.sqlState());
        fields.put("deadLetterRetryable", String.valueOf(failureDetails.retryable()));
        fields.put("deadLetterVendorCode", String.valueOf(failureDetails.vendorCode()));
        fields.put("deadLetterRootType", failureDetails.errorType());
        fields.put("deadLetterAttempts", String.valueOf(attempts));
        fields.put("deadLetterEntity", operation.entityName());
        var envelope=RedisQueuedGenerationCodec.decode(operation,fields);
        if(envelope.protectedEnvelope()){
            RedisQueueGenerationFence.publish(jedis,config.deadLetterStreamKey(),fields,envelope);
            if (config.deadLetterMaxLength() > 0) {
                jedis.commands()
                        .xtrim(config.deadLetterStreamKey(), config.deadLetterMaxLength(), true);
            }
        } else {
            var xaddParams = redis.clients.jedis.params.XAddParams.xAddParams();
            if (config.deadLetterMaxLength() > 0) {
                xaddParams.maxLen(config.deadLetterMaxLength()).approximateTrimming();
            }
            jedis.commands().xadd(config.deadLetterStreamKey(), xaddParams, fields);
        }
        deadLetterCount.incrementAndGet();
    }

    private void sleepQuietly(long sleepMillis) {
        if (sleepMillis <= 0) {
            return;
        }
        try {
            Thread.sleep(sleepMillis);
        } catch (InterruptedException interruptedException) {
            Thread.currentThread().interrupt();
        }
    }

    private ThreadFactory threadFactory(WriteBehindConfig config) {
        AtomicInteger counter = new AtomicInteger();
        return runnable -> {
            Thread thread =
                    new Thread(
                            runnable,
                            config.activeConsumerNamePrefix()
                                    + "-thread-"
                                    + counter.incrementAndGet());
            thread.setDaemon(config.daemonThreads());
            return thread;
        };
    }

    private ThreadFactory flushThreadFactory(WriteBehindConfig config) {
        AtomicInteger counter = new AtomicInteger();
        return runnable -> {
            Thread thread =
                    new Thread(
                            runnable,
                            config.activeConsumerNamePrefix()
                                    + "-flush-"
                                    + counter.incrementAndGet());
            thread.setDaemon(config.daemonThreads());
            return thread;
        };
    }

    @Override
    public void close() {
        running.set(false);
        executorService.shutdownNow();
        flushExecutorService.shutdownNow();
        try {
            executorService.awaitTermination(config.shutdownAwaitMillis(), TimeUnit.MILLISECONDS);
            flushExecutorService.awaitTermination(
                    config.shutdownAwaitMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException interruptedException) {
            Thread.currentThread().interrupt();
        }
    }

    public WriteBehindWorkerSnapshot snapshot() {
        return new WriteBehindWorkerSnapshot(
                flushedCount.get(),
                batchFlushCount.get(),
                batchFlushedOperationCount.get(),
                lastObservedBacklog.get(),
                lastAdaptiveBatchSize.get(),
                coalescedCount.get(),
                lastInFlightFlushGroups.get(),
                staleSkippedCount.get(),
                retriedCount.get(),
                deadLetterCount.get(),
                claimedCount.get(),
                pendingRecoveryCount.get(),
                lastErrorAtEpochMillis.get(),
                lastErrorType.get(),
                lastErrorMessage.get(),
                lastErrorRootType.get(),
                lastErrorRootMessage.get(),
                lastErrorOrigin.get(),
                lastErrorStackTrace.get());
    }

    private record PendingEntry(
            StreamEntry entry,
            QueuedWriteOperation operation,
            List<StreamEntryID> ackIds,
            boolean compacted,
            String sourceStreamKey,
            com.reactor.cachedb.core.protection.QueuedGenerationEnvelope generationEnvelope,
            boolean durabilityChecked) {
        private PendingEntry(StreamEntry entry,QueuedWriteOperation operation,List<StreamEntryID> ackIds,
                boolean compacted,String sourceStreamKey,
                com.reactor.cachedb.core.protection.QueuedGenerationEnvelope generationEnvelope) {
            this(entry, operation, ackIds, compacted, sourceStreamKey, generationEnvelope, false);
        }
        private PendingEntry(StreamEntry entry,QueuedWriteOperation operation,List<StreamEntryID> ackIds,
                boolean compacted,String sourceStreamKey) {
            this(entry,operation,ackIds,compacted,sourceStreamKey,
                    new com.reactor.cachedb.core.protection.QueuedGenerationEnvelope(operation,java.util.Map.of()), false);
        }
        private PendingEntry withDurabilityChecked() {
            return durabilityChecked ? this : new PendingEntry(
                    entry, operation, ackIds, compacted, sourceStreamKey, generationEnvelope, true);
        }
        private PendingEntry merge(PendingEntry newerEntry) {
            ArrayList<StreamEntryID> mergedAckIds =
                    new ArrayList<>(ackIds.size() + newerEntry.ackIds().size());
            mergedAckIds.addAll(ackIds);
            mergedAckIds.addAll(newerEntry.ackIds());
            if (newerEntry.operation().version() >= operation().version()) {
                return new PendingEntry(
                        newerEntry.entry(),
                        newerEntry.operation(),
                        List.copyOf(mergedAckIds),
                        compacted || newerEntry.compacted(),
                        newerEntry.sourceStreamKey(),newerEntry.generationEnvelope(),
                        durabilityChecked && newerEntry.durabilityChecked());
            }
            return new PendingEntry(
                    entry(),
                    operation(),
                    List.copyOf(mergedAckIds),
                    compacted || newerEntry.compacted(),
                    sourceStreamKey(),generationEnvelope(),
                    durabilityChecked && newerEntry.durabilityChecked());
        }
    }

    private record CompactionGenerationKey(String namespace,String id,String generation,String tenant,String scope){
        static CompactionGenerationKey of(String namespace,String id,Map<String,String> fields){
            return new CompactionGenerationKey(namespace,id,fields.get("tenantGeneration"),fields.get("tenantToken"),fields.get("generationScope"));
        }
    }

    private record CompactionStreamGenerationKey(
            String sourceStreamKey, String namespace, String id, String generation, String tenant, String scope) {
        static CompactionStreamGenerationKey of(
                String sourceStreamKey, String namespace, String id, Map<String, String> fields) {
            return new CompactionStreamGenerationKey(
                    sourceStreamKey,
                    namespace,
                    id,
                    fields.get("tenantGeneration"),
                    fields.get("tenantToken"),
                    fields.get("generationScope"));
        }
    }

    private record CompactionTokenGroup(
            String sourceStreamKey,
            StreamEntry entry,
            String namespace,
            String id,
            List<StreamEntryID> ackIds,
            long streamVersion) {
        private static CompactionTokenGroup initial(
                String sourceStreamKey, StreamEntry entry, String namespace, String id) {
            return new CompactionTokenGroup(
                    sourceStreamKey, entry, namespace, id, List.of(entry.getID()), parseStreamVersion(entry));
        }

        private CompactionTokenGroup merge(StreamEntry newerEntry) {
            ArrayList<StreamEntryID> mergedAckIds = new ArrayList<>(ackIds.size() + 1);
            mergedAckIds.addAll(ackIds);
            mergedAckIds.add(newerEntry.getID());
            long newerVersion = parseStreamVersion(newerEntry);
            if (newerVersion >= streamVersion) {
                return new CompactionTokenGroup(
                        sourceStreamKey, newerEntry, namespace, id, List.copyOf(mergedAckIds), newerVersion);
            }
            return new CompactionTokenGroup(
                    sourceStreamKey, entry, namespace, id, List.copyOf(mergedAckIds), streamVersion);
        }

        private static long parseStreamVersion(StreamEntry entry) {
            String rawVersion = entry.getFields().get("version");
            if (rawVersion == null || rawVersion.isBlank()) {
                return 0L;
            }
            try {
                return Long.parseLong(rawVersion);
            } catch (NumberFormatException ignored) {
                return 0L;
            }
        }
    }

    private record FlushGroupKey(
            String tableName,
            String idColumn,
            String versionColumn,
            String operationType,
            List<String> columns) {
        private static FlushGroupKey of(QueuedWriteOperation operation) {
            Map<String, String> cols = operation.columns();
            List<String> colNames = cols instanceof com.reactor.cachedb.core.model.IndexedColumnMap idx
                    && !idx.hasExtraColumns()
                    ? idx.columnNames()
                    : List.copyOf(cols.keySet());
            return new FlushGroupKey(
                    operation.tableName(),
                    operation.idColumn(),
                    operation.versionColumn(),
                    operation.type().name(),
                    colNames);
        }

        private static FlushGroupKey tableOrdered(String tableName) {
            return new FlushGroupKey(
                    tableName == null ? "__null__" : tableName,
                    "__ordered__",
                    "__ordered__",
                    "__ordered__",
                    List.of("__ordered__"));
        }

        private static FlushGroupKey singleGroup() {
            return new FlushGroupKey(
                    "__single__", "__single__", "__single__", "__single__", List.of("__single__"));
        }
    }

    private record StreamEntityKey(String sourceStreamKey, String namespace, String id) {
        private static StreamEntityKey of(String sourceStreamKey, QueuedWriteOperation operation) {
            return new StreamEntityKey(sourceStreamKey, operation.redisNamespace(), operation.id());
        }
    }

    private record EntityKey(String namespace, String id) {
        private static EntityKey of(String namespace, String id) {
            return new EntityKey(namespace, id);
        }

        private static EntityKey of(QueuedWriteOperation operation) {
            return new EntityKey(operation.redisNamespace(), operation.id());
        }
    }

    private record DependencyPartition(List<PendingEntry> ready, List<PendingEntry> blocked) {
        private static DependencyPartition empty() {
            return new DependencyPartition(List.of(), List.of());
        }
    }

    private record PendingEntryIdentity(String sourceStreamKey, StreamEntryID streamEntryId) {
        private static PendingEntryIdentity of(PendingEntry entry) {
            return new PendingEntryIdentity(entry.sourceStreamKey(), entry.entry().getID());
        }
    }
}
