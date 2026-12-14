package com.reactor.cachedb.redis;

import com.reactor.cachedb.core.cache.CachePolicy;
import com.reactor.cachedb.core.config.HardLimitEntityPolicy;
import com.reactor.cachedb.core.config.HardLimitQueryPolicy;
import com.reactor.cachedb.core.config.RedisGuardrailConfig;
import com.reactor.cachedb.core.config.WriteBehindConfig;
import com.reactor.cachedb.core.query.HardLimitQueryClass;
import com.reactor.cachedb.core.queue.RedisBackpressureException;
import com.reactor.cachedb.core.queue.RedisGuardrailSnapshot;
import com.reactor.cachedb.core.queue.RedisRuntimeProfileEvent;
import com.reactor.cachedb.core.queue.RedisRuntimeProfileSnapshot;

import redis.clients.jedis.JedisPooled;
import redis.clients.jedis.params.XAddParams;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

public final class RedisProducerGuard {
    private final java.util.concurrent.locks.ReentrantLock profileLock = new java.util.concurrent.locks.ReentrantLock();

    private final RedisClientOperations jedis;
    private final RedisGuardrailConfig config;
    private final WriteBehindConfig writeBehindConfig;
    private final RedisKeyStrategy keyStrategy;
    private final String diagnosticsStreamKey;
    private final long diagnosticsMaxLength;
    private final AtomicLong producerHighPressureDelayCount = new AtomicLong();
    private final AtomicLong producerCriticalPressureDelayCount = new AtomicLong();
    private final AtomicBoolean samplingInProgress = new AtomicBoolean(false);
    private final AtomicLong nextSampleAllowedAtEpochMillis = new AtomicLong();
    private final AtomicReference<RedisGuardrailSnapshot> lastSnapshot =
            new AtomicReference<>(
                    new RedisGuardrailSnapshot(
                            0L, 0L, 0L, "unknown", false, true, 0L, 0L, 0L, 0L, 0L, 0L, 0L,
                            "NORMAL"));
    private final AtomicReference<RedisRuntimeProfileSnapshot> runtimeProfileSnapshot =
            new AtomicReference<>(
                    new RedisRuntimeProfileSnapshot("STANDARD", "NORMAL", 0L, 0L, 0L, 0L, 0L));
    private final AtomicReference<String> manualRuntimeProfileOverride = new AtomicReference<>();
    private final ArrayDeque<RedisRuntimeProfileEvent> recentRuntimeProfileEvents =
            new ArrayDeque<>();
    private final java.util.concurrent.ConcurrentHashMap<CachePolicy, CachePolicy[]> effectivePolicyCache =
            new java.util.concurrent.ConcurrentHashMap<>(8);

    public RedisProducerGuard(
            JedisPooled jedis,
            RedisGuardrailConfig config,
            WriteBehindConfig writeBehindConfig,
            RedisKeyStrategy keyStrategy,
            String diagnosticsStreamKey,
            long diagnosticsMaxLength) {
        this(
                JedisPooledOperations.of(jedis),
                config,
                writeBehindConfig,
                keyStrategy,
                diagnosticsStreamKey,
                diagnosticsMaxLength);
    }

    public RedisProducerGuard(
            RedisClientOperations jedis,
            RedisGuardrailConfig config,
            WriteBehindConfig writeBehindConfig,
            RedisKeyStrategy keyStrategy,
            String diagnosticsStreamKey,
            long diagnosticsMaxLength) {
        this.jedis = jedis;
        this.config = config;
        this.writeBehindConfig = writeBehindConfig;
        this.keyStrategy = keyStrategy;
        this.diagnosticsStreamKey = diagnosticsStreamKey;
        this.diagnosticsMaxLength = diagnosticsMaxLength;
    }

    public void applyBackpressure() {
        if (!config.enabled() || !config.producerBackpressureEnabled()) {
            return;
        }
        RedisGuardrailSnapshot snapshot = sampleForForegroundPath();
        if ("CRITICAL".equals(snapshot.pressureLevel())) {
            producerCriticalPressureDelayCount.incrementAndGet();
            if (config.rejectWritesOnHardLimit() && isHardLimitActive(snapshot)) {
                throw new RedisBackpressureException(snapshot);
            }
            sleepQuietly(effectiveCriticalSleepMillis());
            return;
        }
        if ("WARN".equals(snapshot.pressureLevel())) {
            producerHighPressureDelayCount.incrementAndGet();
            sleepQuietly(effectiveHighSleepMillis());
        }
    }

    public RedisGuardrailSnapshot snapshot() {
        return sampleSafely();
    }

    /**
     * Non-blocking snapshot for Prometheus / Micrometer scrape threads: returns the latest
     * observed guardrail state immediately with zero foreground Redis I/O, kicking off a
     * coalesced background virtual-thread refresh when the sample interval has elapsed.
     */
    public RedisGuardrailSnapshot cachedSnapshot() {
        RedisGuardrailSnapshot current = lastSnapshot.get();
        if (!config.enabled()) {
            return current;
        }
        long now = System.currentTimeMillis();
        if (nextSampleAllowedAtEpochMillis.get() > now) {
            return current;
        }
        if (samplingInProgress.compareAndSet(false, true)) {
            long minSampleIntervalMillis = Math.max(1L, config.sampleIntervalMillis());
            Thread.ofVirtual()
                    .name("cachedb-producer-guard-scrape")
                    .start(() -> executeSampleAttempt(now, minSampleIntervalMillis));
        }
        return current;
    }

    public RedisRuntimeProfileSnapshot runtimeProfileSnapshot() {
        sampleSafely();
        return runtimeProfileSnapshot.get();
    }

    public CachePolicy effectiveCachePolicy(CachePolicy basePolicy) {
        sampleForForegroundPath();
        return cachedPolicyFor(basePolicy, RuntimeProfile.parse(runtimeProfileSnapshot.get().activeProfile()));
    }

    /** Published profile only: capacity inspection must not initiate sampling I/O. */
    CachePolicy cachedEffectiveCachePolicy(CachePolicy basePolicy) {
        return cachedPolicyFor(basePolicy, RuntimeProfile.parse(runtimeProfileSnapshot.get().activeProfile()));
    }

    private CachePolicy cachedPolicyFor(CachePolicy basePolicy, RuntimeProfile profile) {
        if (profile == RuntimeProfile.STANDARD && basePolicy.pageSize() >= 1
                && basePolicy.entityTtlSeconds() <= Integer.MAX_VALUE
                && basePolicy.pageTtlSeconds() <= Integer.MAX_VALUE) {
            return basePolicy;
        }
        CachePolicy[] cached = effectivePolicyCache.get(basePolicy);
        if (cached != null) {
            CachePolicy existing = cached[profile.ordinal()];
            if (existing != null) {
                return existing;
            }
        }
        CachePolicy computed = profile.apply(basePolicy);
        if (effectivePolicyCache.size() < 64 || cached != null) {
            CachePolicy[] slots = effectivePolicyCache.computeIfAbsent(basePolicy, ignored -> new CachePolicy[3]);
            slots[profile.ordinal()] = computed;
        }
        return computed;
    }

    public boolean shouldShedPageCacheWrites() {
        return config.shedPageCacheWritesOnHardLimit() && isHardLimitActive();
    }

    public boolean shouldShedPageCacheWrites(String namespace) {
        if (!isHardLimitActive()) {
            return false;
        }
        HardLimitEntityPolicy policy = entityPolicy(namespace);
        return policy != null
                ? policy.shedPageCacheWrites()
                : config.shedPageCacheWritesOnHardLimit();
    }

    public boolean shouldShedReadThroughCache() {
        return config.shedReadThroughCacheOnHardLimit() && isHardLimitActive();
    }

    public boolean shouldShedReadThroughCache(String namespace) {
        if (!isHardLimitActive()) {
            return false;
        }
        HardLimitEntityPolicy policy = entityPolicy(namespace);
        return policy != null
                ? policy.shedReadThroughCache()
                : config.shedReadThroughCacheOnHardLimit();
    }

    public boolean shouldShedHotSetTracking() {
        return config.shedHotSetTrackingOnHardLimit() && isHardLimitActive();
    }

    public boolean shouldShedHotSetTracking(String namespace) {
        if (!isHardLimitActive()) {
            return false;
        }
        HardLimitEntityPolicy policy = entityPolicy(namespace);
        return policy != null
                ? policy.shedHotSetTracking()
                : config.shedHotSetTrackingOnHardLimit();
    }

    public boolean shouldShedQueryIndexWrites() {
        return config.shedQueryIndexWritesOnHardLimit() && isHardLimitActive();
    }

    public boolean shouldShedQueryIndexWrites(String namespace) {
        if (!isHardLimitActive()) {
            return false;
        }
        HardLimitEntityPolicy policy = entityPolicy(namespace);
        return policy != null
                ? policy.shedQueryIndexWrites()
                : config.shedQueryIndexWritesOnHardLimit();
    }

    public boolean shouldShedQueryIndexReads() {
        return config.shedQueryIndexReadsOnHardLimit() && isHardLimitActive();
    }

    public boolean shouldShedQueryIndexReads(
            String namespace, java.util.Collection<HardLimitQueryClass> queryClasses) {
        if (!isHardLimitActive()) {
            return false;
        }
        for (HardLimitQueryClass queryClass : queryClasses) {
            HardLimitQueryPolicy queryPolicy = queryPolicy(namespace, queryClass);
            if (queryPolicy != null) {
                return queryPolicy.shedReads();
            }
        }
        HardLimitEntityPolicy entityPolicy = entityPolicy(namespace);
        if (entityPolicy != null) {
            return entityPolicy.shedQueryIndexReads();
        }
        return config.shedQueryIndexReadsOnHardLimit();
    }

    public boolean shouldShedPlannerLearning() {
        return config.shedPlannerLearningOnHardLimit() && isHardLimitActive();
    }

    public boolean shouldShedPlannerLearning(
            String namespace, java.util.Collection<HardLimitQueryClass> queryClasses) {
        if (!isHardLimitActive()) {
            return false;
        }
        for (HardLimitQueryClass queryClass : queryClasses) {
            HardLimitQueryPolicy queryPolicy = queryPolicy(namespace, queryClass);
            if (queryPolicy != null) {
                return queryPolicy.shedLearning();
            }
        }
        HardLimitEntityPolicy entityPolicy = entityPolicy(namespace);
        if (entityPolicy != null) {
            return entityPolicy.shedPlannerLearning();
        }
        return config.shedPlannerLearningOnHardLimit();
    }

    public boolean shouldAutoRecoverDegradedIndexes(String namespace) {
        HardLimitEntityPolicy policy = entityPolicy(namespace);
        if (policy != null) {
            return policy.autoRebuildIndexes();
        }
        return config.autoRecoverDegradedIndexesEnabled();
    }

    public List<RedisRuntimeProfileEvent> runtimeProfileEvents() {
        profileLock.lock();
        try {
            return List.copyOf(recentRuntimeProfileEvents);
        } finally {
            profileLock.unlock();
        }
    }

    public String manualRuntimeProfileOverride() {
        profileLock.lock();
        try {
            return manualRuntimeProfileOverride.get();
        } finally {
            profileLock.unlock();
        }
    }

    public void setManualRuntimeProfile(String profileName) {
        RedisRuntimeProfileEvent switched;
        profileLock.lock();
        try {
            RuntimeProfile selected = RuntimeProfile.parse(profileName);
            manualRuntimeProfileOverride.set(selected.name());
            switched = applyRuntimeProfileOverrideLocked(selected, "MANUAL_OVERRIDE");
        } finally {
            profileLock.unlock();
        }
        if (switched != null) {
            publishRuntimeProfileDiagnostics(switched);
        }
    }

    public void clearManualRuntimeProfileOverride() {
        RedisRuntimeProfileEvent switched;
        profileLock.lock();
        try {
            manualRuntimeProfileOverride.set(null);
            switched = updateRuntimeProfileLocked(lastSnapshot.get());
        } finally {
            profileLock.unlock();
        }
        if (switched != null) {
            publishRuntimeProfileDiagnostics(switched);
        }
    }

    public Map<String, String> activeRuntimeProfileProperties() {
        sampleSafely(); // Redis I/O must not run while holding the profile monitor.
        profileLock.lock();
        try {
        RuntimeProfile profile = RuntimeProfile.parse(runtimeProfileSnapshot.get().activeProfile());
        LinkedHashMap<String, String> values = new LinkedHashMap<>();
        values.put("profile", profile.name());
        values.put("mode", manualRuntimeProfileOverride.get() == null ? "AUTO" : "MANUAL");
        values.put(
                "automaticSwitchingEnabled",
                String.valueOf(config.automaticRuntimeProfileSwitchingEnabled()));
        values.put("hotEntityLimitFactor", String.valueOf(profile.hotEntityLimitFactor));
        values.put("pageSizeFactor", String.valueOf(profile.pageSizeFactor));
        values.put("entityTtlCapSeconds", String.valueOf(profile.entityTtlCapSeconds));
        values.put("pageTtlCapSeconds", String.valueOf(profile.pageTtlCapSeconds));
        values.put("highSleepMillisBonus", String.valueOf(profile.highSleepMillisBonus));
        values.put("criticalSleepMillisBonus", String.valueOf(profile.criticalSleepMillisBonus));
        values.put(
                "effectiveHighSleepMillis",
                String.valueOf(profile.adjustHighSleep(config.highSleepMillis())));
        values.put(
                "effectiveCriticalSleepMillis",
                String.valueOf(profile.adjustCriticalSleep(config.criticalSleepMillis())));
        return values;
        } finally {
            profileLock.unlock();
        }
    }

    private RedisGuardrailSnapshot sampleNow(long now) {
        Object memoryInfoResponse = jedis.memoryInfo(keyStrategy.compactionStatsKey());
        String memoryInfo =
                memoryInfoResponse instanceof byte[] bytes
                        ? new String(bytes, StandardCharsets.UTF_8)
                        : String.valueOf(memoryInfoResponse);
        Map<String, String> memoryStats = parseInfo(memoryInfo);
        long usedMemory = parseLong(memoryStats.get("used_memory"));
        long usedMemoryPeak = parseLong(memoryStats.get("used_memory_peak"));
        long maxMemory = parseLong(memoryStats.get("maxmemory"));
        String maxMemoryPolicy = memoryStats.getOrDefault("maxmemory_policy", "unknown");
        boolean maxMemoryPolicyExpected = maxmemoryPolicyExpected(maxMemoryPolicy);
        CompactionAndBacklogSample queueSample = sampleCompactionAndBacklog();
        long pendingCount = queueSample.pendingCount();
        long payloadCount = queueSample.payloadCount();
        long hardRejectedWriteCount = queueSample.hardRejectedWriteCount();
        long backlog = queueSample.backlog();

        String pressureLevel = "NORMAL";
        if (config.usedMemoryCriticalBytes() > 0
                && usedMemory >= config.usedMemoryCriticalBytes()) {
            pressureLevel = "CRITICAL";
        } else if (memoryPercentExceeded(
                usedMemory, maxMemory, config.usedMemoryCriticalMaxmemoryPercent())) {
            pressureLevel = "CRITICAL";
        } else if (config.writeBehindBacklogCriticalThreshold() > 0
                && backlog >= config.writeBehindBacklogCriticalThreshold()) {
            pressureLevel = "CRITICAL";
        } else if (config.compactionPendingCriticalThreshold() > 0
                && pendingCount >= config.compactionPendingCriticalThreshold()) {
            pressureLevel = "CRITICAL";
        } else if (config.usedMemoryWarnBytes() > 0 && usedMemory >= config.usedMemoryWarnBytes()) {
            pressureLevel = "WARN";
        } else if (memoryPercentExceeded(
                usedMemory, maxMemory, config.usedMemoryWarnMaxmemoryPercent())) {
            pressureLevel = "WARN";
        } else if (config.warnOnMissingMaxmemory() && maxMemory <= 0L) {
            pressureLevel = "WARN";
        } else if (!maxMemoryPolicyExpected) {
            pressureLevel = "WARN";
        } else if (config.writeBehindBacklogWarnThreshold() > 0
                && backlog >= config.writeBehindBacklogWarnThreshold()) {
            pressureLevel = "WARN";
        } else if (config.compactionPendingWarnThreshold() > 0
                && pendingCount >= config.compactionPendingWarnThreshold()) {
            pressureLevel = "WARN";
        }

        RedisGuardrailSnapshot snapshot =
                new RedisGuardrailSnapshot(
                        usedMemory,
                        usedMemoryPeak,
                        maxMemory,
                        maxMemoryPolicy,
                        maxMemory > 0L,
                        maxMemoryPolicyExpected,
                        backlog,
                        pendingCount,
                        payloadCount,
                        hardRejectedWriteCount,
                        producerHighPressureDelayCount.get(),
                        producerCriticalPressureDelayCount.get(),
                        now,
                        pressureLevel);
        updateRuntimeProfile(snapshot);
        lastSnapshot.set(snapshot);
        return snapshot;
    }

    private record CompactionAndBacklogSample(
            long pendingCount, long payloadCount, long hardRejectedWriteCount, long backlog) {}

    private static redis.clients.jedis.AbstractPipeline openPipelineQuietly(RedisClientOperations jedis) {
        try {
            return jedis.pipeline();
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private CompactionAndBacklogSample sampleCompactionAndBacklog() {
        var activeStreams = writeBehindConfig.activeStreamKeys();
        boolean durableCompaction = writeBehindConfig.durableCompactionEnabled();
        var pipe = openPipelineQuietly(jedis);
        if (pipe != null) {
            if (keyStrategy instanceof ClusterHashTagKeyStrategy cluster && cluster.namespaceSharded()) {
                var namespaces = cluster.namespaces();
                var statsResponses = new java.util.ArrayList<redis.clients.jedis.Response<Map<String, String>>>(namespaces.size());
                var streamResponses = new java.util.ArrayList<java.util.List<redis.clients.jedis.Response<Long>>>(namespaces.size());
                try (pipe) {
                    for (String namespace : namespaces) {
                        statsResponses.add(pipe.hgetAll(cluster.compactionStatsKey(namespace)));
                        var nsStreams = new java.util.ArrayList<redis.clients.jedis.Response<Long>>(activeStreams.size());
                        for (String stream : activeStreams) {
                            nsStreams.add(pipe.xlen(cluster.writeStreamKey(stream, namespace)));
                        }
                        streamResponses.add(nsStreams);
                    }
                    pipe.sync();
                } catch (RuntimeException ignored) {
                    return sampleCompactionAndBacklogFallback();
                }
                long pendingCount = 0L;
                long payloadCount = 0L;
                long hardRejectedWriteCount = 0L;
                long backlog = 0L;
                for (int i = 0; i < namespaces.size(); i++) {
                    Map<String, String> stats = safeResponse(statsResponses.get(i), Map.of());
                    long nsPending = parseLong(stats.get("pendingCount"));
                    pendingCount += nsPending;
                    payloadCount += parseLong(stats.get("payloadCount"));
                    hardRejectedWriteCount += parseLong(stats.get("hardRejectedWriteCount"));
                    long streamCount = 0L;
                    for (var resp : streamResponses.get(i)) {
                        streamCount += Math.max(0L, safeResponse(resp, 0L));
                    }
                    backlog += (durableCompaction && !stats.isEmpty())
                            ? Math.max(nsPending, streamCount)
                            : streamCount;
                }
                return new CompactionAndBacklogSample(pendingCount, payloadCount, hardRejectedWriteCount, backlog);
            }
            redis.clients.jedis.Response<Map<String, String>> statsResp;
            var streamResps = new java.util.ArrayList<redis.clients.jedis.Response<Long>>(activeStreams.size());
            try (pipe) {
                statsResp = pipe.hgetAll(keyStrategy.compactionStatsKey());
                for (String stream : activeStreams) {
                    streamResps.add(pipe.xlen(stream));
                }
                pipe.sync();
            } catch (RuntimeException ignored) {
                return sampleCompactionAndBacklogFallback();
            }
            Map<String, String> stats = safeResponse(statsResp, Map.of());
            long pendingCount = parseLong(stats.get("pendingCount"));
            long payloadCount = parseLong(stats.get("payloadCount"));
            long hardRejectedWriteCount = parseLong(stats.get("hardRejectedWriteCount"));
            long backlog;
            if (durableCompaction && (pendingCount > 0L || !stats.isEmpty())) {
                backlog = pendingCount;
            } else {
                long streamTotal = 0L;
                for (var resp : streamResps) {
                    streamTotal += Math.max(0L, safeResponse(resp, 0L));
                }
                backlog = streamTotal;
            }
            return new CompactionAndBacklogSample(pendingCount, payloadCount, hardRejectedWriteCount, backlog);
        }
        return sampleCompactionAndBacklogFallback();
    }

    private CompactionAndBacklogSample sampleCompactionAndBacklogFallback() {
        Map<String, String> compactionStats = compactionStats();
        long pendingCount = parseLong(compactionStats.get("pendingCount"));
        long payloadCount = parseLong(compactionStats.get("payloadCount"));
        long hardRejectedWriteCount = parseLong(compactionStats.get("hardRejectedWriteCount"));
        long backlog = RedisBacklogEstimator.estimateWriteBehindBacklog(jedis, keyStrategy, writeBehindConfig);
        return new CompactionAndBacklogSample(pendingCount, payloadCount, hardRejectedWriteCount, backlog);
    }

    private static <V> V safeResponse(redis.clients.jedis.Response<V> response, V fallback) {
        try {
            V value = response.get();
            return value != null ? value : fallback;
        } catch (RuntimeException ignored) {
            return fallback;
        }
    }

    private Map<String, String> compactionStats() {
        if (!(keyStrategy instanceof ClusterHashTagKeyStrategy cluster) || !cluster.namespaceSharded())
            return jedis.commands().hgetAll(keyStrategy.compactionStatsKey());
        Map<String, Long> counts = new java.util.HashMap<>();
        for (String namespace : cluster.namespaces()) {
            var stats = jedis.commands().hgetAll(keyStrategy.compactionStatsKey(namespace));
            for (String name : java.util.List.of("pendingCount", "payloadCount", "hardRejectedWriteCount"))
                counts.merge(name, parseLong(stats.get(name)), Long::sum);
        }
        Map<String, String> result = new java.util.HashMap<>();
        counts.forEach((name, count) -> result.put(name, Long.toString(count)));
        return result;
    }

    /**
     * Non-blocking foreground guardrail sampler: once warmed with an initial sample and a positive
     * sample interval, refreshes run on a single coalesced background virtual thread so user
     * requests never experience periodic INFO/HGETALL/XLEN latency spikes.
     */
    private RedisGuardrailSnapshot sampleForForegroundPath() {
        long now = System.currentTimeMillis();
        RedisGuardrailSnapshot current = lastSnapshot.get();
        long configuredInterval = config.sampleIntervalMillis();
        if (current.lastSampleAtEpochMillis() == 0L || configuredInterval <= 0L) {
            return sampleSafely();
        }
        if (nextSampleAllowedAtEpochMillis.get() > now) {
            return current;
        }
        if (samplingInProgress.compareAndSet(false, true)) {
            long minSampleIntervalMillis = Math.max(1L, configuredInterval);
            Thread.ofVirtual()
                    .name("cachedb-producer-guard-sample")
                    .start(() -> executeSampleAttempt(now, minSampleIntervalMillis));
        }
        return current;
    }

    private RedisGuardrailSnapshot sampleSafely() {
        long now = System.currentTimeMillis();
        RedisGuardrailSnapshot current = lastSnapshot.get();
        long minSampleIntervalMillis = Math.max(1L, config.sampleIntervalMillis());
        long nextAllowedAt = nextSampleAllowedAtEpochMillis.get();
        if (nextAllowedAt > now) {
            return current;
        }
        if (!samplingInProgress.compareAndSet(false, true)) {
            return current;
        }
        return executeSampleAttempt(now, minSampleIntervalMillis);
    }

    private RedisGuardrailSnapshot executeSampleAttempt(long now, long minSampleIntervalMillis) {
        try {
            RedisGuardrailSnapshot snapshot = sampleNow(now);
            nextSampleAllowedAtEpochMillis.set(now + minSampleIntervalMillis);
            return snapshot;
        } catch (RuntimeException ignored) {
            long failureCooldownMillis = Math.max(minSampleIntervalMillis, 1_000L);
            nextSampleAllowedAtEpochMillis.set(now + failureCooldownMillis);
            return lastSnapshot.get();
        } finally {
            samplingInProgress.set(false);
        }
    }

    private void updateRuntimeProfile(RedisGuardrailSnapshot snapshot) {
        RedisRuntimeProfileEvent switched;
        profileLock.lock();
        try {
            switched = updateRuntimeProfileLocked(snapshot);
        } finally {
            profileLock.unlock();
        }
        if (switched != null) {
            publishRuntimeProfileDiagnostics(switched);
        }
    }

    private RedisRuntimeProfileEvent updateRuntimeProfileLocked(RedisGuardrailSnapshot snapshot) {
        RedisRuntimeProfileSnapshot current = runtimeProfileSnapshot.get();
        long normalSamples =
                "NORMAL".equals(snapshot.pressureLevel())
                        ? current.normalPressureSamples() + 1L
                        : 0L;
        long warnSamples =
                "WARN".equals(snapshot.pressureLevel()) ? current.warnPressureSamples() + 1L : 0L;
        long criticalSamples =
                "CRITICAL".equals(snapshot.pressureLevel())
                        ? current.criticalPressureSamples() + 1L
                        : 0L;
        RuntimeProfile activeProfile = RuntimeProfile.parse(current.activeProfile());
        String manualOverride = manualRuntimeProfileOverride.get();

        if (manualOverride != null && !manualOverride.isBlank()) {
            return applyRuntimeProfileOverrideLocked(
                    RuntimeProfile.parse(manualOverride), snapshot.pressureLevel());
        }

        if (config.automaticRuntimeProfileSwitchingEnabled()) {
            if ("CRITICAL".equals(snapshot.pressureLevel())
                    && criticalSamples >= Math.max(1, config.criticalSamplesToAggressive())) {
                activeProfile = RuntimeProfile.AGGRESSIVE;
            } else if ("WARN".equals(snapshot.pressureLevel())
                    && warnSamples >= Math.max(1, config.warnSamplesToBalanced())) {
                activeProfile =
                        current.activeProfile().equals("AGGRESSIVE")
                                ? RuntimeProfile.AGGRESSIVE
                                : RuntimeProfile.BALANCED;
            } else if ("WARN".equals(snapshot.pressureLevel())
                    && current.activeProfile().equals("AGGRESSIVE")
                    && warnSamples >= Math.max(1, config.warnSamplesToDeescalateAggressive())) {
                activeProfile = RuntimeProfile.BALANCED;
            } else if ("NORMAL".equals(snapshot.pressureLevel())
                    && normalSamples >= Math.max(1, config.normalSamplesToStandard())) {
                activeProfile = RuntimeProfile.STANDARD;
            }
        }

        long switchCount = current.switchCount();
        long lastSwitchedAtEpochMillis = current.lastSwitchedAtEpochMillis();
        String previousProfile = current.activeProfile();
        RedisRuntimeProfileEvent switched = null;
        if (!activeProfile.name().equals(current.activeProfile())) {
            switchCount++;
            lastSwitchedAtEpochMillis = snapshot.lastSampleAtEpochMillis();
            switched =
                    new RedisRuntimeProfileEvent(
                            previousProfile,
                            activeProfile.name(),
                            snapshot.pressureLevel(),
                            Instant.ofEpochMilli(snapshot.lastSampleAtEpochMillis()),
                            switchCount,
                            snapshot.usedMemoryBytes(),
                            snapshot.writeBehindBacklog(),
                            snapshot.compactionPendingCount());
            appendRuntimeProfileEventLocked(switched);
        }

        runtimeProfileSnapshot.set(
                new RedisRuntimeProfileSnapshot(
                        activeProfile.name(),
                        snapshot.pressureLevel(),
                        switchCount,
                        lastSwitchedAtEpochMillis,
                        normalSamples,
                        warnSamples,
                        criticalSamples));
        return switched;
    }

    private RedisRuntimeProfileEvent applyRuntimeProfileOverrideLocked(
            RuntimeProfile selectedProfile, String pressureLevel) {
        RedisRuntimeProfileSnapshot current = runtimeProfileSnapshot.get();
        long switchCount = current.switchCount();
        long lastSwitchedAtEpochMillis = current.lastSwitchedAtEpochMillis();
        String previousProfile = current.activeProfile();
        long sampledAt = System.currentTimeMillis();
        RedisRuntimeProfileEvent switched = null;
        if (!selectedProfile.name().equals(previousProfile)) {
            switchCount++;
            lastSwitchedAtEpochMillis = sampledAt;
            RedisGuardrailSnapshot snapshot = lastSnapshot.get();
            switched =
                    new RedisRuntimeProfileEvent(
                            previousProfile,
                            selectedProfile.name(),
                            pressureLevel,
                            Instant.ofEpochMilli(sampledAt),
                            switchCount,
                            snapshot.usedMemoryBytes(),
                            snapshot.writeBehindBacklog(),
                            snapshot.compactionPendingCount());
            appendRuntimeProfileEventLocked(switched);
        }
        runtimeProfileSnapshot.set(
                new RedisRuntimeProfileSnapshot(
                        selectedProfile.name(),
                        pressureLevel,
                        switchCount,
                        lastSwitchedAtEpochMillis,
                        current.normalPressureSamples(),
                        current.warnPressureSamples(),
                        current.criticalPressureSamples()));
        return switched;
    }

    private RuntimeProfile activeRuntimeProfile() {
        sampleForForegroundPath();
        return RuntimeProfile.parse(runtimeProfileSnapshot.get().activeProfile());
    }

    private boolean isHardLimitActive() {
        return isHardLimitActive(sampleForForegroundPath());
    }

    private boolean isHardLimitActive(RedisGuardrailSnapshot snapshot) {
        if (config.usedMemoryCriticalBytes() > 0
                && snapshot.usedMemoryBytes() >= config.usedMemoryCriticalBytes()) {
            return true;
        }
        if (memoryPercentExceeded(
                snapshot.usedMemoryBytes(),
                snapshot.maxMemoryBytes(),
                config.usedMemoryCriticalMaxmemoryPercent())) {
            return true;
        }
        if (config.writeBehindBacklogHardLimit() > 0
                && snapshot.writeBehindBacklog() >= config.writeBehindBacklogHardLimit()) {
            return true;
        }
        if (config.compactionPendingHardLimit() > 0
                && snapshot.compactionPendingCount() >= config.compactionPendingHardLimit()) {
            return true;
        }
        return config.compactionPayloadHardLimit() > 0
                && snapshot.compactionPayloadCount() >= config.compactionPayloadHardLimit();
    }

    private boolean memoryPercentExceeded(
            long usedMemoryBytes, long maxMemoryBytes, int thresholdPercent) {
        return thresholdPercent > 0
                && maxMemoryBytes > 0
                && usedMemoryBytes > 0
                && usedMemoryBytes * 100L >= maxMemoryBytes * (long) thresholdPercent;
    }

    private boolean maxmemoryPolicyExpected(String actualPolicy) {
        if (!config.warnOnUnexpectedMaxmemoryPolicy()) {
            return true;
        }
        String expectedPolicy = config.expectedMaxmemoryPolicy();
        if (expectedPolicy == null || expectedPolicy.isBlank()) {
            return true;
        }
        return actualPolicy != null && expectedPolicy.trim().equalsIgnoreCase(actualPolicy.trim());
    }

    private HardLimitEntityPolicy entityPolicy(String namespace) {
        for (HardLimitEntityPolicy policy : config.entityPolicies()) {
            if (policy.matches(namespace)) {
                return policy;
            }
        }
        return null;
    }

    private HardLimitQueryPolicy queryPolicy(String namespace, HardLimitQueryClass queryClass) {
        for (HardLimitQueryPolicy policy : config.queryPolicies()) {
            if (policy.matches(namespace, queryClass)) {
                return policy;
            }
        }
        return null;
    }

    private void appendRuntimeProfileEventLocked(RedisRuntimeProfileEvent event) {
        if (recentRuntimeProfileEvents.size() >= 64) {
            recentRuntimeProfileEvents.removeFirst();
        }
        recentRuntimeProfileEvents.addLast(event);
    }

    private void publishRuntimeProfileDiagnostics(RedisRuntimeProfileEvent event) {
        if (diagnosticsStreamKey == null || diagnosticsStreamKey.isBlank()) {
            return;
        }
        LinkedHashMap<String, String> fields = LinkedHashMap.newLinkedHashMap(12);
        fields.put("source", "redis-runtime-profile");
        fields.put("note", event.fromProfile() + "->" + event.toProfile());
        fields.put("status", healthStatusForPressure(event.pressureLevel()));
        fields.put("recordedAt", event.switchedAt().toString());
        fields.put("eventType", "RUNTIME_PROFILE_SWITCH");
        fields.put("fromProfile", event.fromProfile());
        fields.put("toProfile", event.toProfile());
        fields.put("pressureLevel", event.pressureLevel());
        fields.put("switchCount", String.valueOf(event.switchCount()));
        fields.put("usedMemoryBytes", String.valueOf(event.usedMemoryBytes()));
        fields.put("writeBehindBacklog", String.valueOf(event.writeBehindBacklog()));
        fields.put("compactionPendingCount", String.valueOf(event.compactionPendingCount()));
        try {
            jedis.commands().xadd(diagnosticsStreamKey, XAddParams.xAddParams(), fields);
            if (diagnosticsMaxLength > 0) {
                jedis.commands().xtrim(diagnosticsStreamKey, diagnosticsMaxLength, true);
            }
        } catch (RuntimeException ignored) {
            // Diagnostics should not block producer-path switching.
        }
    }

    private String healthStatusForPressure(String pressureLevel) {
        return switch (pressureLevel) {
            case "CRITICAL" -> "DOWN";
            case "WARN" -> "DEGRADED";
            default -> "UP";
        };
    }

    private long effectiveHighSleepMillis() {
        return activeRuntimeProfile().adjustHighSleep(config.highSleepMillis());
    }

    private long effectiveCriticalSleepMillis() {
        return activeRuntimeProfile().adjustCriticalSleep(config.criticalSleepMillis());
    }

    private Map<String, String> parseInfo(String info) {
        LinkedHashMap<String, String> values = LinkedHashMap.newLinkedHashMap(16);
        if (info == null || info.isEmpty()) {
            return values;
        }
        int len = info.length();
        int start = 0;
        while (start < len) {
            int end = info.indexOf('\n', start);
            if (end < 0) {
                end = len;
            }
            int lineEnd = end;
            if (lineEnd > start && info.charAt(lineEnd - 1) == '\r') {
                lineEnd--;
            }
            if (lineEnd > start && info.charAt(start) != '#') {
                int separator = info.indexOf(':', start);
                if (separator > start && separator < lineEnd) {
                    values.put(info.substring(start, separator), info.substring(separator + 1, lineEnd));
                }
            }
            start = end + 1;
        }
        return values;
    }

    private long parseLong(String value) {
        if (value == null || value.isBlank()) {
            return 0L;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException exception) {
            return 0L;
        }
    }

    private void sleepQuietly(long sleepMillis) {
        if (sleepMillis <= 0L) {
            return;
        }
        try {
            Thread.sleep(sleepMillis);
        } catch (InterruptedException interruptedException) {
            Thread.currentThread().interrupt();
        }
    }

    private enum RuntimeProfile {
        STANDARD(1.0d, 1.0d, Integer.MAX_VALUE, Integer.MAX_VALUE, 0L, 0L),
        BALANCED(0.75d, 0.85d, 1_800, 600, 1L, 3L),
        AGGRESSIVE(0.55d, 0.70d, 900, 300, 3L, 6L);

        private final double hotEntityLimitFactor;
        private final double pageSizeFactor;
        private final int entityTtlCapSeconds;
        private final int pageTtlCapSeconds;
        private final long highSleepMillisBonus;
        private final long criticalSleepMillisBonus;

        RuntimeProfile(
                double hotEntityLimitFactor,
                double pageSizeFactor,
                int entityTtlCapSeconds,
                int pageTtlCapSeconds,
                long highSleepMillisBonus,
                long criticalSleepMillisBonus) {
            this.hotEntityLimitFactor = hotEntityLimitFactor;
            this.pageSizeFactor = pageSizeFactor;
            this.entityTtlCapSeconds = entityTtlCapSeconds;
            this.pageTtlCapSeconds = pageTtlCapSeconds;
            this.highSleepMillisBonus = highSleepMillisBonus;
            this.criticalSleepMillisBonus = criticalSleepMillisBonus;
        }

        private CachePolicy apply(CachePolicy basePolicy) {
            if (this == STANDARD && basePolicy.pageSize() >= 1
                    && basePolicy.entityTtlSeconds() <= Integer.MAX_VALUE
                    && basePolicy.pageTtlSeconds() <= Integer.MAX_VALUE) return basePolicy;
            return CachePolicy.builder()
                    .accessDebounceMillis(basePolicy.accessDebounceMillis())
                    .recentTouchSlots(basePolicy.recentTouchSlots())
                    .nearCachePolicy(basePolicy.nearCachePolicy())
                    .hotEntityLimit(
                            basePolicy.hotEntityLimit() <= 0
                                    ? basePolicy.hotEntityLimit()
                                    : Math.max(
                                            1,
                                            (int)
                                                    Math.round(
                                                            basePolicy.hotEntityLimit()
                                                                    * hotEntityLimitFactor)))
                    .pageSize(Math.max(1, (int) Math.round(basePolicy.pageSize() * pageSizeFactor)))
                    .lruEvictionEnabled(basePolicy.lruEvictionEnabled())
                    .entityTtlSeconds(
                            basePolicy.entityTtlSeconds() <= 0L
                                    ? 0L
                                    : Math.min(basePolicy.entityTtlSeconds(), entityTtlCapSeconds))
                    .pageTtlSeconds(
                            basePolicy.pageTtlSeconds() <= 0L
                                    ? 0L
                                    : Math.min(basePolicy.pageTtlSeconds(), pageTtlCapSeconds))
                    .hotPolicy(basePolicy.hotPolicy())
                    .build();
        }

        private long adjustHighSleep(long baseSleepMillis) {
            return baseSleepMillis + highSleepMillisBonus;
        }

        private long adjustCriticalSleep(long baseSleepMillis) {
            return baseSleepMillis + criticalSleepMillisBonus;
        }

        private static RuntimeProfile parse(String value) {
            return switch (value.toUpperCase()) {
                case "BALANCED" -> BALANCED;
                case "AGGRESSIVE" -> AGGRESSIVE;
                default -> STANDARD;
            };
        }
    }
}
