package com.reactor.cachedb.spring.boot;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.reactor.cachedb.redis.JedisPooledOperations;
import com.reactor.cachedb.redis.RedisClientOperations;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redis.clients.jedis.JedisPooled;
import redis.clients.jedis.StreamEntryID;
import redis.clients.jedis.exceptions.JedisDataException;
import redis.clients.jedis.params.XAutoClaimParams;
import redis.clients.jedis.params.XReadGroupParams;
import redis.clients.jedis.resps.StreamEntry;

/**
 * Executes typed jobs through a Redis Stream consumer group. The command and its arguments remain
 * in Redis until a handler completes, so another pod can claim abandoned work. The legacy Supplier
 * API remains node-local by design.
 */
public final class CacheDistributedJobExecutor implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(CacheDistributedJobExecutor.class);
    private static final String FIELD_JOB_ID = "jobId";
    private static final String FIELD_ROUTE = "route";
    private static final String FIELD_PAYLOAD = "payloadJson";
    private static final String CLAIM_AND_START_SCRIPT = """
            local cur = redis.call('HMGET', KEYS[1], 'status', 'attempt', 'submittedAtEpochMillis', 'checkpointJson', 'traceMetadata')
            local st = cur[1]
            if st == 'COMPLETED' or st == 'FAILED' then
              return {'TERMINAL'}
            end
            local nextAttempt = (tonumber(cur[2]) or 0) + 1
            local submittedAt = cur[3] or ARGV[4]
            redis.call('HDEL', KEYS[1], 'resultJson', 'errorType', 'errorMessage')
            if not st then
              redis.call('HSET', KEYS[1],
                'jobId', ARGV[1], 'route', ARGV[2], 'status', 'RUNNING',
                'ownerInstanceId', ARGV[3], 'submittedAtEpochMillis', submittedAt,
                'attempt', tostring(nextAttempt), 'startedAtEpochMillis', ARGV[4],
                'payloadJson', ARGV[5])
            else
              redis.call('HSET', KEYS[1],
                'jobId', ARGV[1], 'route', ARGV[2], 'status', 'RUNNING',
                'ownerInstanceId', ARGV[3], 'submittedAtEpochMillis', submittedAt,
                'attempt', tostring(nextAttempt), 'startedAtEpochMillis', ARGV[4])
            end
            redis.call('EXPIRE', KEYS[1], tonumber(ARGV[6]))
            return {'STARTED', tostring(nextAttempt), submittedAt, cur[4] or '', cur[5] or ''}
            """;
    private static final String[] FIND_FIELDS = {
            FIELD_JOB_ID, FIELD_ROUTE, "status", "ownerInstanceId",
            "submittedAtEpochMillis", "startedAtEpochMillis", "finishedAtEpochMillis",
            "resultJson", "errorType", "errorMessage"
    };
    private static final String SUBMIT_ATOMIC_SCRIPT = """
            if redis.call('XLEN', KEYS[1]) >= tonumber(ARGV[1]) then return false end
            redis.call('HSET', KEYS[2], unpack(ARGV, 7))
            redis.call('PEXPIRE', KEYS[2], tonumber(ARGV[5]) * 1000)
            return redis.call('XADD', KEYS[1], '*', 'jobId', ARGV[2], 'route', ARGV[3], 'payloadJson', ARGV[4], 'traceMetadata', ARGV[6])
            """;
    private static final String ENQUEUE_IF_CAPACITY_SCRIPT =
            """
            if redis.call('XLEN', KEYS[1]) >= tonumber(ARGV[1]) then
                return false
            end
            return redis.call(
                'XADD', KEYS[1], '*',
                'jobId', ARGV[2],
                'route', ARGV[3],
                'payloadJson', ARGV[4], 'traceMetadata', ARGV[5] or ''
            )
            """;

    private final RedisClientOperations jedis;
    private final com.reactor.cachedb.core.trace.TraceContextPropagator trace;
    private final ObjectMapper objectMapper;
    private final String ownerInstanceId;
    private final String keyPrefix;
    private final String streamKey;
    private final String consumerGroup;
    private final int statusTtlSeconds;
    private final int maxResultBytes;
    private final long shutdownAwaitMillis;
    private final int queueCapacity;
    private final int defaultMaxAttempts;
    private final long claimIdleMillis;
    private final int pollBlockMillis;
    private final long retryBackoffMillis;
    private volatile ThreadPoolExecutor localExecutor;
    private final int workerCount;
    private final ExecutorService streamWorkers;
    private volatile ScheduledExecutorService heartbeatExecutor;
    private final Map<String, CacheDistributedJobHandler<?>> handlers;
    private final XReadGroupParams readGroupParams;
    private final XAutoClaimParams autoClaimParams = XAutoClaimParams.xAutoClaimParams().count(8);
    private final redis.clients.jedis.params.XClaimParams heartbeatClaimParams = redis.clients.jedis.params.XClaimParams.xClaimParams();
    private final Map<String, StreamEntryID> pollStreamMap;
    private final long claimIntervalNanos;
    private final long heartbeatIntervalMillis;
    private final ConcurrentHashMap<StreamEntryID, ActiveJob> activeJobs = new ConcurrentHashMap<>();
    private final java.util.concurrent.locks.ReentrantLock lifecycleLock = new java.util.concurrent.locks.ReentrantLock();
    private final java.util.concurrent.atomic.AtomicLong sharedNextClaimAtNanos = new java.util.concurrent.atomic.AtomicLong();
    private final AtomicBoolean running = new AtomicBoolean(true);

    private static final class ActiveJob {
        final StreamEntryID entryId;
        final String jobKey;
        volatile long nextRenewAtNanos;

        ActiveJob(StreamEntryID entryId, String jobKey, long nextRenewAtNanos) {
            this.entryId = entryId;
            this.jobKey = jobKey;
            this.nextRenewAtNanos = nextRenewAtNanos;
        }
    }

    public CacheDistributedJobExecutor(
            JedisPooled jedis,
            ObjectMapper objectMapper,
            String ownerInstanceId,
            CacheDbSpringProperties.JobExecutorProperties properties) {
        this(JedisPooledOperations.of(jedis), objectMapper, ownerInstanceId, properties);
    }

    public CacheDistributedJobExecutor(
            RedisClientOperations jedis,
            ObjectMapper objectMapper,
            String ownerInstanceId,
            CacheDbSpringProperties.JobExecutorProperties properties) {
        this(jedis, objectMapper, ownerInstanceId, properties, List.of());
    }

    public CacheDistributedJobExecutor(
            JedisPooled jedis,
            ObjectMapper objectMapper,
            String ownerInstanceId,
            CacheDbSpringProperties.JobExecutorProperties properties,
            Collection<? extends CacheDistributedJobHandler<?>> handlers) {
        this(JedisPooledOperations.of(jedis), objectMapper, ownerInstanceId, properties, handlers);
    }

    public CacheDistributedJobExecutor(
            RedisClientOperations jedis,
            ObjectMapper objectMapper,
            String ownerInstanceId,
            CacheDbSpringProperties.JobExecutorProperties properties,
            Collection<? extends CacheDistributedJobHandler<?>> handlers) {
        this(jedis, objectMapper, ownerInstanceId, properties, handlers, true);
    }

    public CacheDistributedJobExecutor(
            RedisClientOperations jedis, ObjectMapper objectMapper, String ownerInstanceId,
            CacheDbSpringProperties.JobExecutorProperties properties,
            Collection<? extends CacheDistributedJobHandler<?>> handlers, boolean consumeJobs) {
        this(jedis, objectMapper, ownerInstanceId, properties, handlers, consumeJobs,
                com.reactor.cachedb.core.trace.TraceContexts.threadLocal());
    }

    public CacheDistributedJobExecutor(
            RedisClientOperations jedis, ObjectMapper objectMapper, String ownerInstanceId,
            CacheDbSpringProperties.JobExecutorProperties properties,
            Collection<? extends CacheDistributedJobHandler<?>> handlers, boolean consumeJobs,
            com.reactor.cachedb.core.trace.TraceContextPropagator trace) {
        this.trace = Objects.requireNonNull(trace);
        this.jedis = Objects.requireNonNull(jedis, "jedis");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.ownerInstanceId = requireText(ownerInstanceId, "ownerInstanceId");
        Objects.requireNonNull(properties, "properties");
        this.keyPrefix = normalizePrefix(properties.getKeyPrefix());
        this.streamKey = keyPrefix + ":stream";
        this.consumerGroup = requireText(properties.getConsumerGroup(), "consumerGroup");
        this.statusTtlSeconds = Math.max(60, properties.getStatusTtlSeconds());
        this.maxResultBytes = Math.max(1_024, properties.getMaxResultBytes());
        this.shutdownAwaitMillis = Math.max(0L, properties.getShutdownAwaitMillis());
        this.queueCapacity = Math.max(1, properties.getQueueCapacity());
        this.defaultMaxAttempts = Math.max(1, properties.getMaxAttempts());
        this.claimIdleMillis = Math.max(1_000L, properties.getClaimIdleMillis());
        this.pollBlockMillis = Math.max(100, properties.getPollBlockMillis());
        this.retryBackoffMillis = Math.max(0L, properties.getRetryBackoffMillis());
        this.readGroupParams = XReadGroupParams.xReadGroupParams().count(1).block(pollBlockMillis);
        this.pollStreamMap = Map.of(streamKey, StreamEntryID.XREADGROUP_UNDELIVERED_ENTRY);
        this.heartbeatIntervalMillis = Math.max(500L, claimIdleMillis / 3L);
        this.claimIntervalNanos = TimeUnit.MILLISECONDS.toNanos(this.heartbeatIntervalMillis);
        int workers = Math.max(1, properties.getWorkerThreads());
        this.workerCount = workers;
        this.handlers = handlerMap(handlers);
        if (this.handlers.isEmpty() || !consumeJobs) {
            this.streamWorkers = null;
        } else {
            ensureConsumerGroup();
            this.streamWorkers =
                    Executors.newFixedThreadPool(
                            workers,
                            runnable ->
                                    daemonThread(
                                            runnable, "cachedb-job-worker-" + ownerInstanceId));
            for (int index = 0; index < workers; index++) {
                this.streamWorkers.execute(this::workerLoop);
            }
        }
    }

    private ThreadPoolExecutor localExecutor() {
        ThreadPoolExecutor existing = this.localExecutor;
        if (existing != null && running.get()) {
            return existing;
        }
        lifecycleLock.lock();
        try {
            if (!running.get()) throw new RejectedExecutionException("Job executor is closed");
            if (localExecutor == null) localExecutor = new ThreadPoolExecutor(
                    workerCount, workerCount, 0L, TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(queueCapacity),
                    task -> daemonThread(task, "cachedb-local-job-" + ownerInstanceId),
                    new ThreadPoolExecutor.AbortPolicy());
            return localExecutor;
        } finally {
            lifecycleLock.unlock();
        }
    }

    private ScheduledExecutorService heartbeatExecutor() {
        ScheduledExecutorService existing = this.heartbeatExecutor;
        if (existing != null && running.get()) {
            return existing;
        }
        lifecycleLock.lock();
        try {
            if (!running.get()) throw new RejectedExecutionException("Job executor is closed");
            if (heartbeatExecutor == null) {
                ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(
                        task -> daemonThread(task, "cachedb-job-heartbeat-" + ownerInstanceId));
                long tickMillis = Math.max(100L, Math.min(heartbeatIntervalMillis, 500L));
                exec.scheduleAtFixedRate(this::heartbeatTick, tickMillis, tickMillis, TimeUnit.MILLISECONDS);
                heartbeatExecutor = exec;
            }
            return heartbeatExecutor;
        } finally {
            lifecycleLock.unlock();
        }
    }

    private void heartbeatTick() {
        if (!running.get() || activeJobs.isEmpty()) {
            return;
        }
        long nowNanos = System.nanoTime();
        long intervalNanos = TimeUnit.MILLISECONDS.toNanos(heartbeatIntervalMillis);
        java.util.ArrayList<ActiveJob> due = null;
        for (ActiveJob job : activeJobs.values()) {
            if (nowNanos >= job.nextRenewAtNanos) {
                if (due == null) {
                    due = new java.util.ArrayList<>(activeJobs.size());
                }
                due.add(job);
            }
        }
        if (due == null) {
            return;
        }
        String nowStr = Long.toString(Instant.now().toEpochMilli());
        StreamEntryID[] dueIds = new StreamEntryID[due.size()];
        for (int i = 0; i < due.size(); i++) {
            dueIds[i] = due.get(i).entryId;
        }
        try {
            var pipe = tryPipeline();
            if (pipe != null) {
                try (pipe) {
                    pipe.xclaimJustId(
                            streamKey,
                            consumerGroup,
                            ownerInstanceId,
                            0L,
                            heartbeatClaimParams,
                            dueIds);
                    for (int i = 0; i < due.size(); i++) {
                        ActiveJob job = due.get(i);
                        pipe.hset(job.jobKey, "heartbeatAtEpochMillis", nowStr);
                        pipe.expire(job.jobKey, statusTtlSeconds);
                    }
                    pipe.sync();
                }
            } else {
                jedis.commands()
                        .xclaimJustId(
                                streamKey,
                                consumerGroup,
                                ownerInstanceId,
                                0L,
                                heartbeatClaimParams,
                                dueIds);
                for (int i = 0; i < due.size(); i++) {
                    ActiveJob job = due.get(i);
                    jedis.commands().hset(job.jobKey, Map.of("heartbeatAtEpochMillis", nowStr));
                    jedis.commands().expire(job.jobKey, statusTtlSeconds);
                }
            }
            long nextDue = System.nanoTime() + intervalNanos;
            for (int i = 0; i < due.size(); i++) {
                due.get(i).nextRenewAtNanos = nextDue;
            }
        } catch (RuntimeException exception) {
            LOGGER.warn("Could not renew distributed job heartbeats (count={})", due.size(), exception);
        }
    }

    /**
     * Submits a durable typed command. A handler with the same route must be registered on every
     * pod that participates in the consumer group.
     */
    public CacheDistributedJobSnapshot submit(String route, Object arguments) {
        String normalizedRoute = requireText(route, "route");
        CacheDistributedJobHandler<?> handler = handlers.get(normalizedRoute);
        if (handler == null) {
            throw new IllegalArgumentException(
                    "No distributed job handler is registered for route=" + normalizedRoute);
        }
        handler.definition().requireArguments(arguments);
        String payloadJson = writeArguments(handler, arguments);
        String jobId = UUID.randomUUID().toString();
        long submittedAt = Instant.now().toEpochMilli();
        CacheDistributedJobSnapshot queued = queued(jobId, normalizedRoute, submittedAt);
        String traceMetadata = com.reactor.cachedb.core.trace.TraceMetadataCodec.encode(trace.capture());
        if (!jedis.clustered() || redis.clients.jedis.util.JedisClusterCRC16.getSlot(streamKey)
                == redis.clients.jedis.util.JedisClusterCRC16.getSlot(key(jobId))) {
            List<String> args = new java.util.ArrayList<>(List.of(
                    Integer.toString(queueCapacity), jobId, normalizedRoute, payloadJson,
                    Integer.toString(statusTtlSeconds),
                    traceMetadata,
                    FIELD_JOB_ID, jobId, FIELD_ROUTE, normalizedRoute,
                    "status", queued.status().name(), "ownerInstanceId", queued.ownerInstanceId(),
                    "submittedAtEpochMillis", Long.toString(submittedAt), "attempt", "0",
                    FIELD_PAYLOAD, payloadJson, "traceMetadata", traceMetadata));
            Object accepted = jedis.eval(SUBMIT_ATOMIC_SCRIPT, List.of(streamKey, key(jobId)), args);
            if (accepted == null) throw queueFull();
            return queued;
        }
        try {
            try (var pipeline = jedis.pipeline()) {
                pipeline.hset(key(jobId), Map.of(
                        FIELD_JOB_ID, jobId, FIELD_ROUTE, normalizedRoute,
                        "status", queued.status().name(), "ownerInstanceId", queued.ownerInstanceId(),
                        "submittedAtEpochMillis", Long.toString(submittedAt), "attempt", "0",
                        FIELD_PAYLOAD, payloadJson, "traceMetadata", traceMetadata));
                pipeline.expire(key(jobId), statusTtlSeconds);
                pipeline.sync();
            }
            Object streamEntryId =
                    jedis.eval(
                            ENQUEUE_IF_CAPACITY_SCRIPT,
                            List.of(streamKey),
                            List.of(
                                    Integer.toString(queueCapacity),
                                    jobId,
                                    normalizedRoute,
                                    payloadJson, traceMetadata));
            if (streamEntryId == null) {
                throw queueFull();
            }
            return queued;
        } catch (RuntimeException exception) {
            try { jedis.commands().del(key(jobId)); }
            catch (RuntimeException cleanupFailure) { exception.addSuppressed(cleanupFailure); }
            throw exception;
        }
    }

    public <A> CacheDistributedJobSnapshot submit(
            CacheDistributedJobDefinition<A> definition, A arguments) {
        CacheDistributedJobDefinition<A> resolved =
                Objects.requireNonNull(definition, "definition");
        A typedArguments = resolved.requireArguments(arguments);
        CacheDistributedJobHandler<?> handler = handlers.get(resolved.route());
        if (handler == null) {
            throw new IllegalArgumentException(
                    "No distributed job handler is registered for route=" + resolved.route());
        }
        if (!handler.definition().argumentType().equals(resolved.argumentType())) {
            throw new IllegalArgumentException(
                    "Distributed job definition for route="
                            + resolved.route()
                            + " does not match the registered handler argument type");
        }
        return submit(resolved.route(), typedArguments);
    }

    /**
     * Compatibility surface for in-process work. This overload cannot fail over to another pod
     * because a Java closure cannot be serialized safely.
     */
    @Deprecated(since = "0.6.0", forRemoval = false)
    public CacheDistributedJobSnapshot submit(String route, Supplier<?> operation) {
        Objects.requireNonNull(operation, "operation");
        var traceMetadata = com.reactor.cachedb.core.trace.TraceContexts.boundedCopy(trace.capture());
        String normalizedRoute = requireText(route, "route");
        String jobId = UUID.randomUUID().toString();
        long submittedAt = Instant.now().toEpochMilli();
        CacheDistributedJobSnapshot queued = queued(jobId, normalizedRoute, submittedAt);
        store(queued, null, null, 0, null);
        try {
            localExecutor().execute(() -> {
                try (var scope = trace.restore(traceMetadata)) { runLocal(queued, operation); }
            });
        } catch (RejectedExecutionException exception) {
            jedis.commands().del(key(jobId));
            throw queueFull();
        }
        return queued;
    }

    public Optional<CacheDistributedJobSnapshot> find(String jobId) {
        if (jobId == null || jobId.isBlank()) {
            return Optional.empty();
        }
        String redisKey = key(jobId.trim());
        List<String> values = jedis.commands().hmget(redisKey, FIND_FIELDS);
        if (values != null && values.size() == FIND_FIELDS.length) {
            if (values.get(2) == null) {
                return Optional.empty();
            }
            LinkedHashMap<String, String> fields = LinkedHashMap.newLinkedHashMap(FIND_FIELDS.length);
            for (int i = 0; i < FIND_FIELDS.length; i++) {
                String v = values.get(i);
                if (v != null) {
                    fields.put(FIND_FIELDS[i], v);
                }
            }
            return Optional.of(fromFields(fields));
        }
        Map<String, String> fields = jedis.commands().hgetAll(redisKey);
        return fields == null || fields.isEmpty()
                ? Optional.empty()
                : Optional.of(fromFields(fields));
    }

    @Override
    public void close() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        ScheduledExecutorService heartbeat;
        ThreadPoolExecutor local;
        lifecycleLock.lock();
        try {
            heartbeat = heartbeatExecutor;
            local = localExecutor;
        } finally {
            lifecycleLock.unlock();
        }
        shutdown(streamWorkers, true);
        shutdown(heartbeat, true);
        shutdown(local, true);
    }

    private void workerLoop() {
        while (running.get() && !Thread.currentThread().isInterrupted()) {
            try {
                long now = System.nanoTime();
                long scheduled = sharedNextClaimAtNanos.get();
                if (now >= scheduled && sharedNextClaimAtNanos.compareAndSet(scheduled, now + claimIntervalNanos)) {
                    List<StreamEntry> claimed = claimAbandoned();
                    if (!claimed.isEmpty()) {
                        if (claimed.size() >= 8) {
                            sharedNextClaimAtNanos.set(0L);
                        }
                        if (claimed.size() > 1) {
                            // Pre-register all claimed entries so queued jobs receive heartbeats while earlier jobs run.
                            heartbeatExecutor();
                            long renewAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(heartbeatIntervalMillis);
                            java.util.ArrayList<ActiveJob> preRegistered = new java.util.ArrayList<>(claimed.size());
                            for (StreamEntry claimedEntry : claimed) {
                                String cid = claimedEntry.getFields().get(FIELD_JOB_ID);
                                if (cid != null) {
                                    ActiveJob pre = new ActiveJob(claimedEntry.getID(), key(cid), renewAt);
                                    activeJobs.put(claimedEntry.getID(), pre);
                                    preRegistered.add(pre);
                                }
                            }
                            try {
                                for (StreamEntry claimedEntry : claimed) {
                                    processEntry(claimedEntry);
                                }
                            } finally {
                                for (ActiveJob pre : preRegistered) {
                                    activeJobs.remove(pre.entryId, pre);
                                }
                            }
                        } else {
                            processEntry(claimed.get(0));
                        }
                        continue;
                    }
                }
                var streams =
                        jedis.commands()
                                .xreadGroup(
                                        consumerGroup,
                                        ownerInstanceId,
                                        readGroupParams,
                                        pollStreamMap);
                if (streams == null) {
                    continue;
                }
                streams.forEach(stream -> stream.getValue().forEach(this::processEntry));
            } catch (RuntimeException exception) {
                if (running.get()) {
                    LOGGER.warn(
                            "CacheDB distributed job worker failed; polling will retry", exception);
                    sleep(Math.max(100L, retryBackoffMillis));
                }
            }
        }
    }

    private List<StreamEntry> claimAbandoned() {
        var claimed =
                jedis.commands()
                        .xautoclaim(
                                streamKey,
                                consumerGroup,
                                ownerInstanceId,
                                claimIdleMillis,
                                StreamEntryID.MINIMUM_ID,
                                autoClaimParams);
        return claimed == null || claimed.getValue() == null ? List.of() : claimed.getValue();
    }

    private void processEntry(StreamEntry entry) {
        Map<String, String> fields = entry.getFields();
        String jobId = fields.get(FIELD_JOB_ID);
        String route = fields.get(FIELD_ROUTE);
        String payloadJson = fields.get(FIELD_PAYLOAD);
        if (jobId == null || route == null || payloadJson == null) {
            terminalFailure(
                    entry,
                    jobId,
                    route,
                    "InvalidJobCommand",
                    "Stored job command is incomplete",
                    1);
            return;
        }
        String jobKey = key(jobId);
        CacheDistributedJobHandler<?> handler = handlers.get(route);
        int attempt;
        long submittedAt;
        long startedAt = Instant.now().toEpochMilli();
        String checkpointJson;
        String storedTrace;
        boolean atomicClaimed = false;
        if (handler != null) {
            try {
                Object evalResult = jedis.eval(
                        CLAIM_AND_START_SCRIPT,
                        List.of(jobKey),
                        List.of(
                                jobId,
                                route,
                                ownerInstanceId,
                                Long.toString(startedAt),
                                payloadJson,
                                Integer.toString(statusTtlSeconds)));
                if (evalResult instanceof List<?> list && !list.isEmpty()) {
                    String tag = String.valueOf(list.get(0));
                    if ("TERMINAL".equals(tag)) {
                        acknowledge(entry);
                        return;
                    }
                    if ("STARTED".equals(tag) && list.size() >= 5) {
                        attempt = parseInt(String.valueOf(list.get(1)), 1);
                        submittedAt = parseLong(String.valueOf(list.get(2)), startedAt);
                        String cp = list.get(3) == null ? "" : String.valueOf(list.get(3));
                        String tr = list.get(4) == null ? "" : String.valueOf(list.get(4));
                        checkpointJson = cp.isEmpty() ? null : cp;
                        storedTrace = tr.isEmpty() ? null : tr;
                        atomicClaimed = true;
                    } else {
                        attempt = 0;
                        submittedAt = startedAt;
                        checkpointJson = null;
                        storedTrace = null;
                    }
                } else {
                    attempt = 0;
                    submittedAt = startedAt;
                    checkpointJson = null;
                    storedTrace = null;
                }
            } catch (UnsupportedOperationException fallback) {
                attempt = 0;
                submittedAt = startedAt;
                checkpointJson = null;
                storedTrace = null;
            }
        } else {
            attempt = 0;
            submittedAt = startedAt;
            checkpointJson = null;
            storedTrace = null;
        }
        if (!atomicClaimed) {
            // 5-field HMGET skips downloading payloadJson/resultJson/error fields; falls back to HGETALL for sparse test mocks.
            String existingStatus;
            String attemptStr;
            String submittedAtStr;
            List<String> meta = jedis.commands().hmget(
                    jobKey, "status", "attempt", "submittedAtEpochMillis", "checkpointJson", "traceMetadata");
            if (meta != null && meta.size() == 5) {
                existingStatus = meta.get(0);
                attemptStr = meta.get(1);
                submittedAtStr = meta.get(2);
                checkpointJson = meta.get(3);
                storedTrace = meta.get(4);
            } else {
                Map<String, String> storedFields = jedis.commands().hgetAll(jobKey);
                if (storedFields == null) {
                    storedFields = Map.of();
                }
                existingStatus = storedFields.get("status");
                attemptStr = storedFields.get("attempt");
                submittedAtStr = storedFields.get("submittedAtEpochMillis");
                checkpointJson = storedFields.get("checkpointJson");
                storedTrace = storedFields.get("traceMetadata");
            }
            if (existingStatus != null && isTerminalStatusName(existingStatus)) {
                acknowledge(entry);
                return;
            }
            if (handler == null) {
                Map<String, String> fallback = new LinkedHashMap<>(4);
                if (submittedAtStr != null) fallback.put("submittedAtEpochMillis", submittedAtStr);
                if (checkpointJson != null) fallback.put("checkpointJson", checkpointJson);
                if (existingStatus == null) fallback.put(FIELD_PAYLOAD, payloadJson);
                terminalFailure(
                        entry,
                        jobId,
                        route,
                        "MissingHandler",
                        "No handler is registered for route=" + route,
                        1,
                        fallback);
                return;
            }
            attempt = parseInt(attemptStr, 0) + 1;
            submittedAt = parseLong(submittedAtStr, startedAt);
            CacheDistributedJobSnapshot runningSnapshot =
                    new CacheDistributedJobSnapshot(
                            jobId,
                            route,
                            CacheDistributedJobState.RUNNING,
                            ownerInstanceId,
                            submittedAt,
                            startedAt,
                            null,
                            null,
                            null);
            // payloadJson is immutable once written at submit(); only rewrite if the hash expired/was absent.
            store(runningSnapshot, null, existingStatus == null ? payloadJson : null, attempt, null);
        }
        heartbeatExecutor();
        ActiveJob active = new ActiveJob(
                entry.getID(), jobKey, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(heartbeatIntervalMillis));
        activeJobs.put(entry.getID(), active);
        try (var scope = trace.restore(com.reactor.cachedb.core.trace.TraceMetadataCodec.decode(
                storedTrace != null ? storedTrace : fields.get("traceMetadata")))) {
            Object result =
                    execute(handler, payloadJson, new RedisJobContext(jobId, route, attempt, checkpointJson));
            String resultJson = writeJson(result);
            requireResultSize(resultJson);
            // Fuse COMPLETED HSET/EXPIRE + XACK/XDEL into a single pipeline RTT without resending payloadJson.
            storeAndAcknowledge(
                    entry,
                    new CacheDistributedJobSnapshot(
                            jobId,
                            route,
                            CacheDistributedJobState.COMPLETED,
                            ownerInstanceId,
                            submittedAt,
                            startedAt,
                            Instant.now().toEpochMilli(),
                            null,
                            null),
                    resultJson,
                    null,
                    attempt,
                    null);
        } catch (RuntimeException | JsonProcessingException exception) {
            if (attempt < defaultMaxAttempts && running.get()) {
                LOGGER.warn(
                        "CacheDB job {} failed on attempt {}; it remains pending for another claim",
                        jobId,
                        attempt,
                        exception);
                store(
                        new CacheDistributedJobSnapshot(
                                jobId,
                                route,
                                CacheDistributedJobState.QUEUED,
                                ownerInstanceId,
                                submittedAt,
                                startedAt,
                                null,
                                null,
                                new CacheDistributedJobSnapshot.JobError(
                                        exception.getClass().getSimpleName(),
                                        "Attempt "
                                                + attempt
                                                + " failed; the command will be reclaimed")),
                        null,
                        null,
                        attempt,
                        null);
                sleep(retryBackoffMillis);
            } else {
                // Already have submittedAt/startedAt/checkpointJson and payloadJson is already persisted in Redis.
                storeAndAcknowledge(
                        entry,
                        new CacheDistributedJobSnapshot(
                                jobId,
                                route,
                                CacheDistributedJobState.FAILED,
                                ownerInstanceId,
                                submittedAt,
                                startedAt,
                                Instant.now().toEpochMilli(),
                                null,
                                new CacheDistributedJobSnapshot.JobError(
                                        exception.getClass().getSimpleName(),
                                        "Job failed after "
                                                + attempt
                                                + " attempt(s); inspect logs using jobId="
                                                + jobId)),
                        null,
                        null,
                        attempt,
                        checkpointJson);
            }
        } finally {
            activeJobs.remove(entry.getID(), active);
        }
    }

    private void terminalFailure(
            StreamEntry entry,
            String jobId,
            String route,
            String errorType,
            String message,
            int attempt) {
        String safeJobId = jobId == null ? "unknown-" + entry.getID() : jobId;
        Map<String, String> stored = jedis.commands().hgetAll(key(safeJobId));
        terminalFailure(entry, jobId, route, errorType, message, attempt, stored == null ? Map.of() : stored);
    }

    private void terminalFailure(
            StreamEntry entry,
            String jobId,
            String route,
            String errorType,
            String message,
            int attempt,
            Map<String, String> stored) {
        String safeJobId = jobId == null ? "unknown-" + entry.getID() : jobId;
        String safeRoute = route == null ? "unknown" : route;
        long submittedAt =
                parseLong(stored.get("submittedAtEpochMillis"), Instant.now().toEpochMilli());
        storeAndAcknowledge(
                entry,
                new CacheDistributedJobSnapshot(
                        safeJobId,
                        safeRoute,
                        CacheDistributedJobState.FAILED,
                        ownerInstanceId,
                        submittedAt,
                        parseNullableLong(stored.get("startedAtEpochMillis")),
                        Instant.now().toEpochMilli(),
                        null,
                        new CacheDistributedJobSnapshot.JobError(errorType, message)),
                null,
                stored.get(FIELD_PAYLOAD),
                attempt,
                stored.get("checkpointJson"));
    }

    private void storeAndAcknowledge(
            StreamEntry entry,
            CacheDistributedJobSnapshot snapshot,
            String resultJson,
            String payloadJson,
            int attempt,
            String checkpointJson) {
        LinkedHashMap<String, String> fields = buildStatusFields(snapshot, resultJson, payloadJson, attempt, checkpointJson);
        String redisKey = key(snapshot.jobId());
        var pipe = tryPipeline();
        if (pipe != null) {
            try (pipe) {
                pipe.hdel(redisKey, "resultJson", "errorType", "errorMessage");
                pipe.hset(redisKey, fields);
                pipe.expire(redisKey, statusTtlSeconds);
                pipe.xack(streamKey, consumerGroup, entry.getID());
                pipe.xdel(streamKey, entry.getID());
                pipe.sync();
                return;
            }
        }
        jedis.commands().hdel(redisKey, "resultJson", "errorType", "errorMessage");
        jedis.commands().hset(redisKey, fields);
        jedis.commands().expire(redisKey, statusTtlSeconds);
        jedis.commands().xack(streamKey, consumerGroup, entry.getID());
        jedis.commands().xdel(streamKey, entry.getID());
    }

    private void acknowledge(StreamEntry entry) {
        var pipe = tryPipeline();
        if (pipe != null) {
            try (pipe) {
                pipe.xack(streamKey, consumerGroup, entry.getID());
                pipe.xdel(streamKey, entry.getID());
                pipe.sync();
                return;
            }
        }
        jedis.commands().xack(streamKey, consumerGroup, entry.getID());
        jedis.commands().xdel(streamKey, entry.getID());
    }

    private redis.clients.jedis.AbstractPipeline tryPipeline() {
        try {
            return jedis.pipeline();
        } catch (UnsupportedOperationException fallback) {
            return null;
        }
    }

    private void runLocal(CacheDistributedJobSnapshot queued, Supplier<?> operation) {
        long startedAt = Instant.now().toEpochMilli();
        store(
                new CacheDistributedJobSnapshot(
                        queued.jobId(),
                        queued.route(),
                        CacheDistributedJobState.RUNNING,
                        ownerInstanceId,
                        queued.submittedAtEpochMillis(),
                        startedAt,
                        null,
                        null,
                        null),
                null,
                null,
                1,
                null);
        try {
            String resultJson = writeJson(operation.get());
            requireResultSize(resultJson);
            store(
                    new CacheDistributedJobSnapshot(
                            queued.jobId(),
                            queued.route(),
                            CacheDistributedJobState.COMPLETED,
                            ownerInstanceId,
                            queued.submittedAtEpochMillis(),
                            startedAt,
                            Instant.now().toEpochMilli(),
                            null,
                            null),
                    resultJson,
                    null,
                    1,
                    null);
        } catch (RuntimeException exception) {
            LOGGER.error(
                    "Node-local job {} failed for route {}",
                    queued.jobId(),
                    queued.route(),
                    exception);
            store(
                    new CacheDistributedJobSnapshot(
                            queued.jobId(),
                            queued.route(),
                            CacheDistributedJobState.FAILED,
                            ownerInstanceId,
                            queued.submittedAtEpochMillis(),
                            startedAt,
                            Instant.now().toEpochMilli(),
                            null,
                            new CacheDistributedJobSnapshot.JobError(
                                    exception.getClass().getSimpleName(),
                                    "Job failed; inspect server logs using jobId="
                                            + queued.jobId())),
                    null,
                    null,
                    1,
                    null);
        }
    }

    private void store(
            CacheDistributedJobSnapshot snapshot,
            String resultJson,
            String payloadJson,
            int attempt,
            String checkpointJson) {
        LinkedHashMap<String, String> fields = buildStatusFields(snapshot, resultJson, payloadJson, attempt, checkpointJson);
        String redisKey = key(snapshot.jobId());
        var pipe = tryPipeline();
        if (pipe != null) {
            try (pipe) {
                pipe.hdel(redisKey, "resultJson", "errorType", "errorMessage");
                pipe.hset(redisKey, fields);
                pipe.expire(redisKey, statusTtlSeconds);
                pipe.sync();
                return;
            }
        }
        jedis.commands().hdel(redisKey, "resultJson", "errorType", "errorMessage");
        jedis.commands().hset(redisKey, fields);
        jedis.commands().expire(redisKey, statusTtlSeconds);
    }

    private LinkedHashMap<String, String> buildStatusFields(
            CacheDistributedJobSnapshot snapshot,
            String resultJson,
            String payloadJson,
            int attempt,
            String checkpointJson) {
        LinkedHashMap<String, String> fields = LinkedHashMap.newLinkedHashMap(12);
        fields.put(FIELD_JOB_ID, snapshot.jobId());
        fields.put(FIELD_ROUTE, snapshot.route());
        fields.put("status", snapshot.status().name());
        fields.put("ownerInstanceId", snapshot.ownerInstanceId());
        fields.put("submittedAtEpochMillis", Long.toString(snapshot.submittedAtEpochMillis()));
        fields.put("attempt", Integer.toString(Math.max(0, attempt)));
        putLong(fields, "startedAtEpochMillis", snapshot.startedAtEpochMillis());
        putLong(fields, "finishedAtEpochMillis", snapshot.finishedAtEpochMillis());
        putText(fields, "resultJson", resultJson);
        putText(fields, FIELD_PAYLOAD, payloadJson);
        putText(fields, "checkpointJson", checkpointJson);
        if (snapshot.error() != null) {
            fields.put("errorType", snapshot.error().type());
            fields.put("errorMessage", snapshot.error().message());
        }
        return fields;
    }

    private CacheDistributedJobSnapshot fromFields(Map<String, String> fields) {
        JsonNode result = readTree(fields.get("resultJson"));
        CacheDistributedJobSnapshot.JobError error =
                fields.containsKey("errorType")
                        ? new CacheDistributedJobSnapshot.JobError(
                                fields.get("errorType"), fields.get("errorMessage"))
                        : null;
        return new CacheDistributedJobSnapshot(
                fields.get(FIELD_JOB_ID),
                fields.get(FIELD_ROUTE),
                CacheDistributedJobState.valueOf(fields.get("status")),
                fields.getOrDefault("ownerInstanceId", "unknown"),
                parseLong(fields.get("submittedAtEpochMillis"), 0L),
                parseNullableLong(fields.get("startedAtEpochMillis")),
                parseNullableLong(fields.get("finishedAtEpochMillis")),
                result,
                error);
    }

    private void ensureConsumerGroup() {
        try {
            jedis.commands()
                    .xgroupCreate(streamKey, consumerGroup, new StreamEntryID(0L, 0L), true);
        } catch (JedisDataException exception) {
            if (exception.getMessage() == null || !exception.getMessage().contains("BUSYGROUP")) {
                throw exception;
            }
        }
    }

    private Map<String, CacheDistributedJobHandler<?>> handlerMap(
            Collection<? extends CacheDistributedJobHandler<?>> candidates) {
        Map<String, CacheDistributedJobHandler<?>> result = new ConcurrentHashMap<>();
        for (CacheDistributedJobHandler<?> handler : candidates) {
            CacheDistributedJobDefinition<?> definition =
                    Objects.requireNonNull(handler.definition(), "handler.definition");
            String route = definition.route();
            CacheDistributedJobHandler<?> previous = result.putIfAbsent(route, handler);
            if (previous != null) {
                throw new IllegalStateException(
                        "Multiple distributed job handlers use route=" + route);
            }
        }
        return Map.copyOf(result);
    }

    @SuppressWarnings("unchecked")
    private <A> Object execute(
            CacheDistributedJobHandler<?> rawHandler,
            String payloadJson,
            CacheDistributedJobContext context)
            throws JsonProcessingException {
        CacheDistributedJobHandler<A> handler = (CacheDistributedJobHandler<A>) rawHandler;
        A arguments;
        if (handler.argumentCodec() == null) arguments = objectMapper.readValue(payloadJson, handler.definition().argumentType());
        else {
            try { arguments = handler.argumentCodec().decodeValue(payloadJson); }
            catch (java.io.IOException failure) { throw new IllegalArgumentException("Invalid generated job payload", failure); }
        }
        return handler.execute(arguments, context);
    }

    private String currentCheckpoint(String jobId) {
        return jedis.commands().hget(key(jobId), "checkpointJson");
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new IllegalArgumentException(
                    "Distributed job arguments must be JSON serializable", exception);
        }
    }

    @SuppressWarnings("unchecked")
    private <A> String writeArguments(CacheDistributedJobHandler<?> raw, Object arguments) {
        CacheDistributedJobHandler<A> handler = (CacheDistributedJobHandler<A>) raw;
        try {
            String json = handler.argumentCodec() == null ? writeJson(arguments)
                    : handler.argumentCodec().encodeValue((A) arguments);
            if (json.length() > 1048576) throw new IllegalArgumentException("Job arguments exceed 1 MiB characters");
            return json;
        } catch (java.io.IOException failure) { throw new IllegalArgumentException("Invalid job arguments", failure); }
    }

    private JsonNode readTree(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readTree(value);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Stored distributed job JSON is invalid", exception);
        }
    }

    private void requireResultSize(String resultJson) {
        if (com.reactor.cachedb.core.codec.Utf8Length.of(resultJson) > maxResultBytes) {
            throw new IllegalStateException(
                    "Job result exceeds configured maxResultBytes=" + maxResultBytes);
        }
    }

    private CacheDistributedJobQueueFullException queueFull() {
        return new CacheDistributedJobQueueFullException(
                "Distributed job queue is full. Retry after an existing job completes; capacity="
                        + queueCapacity);
    }

    private CacheDistributedJobSnapshot queued(String jobId, String route, long submittedAt) {
        return new CacheDistributedJobSnapshot(
                jobId,
                route,
                CacheDistributedJobState.QUEUED,
                ownerInstanceId,
                submittedAt,
                null,
                null,
                null,
                null);
    }

    private void shutdown(ExecutorService executor, boolean interrupt) {
        if (executor == null) {
            return;
        }
        executor.shutdown();
        if (!awaitTermination(executor, shutdownAwaitMillis) && interrupt) {
            executor.shutdownNow();
            awaitTermination(executor, Math.min(1_000L, shutdownAwaitMillis));
        }
    }

    private boolean awaitTermination(ExecutorService executor, long timeoutMillis) {
        try {
            return executor.awaitTermination(Math.max(0L, timeoutMillis), TimeUnit.MILLISECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void sleep(long millis) {
        if (millis <= 0L) {
            return;
        }
        try {
            Thread.sleep(millis);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    private String key(String jobId) {
        return keyPrefix + ":job:" + jobId;
    }

    private static boolean isTerminalStatusName(String status) {
        return "COMPLETED".equals(status) || "FAILED".equals(status) || "CANCELLED".equals(status);
    }

    private static boolean isTerminal(CacheDistributedJobState state) {
        return state == CacheDistributedJobState.COMPLETED
                || state == CacheDistributedJobState.FAILED
                || state == CacheDistributedJobState.CANCELLED;
    }

    private static Thread daemonThread(Runnable runnable, String name) {
        Thread thread = new Thread(runnable, name);
        thread.setDaemon(true);
        return thread;
    }

    private static void putLong(Map<String, String> fields, String name, Long value) {
        if (value != null) {
            fields.put(name, Long.toString(value));
        }
    }

    private static void putText(Map<String, String> fields, String name, String value) {
        if (value != null && !value.isBlank()) {
            fields.put(name, value);
        }
    }

    private static Long parseNullableLong(String value) {
        return value == null || value.isBlank() ? null : parseLong(value, 0L);
    }

    private static long parseLong(String value, long fallback) {
        try {
            return value == null ? fallback : Long.parseLong(value);
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static int parseInt(String value, int fallback) {
        try {
            return value == null ? fallback : Integer.parseInt(value);
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static String normalizePrefix(String value) {
        String prefix = requireText(value, "keyPrefix");
        while (prefix.endsWith(":")) {
            prefix = prefix.substring(0, prefix.length() - 1);
        }
        return prefix;
    }

    private static String requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value.trim();
    }

    private final class RedisJobContext implements CacheDistributedJobContext {
        private final String jobId;
        private final String route;
        private final int attempt;
        private volatile String cachedCheckpointJson;

        private RedisJobContext(String jobId, String route, int attempt, String initialCheckpointJson) {
            this.jobId = jobId;
            this.route = route;
            this.attempt = attempt;
            this.cachedCheckpointJson = initialCheckpointJson;
        }

        @Override
        public String jobId() {
            return jobId;
        }

        @Override
        public String route() {
            return route;
        }

        @Override
        public int attempt() {
            return attempt;
        }

        @Override
        public Optional<JsonNode> checkpoint() {
            return Optional.ofNullable(readTree(cachedCheckpointJson));
        }

        @Override
        public void checkpoint(Object value) {
            String json = writeJson(value);
            this.cachedCheckpointJson = json;
            String jobKey = key(jobId);
            var pipe = tryPipeline();
            if (pipe != null) {
                try (pipe) {
                    pipe.hset(jobKey, "checkpointJson", json);
                    pipe.expire(jobKey, statusTtlSeconds);
                    pipe.sync();
                    return;
                }
            }
            jedis.commands().hset(jobKey, Map.of("checkpointJson", json));
            jedis.commands().expire(jobKey, statusTtlSeconds);
        }
    }
}
