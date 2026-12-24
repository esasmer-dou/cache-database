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

    /**
     * Registers a bounded near-cache store backed by an additional zero-GC native off-heap
     * ring-slab L1 tier that scales beyond the 64 MiB on-heap ceiling with RESP3 invalidation parity.
     */
    public Store register(
            String namespace,
            NearCachePolicy policy,
            com.reactor.cachedb.core.cache.OffHeapNearCacheConfig offHeapConfig) {
        Store store = register(namespace, policy);
        if (offHeapConfig != null && offHeapConfig.enabled()) {
            store.attachOffHeap(offHeapConfig);
        }
        return store;
    }

    public boolean connected() { return !closed && invalidation.ready(); }
    boolean connected(long nowNanos) { return !closed && invalidation.ready(nowNanos); }

    public void refresh(Store store, String id, Runnable task) {
        if (!connected()) return;
        Objects.requireNonNull(store, "store"); Objects.requireNonNull(task, "task");
        if (id == null || id.length() > 4096) throw new IllegalArgumentException("Invalid refresh identity");
        if (!refreshBudget.tryAcquire()) { refreshRejected.incrementAndGet(); return; }
        var key = new RefreshKey(store, id);
        if (!refreshing.add(key)) { refreshBudget.release(); return; }
        var work = new RefreshTask(key, task);
        try {
            ExecutorService existing = this.refreshes;
            if (existing != null && !closed) {
                existing.execute(work);
                return;
            }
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
        stores.values().forEach(Store::closeOffHeap);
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
            private final int payloadUtf8Bytes;
            String key;
            Entry prev;
            Entry next;
            @SuppressWarnings("unused")
            private int pendingReads;

            public Entry(String payload, Object decoded, long expiresAt, long softExpiresAt, long bytes, long version) {
                this(payload, decoded, expiresAt, softExpiresAt, bytes, version,
                        payload == null ? 0 : (int) Math.min(Integer.MAX_VALUE, com.reactor.cachedb.core.codec.Utf8Length.of(payload)));
            }
            Entry(String payload, Object decoded, long expiresAt, long softExpiresAt, long bytes, long version, int payloadUtf8Bytes) {
                this.payload = payload;
                this.decoded = decoded;
                this.expiresAt = expiresAt;
                this.softExpiresAt = softExpiresAt;
                this.bytes = bytes;
                this.version = version;
                this.payloadUtf8Bytes = payloadUtf8Bytes;
            }
            public String payload() { return payload; }
            public Object decoded() { return decoded; }
            public long expiresAt() { return expiresAt; }
            public long softExpiresAt() { return softExpiresAt; }
            public long bytes() { return bytes; }
            public long version() { return version; }
            int payloadUtf8Bytes() { return payloadUtf8Bytes; }
            public boolean softExpired() { return System.nanoTime() - softExpiresAt >= 0; }
            boolean softExpired(long nowNanos) { return nowNanos - softExpiresAt >= 0; }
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
        private static final int KEY_EPOCH_STRIPES = 1024;
        private static final int KEY_EPOCH_MASK = KEY_EPOCH_STRIPES - 1;
        private static final java.lang.invoke.VarHandle KEY_EPOCHS_VH =
                java.lang.invoke.MethodHandles.arrayElementVarHandle(long[].class);

        private final NearCachePolicy policy;
        private final Segment[] segments;
        private final long[] keyEpochs = new long[KEY_EPOCH_STRIPES];
        private final AtomicLong epoch = new AtomicLong();
        private final AtomicLong clearEpoch = new AtomicLong();
        private volatile boolean legacyEpochObserved;
        private volatile boolean heapPopulated;
        private volatile OffHeapNearCacheSlab offHeapSlab;

        private static int epochSlot(int hashCode) {
            int h = hashCode;
            h ^= (h >>> 16);
            h *= 0x85ebca6b;
            h ^= (h >>> 13);
            return h & KEY_EPOCH_MASK;
        }

        private long keyEpoch(int slot) {
            return (long) KEY_EPOCHS_VH.getVolatile(keyEpochs, slot);
        }

        private void incrementKeyEpoch(int slot) {
            KEY_EPOCHS_VH.getAndAdd(keyEpochs, slot, 1L);
        }

        public Store attachOffHeap(com.reactor.cachedb.core.cache.OffHeapNearCacheConfig config) {
            Objects.requireNonNull(config, "config");
            OffHeapNearCacheSlab previous = this.offHeapSlab;
            if (!config.enabled()) {
                this.offHeapSlab = null;
                if (previous != null) previous.close();
                return this;
            }
            OffHeapNearCacheSlab next = new OffHeapNearCacheSlab(config);
            this.offHeapSlab = next;
            if (previous != null) previous.close();
            return this;
        }

        public OffHeapNearCacheSlab offHeapSlab() {
            return offHeapSlab;
        }

        void closeOffHeap() {
            OffHeapNearCacheSlab slab = this.offHeapSlab;
            this.offHeapSlab = null;
            if (slab != null) {
                slab.close();
            }
        }

        boolean putOffHeap(String id, byte[] payload, long redisTtlMillis, Stamp stamp, long version) {
            OffHeapNearCacheSlab slab = this.offHeapSlab;
            if (slab == null || payload == null) return false;
            int eSlot = epochSlot(id.hashCode());
            if (stamp != null && (clearEpoch.get() != stamp.clearEpoch() || keyEpoch(eSlot) != stamp.segmentEpoch())) {
                return false;
            }
            boolean stored = slab.put(id, payload, redisTtlMillis, version);
            if (stored && stamp != null
                    && (clearEpoch.get() != stamp.clearEpoch() || keyEpoch(eSlot) != stamp.segmentEpoch())) {
                slab.invalidate(id);
                return false;
            }
            return stored;
        }

        boolean putOffHeap(String id, byte[] payload, long redisTtlMillis, long observedEpoch, long version) {
            OffHeapNearCacheSlab slab = this.offHeapSlab;
            if (slab == null || payload == null || epoch.get() != observedEpoch) return false;
            boolean stored = slab.put(id, payload, redisTtlMillis, version);
            if (stored && epoch.get() != observedEpoch) {
                slab.invalidate(id);
                return false;
            }
            return stored;
        }
        Store(NearCachePolicy policy) {
            this.policy = policy;
            int count = Integer.highestOneBit(Math.max(1, Math.min(16, policy.maxEntries())));
            segments = new Segment[count];
            segmentMask = count - 1;
            for (int i = 0; i < count; i++) segments[i] = new Segment(
                    policy.maxEntries() / count + (i < policy.maxEntries() % count ? 1 : 0),
                    policy.maxBytes() / count);
        }
        private final int segmentMask;
        private Segment segment(String id) { return segments[id.hashCode() & segmentMask]; }
        boolean hasHeapEntries() { return heapPopulated; }
        public long epoch() { legacyEpochObserved = true; return epoch.get(); }
        public record Stamp(long clearEpoch, long segmentEpoch) {}
        public record Snapshot(long clearEpoch, long[] segmentEpochs) {
            public Stamp stampFor(String id) {
                int slot = segmentEpochs.length == KEY_EPOCH_STRIPES
                        ? epochSlot(id.hashCode())
                        : (id.hashCode() & (segmentEpochs.length - 1));
                return new Stamp(clearEpoch, segmentEpochs[slot]);
            }
        }
        public Snapshot captureAll() {
            long cEpoch = clearEpoch.get();
            long[] sEpochs = new long[KEY_EPOCH_STRIPES];
            for (int i = 0; i < KEY_EPOCH_STRIPES; i++) {
                sEpochs[i] = keyEpoch(i);
            }
            return new Snapshot(cEpoch, sEpochs);
        }
        public Stamp capture(String id) {
            if (id == null || id.length() > 4096) throw new IllegalArgumentException("Invalid near-cache identity");
            return new Stamp(clearEpoch.get(), keyEpoch(epochSlot(id.hashCode())));
        }
        public Entry lookup(String id, long minVersion) {
            return lookup(id, minVersion, System.nanoTime());
        }
        Entry lookup(String id, long minVersion, long nowNanos) {
            var segment = segment(id);
            var entry = segment.entries.get(id);
            if (entry == null) return null;
            if (nowNanos - entry.expiresAt >= 0) {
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
            if (entry == null || entry.payload == null || !entry.payload.equals(expectedPayload)) return null;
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
            putInternal(id, payload, decoded, -1, redisTtlMillis, observedEpoch, version, null);
        }
        public void put(String id, String payload, long redisTtlMillis, Stamp stamp) {
            put(id, payload, null, redisTtlMillis, stamp, 0);
        }
        public void put(String id, String payload, Object decoded, long redisTtlMillis, Stamp stamp) {
            put(id, payload, decoded, redisTtlMillis, stamp, 0);
        }
        public void put(String id, String payload, Object decoded, long redisTtlMillis, Stamp stamp, long version) {
            putInternal(id, payload, decoded, -1, redisTtlMillis, 0, version, Objects.requireNonNull(stamp));
        }
        /** Stores only the immutable decoded entity (no duplicate raw payload string) to halve L1 heap usage. */
        void putDecoded(String id, Object decoded, int payloadUtf8Bytes, long redisTtlMillis, Stamp stamp, long version) {
            putInternal(id, null, Objects.requireNonNull(decoded, "decoded"), Math.max(0, payloadUtf8Bytes),
                    redisTtlMillis, 0, version, Objects.requireNonNull(stamp));
        }
        void putDecoded(String id, Object decoded, int payloadUtf8Bytes, long redisTtlMillis, long observedEpoch, long version) {
            putInternal(id, null, Objects.requireNonNull(decoded, "decoded"), Math.max(0, payloadUtf8Bytes),
                    redisTtlMillis, observedEpoch, version, null);
        }
        private void putInternal(String id, String payload, Object decoded, int explicitUtf8Bytes, long redisTtlMillis,
                long observedEpoch, long version, Stamp stamp) {
            if (id == null || id.length() > 4096 || (payload == null && decoded == null))
                throw new IllegalArgumentException("Invalid near-cache identity/payload");
            if (redisTtlMillis == -2 || redisTtlMillis == 0 || stamp == null && epoch.get() != observedEpoch) return;
            long ttl = policy.ttlSeconds() * 1000L;
            if (redisTtlMillis > 0) ttl = Math.min(ttl, redisTtlMillis);
            int utf8Bytes = explicitUtf8Bytes >= 0
                    ? explicitUtf8Bytes
                    : (int) Math.min(Integer.MAX_VALUE, com.reactor.cachedb.core.codec.Utf8Length.of(payload));
            long bytes;
            if (payload == null) {
                bytes = 256L + 2L * id.length() + 2L * utf8Bytes;
            } else if (decoded == null) {
                bytes = 256L + 2L * (id.length() + payload.length());
            } else {
                bytes = 384L + 2L * id.length() + 3L * payload.length();
            }
            var segment = segment(id);
            if (bytes > segment.maxBytes) return;
            int eSlot = epochSlot(id.hashCode());
            segment.lock.lock();
            segment.beginPut();
            try {
                if (stamp == null ? epoch.get() != observedEpoch
                        : clearEpoch.get() != stamp.clearEpoch() || keyEpoch(eSlot) != stamp.segmentEpoch()) return;
                var previous = segment.entries.get(id);
                if (previous != null && previous.version > version) return;
                if (previous != null) {
                    int pending = previous.takePendingReads();
                    segment.incrementFrequency(id, pending + 1);
                    segment.unlink(previous);
                    segment.entries.remove(id);
                    segment.bytes -= previous.bytes;
                } else {
                    segment.incrementFrequency(id, 1);
                }
                while (segment.head != null && (segment.entries.size() >= segment.capacity
                        || segment.bytes + bytes > segment.maxBytes)) {
                    segment.evict(id);
                }
                long now = System.nanoTime();
                long expires = now + ttl * 1_000_000L;
                long soft = policy.softTtlSeconds() == 0 ? expires : Math.min(expires, now + policy.softTtlSeconds() * 1_000_000_000L);
                var inserted = new Entry(payload, decoded, expires, soft, bytes, version, utf8Bytes);
                inserted.key = id;
                segment.entries.put(id, inserted);
                segment.linkTail(inserted);
                segment.bytes += bytes;
                if (!heapPopulated) heapPopulated = true;
            } finally {
                segment.endPut();
                segment.lock.unlock();
            }
            if (stamp == null && epoch.get() != observedEpoch) {
                segment.lock.lock();
                try { segment.removeLocked(id); }
                finally { segment.lock.unlock(); }
            }
        }
        public void invalidate(String id) {
            if (legacyEpochObserved) {
                epoch.incrementAndGet();
            }
            int hash = id.hashCode();
            incrementKeyEpoch(epochSlot(hash));
            OffHeapNearCacheSlab slab = this.offHeapSlab;
            if (slab != null) {
                slab.invalidate(id);
            }
            var segment = segments[hash & segmentMask];
            if (segment.activePuts == 0 && (!heapPopulated || segment.entries.isEmpty() || !segment.entries.containsKey(id))) {
                return;
            }
            segment.lock.lock();
            try {
                segment.removeLocked(id);
            } finally {
                segment.lock.unlock();
            }
        }
        void invalidateUtf8(byte[] buf, int offset, int length) {
            if (legacyEpochObserved) {
                epoch.incrementAndGet();
            }
            int hash = 0;
            boolean ascii = true;
            for (int i = offset, end = offset + length; i < end; i++) {
                int b = buf[i];
                if (b < 0) {
                    ascii = false;
                    break;
                }
                hash = 31 * hash + b;
            }
            if (ascii) {
                incrementKeyEpoch(epochSlot(hash));
                OffHeapNearCacheSlab slab = this.offHeapSlab;
                if (slab != null) {
                    slab.invalidateSlice(buf, offset, length);
                }
                var segment = segments[hash & segmentMask];
                if (segment.activePuts == 0 && (!heapPopulated || segment.entries.isEmpty())) {
                    return;
                }
                String id = new String(buf, offset, length, StandardCharsets.ISO_8859_1);
                if (segment.activePuts == 0 && !segment.entries.containsKey(id)) {
                    return;
                }
                segment.lock.lock();
                try {
                    segment.removeLocked(id);
                } finally {
                    segment.lock.unlock();
                }
                return;
            }
            String id = new String(buf, offset, length, StandardCharsets.UTF_8);
            int uHash = id.hashCode();
            incrementKeyEpoch(epochSlot(uHash));
            OffHeapNearCacheSlab slab = this.offHeapSlab;
            if (slab != null) {
                slab.invalidateSlice(buf, offset, length);
            }
            var segment = segments[uHash & segmentMask];
            if (segment.activePuts == 0 && (!heapPopulated || segment.entries.isEmpty() || !segment.entries.containsKey(id))) {
                return;
            }
            segment.lock.lock();
            try {
                segment.removeLocked(id);
            } finally {
                segment.lock.unlock();
            }
        }
        public void clear() {
            clearEpoch.incrementAndGet();
            epoch.incrementAndGet();
            heapPopulated = false;
            OffHeapNearCacheSlab slab = this.offHeapSlab;
            if (slab != null) {
                slab.clear();
            }
            for (var segment : segments) {
                segment.lock.lock();
                try {
                    segment.entries.clear();
                    segment.head = null;
                    segment.tail = null;
                    segment.bytes = 0;
                    Arrays.fill(segment.frequencies, 0);
                    segment.samples = 0;
                } finally {
                    segment.lock.unlock();
                }
            }
        }
        private static final class Segment {
            private static final int MAX_EVICT_PROMOTIONS = 16;
            private static final java.lang.invoke.VarHandle ACTIVE_PUTS_VH;
            static {
                try {
                    ACTIVE_PUTS_VH = java.lang.invoke.MethodHandles.lookup()
                            .findVarHandle(Segment.class, "activePuts", int.class);
                } catch (ReflectiveOperationException impossible) {
                    throw new ExceptionInInitializerError(impossible);
                }
            }
            final java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();
            final int capacity;
            final long maxBytes;
            final ConcurrentHashMap<String, Entry> entries;
            Entry head;
            Entry tail;
            long bytes;
            final long[] frequencies;
            int samples;
            volatile int activePuts;
            void beginPut() {
                ACTIVE_PUTS_VH.getAndAdd(this, 1);
            }
            void endPut() {
                ACTIVE_PUTS_VH.getAndAdd(this, -1);
            }
            Segment(int capacity, long maxBytes) {
                this.capacity = capacity;
                this.maxBytes = maxBytes;
                this.entries = new ConcurrentHashMap<>(Math.min(capacity + 4, 256));
                int targetLongs = Math.max(16, (capacity + 15) >>> 4);
                int size = 16;
                while (size < targetLongs && size < 256) size <<= 1;
                frequencies = new long[size];
            }
            void linkTail(Entry entry) {
                entry.prev = tail;
                entry.next = null;
                if (tail != null) tail.next = entry;
                else head = entry;
                tail = entry;
            }
            void unlink(Entry entry) {
                Entry p = entry.prev;
                Entry n = entry.next;
                if (p != null) p.next = n;
                else head = n;
                if (n != null) n.prev = p;
                else tail = p;
                entry.prev = null;
                entry.next = null;
            }
            void moveToTail(Entry entry) {
                if (entry == tail) return;
                unlink(entry);
                linkTail(entry);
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
            void incrementFrequency(String id, int delta) {
                if (delta <= 0) return;
                for (int seed = 1; seed <= 4; seed++) {
                    int index = counter(id, seed), shift = (index & 15) * 4;
                    int slot = index >>> 4;
                    int current = (int) ((frequencies[slot] >>> shift) & 15L);
                    int next = Math.min(15, current + delta);
                    if (next != current) {
                        frequencies[slot] += ((long) (next - current)) << shift;
                    }
                }
                samples += delta;
                int limit = capacity * 10;
                if (samples >= limit) {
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
                int maxPromotions = Math.min(MAX_EVICT_PROMOTIONS, entries.size());
                for (int promoted = 0; promoted < maxPromotions && head != null; promoted++) {
                    Entry headEntry = head;
                    int pending = headEntry.takePendingReads();
                    if (pending <= 0) {
                        break;
                    }
                    incrementFrequency(headEntry.key, pending);
                    moveToTail(headEntry);
                }
                int frequency = estimateFrequency(incoming);
                Entry bestVictim = null;
                int bestFreq = Integer.MAX_VALUE;
                for (int probe = 0; probe < 4 && head != null; probe++) {
                    Entry victimEntry = head;
                    int pending = victimEntry.takePendingReads();
                    if (pending > 0) {
                        incrementFrequency(victimEntry.key, pending);
                    }
                    int victimFreq = estimateFrequency(victimEntry.key);
                    if (victimFreq <= frequency + 1) {
                        removeEntryLocked(victimEntry);
                        return;
                    }
                    if (victimFreq < bestFreq) {
                        bestFreq = victimFreq;
                        bestVictim = victimEntry;
                    }
                    moveToTail(victimEntry);
                }
                Entry chosen = bestVictim != null ? bestVictim : head;
                if (chosen != null) {
                    removeEntryLocked(chosen);
                }
            }
            void removeEntryLocked(Entry entry) {
                unlink(entry);
                if (entries.remove(entry.key, entry)) {
                    bytes -= entry.bytes;
                }
            }
            void removeLocked(String id) {
                var old = entries.remove(id);
                if (old != null) {
                    unlink(old);
                    bytes -= old.bytes;
                }
            }
        }
    }
}
