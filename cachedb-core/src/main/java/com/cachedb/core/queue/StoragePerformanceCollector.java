package com.reactor.cachedb.core.queue;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

public class StoragePerformanceCollector {

    private static final int SAMPLE_LIMIT = 256;
    private static final int SAMPLE_MASK = SAMPLE_LIMIT - 1;
    private static final int BREAKDOWN_TAG_LIMIT = 1_024;
    private static final String OVERFLOW_TAG = "__overflow__";
    private static final StoragePerformanceCollector NO_OP = new NoOpStoragePerformanceCollector();

    private final LatencyAccumulator redisRead = new LatencyAccumulator();
    private final LatencyAccumulator redisWrite = new LatencyAccumulator();
    private final LatencyAccumulator postgresRead = new LatencyAccumulator();
    private final LatencyAccumulator postgresWrite = new LatencyAccumulator();
    private final ConcurrentHashMap<String, LatencyAccumulator> redisReadBreakdown = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, LatencyAccumulator> redisWriteBreakdown = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, LatencyAccumulator> postgresReadBreakdown = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, LatencyAccumulator> postgresWriteBreakdown = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CacheAdmissionAccumulator> cacheAdmissionBreakdown = new ConcurrentHashMap<>();

    public static StoragePerformanceCollector noop() {
        return NO_OP;
    }

    public long redisReadOperationCount() { return redisRead.operationCount.sum(); }
    public long redisReadTotalMicros() { return redisRead.totalMicros.sum(); }
    public long redisWriteOperationCount() { return redisWrite.operationCount.sum(); }
    public long redisWriteTotalMicros() { return redisWrite.totalMicros.sum(); }
    public long sqlWriteOperationCount() { return postgresWrite.operationCount.sum(); }
    public long sqlWriteTotalMicros() { return postgresWrite.totalMicros.sum(); }

    public void recordRedisRead(long elapsedMicros) {
        record(redisRead, redisReadBreakdown, PerformanceObservationContext.currentTag(), elapsedMicros);
    }

    public void recordRedisRead(String tag, long elapsedMicros) {
        record(redisRead, redisReadBreakdown, tag, elapsedMicros);
    }

    public void recordRedisWrite(long elapsedMicros) {
        record(redisWrite, redisWriteBreakdown, PerformanceObservationContext.currentTag(), elapsedMicros);
    }

    public void recordRedisWrite(String tag, long elapsedMicros) {
        record(redisWrite, redisWriteBreakdown, tag, elapsedMicros);
    }

    public void recordPostgresRead(long elapsedMicros) {
        record(postgresRead, postgresReadBreakdown, PerformanceObservationContext.currentTag(), elapsedMicros);
    }

    public void recordPostgresRead(String tag, long elapsedMicros) {
        record(postgresRead, postgresReadBreakdown, tag, elapsedMicros);
    }

    public void recordSqlRead(long elapsedMicros) {
        recordPostgresRead(elapsedMicros);
    }

    public void recordSqlRead(String tag, long elapsedMicros) {
        recordPostgresRead(tag, elapsedMicros);
    }

    public void recordPostgresWrite(long elapsedMicros) {
        record(postgresWrite, postgresWriteBreakdown, PerformanceObservationContext.currentTag(), elapsedMicros);
    }

    public void recordPostgresWrite(String tag, long elapsedMicros) {
        record(postgresWrite, postgresWriteBreakdown, tag, elapsedMicros);
    }

    public void recordSqlWrite(long elapsedMicros) {
        recordPostgresWrite(elapsedMicros);
    }

    public void recordSqlWrite(String tag, long elapsedMicros) {
        recordPostgresWrite(tag, elapsedMicros);
    }

    public void recordCacheAdmission(String tag, boolean admitted) {
        String normalized = normalizeTag(tag);
        if (normalized.isEmpty()) {
            return;
        }
        CacheAdmissionAccumulator acc = cacheAdmissionBreakdown.get(normalized);
        if (acc == null) {
            String boundedTag = cacheAdmissionBreakdown.size() < BREAKDOWN_TAG_LIMIT ? normalized : OVERFLOW_TAG;
            acc = cacheAdmissionBreakdown.get(boundedTag);
            if (acc == null) {
                acc = cacheAdmissionBreakdown.computeIfAbsent(boundedTag, ignored -> new CacheAdmissionAccumulator());
            }
        }
        acc.recordAdmission(admitted);
    }

    public void recordCacheEviction(String tag, long evictedCount) {
        String normalized = normalizeTag(tag);
        if (normalized.isEmpty() || evictedCount <= 0L) {
            return;
        }
        CacheAdmissionAccumulator acc = cacheAdmissionBreakdown.get(normalized);
        if (acc == null) {
            String boundedTag = cacheAdmissionBreakdown.size() < BREAKDOWN_TAG_LIMIT ? normalized : OVERFLOW_TAG;
            acc = cacheAdmissionBreakdown.get(boundedTag);
            if (acc == null) {
                acc = cacheAdmissionBreakdown.computeIfAbsent(boundedTag, ignored -> new CacheAdmissionAccumulator());
            }
        }
        acc.recordEviction(evictedCount);
    }

    public StoragePerformanceSnapshot snapshot() {
        return new StoragePerformanceSnapshot(
                redisRead.snapshot(),
                redisWrite.snapshot(),
                postgresRead.snapshot(),
                postgresWrite.snapshot(),
                snapshot(redisReadBreakdown),
                snapshot(redisWriteBreakdown),
                snapshot(postgresReadBreakdown),
                snapshot(postgresWriteBreakdown),
                snapshotAdmission(cacheAdmissionBreakdown)
        );
    }

    public StoragePerformanceSnapshot reset() {
        StoragePerformanceSnapshot snapshot = snapshot();
        redisRead.clear();
        redisWrite.clear();
        postgresRead.clear();
        postgresWrite.clear();
        clear(redisReadBreakdown);
        clear(redisWriteBreakdown);
        clear(postgresReadBreakdown);
        clear(postgresWriteBreakdown);
        clearAdmission(cacheAdmissionBreakdown);
        return snapshot;
    }

    public boolean enabled() {
        return true;
    }

    private void record(
            LatencyAccumulator aggregate,
            ConcurrentHashMap<String, LatencyAccumulator> breakdown,
            String tag,
            long elapsedMicros
    ) {
        long nowMillis = System.currentTimeMillis();
        aggregate.record(elapsedMicros, nowMillis);
        String normalized = normalizeTag(tag);
        if (!normalized.isEmpty()) {
            LatencyAccumulator target = breakdown.get(normalized);
            if (target == null) {
                String boundedTag = breakdown.size() < BREAKDOWN_TAG_LIMIT ? normalized : OVERFLOW_TAG;
                target = breakdown.get(boundedTag);
                if (target == null) {
                    target = breakdown.computeIfAbsent(boundedTag, ignored -> new LatencyAccumulator());
                }
            }
            target.record(elapsedMicros, nowMillis);
        }
    }

    private String boundedTag(ConcurrentHashMap<String, ?> breakdown, String tag) {
        if (breakdown.containsKey(tag) || breakdown.size() < BREAKDOWN_TAG_LIMIT) {
            return tag;
        }
        return OVERFLOW_TAG;
    }

    private Map<String, LatencyMetricSnapshot> snapshot(ConcurrentHashMap<String, LatencyAccumulator> accumulators) {
        ArrayList<String> keys = new ArrayList<>(accumulators.keySet());
        Collections.sort(keys);
        LinkedHashMap<String, LatencyMetricSnapshot> snapshot = new LinkedHashMap<>(keys.size());
        for (String key : keys) {
            LatencyAccumulator acc = accumulators.get(key);
            if (acc != null) {
                snapshot.put(key, acc.snapshot());
            }
        }
        return Map.copyOf(snapshot);
    }

    private void clear(ConcurrentHashMap<String, LatencyAccumulator> accumulators) {
        for (LatencyAccumulator accumulator : accumulators.values()) {
            accumulator.clear();
        }
        accumulators.clear();
    }

    private Map<String, CacheAdmissionMetricSnapshot> snapshotAdmission(ConcurrentHashMap<String, CacheAdmissionAccumulator> accumulators) {
        ArrayList<String> keys = new ArrayList<>(accumulators.keySet());
        Collections.sort(keys);
        LinkedHashMap<String, CacheAdmissionMetricSnapshot> snapshot = new LinkedHashMap<>(keys.size());
        for (String key : keys) {
            CacheAdmissionAccumulator acc = accumulators.get(key);
            if (acc != null) {
                snapshot.put(key, acc.snapshot());
            }
        }
        return Map.copyOf(snapshot);
    }

    private void clearAdmission(ConcurrentHashMap<String, CacheAdmissionAccumulator> accumulators) {
        for (CacheAdmissionAccumulator accumulator : accumulators.values()) {
            accumulator.clear();
        }
        accumulators.clear();
    }

    private String normalizeTag(String tag) {
        if (tag == null || tag.isEmpty()) {
            return "";
        }
        int len = tag.length();
        if (tag.charAt(0) > ' ' && tag.charAt(len - 1) > ' ') {
            return tag;
        }
        return tag.trim();
    }

    private static final class LatencyAccumulator {
        private static final VarHandle LONG_ARRAY = MethodHandles.arrayElementVarHandle(long[].class);
        private static final long UNSET = -1L;

        private final LongAdder operationCount = new LongAdder();
        private final LongAdder totalMicros = new LongAdder();
        private final AtomicLong maxMicros = new AtomicLong();
        private final AtomicLong lastMicros = new AtomicLong();
        private final AtomicLong lastObservedAtEpochMillis = new AtomicLong();
        private final AtomicLong sampleIndex = new AtomicLong();
        private volatile boolean ringFull;
        private final long[] samples = new long[SAMPLE_LIMIT];

        LatencyAccumulator() {
            Arrays.fill(samples, UNSET);
        }

        void record(long elapsedMicros, long nowMillis) {
            long normalized = Math.max(0L, elapsedMicros);
            operationCount.increment();
            totalMicros.add(normalized);
            long currentMax = maxMicros.getOpaque();
            if (normalized > currentMax) {
                updateMax(normalized, currentMax);
            }
            if (lastMicros.getOpaque() != normalized) {
                lastMicros.setOpaque(normalized);
            }
            if (lastObservedAtEpochMillis.getOpaque() != nowMillis) {
                lastObservedAtEpochMillis.setOpaque(nowMillis);
            }
            int slot;
            if (!ringFull) {
                long idx = sampleIndex.getAndIncrement();
                if (idx >= SAMPLE_LIMIT - 1) {
                    ringFull = true;
                }
                slot = (int) (idx & SAMPLE_MASK);
            } else {
                slot = java.util.concurrent.ThreadLocalRandom.current().nextInt(SAMPLE_LIMIT);
            }
            LONG_ARRAY.setRelease(samples, slot, normalized);
        }

        private void updateMax(long candidate, long observed) {
            long current = observed;
            while (candidate > current) {
                long witness = maxMicros.compareAndExchangeRelease(current, candidate);
                if (witness == current) {
                    return;
                }
                current = witness;
            }
        }

        LatencyMetricSnapshot snapshot() {
            long count = operationCount.sum();
            if (count == 0L) {
                return LatencyMetricSnapshot.empty();
            }
            long[] buffer = new long[SAMPLE_LIMIT];
            int collected = 0;
            for (int i = 0; i < SAMPLE_LIMIT; i++) {
                long value = (long) LONG_ARRAY.getAcquire(samples, i);
                if (value != UNSET) {
                    buffer[collected++] = value;
                }
            }
            if (collected == 0) {
                long fallback = lastMicros.get();
                buffer[0] = fallback;
                collected = 1;
            } else {
                Arrays.sort(buffer, 0, collected);
            }
            return new LatencyMetricSnapshot(
                    count,
                    totalMicros.sum() / Math.max(1L, count),
                    percentile(buffer, collected, 0.95d),
                    percentile(buffer, collected, 0.99d),
                    maxMicros.get(),
                    lastMicros.get(),
                    lastObservedAtEpochMillis.get()
            );
        }

        void clear() {
            operationCount.reset();
            totalMicros.reset();
            maxMicros.set(0L);
            lastMicros.set(0L);
            lastObservedAtEpochMillis.set(0L);
            sampleIndex.set(0L);
            ringFull = false;
            for (int i = 0; i < SAMPLE_LIMIT; i++) {
                LONG_ARRAY.setRelease(samples, i, UNSET);
            }
        }

        private static long percentile(long[] sortedValues, int length, double percentile) {
            if (length <= 0) {
                return 0L;
            }
            int index = (int) Math.ceil(percentile * length) - 1;
            int bounded = Math.max(0, Math.min(length - 1, index));
            return sortedValues[bounded];
        }
    }

    private static final class CacheAdmissionAccumulator {
        private final LongAdder admittedCount = new LongAdder();
        private final LongAdder rejectedCount = new LongAdder();
        private final LongAdder evictedCount = new LongAdder();
        private final AtomicLong lastObservedAtEpochMillis = new AtomicLong();

        void recordAdmission(boolean admitted) {
            if (admitted) {
                admittedCount.increment();
            } else {
                rejectedCount.increment();
            }
            long nowMillis = System.currentTimeMillis();
            if (lastObservedAtEpochMillis.getOpaque() != nowMillis) {
                lastObservedAtEpochMillis.setOpaque(nowMillis);
            }
        }

        void recordEviction(long count) {
            evictedCount.add(Math.max(0L, count));
            long nowMillis = System.currentTimeMillis();
            if (lastObservedAtEpochMillis.getOpaque() != nowMillis) {
                lastObservedAtEpochMillis.setOpaque(nowMillis);
            }
        }

        CacheAdmissionMetricSnapshot snapshot() {
            long admitted = admittedCount.sum();
            long rejected = rejectedCount.sum();
            long evicted = evictedCount.sum();
            if (admitted == 0L && rejected == 0L && evicted == 0L) {
                return CacheAdmissionMetricSnapshot.empty();
            }
            return new CacheAdmissionMetricSnapshot(
                    admitted,
                    rejected,
                    evicted,
                    lastObservedAtEpochMillis.get()
            );
        }

        void clear() {
            admittedCount.reset();
            rejectedCount.reset();
            evictedCount.reset();
            lastObservedAtEpochMillis.set(0L);
        }
    }

    private static final class NoOpStoragePerformanceCollector extends StoragePerformanceCollector {
        private static final StoragePerformanceSnapshot EMPTY = new StoragePerformanceSnapshot(
                LatencyMetricSnapshot.empty(),
                LatencyMetricSnapshot.empty(),
                LatencyMetricSnapshot.empty(),
                LatencyMetricSnapshot.empty()
        );

        @Override
        public void recordRedisRead(long elapsedMicros) {
        }

        @Override
        public void recordRedisRead(String tag, long elapsedMicros) {
        }

        @Override
        public void recordRedisWrite(long elapsedMicros) {
        }

        @Override
        public void recordRedisWrite(String tag, long elapsedMicros) {
        }

        @Override
        public void recordPostgresRead(long elapsedMicros) {
        }

        @Override
        public void recordPostgresRead(String tag, long elapsedMicros) {
        }

        @Override
        public void recordPostgresWrite(long elapsedMicros) {
        }

        @Override
        public void recordPostgresWrite(String tag, long elapsedMicros) {
        }

        @Override
        public void recordCacheAdmission(String tag, boolean admitted) {
        }

        @Override
        public void recordCacheEviction(String tag, long evictedCount) {
        }

        @Override
        public StoragePerformanceSnapshot snapshot() {
            return EMPTY;
        }

        @Override
        public StoragePerformanceSnapshot reset() {
            return EMPTY;
        }

        @Override
        public boolean enabled() {
            return false;
        }
    }
}
