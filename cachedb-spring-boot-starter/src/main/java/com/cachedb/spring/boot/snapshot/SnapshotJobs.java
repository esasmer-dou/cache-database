package com.reactor.cachedb.spring.boot.snapshot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.reactor.cachedb.core.codec.JsonArrayCodec;
import com.reactor.cachedb.redis.JedisPooledOperations;
import com.reactor.cachedb.redis.RedisClientOperations;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import redis.clients.jedis.JedisPooled;
import redis.clients.jedis.params.SetParams;

/** Framework-owned bounded snapshot preparation, coordination and generation publication. */
public final class SnapshotJobs implements SnapshotOperations, SmartLifecycle, AutoCloseable {
    private final java.util.concurrent.locks.ReentrantLock lifecycleLock = new java.util.concurrent.locks.ReentrantLock();
    private static final Logger LOG = LoggerFactory.getLogger(SnapshotJobs.class);
    private static final String RENEW =
            "if redis.call('GET',KEYS[1]) == ARGV[1] then return"
                    + " redis.call('PEXPIRE',KEYS[1],ARGV[2]) end return 0";
    private static final String RELEASE =
            "if redis.call('GET',KEYS[1]) == ARGV[1] then return redis.call('DEL',KEYS[1]) end"
                    + " return 0";
    private static final String COMMIT =
            """
if redis.call('GET',KEYS[1]) ~= ARGV[1] then return {0,''} end
if redis.call('HLEN',KEYS[2]) ~= tonumber(ARGV[5]) then return {0,''} end
if ARGV[6] == '1' and redis.call('HLEN',KEYS[5]) ~= tonumber(ARGV[5]) then return {0,''} end
local previous=redis.call('GET',KEYS[3]) or ''
redis.call('SET',KEYS[3],ARGV[2],'PX',ARGV[3])
redis.call('PEXPIRE',KEYS[2],ARGV[3])
redis.call('SET',KEYS[4],ARGV[4])
return {1,previous}
""";
    private static final String CLEAN =
            """
            local active=redis.call('GET',KEYS[1]) or ''
            if string.sub(active,1,string.len(ARGV[1])+1) ~= ARGV[1]..':' then
              if #KEYS >= 2 then
                local n=#KEYS
                for s=3,n,500 do
                  redis.call('UNLINK',unpack(KEYS,s,math.min(n,s+499)))
                end
                return redis.call('UNLINK',KEYS[2])
              end
              return 0
            end
            return 0
            """;
    private static final String CLEAN_INDEXES =
            """
            local active=redis.call('GET',KEYS[1]) or ''
            if string.sub(active,1,string.len(ARGV[1])+1) == ARGV[1]..':' then return 0 end
            local n=#KEYS
            for s=2,n,500 do
              redis.call('UNLINK',unpack(KEYS,s,math.min(n,s+499)))
            end
            return 1
            """;
    private static final String CLEAN_CONTENT =
            """
local snap=redis.call('MGET',KEYS[1],KEYS[2])
local active=snap[1] or ''
local gen=string.match(active,'^([^:]+):') or ''
if gen == ARGV[2] then return 0 end
local staging=snap[2] or ''
local n=#ARGV
if n < 3 then return 1 end
local checkStaging=(staging ~= ARGV[2])
local activeKey=ARGV[1]..':digests:'..gen
local stagingKey=ARGV[1]..':digests:'..staging
local contentPrefix=ARGV[1]..':content:'
local toUnlink={}
for s=3,n,500 do
  local e=math.min(n,s+499)
  local inActive=redis.call('SMISMEMBER',activeKey,unpack(ARGV,s,e))
  local inStaging=checkStaging and redis.call('SMISMEMBER',stagingKey,unpack(ARGV,s,e)) or nil
  for k=1,(e-s+1) do
    if inActive[k] == 0 and (not checkStaging or inStaging[k] == 0) then
      toUnlink[#toUnlink+1]=contentPrefix..ARGV[s+k-1]
    end
  end
end
for s=1,#toUnlink,500 do
  redis.call('UNLINK',unpack(toUnlink,s,math.min(#toUnlink,s+499)))
end
return 1
""";
    private final DataSource dataSource;
    private final RedisClientOperations redis;
    private final RedisClientOperations readRedis;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final Map<String, Job> jobs = new LinkedHashMap<>();
    private volatile ScheduledExecutorService scheduler;
    private volatile ScheduledExecutorService dirtyScheduler;
    private volatile ScheduledExecutorService heartbeat;
    private final List<ScheduledFuture<?>> schedules = new ArrayList<>();
    private volatile boolean running;
    private volatile boolean closed;
    private boolean schedulingEnabled = true;
    private AutoCloseable changeRegistration;
    private com.reactor.cachedb.starter.CacheDatabase changeDatabase;

    /** SQL-backed snapshots observe committed changes, never a producer's not-yet-durable receipt. */
    public SnapshotJobs withDatabase(com.reactor.cachedb.starter.CacheDatabase database) {
        lifecycleLock.lock();
        try {
            if (running || changeRegistration != null) throw new IllegalStateException("Configure the dirty bridge before start");
            changeDatabase = Objects.requireNonNull(database);
            Map<String, List<DirtyTarget>> targets = new LinkedHashMap<>();
            for (Job job : jobs.values()) for (SnapshotDirtyBinding binding : job.plan.autoDirtyBindings()) {
                if (job.plan.rootScope() == null)
                    throw new IllegalArgumentException("Auto-dirty requires an explicit scopedBy/rootScope for " + job.plan.name());
                var reg = database.entityRegistry().find(binding.entityName());
                if (reg.isEmpty())
                    throw new IllegalArgumentException("Unknown auto-dirty entity: " + binding.entityName());
                targets.computeIfAbsent(binding.entityName(), ignored -> new ArrayList<>())
                        .add(new DirtyTarget(job, binding, reg.get()));
            }
            if (!targets.isEmpty()) changeRegistration = database.onDurableEntityChange(operation -> {
                if (closed) return;
                for (DirtyTarget target : targets.getOrDefault(operation.entityName(), List.of())) {
                    Job job = target.job();
                    if (!job.settings.enabled()) continue;
                    try {
                        String id;
                        if (target.binding().rootEntity()) id = operation.id();
                        else {
                            // A partial/delete event cannot reconstruct a complete child or its previous parent.
                            // Keep reconciliation authoritative rather than guessing a root ID or issuing N point loads.
                            job.forceFull.set(true);
                            var entity = target.registration();
                            if (operation.type() != com.reactor.cachedb.core.model.OperationType.UPSERT
                                    || !operation.columns().keySet().containsAll(entity.metadata().columns())) continue;
                            Object changed = entity.codec().fromColumns(new LinkedHashMap<>(operation.columns()));
                            id = target.binding().rootIdExtractor().apply(changed);
                        }
                        queueDirtyRoot(job, id);
                    } catch (RuntimeException failure) {
                        job.forceFull.set(true);
                        LOG.warn("Auto-dirty mapping requires reconciliation: plan={}", job.plan.name());
                    }
                }
            });
            return this;
        } finally {
            lifecycleLock.unlock();
        }
    }

    private record DirtyTarget(
            Job job,
            SnapshotDirtyBinding binding,
            com.reactor.cachedb.core.registry.EntityBinding<?, ?> registration) {}

    private void queueDirtyRoot(Job job, String id) {
        if (id == null || id.isBlank() || id.length() > 512 || id.indexOf('\n') >= 0) {
            job.forceFull.set(true);
            return;
        }
        if (job.changedRoots.contains(id)) return;
        int current;
        do {
            current = job.queuedRoots.get();
            if (current >= job.settings.batchRows()) { job.forceFull.set(true); return; }
        } while (!job.queuedRoots.compareAndSet(current, current + 1));
        if (!job.changedRoots.add(id)) job.queuedRoots.decrementAndGet();
        else job.resetDirtyBackoff();
    }

    private void dirtyTick(Job job) {
        if (closed || !job.dirtyBusy.compareAndSet(false, true)) return;
        try {
            var roots = new ArrayList<String>();
            for (String id : job.changedRoots) {
                if (roots.size() >= job.settings.batchRows()) break;
                if (job.changedRoots.remove(id)) { job.queuedRoots.decrementAndGet(); roots.add(id); }
            }
            if (!roots.isEmpty()) {
                job.resetDirtyBackoff();
                try { markDirty(job.plan.name(), roots); }
                catch (RuntimeException capacityOrRedisFailure) {
                    job.forceFull.set(true);
                    LOG.warn("Auto-dirty admission failed; full reconciliation is due: plan={}", job.plan.name());
                }
            }
            boolean automatic = !job.settings.dirtyFlushInterval().isZero() || job.settings.dirtyFlushThreshold() > 0;
            if (!automatic || job.busy.get()) return;
            if (job.forceFull.getAndSet(false)) {
                job.resetDirtyBackoff();
                var result = refresh(job.plan.name(), true);
                if (!"COMPLETED".equals(result.status())) job.forceFull.set(true);
                return;
            }
            long now = clock.millis();
            boolean interval = !job.settings.dirtyFlushInterval().isZero()
                    && now - job.lastDirtyFlushMillis >= job.settings.dirtyFlushInterval().toMillis();
            if (!interval && roots.isEmpty() && now < job.nextDirtyPollAtMillis) {
                return;
            }
            boolean threshold = !interval
                    && job.settings.dirtyFlushThreshold() > 0
                    && job.dirtyRoots(redis).pendingCount() >= job.settings.dirtyFlushThreshold();
            if (interval || threshold) {
                job.resetDirtyBackoff();
                try {
                    flushDirty(job.plan.name());
                    job.lastDirtyFlushMillis = now;
                } catch (IllegalStateException contention) {
                    String msg = contention.getMessage();
                    if ("Dirty-root claim BUSY".equals(msg) || "Dirty-root refresh BUSY".equals(msg)) {
                        // Peer pod holds the lease; retry on next tick without triggering a full rebuild.
                        return;
                    }
                    throw contention;
                }
            } else if (roots.isEmpty()) {
                long capMillis = !job.settings.dirtyFlushInterval().isZero()
                        ? Math.min(2_000L, Math.max(250L, job.settings.dirtyFlushInterval().toMillis()))
                        : 2_000L;
                long backoff = Math.min(capMillis, Math.max(250L, job.dirtyIdleBackoffMillis));
                job.nextDirtyPollAtMillis = now + backoff;
                job.dirtyIdleBackoffMillis = Math.min(capMillis, backoff << 1);
            }
        } catch (RuntimeException failure) {
            job.forceFull.set(true);
            LOG.warn("Auto-dirty execution failed; reconciliation remains due: plan={}", job.plan.name());
        } finally { job.dirtyBusy.set(false); }
    }

    public SnapshotJobs withSchedulingEnabled(boolean enabled) {
        if (running)
            throw new IllegalStateException("Configure scheduling before starting snapshot jobs");
        schedulingEnabled = enabled;
        return this;
    }

    public SnapshotJobs(
            DataSource source,
            JedisPooled redis,
            ObjectMapper mapper,
            Clock clock,
            String namespace,
            List<SnapshotPlan<?, ?>> plans,
            Map<String, SnapshotSettings> settings) {
        this(source, JedisPooledOperations.of(redis), mapper, clock, namespace, plans, settings);
    }

    public SnapshotJobs(
            DataSource source,
            RedisClientOperations redis,
            ObjectMapper mapper,
            Clock clock,
            String namespace,
            List<SnapshotPlan<?, ?>> plans,
            Map<String, SnapshotSettings> settings) {
        this(source, redis, redis, mapper, clock, namespace, plans, settings);
    }

    public SnapshotJobs(
            DataSource source,
            JedisPooled redis,
            JedisPooled readRedis,
            ObjectMapper mapper,
            Clock clock,
            String namespace,
            List<SnapshotPlan<?, ?>> plans,
            Map<String, SnapshotSettings> settings) {
        this(
                source,
                JedisPooledOperations.of(redis),
                JedisPooledOperations.of(readRedis),
                mapper,
                clock,
                namespace,
                plans,
                settings);
    }

    public SnapshotJobs(
            DataSource source,
            RedisClientOperations redis,
            RedisClientOperations readRedis,
            ObjectMapper mapper,
            Clock clock,
            String namespace,
            List<SnapshotPlan<?, ?>> plans,
            Map<String, SnapshotSettings> settings) {
        this(source, redis, readRedis, mapper, clock, namespace, plans, settings, false);
    }

    /** No mapper is created or required. Every plan must explicitly declare its JSON codec. */
    public static SnapshotJobs jacksonFree(
            DataSource source, RedisClientOperations redis, RedisClientOperations readRedis,
            Clock clock, String namespace, List<SnapshotPlan<?, ?>> plans, Map<String, SnapshotSettings> settings) {
        return new SnapshotJobs(source, redis, readRedis, null, clock, namespace, plans, settings, true);
    }

    private SnapshotJobs(
            DataSource source, RedisClientOperations redis, RedisClientOperations readRedis,
            ObjectMapper mapper, Clock clock, String namespace, List<SnapshotPlan<?, ?>> plans,
            Map<String, SnapshotSettings> settings, boolean jacksonFree) {
        this.dataSource = Objects.requireNonNull(source);
        this.redis = Objects.requireNonNull(redis);
        this.readRedis = Objects.requireNonNull(readRedis);
        this.mapper = jacksonFree ? null : Objects.requireNonNull(mapper);
        this.clock = Objects.requireNonNull(clock);
        if (namespace == null || !namespace.matches("[A-Za-z0-9:_{}-]{1,210}"))
            throw new IllegalArgumentException("Invalid snapshot namespace");
        if (namespace.contains("{"))
            com.reactor.cachedb.redis.ClusterHashTagKeyStrategy.validateTagged(namespace);
        for (var plan : plans) {
            if (jacksonFree && plan.jsonCodec() == null)
                throw new IllegalArgumentException("Jackson-free snapshot plan requires withJsonCodec: " + plan.name());
            Job job =
                    new Job(
                            plan,
                            settings.getOrDefault(plan.name(), SnapshotSettings.defaults()),
                            snapshotPrefix(namespace, plan.name()));
            if (jobs.putIfAbsent(plan.name(), job) != null)
                throw new IllegalArgumentException("Duplicate snapshot plan");
        }
    }

    private ScheduledExecutorService heartbeat() {
        lifecycleLock.lock();
        try {
            if (closed) throw new IllegalStateException("Snapshot jobs are closed");
            if (heartbeat == null) heartbeat = Executors.newScheduledThreadPool(
                    Math.max(1, Math.min(4, jobs.size())), task -> {
                        Thread thread = new Thread(task, "cachedb-snapshot-lease");
                        thread.setDaemon(true);
                        return thread;
                    });
            return heartbeat;
        } finally {
            lifecycleLock.unlock();
        }
    }

    public SnapshotRepository repository(String name) {
        Job job = job(name);
        return new RedisSnapshotRepository(
                readRedis,
                job.prefix,
                job.plan.indexSpec() != null,
                ids -> refreshRoots(name, ids),
                job.settings.batchTargetSize().toBytes(),
                clock,
                job.settings.warnAge());
    }

    static String snapshotPrefix(String namespace, String name) {
        // The first tag selects the slot. Never let a preceding application tag win.
        return namespace.contains("{")
                ? namespace.replace("{", "").replace("}", "")
                        + ":{snapshot:"
                        + Base64.getUrlEncoder().withoutPadding().encodeToString(namespace.getBytes(java.nio.charset.StandardCharsets.UTF_8))
                        + ":"
                        + name
                        + "}"
                : namespace + ":{snapshot:" + name + "}";
    }

    public <V> TypedSnapshotRepository<String, V> typedRepository(String name) {
        return typedRepository(name, SnapshotIdentity.INSTANCE);
    }

    public <ID, V> TypedSnapshotRepository<ID, V> typedRepository(
            String name, java.util.function.Function<ID, String> idMapper) {
        Job job = job(name);
        @SuppressWarnings("unchecked") JsonArrayCodec<V> codec = (JsonArrayCodec<V>) job.codec(mapper);
        if (codec instanceof JacksonJsonArrayCodec<?> legacy) legacy.prepared();
        return new DecodedSnapshotRepository<>(repository(name), codec, idMapper);
    }

    public <V> TypedSnapshotRepository<String, V> typedRepository(String name, Class<V> valueType) {
        if (!job(name).plan.valueType().equals(valueType))
            throw new IllegalArgumentException("Snapshot value type does not match plan");
        return typedRepository(name);
    }

    public <ID, V> TypedSnapshotRepository<ID, V> typedRepository(
            String name, Class<V> valueType, java.util.function.Function<ID, String> idMapper) {
        if (!job(name).plan.valueType().equals(valueType))
            throw new IllegalArgumentException("Snapshot value type does not match plan");
        return typedRepository(name, idMapper);
    }

    public SnapshotSettings settings(String name) {
        return job(name).settings;
    }

    public SnapshotRefreshResult refresh(String name, boolean manual) {
        return refresh(name, manual, List.of());
    }

    @Override
    public SnapshotRefreshResult refreshRoots(String name, Collection<String> rootIds) {
        Job job = job(name);
        if (job.plan.rootScope() == null)
            throw new IllegalStateException("Partial refresh requires an explicit root scope");
        job.plan.rootScope().validate(job.plan);
        List<String> ids = List.copyOf(new LinkedHashSet<>(Objects.requireNonNull(rootIds)));
        if (ids.isEmpty() || ids.size() > job.settings.batchRows())
            throw new IllegalArgumentException("Partial refresh root count must be 1..batchRows");
        for (String id : ids)
            if (id.isBlank() || id.length() > 512 || id.indexOf('\n') >= 0)
                throw new IllegalArgumentException("Invalid partial refresh root id");
        return refresh(name, true, ids);
    }

    private SnapshotRefreshResult refresh(String name, boolean manual, List<String> rootIds) {
        Job job = job(name);
        job.lock.lock();
        try {
            if (closed) throw new IllegalStateException("Snapshot jobs are closed");
            if (!job.busy.compareAndSet(false, true)) return SnapshotRefreshResult.skipped("BUSY");
            job.worker = Thread.currentThread();
        } finally {
            job.lock.unlock();
        }
        String owner = UUID.randomUUID().toString();
        String generation = UUID.randomUUID().toString();
        String lock = job.prefix + ":lock";
        boolean acquired = false;
        boolean[] commitState = new boolean[2]; // [0]=staged, [1]=committed
        long started = System.nanoTime();
        try {
            if (!manual && !due(job)) return SnapshotRefreshResult.skipped("NOT_DUE");
            acquired =
                    "OK"
                            .equals(
                                    redis.commands()
                                            .set(
                                                    lock,
                                                    owner,
                                                    SetParams.setParams()
                                                            .nx()
                                                            .px(
                                                                    job.settings
                                                                            .leaseDuration()
                                                                            .toMillis())));
            if (!acquired) return SnapshotRefreshResult.skipped("BUSY");
            if (!manual && !due(job)) return SnapshotRefreshResult.skipped("NOT_DUE");
            return execute(job, lock, owner, generation, started, rootIds, commitState);
        } catch (RuntimeException failure) {
            LOG.error("Snapshot refresh failed: job={}", name, failure);
            throw failure;
        } finally {
            if (acquired) {
                // Only clean the working generation when it was staged and not confirmed committed.
                // Uncertain commit timeouts still leave committed=false so clean() runs safely.
                if (commitState[0] && !commitState[1]) {
                    clean(job, generation);
                }
                try {
                    redis.eval(RELEASE, List.of(lock), List.of(owner));
                } catch (RuntimeException failure) {
                    LOG.warn("Snapshot lease release failed: job={}", name);
                }
            }
            job.lock.lock();
            try {
                job.worker = null;
                job.busy.set(false);
            } finally {
                job.lock.unlock();
            }
        }
    }

    private SnapshotRefreshResult execute(
            Job job,
            String lock,
            String owner,
            String generation,
            long started,
            List<String> rootIds,
            boolean[] commitState) {
        AtomicBoolean lost = new AtomicBoolean();
        Thread worker = Thread.currentThread();
        var guard = new java.util.concurrent.locks.ReentrantLock();
        AtomicBoolean active = new AtomicBoolean(true);
        long renewMillis = Math.max(250, job.settings.leaseDuration().toMillis() / 3);
        var renewal =
                heartbeat().scheduleAtFixedRate(
                        () -> {
                            boolean failed;
                            try {
                                failed =
                                        closed
                                                || System.nanoTime() - started
                                                        >= job.settings.timeout().toNanos()
                                                || !Long.valueOf(1)
                                                        .equals(
                                                                redis.eval(
                                                                        RENEW,
                                                                        List.of(lock),
                                                                        List.of(
                                                                                owner,
                                                                                Long.toString(
                                                                                        job.settings
                                                                                                .leaseDuration()
                                                                                                .toMillis()))));
                            } catch (RuntimeException failure) {
                                failed = true;
                            }
                            guard.lock();
                            try {
                                if (active.get() && failed) {
                                    lost.set(true);
                                    worker.interrupt();
                                }
                            } finally {
                                guard.unlock();
                            }
                        },
                        renewMillis,
                        renewMillis,
                        TimeUnit.MILLISECONDS);
        Runnable check =
                () -> {
                    if (closed
                            || lost.get()
                            || Thread.currentThread().isInterrupted()
                            || System.nanoTime() - started >= job.settings.timeout().toNanos())
                        throw new IllegalStateException(
                                "Snapshot lease lost or execution timed out");
                };
        long sourceAt = clock.millis();
        try (var spool = new SnapshotSpool(job.settings.directory())) {
            String expectedActive =
                    rootIds.isEmpty() ? null : redis.commands().get(job.prefix + ":active");
            if (!rootIds.isEmpty() && expectedActive == null)
                throw new IllegalStateException(
                        "First complete snapshot is required before partial refresh");
            Runnable prepareCheck =
                    () -> {
                        check.run();
                        if (System.nanoTime() - started
                                >= job.settings.preparationTimeout().toNanos())
                            throw new IllegalStateException("Snapshot preparation timed out");
                    };
            prepareTyped(job.plan, job.settings, spool, prepareCheck, rootIds);
            if (!rootIds.isEmpty()) {
                if (spool.bytes() > job.settings.batchTargetSize().toBytes())
                    throw new IllegalStateException(
                            "Partial refresh exceeds atomic batch byte budget");
                Set<String> deltaAvailable = Set.of();
                if (job.plan.contentReuse() && !spool.entries().isEmpty()) {
                    int sep = expectedActive.indexOf(':');
                    String activeGen = sep > 0 ? expectedActive.substring(0, sep) : expectedActive;
                    deltaAvailable = availableContentFromActiveDigests(job, activeGen, spool.entries());
                    if (deltaAvailable == null) {
                        deltaAvailable = availableContent(job, spool.entries());
                    }
                }
                var delta =
                        SnapshotDelta.batch(
                                job.prefix,
                                lock,
                                owner,
                                expectedActive,
                                sourceAt,
                                job.plan.contentReuse(),
                                rootIds,
                                spool,
                                check,
                                deltaAvailable);
                check.run();
                Object applied = redis.eval(SnapshotDelta.APPLY, delta.keys(), delta.arguments());
                if (Long.valueOf(-1L).equals(applied)) {
                    check.run();
                    delta = SnapshotDelta.batch(job.prefix, lock, owner, expectedActive, sourceAt,
                            job.plan.contentReuse(), rootIds, spool, check);
                    applied = redis.eval(SnapshotDelta.APPLY, delta.keys(), delta.arguments());
                }
                if (!Long.valueOf(rootIds.size()).equals(applied))
                    throw new IllegalStateException("Partial refresh ownership or generation lost");
                return new SnapshotRefreshResult(
                        "COMPLETED",
                        rootIds.size(),
                        spool.entries().size(),
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            }
            commitState[0] = true;
            int submitted = publish(job, spool, lock, owner, generation, check);
            check.run();
            var reply =
                    (List<?>)
                            redis.eval(
                                    COMMIT,
                                    List.of(
                                            lock,
                                            job.prefix + ":data:" + generation,
                                            job.prefix + ":active",
                                            job.prefix + ":completed-at",
                                            job.prefix + ":meta:" + generation),
                                    List.of(
                                            owner,
                                            generation + ":" + sourceAt,
                                            Long.toString(job.settings.retention().toMillis()),
                                            Long.toString(clock.millis()),
                                            Integer.toString(spool.entries().size()),
                                            job.plan.indexSpec() == null ? "0" : "1"));
            if (!Long.valueOf(1).equals(reply.get(0)))
                throw new IllegalStateException("Snapshot publication ownership lost");
            commitState[1] = true;
            String previous = (String) reply.get(1);
            if (!previous.isEmpty()) clean(job, previous.substring(0, previous.indexOf(':')));
            long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            LOG.info(
                    "Snapshot committed: job={} rows={} bytes={} durationMs={}",
                    job.plan.name(),
                    submitted,
                    spool.bytes(),
                    millis);
            return new SnapshotRefreshResult(
                    "COMPLETED", spool.entries().size(), submitted, millis);
        } catch (IOException failure) {
            throw new UncheckedIOException("Snapshot temporary storage failed", failure);
        } finally {
            guard.lock();
            try {
                active.set(false);
            } finally {
                guard.unlock();
            }
            renewal.cancel(false);
            if (lost.get()) Thread.interrupted();
        }
    }

    private <R, V> void prepareTyped(
            SnapshotPlan<R, V> plan,
            SnapshotSettings settings,
            SnapshotSpool spool,
            Runnable check,
            List<String> rootIds)
            throws IOException {
        if (plan.streaming())
            spool.prepareStreaming(dataSource, plan, settings, codec(plan), check, rootIds);
        else {
            SnapshotRows rows = SnapshotJdbcReader.read(dataSource, plan, settings, check, rootIds);
            spool.prepare(plan, rows, codec(plan), check);
        }
    }

    @SuppressWarnings("unchecked")
    private <R, V> JsonArrayCodec<V> codec(SnapshotPlan<R, V> plan) {
        return (JsonArrayCodec<V>) job(plan.name()).codec(mapper);
    }

    private void prepare(Job job, SnapshotSpool spool, Runnable check) throws IOException {
        prepareTyped(job.plan, job.settings, spool, check, List.of());
    }

    private int publish(
            Job job,
            SnapshotSpool spool,
            String lock,
            String owner,
            String generation,
            Runnable check)
            throws IOException {
        int submitted = 0;
        long warningCount = 0;
        long payloadWarningBytes = job.settings.payloadWarningSize().toBytes();
        if (payloadWarningBytes > 0)
            for (var entry : spool.entries())
                if (entry.bytes() > payloadWarningBytes) warningCount++;
        if (warningCount > 0
                || (job.settings.catalogWarningSize().toBytes() > 0
                        && spool.bytes() > job.settings.catalogWarningSize().toBytes()))
            LOG.warn(
                    "Large snapshot: job={} bytes={} largeRows={}; no rows truncated",
                    job.plan.name(),
                    spool.bytes(),
                    warningCount);
        String activeHeader = job.plan.contentReuse() ? redis.commands().get(job.prefix + ":active") : null;
        Set<String> precheckedAvailable = null;
        if (job.plan.contentReuse()) {
            if (activeHeader == null || spool.entries().isEmpty()) {
                precheckedAvailable = Set.of();
            } else {
                int sep = activeHeader.indexOf(':');
                String activeGen = sep > 0 ? activeHeader.substring(0, sep) : activeHeader;
                precheckedAvailable = availableContentFromActiveDigests(job, activeGen, spool.entries());
            }
        }
        // Empty generations also need owner-checked format metadata before publication.
        do {
            check.run();
            int count = 0;
            long bytes = 0;
            while (submitted + count < spool.entries().size() && count < job.settings.batchRows()) {
                var entry = spool.entries().get(submitted + count);
                if (count > 0 && entry.bytes() > job.settings.batchTargetSize().toBytes() - bytes)
                    break;
                bytes += entry.bytes();
                count++;
                if (bytes >= job.settings.batchTargetSize().toBytes()) break;
            }
            check.run();
            Object accepted = precheckedAvailable != null
                    ? stage(job, spool, lock, owner, generation, submitted, count, check, precheckedAvailable)
                    : stage(job, spool, lock, owner, generation, submitted, count, check);
            if (!Long.valueOf(count).equals(accepted))
                throw new IllegalStateException("Snapshot stage ownership lost");
            submitted += count;
        } while (submitted < spool.entries().size());
        return submitted;
    }

    private Set<String> availableContentFromActiveDigests(
            Job job, String activeGen, List<SnapshotSpool.Entry> entries) {
        ArrayList<String> unique = new ArrayList<>(Math.min(entries.size(), 1024));
        HashSet<String> seen = HashSet.newHashSet(entries.size());
        for (var entry : entries) {
            String digest = entry.contentDigest();
            if (digest != null && seen.add(digest)) {
                unique.add(digest);
            }
        }
        if (unique.isEmpty()) return Set.of();
        String activeDigestsKey = job.prefix + ":digests:" + activeGen;
        try {
            ArrayList<String[]> chunks = new ArrayList<>((unique.size() + 999) / 1000);
            ArrayList<redis.clients.jedis.Response<List<Boolean>>> responses = new ArrayList<>(chunks.size());
            try (var pipeline = redis.pipeline()) {
                for (int s = 0; s < unique.size(); s += 1000) {
                    int e = Math.min(unique.size(), s + 1000);
                    String[] chunk = unique.subList(s, e).toArray(String[]::new);
                    chunks.add(chunk);
                    responses.add(pipeline.smismember(activeDigestsKey, chunk));
                }
                pipeline.sync();
            }
            HashSet<String> available = HashSet.newHashSet(unique.size());
            for (int c = 0; c < chunks.size(); c++) {
                String[] chunk = chunks.get(c);
                List<Boolean> flags = responses.get(c).get();
                if (flags == null || flags.size() != chunk.length) {
                    return null;
                }
                for (int i = 0; i < chunk.length; i++) {
                    if (Boolean.TRUE.equals(flags.get(i))) {
                        available.add(chunk[i]);
                    }
                }
            }
            return available;
        } catch (UnsupportedOperationException fallback) {
            return null;
        }
    }

    private boolean due(Job job) {
        String completed = redis.commands().get(job.prefix + ":completed-at");
        if (completed == null) return true;
        long age = clock.millis() - Long.parseLong(completed);
        return age < 0 || age >= job.settings.interval().toMillis();
    }

    private Object stage(
            Job job,
            SnapshotSpool spool,
            String lock,
            String owner,
            String generation,
            int start,
            int count,
            Runnable check) {
        return stage(job, spool, lock, owner, generation, start, count, check,
                availableContent(job, spool.entries().subList(start, start + count)));
    }

    private Set<String> availableContent(Job job, List<SnapshotSpool.Entry> entries) {
        if (!job.plan.contentReuse() || entries.isEmpty()) return Set.of();
        Map<String, redis.clients.jedis.Response<Boolean>> responses = new LinkedHashMap<>();
        try (var pipeline = redis.pipeline()) {
            for (var entry : entries) {
                String digest = entry.contentDigest();
                if (digest != null && !responses.containsKey(digest))
                    responses.put(digest, pipeline.exists(job.prefix + ":content:" + digest));
            }
            pipeline.sync();
        }
        Set<String> available = new HashSet<>();
        responses.forEach((digest, response) -> { if (Boolean.TRUE.equals(response.get())) available.add(digest); });
        return available;
    }

    private Object stage(Job job, SnapshotSpool spool, String lock, String owner, String generation,
            int start, int count, Runnable check, Set<String> available) {
        var batch =
                SnapshotPublication.batch(
                        job.prefix,
                        generation,
                        lock,
                        owner,
                        Math.addExact(
                                job.settings.retention().toMillis(),
                                job.settings.timeout().toMillis()),
                        job.plan.contentReuse(),
                        spool.entries().subList(start, start + count),
                        entry -> {
                            try {
                                return spool.read(entry, check);
                            } catch (IOException failure) {
                                throw new UncheckedIOException(failure);
                            }
                        }, available);
        check.run();
        Object result = redis.eval(SnapshotPublication.STAGE, batch.keys(), batch.arguments());
        if (Long.valueOf(-1L).equals(result) && !available.isEmpty()) {
            return stage(job, spool, lock, owner, generation, start, count, check, Set.of());
        }
        return result;
    }

    private void clean(Job job, String generation) {
        try {
            String active = redis.commands().get(job.prefix + ":active");
            if (active != null && active.startsWith(generation + ":")) {
                return;
            }
            String indexCursor = "0";
            do {
                var indexes =
                        redis.commands()
                                .sscan(
                                        job.prefix + ":keys:" + generation,
                                        indexCursor,
                                        new redis.clients.jedis.params.ScanParams().count(1000));
                indexCursor = indexes.getCursor();
                if (!indexes.getResult().isEmpty()) {
                    var keys = new ArrayList<String>(indexes.getResult().size() + 1);
                    keys.add(job.prefix + ":active");
                    keys.addAll(indexes.getResult());
                    Object res = redis.eval(CLEAN_INDEXES, keys, List.of(generation));
                    if (Long.valueOf(0L).equals(res)) {
                        return;
                    }
                }
            } while (!indexCursor.equals("0"));
            if ("content".equals(redis.commands().get(job.prefix + ":format:" + generation))) {
                String cursor = "0";
                do {
                    var result =
                            redis.commands()
                                    .sscan(
                                            job.prefix + ":digests:" + generation,
                                            cursor,
                                            new redis.clients.jedis.params.ScanParams().count(1000));
                    cursor = result.getCursor();
                    if (!result.getResult().isEmpty()) {
                        List<String> args = new ArrayList<>(result.getResult().size() + 2);
                        args.add(job.prefix);
                        args.add(generation);
                        args.addAll(result.getResult());
                        Object res = redis.eval(
                                CLEAN_CONTENT,
                                List.of(job.prefix + ":active", job.prefix + ":staging"),
                                args);
                        if (Long.valueOf(0L).equals(res)) {
                            return;
                        }
                    }
                } while (!cursor.equals("0"));
            }
            redis.eval(
                    CLEAN,
                    List.of(
                            job.prefix + ":active",
                            job.prefix + ":data:" + generation,
                            job.prefix + ":keys:" + generation,
                            job.prefix + ":meta:" + generation,
                            job.prefix + ":format:" + generation,
                            job.prefix + ":times:" + generation,
                            job.prefix + ":revision:" + generation,
                            job.prefix + ":digests:" + generation,
                            job.prefix + ":partition-revisions:" + generation),
                    List.of(generation));
        } catch (RuntimeException failure) {
            LOG.warn("Snapshot cleanup deferred to TTL: job={}", job.plan.name());
        }
    }

    private Job job(String name) {
        Job result = jobs.get(name);
        if (result == null) throw new IllegalArgumentException("Unknown snapshot job: " + name);
        return result;
    }

    public int markDirty(String name, Collection<?> rootIds) {
        Job job = job(name);
        if (job.plan.rootScope() == null) throw new IllegalStateException("Dirty roots require an explicit root scope");
        int marked = job.dirtyRoots(redis).mark(rootIds);
        job.resetDirtyBackoff();
        return marked;
    }

    public Optional<SnapshotManifest> flushDirty(String name) {
        Job job = job(name);
        if (job.plan.rootScope() == null) throw new IllegalStateException("Dirty roots require an explicit root scope");
        return job.dirtyRoots(redis).flush(name, ids -> refreshRoots(name, ids));
    }

    @Override
    public void start() {
        lifecycleLock.lock();
        try {
            if (!schedulingEnabled) return;
            if (changeDatabase == null && jobs.values().stream().anyMatch(job -> !job.plan.autoDirtyBindings().isEmpty()))
                throw new IllegalStateException("Auto-dirty plans require withDatabase or Spring auto-configuration");
            if (closed) throw new IllegalStateException("Snapshot jobs are closed");
            if (running) return;
            if (jobs.values().stream().anyMatch(job -> job.settings.enabled()))
                scheduler = Executors.newScheduledThreadPool(Math.max(1, Math.min(4, jobs.size())), task -> {
                    Thread thread = new Thread(task, "cachedb-snapshot-schedule");
                    thread.setDaemon(true);
                    return thread;
                });
            boolean hasDirtyJobs = jobs.values().stream().anyMatch(job -> job.settings.enabled()
                    && (!job.plan.autoDirtyBindings().isEmpty()
                            || !job.settings.dirtyFlushInterval().isZero()
                            || job.settings.dirtyFlushThreshold() > 0));
            if (hasDirtyJobs) {
                dirtyScheduler = Executors.newSingleThreadScheduledExecutor(task -> {
                    Thread thread = new Thread(task, "cachedb-snapshot-dirty");
                    thread.setDaemon(true);
                    return thread;
                });
            }
            running = true;
            for (Job job : jobs.values())
                if (job.settings.enabled()) {
                    schedules.add(
                            scheduler.scheduleWithFixedDelay(
                                    () -> {
                                        boolean forced = job.forceFull.getAndSet(false);
                                        try {
                                            var result = refresh(job.plan.name(), forced);
                                            if (forced && !"COMPLETED".equals(result.status())) job.forceFull.set(true);
                                        } catch (RuntimeException ignored) {
                                            if (forced) job.forceFull.set(true);
                                        }
                                    },
                                    0,
                                    job.settings.interval().toMillis(),
                                    TimeUnit.MILLISECONDS));
                    if (!job.plan.autoDirtyBindings().isEmpty() || !job.settings.dirtyFlushInterval().isZero()
                            || job.settings.dirtyFlushThreshold() > 0)
                        schedules.add(dirtyScheduler.scheduleWithFixedDelay(() -> dirtyTick(job), 250, 250, TimeUnit.MILLISECONDS));
                }
        } finally {
            lifecycleLock.unlock();
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return Integer.MAX_VALUE - 100;
    }

    @Override
    public void stop() {
        close();
    }

    @Override
    public void close() {
        lifecycleLock.lock();
        try {
            closed = true;
            running = false;
            if (changeRegistration != null) try { changeRegistration.close(); }
            catch (Exception failure) { LOG.warn("Snapshot dirty bridge close failed"); }
            for (Job job : jobs.values()) {
                job.lock.lock();
                try {
                    if (job.worker != null) job.worker.interrupt();
                } finally {
                    job.lock.unlock();
                }
            }
            for (var future : schedules) future.cancel(true);
            if (dirtyScheduler != null) dirtyScheduler.shutdownNow();
            if (scheduler != null) scheduler.shutdownNow();
            if (heartbeat != null) heartbeat.shutdownNow();
        } finally {
            lifecycleLock.unlock();
        }
    }

    private static final class Job {
        private final java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();
        final Set<String> changedRoots = java.util.concurrent.ConcurrentHashMap.newKeySet();
        final java.util.concurrent.atomic.AtomicInteger queuedRoots = new java.util.concurrent.atomic.AtomicInteger();
        final AtomicBoolean forceFull = new AtomicBoolean();
        final AtomicBoolean dirtyBusy = new AtomicBoolean();
        long lastDirtyFlushMillis;
        volatile long nextDirtyPollAtMillis;
        volatile long dirtyIdleBackoffMillis = 250L;
        void resetDirtyBackoff() {
            nextDirtyPollAtMillis = 0L;
            dirtyIdleBackoffMillis = 250L;
        }
        final SnapshotPlan<?, ?> plan;
        final SnapshotSettings settings;
        final String prefix;
        final AtomicBoolean busy = new AtomicBoolean();
        Thread worker;
        private volatile JsonArrayCodec<?> codec;
        private volatile SnapshotDirtyRoots dirtyRoots;

        SnapshotDirtyRoots dirtyRoots(RedisClientOperations redis) {
            var value = dirtyRoots;
            if (value == null) {
                lock.lock();
                try {
                    value = dirtyRoots;
                    if (value == null) dirtyRoots = value = new SnapshotDirtyRoots(redis, prefix, settings);
                } finally {
                    lock.unlock();
                }
            }
            return value;
        }

        JsonArrayCodec<?> codec(ObjectMapper mapper) {
            var value = codec;
            if (value == null) {
                lock.lock();
                try {
                    value = codec;
                    if (value == null) codec = value = plan.jsonCodec() != null ? plan.jsonCodec() : new JacksonJsonArrayCodec<>(mapper, plan.valueType());
                } finally {
                    lock.unlock();
                }
            }
            return value;
        }

        Job(SnapshotPlan<?, ?> plan, SnapshotSettings settings, String prefix) {
            this.plan = plan;
            this.settings = settings;
            this.prefix = prefix;
        }
    }
}
