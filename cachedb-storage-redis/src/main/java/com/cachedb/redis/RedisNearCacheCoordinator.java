package com.reactor.cachedb.redis;

import com.reactor.cachedb.core.cache.NearCachePolicy;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;
import com.reactor.cachedb.core.config.NearCacheInvalidationConfig;
import com.reactor.cachedb.core.config.NearCacheInvalidationMode;

/** One opt-in subscription per runtime. Disconnects invalidate all entries before reconnect. */
public final class RedisNearCacheCoordinator implements AutoCloseable {
    private final java.util.concurrent.locks.ReentrantLock lifecycleLock = new java.util.concurrent.locks.ReentrantLock();
    private static final long MAX_BYTES = 64L * 1024 * 1024;
    private static final AtomicLong COORDINATOR_SEQUENCE = new AtomicLong();
    private final String refreshThreadPrefix = "cachedb-near-refresh-" + COORDINATOR_SEQUENCE.incrementAndGet() + "-";
    private final Semaphore refreshBudget = new Semaphore(258);
    private final Semaphore refreshIoBudget = new Semaphore(2, true);
    private volatile ExecutorService refreshes;
    private record RefreshKey(Store store, String id) {}
    private final Set<RefreshKey> refreshing = ConcurrentHashMap.newKeySet();
    private final Map<String, Store> stores = new ConcurrentHashMap<>();
    private volatile boolean closed;
    private final RedisTrackingCoordinator invalidation;
    private Thread thread;
    private long reservedBytes;
    private int reservedEntries;
    private final AtomicLong refreshRejected = new AtomicLong(), refreshFailures = new AtomicLong();
    public long rejectedRefreshes() { return refreshRejected.get(); }
    public long failedRefreshes() { return refreshFailures.get(); }

    /** Compatibility entry point: legacy PUBLISH consumers remain PUBSUB-only. */
    public RedisNearCacheCoordinator(RedisClientOperations redis, RedisKeyStrategy keys) {
        this(redis, keys, NearCacheInvalidationConfig.defaults().withMode(NearCacheInvalidationMode.PUBSUB));
    }

    public RedisNearCacheCoordinator(RedisClientOperations redis, RedisKeyStrategy keys,
            NearCacheInvalidationConfig config) {
        invalidation = new RedisTrackingCoordinator(Objects.requireNonNull(redis), Objects.requireNonNull(keys), Objects.requireNonNull(config),
                () -> Map.copyOf(stores), this::clear);
    }

    public NearCacheInvalidationMode invalidationMode() { return invalidation.mode(); }
    public boolean trackingReady() { return !closed && invalidation.trackingReady(); }
    public java.util.function.BooleanSupplier trackingReadySupplier() { return this::trackingReady; }
    public boolean publishLegacyInvalidations() { return closed || invalidation.publishLegacy(); }
    public void topologyChanged() { invalidation.changed(); }
    public long invalidationsReceived() { return invalidation.invalidations(); }
    public long flushAllEvents() { return invalidation.flushes(); }
    public long trackingReconnects() { return invalidation.reconnects(); }
    public String invalidationFailure() { return invalidation.lastFailure(); }
    public Map<String, List<Long>> trackingClientIds() { return invalidation.clientIds(); }

    public Store register(String namespace, NearCachePolicy policy) {
        lifecycleLock.lock();
        try {
            if (closed) throw new IllegalStateException("Near cache is closed");
            var existing = stores.get(namespace);
            if (existing != null) {
                if (!existing.policy.equals(policy)) throw new IllegalArgumentException("Conflicting near-cache policies for " + namespace);
                return existing;
            }
            if (!policy.enabled()) throw new IllegalArgumentException("Near cache must be enabled");
            if (stores.size() >= 256 || reservedBytes + policy.maxBytes() > MAX_BYTES
                    || reservedEntries + policy.maxEntries() > 64_000)
                throw new IllegalArgumentException("Runtime near-cache budget exceeded (64 MiB / 64000 entries)");
            var store = new Store(policy);
            stores.put(namespace, store);
            reservedBytes += policy.maxBytes(); reservedEntries += policy.maxEntries();
            invalidation.changed();
            if (thread == null) {
                thread = Thread.ofVirtual().inheritInheritableThreadLocals(false)
                        .name("cachedb-near-invalidation").unstarted(this::listen);
                thread.start();
            }
            return store;
        } finally {
            lifecycleLock.unlock();
        }
    }

    public boolean connected() { return !closed && invalidation.ready(); }

    public void refresh(Store store, String id, Runnable task) {
        if (!connected()) return;
        Objects.requireNonNull(store, "store"); Objects.requireNonNull(task, "task");
        if (id == null || id.length() > 4096) throw new IllegalArgumentException("Invalid refresh identity");
        if (!refreshBudget.tryAcquire()) { refreshRejected.incrementAndGet(); return; }
        var key = new RefreshKey(store, id);
        if (!refreshing.add(key)) { refreshBudget.release(); return; }
        var work = new RefreshTask(key, task);
        try {
            lifecycleLock.lock();
            try {
                if (closed) { work.release(); return; }
                if (refreshes == null) {
                    refreshes = Executors.newThreadPerTaskExecutor(Thread.ofVirtual()
                            .name(refreshThreadPrefix, 0).inheritInheritableThreadLocals(false).factory());
                }
                refreshes.execute(work);
            } finally {
                lifecycleLock.unlock();
            }
        } catch (RejectedExecutionException full) { work.release(); refreshRejected.incrementAndGet(); }
    }

    String refreshThreadPrefix() { return refreshThreadPrefix; }
    int availableRefreshPermits() { return refreshBudget.availablePermits(); }
    boolean refreshExecutorCreated() { return refreshes != null; }

    private final class RefreshTask implements Runnable {
        private final RefreshKey key;
        private final Runnable task;
        private final java.util.concurrent.atomic.AtomicBoolean released = new java.util.concurrent.atomic.AtomicBoolean();
        private RefreshTask(RefreshKey key, Runnable task) { this.key = key; this.task = task; }
        @Override public void run() {
            boolean admitted = false;
            try {
                // Preserve the old two-worker I/O pressure without pooling virtual threads.
                refreshIoBudget.acquire(); admitted = true;
                if (connected()) task.run();
            }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            catch (RuntimeException failure) {
                refreshFailures.incrementAndGet();
                System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING,
                        "Near-cache refresh failed; hard TTL remains active (" + failure.getClass().getSimpleName() + ")");
            } finally {
                if (admitted) refreshIoBudget.release();
                release();
            }
        }
        private void release() {
            if (released.compareAndSet(false, true)) { refreshing.remove(key); refreshBudget.release(); }
        }
    }

    private void listen() { invalidation.run(); }

    public static String message(String namespace, Object id) {
        String value = encode(namespace) + ':' + encode(String.valueOf(id));
        if (value.length() > 4096) throw new IllegalArgumentException("Near-cache identity exceeds 4096 characters");
        return value;
    }
    private static String encode(String value) { return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8)); }
    private void clear() { stores.values().forEach(Store::clear); }
    @Override public void close() {
        ExecutorService executor;
        lifecycleLock.lock();
        try {
            if (closed) return;
            closed = true; executor = refreshes;
        } finally {
            lifecycleLock.unlock();
        }
        clear();
        try {
            // Cancel startup before waiting for unrelated refresh tasks.
            invalidation.close();
        } finally {
            if (executor != null) {
                for (Runnable pending : executor.shutdownNow())
                    if (pending instanceof RefreshTask refresh) refresh.release();
                try { executor.awaitTermination(2, TimeUnit.SECONDS); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            }
            refreshing.clear();
            if (thread != null) thread.interrupt();
        }
    }

    public static final class Store {
        public static final class Entry {
            private static final java.lang.invoke.VarHandle PENDING_READS;
            static {
                try {
                    PENDING_READS = java.lang.invoke.MethodHandles.lookup()
                            .findVarHandle(Entry.class, "pendingReads", int.class);
                } catch (ReflectiveOperationException impossible) {
                    throw new ExceptionInInitializerError(impossible);
                }
            }
            private final String payload;
            private final Object decoded;
            private final long expiresAt;
            private final long softExpiresAt;
            private final long bytes;
            private final long version;
            @SuppressWarnings("unused")
            private int pendingReads;

            public Entry(String payload, Object decoded, long expiresAt, long softExpiresAt, long bytes, long version) {
                this.payload = payload;
                this.decoded = decoded;
                this.expiresAt = expiresAt;
                this.softExpiresAt = softExpiresAt;
                this.bytes = bytes;
                this.version = version;
            }
            public String payload() { return payload; }
            public Object decoded() { return decoded; }
            public long expiresAt() { return expiresAt; }
            public long softExpiresAt() { return softExpiresAt; }
            public long bytes() { return bytes; }
            public long version() { return version; }
            public boolean softExpired() { return System.nanoTime() - softExpiresAt >= 0; }
            void recordRead() {
                int r = (int) PENDING_READS.getOpaque(this);
                if (r < 15) {
                    PENDING_READS.setOpaque(this, r + 1);
                }
            }
            int takePendingReads() {
                int r = (int) PENDING_READS.getOpaque(this);
                if (r != 0) {
                    PENDING_READS.setOpaque(this, 0);
                }
                return r;
            }
        }
        private final NearCachePolicy policy;
        private final Segment[] segments;
        private final AtomicLong epoch = new AtomicLong();
        private final AtomicLong clearEpoch = new AtomicLong();
        Store(NearCachePolicy policy) {
            this.policy = policy;
            int count = Math.min(16, policy.maxEntries());
            segments = new Segment[count];
            for (int i = 0; i < count; i++) segments[i] = new Segment(
                    policy.maxEntries() / count + (i < policy.maxEntries() % count ? 1 : 0),
                    policy.maxBytes() / count);
        }
        private Segment segment(String id) { return segments[(id.hashCode() & Integer.MAX_VALUE) % segments.length]; }
        public long epoch() { return epoch.get(); }
        public record Stamp(long clearEpoch, long segmentEpoch) {}
        public Stamp capture(String id) {
            if (id == null || id.length() > 4096) throw new IllegalArgumentException("Invalid near-cache identity");
            var segment = segment(id);
            return new Stamp(clearEpoch.get(), segment.epoch);
        }
        public Entry lookup(String id, long minVersion) {
            var segment = segment(id);
            var entry = segment.entries.get(id);
            if (entry == null) return null;
            if (System.nanoTime() - entry.expiresAt >= 0) {
                segment.expireIfSame(id, entry);
                return null;
            }
            entry.recordRead();
            return entry.version < minVersion ? null : entry;
        }
        public String get(String id) {
            var entry = lookup(id, 0); return entry == null ? null : entry.payload;
        }
        public Object getDecoded(String id, String expectedPayload) {
            var segment = segment(id);
            var entry = segment.entries.get(id);
            if (entry == null || !entry.payload.equals(expectedPayload)) return null;
            if (System.nanoTime() - entry.expiresAt >= 0) {
                segment.expireIfSame(id, entry);
                return null;
            }
            entry.recordRead();
            return entry.decoded;
        }
        public void put(String id, String payload, long redisTtlMillis, long observedEpoch) {
            put(id, payload, null, redisTtlMillis, observedEpoch);
        }
        public void put(String id, String payload, Object decoded, long redisTtlMillis, long observedEpoch) {
            put(id, payload, decoded, redisTtlMillis, observedEpoch, 0);
        }
        public void put(String id, String payload, Object decoded, long redisTtlMillis, long observedEpoch, long version) {
            putInternal(id, payload, decoded, redisTtlMillis, observedEpoch, version, null);
        }
        public void put(String id, String payload, long redisTtlMillis, Stamp stamp) {
            put(id, payload, null, redisTtlMillis, stamp, 0);
        }
        public void put(String id, String payload, Object decoded, long redisTtlMillis, Stamp stamp) {
            put(id, payload, decoded, redisTtlMillis, stamp, 0);
        }
        public void put(String id, String payload, Object decoded, long redisTtlMillis, Stamp stamp, long version) {
            putInternal(id, payload, decoded, redisTtlMillis, 0, version, Objects.requireNonNull(stamp));
        }
        private void putInternal(String id, String payload, Object decoded, long redisTtlMillis,
                long observedEpoch, long version, Stamp stamp) {
            if (id == null || id.length() > 4096 || payload == null) throw new IllegalArgumentException("Invalid near-cache identity/payload");
            if (redisTtlMillis == -2 || redisTtlMillis == 0 || stamp == null && epoch.get() != observedEpoch) return;
            long ttl = policy.ttlSeconds() * 1000L;
            if (redisTtlMillis > 0) ttl = Math.min(ttl, redisTtlMillis);
            long bytes = 512L + 2L * (id.length() + payload.length());
            if (decoded != null) bytes += 512L + 4L * payload.length();
            var segment = segment(id);
            if (bytes > segment.maxBytes) return;
            segment.lock.lock();
            try {
                if (stamp == null ? epoch.get() != observedEpoch
                        : clearEpoch.get() != stamp.clearEpoch() || segment.epoch != stamp.segmentEpoch()) return;
                var previous = segment.entries.get(id);
                if (previous != null && previous.version > version) return;
                if (previous != null) {
                    int pending = previous.takePendingReads();
                    for (int r = 0; r < pending; r++) segment.incrementFrequency(id);
                    segment.bytes -= previous.bytes;
                }
                segment.incrementFrequency(id);
                int effectiveSize = previous != null ? segment.entries.size() - 1 : segment.entries.size();
                while (!segment.accessOrder.isEmpty() && (effectiveSize >= segment.capacity
                        || segment.bytes + bytes > segment.maxBytes)) {
                    if (previous != null) {
                        segment.accessOrder.remove(id);
                        segment.entries.remove(id);
                        previous = null;
                    }
                    segment.evict(id);
                    effectiveSize = segment.entries.size();
                }
                long now = System.nanoTime();
                long expires = now + ttl * 1_000_000L;
                long soft = policy.softTtlSeconds() == 0 ? expires : Math.min(expires, now + policy.softTtlSeconds() * 1_000_000_000L);
                var inserted = new Entry(payload, decoded, expires, soft, bytes, version);
                segment.entries.put(id, inserted);
                segment.accessOrder.put(id, Boolean.TRUE);
                segment.bytes += bytes;
            } finally {
                segment.lock.unlock();
            }
            if (stamp == null && epoch.get() != observedEpoch) {
                segment.lock.lock();
                try { segment.removeLocked(id); }
                finally { segment.lock.unlock(); }
            }
        }
        public void invalidate(String id) {
            epoch.incrementAndGet();
            var segment = segment(id);
            segment.lock.lock();
            try {
                segment.epoch++;
                segment.removeLocked(id);
            } finally {
                segment.lock.unlock();
            }
        }
        public void clear() {
            clearEpoch.incrementAndGet();
            epoch.incrementAndGet();
            for (var segment : segments) {
                segment.lock.lock();
                try {
                    segment.epoch++;
                    segment.entries.clear();
                    segment.accessOrder.clear();
                    segment.bytes = 0;
                    Arrays.fill(segment.frequencies, 0);
                    segment.samples = 0;
                } finally {
                    segment.lock.unlock();
                }
            }
        }
        private static final class Segment {
            final java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();
            final int capacity;
            final long maxBytes;
            final ConcurrentHashMap<String, Entry> entries;
            final LinkedHashMap<String, Boolean> accessOrder = new LinkedHashMap<>(16, 0.75f, true);
            long bytes;
            final long[] frequencies;
            int samples;
            volatile long epoch;
            Segment(int capacity, long maxBytes) {
                this.capacity = capacity;
                this.maxBytes = maxBytes;
                this.entries = new ConcurrentHashMap<>(Math.min(capacity + 4, 256));
                int size = 16;
                while (size < capacity && size < 4096) size <<= 1;
                frequencies = new long[size];
            }
            void expireIfSame(String id, Entry expected) {
                if (lock.tryLock()) {
                    try {
                        if (entries.get(id) == expected) {
                            removeLocked(id);
                        }
                    } finally {
                        lock.unlock();
                    }
                }
            }
            int counter(String id, int seed) {
                int hash = id.hashCode() ^ (0x9e3779b9 * seed);
                hash ^= hash >>> 16; hash *= 0x7feb352d; hash ^= hash >>> 15;
                return hash & (frequencies.length * 16 - 1);
            }
            void incrementFrequency(String id) {
                for (int seed = 1; seed <= 4; seed++) {
                    int index = counter(id, seed), shift = (index & 15) * 4;
                    if (((frequencies[index >>> 4] >>> shift) & 15) < 15) frequencies[index >>> 4] += 1L << shift;
                }
                if (++samples >= capacity * 10) {
                    for (int i = 0; i < frequencies.length; i++) frequencies[i] = (frequencies[i] >>> 1) & 0x7777777777777777L;
                    samples >>>= 1;
                }
            }
            int estimateFrequency(String id) {
                int min = 15;
                for (int seed = 1; seed <= 4; seed++) {
                    int index = counter(id, seed);
                    min = Math.min(min, (int) (frequencies[index >>> 4] >>> ((index & 15) * 4)) & 15);
                }
                return min;
            }
            void evict(String incoming) {
                int maxPromotions = accessOrder.size();
                for (int promoted = 0; promoted < maxPromotions && !accessOrder.isEmpty(); promoted++) {
                    String head = accessOrder.keySet().iterator().next();
                    Entry headEntry = entries.get(head);
                    int pending = headEntry == null ? 0 : headEntry.takePendingReads();
                    if (pending <= 0) {
                        break;
                    }
                    for (int r = 0; r < pending; r++) incrementFrequency(head);
                    accessOrder.get(head);
                }
                int frequency = estimateFrequency(incoming);
                String bestVictim = null;
                int bestFreq = Integer.MAX_VALUE;
                for (int probe = 0; probe < 4 && !accessOrder.isEmpty(); probe++) {
                    String victim = accessOrder.keySet().iterator().next();
                    Entry victimEntry = entries.get(victim);
                    int pending = victimEntry == null ? 0 : victimEntry.takePendingReads();
                    if (pending > 0) {
                        for (int r = 0; r < pending; r++) incrementFrequency(victim);
                    }
                    int victimFreq = estimateFrequency(victim);
                    if (victimFreq <= frequency + 1) {
                        removeLocked(victim);
                        return;
                    }
                    if (victimFreq < bestFreq) {
                        bestFreq = victimFreq;
                        bestVictim = victim;
                    }
                    accessOrder.get(victim);
                }
                removeLocked(bestVictim != null ? bestVictim : accessOrder.keySet().iterator().next());
            }
            void removeLocked(String id) {
                accessOrder.remove(id);
                var old = entries.remove(id);
                if (old != null) bytes -= old.bytes;
            }
        }
    }
}
