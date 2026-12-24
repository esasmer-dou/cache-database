package com.reactor.cachedb.spring.boot.cache;

import com.reactor.cachedb.core.cache.NearCachePolicy;
import com.reactor.cachedb.redis.RedisClientOperations;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantLock;
import redis.clients.jedis.JedisPubSub;

/** Scope-aware pub/sub lifecycle with bounded generation hints and late-fill fencing. */
public final class CacheDbCacheInvalidationCoordinator implements AutoCloseable {
    private static final int MAX_SCOPES = 4096, MAX_SCOPES_PER_CACHE = 256;
    private static final AtomicLong SEQUENCE = new AtomicLong();
    private record Session(boolean ready) {}
    static final class Cached {
        private final CacheDbCacheStore.State state;
        private final String payload;
        private final long expires;
        private final long softExpires;
        private final long bytes;
        private final Object rawKey;
        private volatile boolean referenced;
        private volatile Object decodedScalar;
        private volatile org.springframework.cache.Cache.ValueWrapper cachedWrapper;

        Cached(CacheDbCacheStore.State state, String payload, long expires, long softExpires, long bytes, Object rawKey) {
            this.state = state;
            this.payload = payload;
            this.expires = expires;
            this.softExpires = softExpires;
            this.bytes = bytes;
            this.rawKey = rawKey;
        }
        CacheDbCacheStore.State state() { return state; }
        String payload() { return payload; }
        long expires() { return expires; }
        long softExpires() { return softExpires; }
        long bytes() { return bytes; }
        Object rawKey() { return rawKey; }
        void markReferenced() { if (!referenced) referenced = true; }
        Object decodedScalar() { return decodedScalar; }
        void cacheDecodedScalar(Object value) { this.decodedScalar = value; }
        org.springframework.cache.Cache.ValueWrapper cachedWrapper() { return cachedWrapper; }
        void cacheWrapper(org.springframework.cache.Cache.ValueWrapper wrapper) { this.cachedWrapper = wrapper; }
    }
    private record NearKey(ScopeStamp scope, String encoded) {}
    private static final class ScopeStamp {
        final String hash;
        final ConcurrentHashMap<String, Cached> entriesByKey;
        final ConcurrentHashMap<Object, Cached> entriesByRawKey;
        volatile CacheDbCacheStore.Generation generation;
        volatile long expires;
        volatile boolean live = true;
        ScopeStamp(String hash, long expires, boolean nearEnabled) {
            this.hash = hash;
            this.expires = expires;
            this.entriesByKey = nearEnabled ? new ConcurrentHashMap<>(32) : null;
            this.entriesByRawKey = nearEnabled ? new ConcurrentHashMap<>(32) : null;
        }
    }
    static final class Ticket {
        final Partition partition;
        final Session session;
        final ScopeStamp scope;
        final String encoded;
        final long epoch;
        Ticket(Partition partition, Session session, ScopeStamp scope, String encoded, long epoch) {
            this.partition = partition; this.session = session; this.scope = scope;
            this.encoded = encoded; this.epoch = epoch;
        }
        CacheDbCacheStore.Generation hint() { return scope == null ? null : scope.generation; }
    }
    private static final class Attempt {
        JedisPubSub listener;
        volatile boolean acknowledged;
        volatile boolean poisoned;
    }

    private static final class Stripe {
        final ReentrantLock lock = new ReentrantLock();
        final LinkedHashMap<NearKey, Cached> entries = new LinkedHashMap<>(16, 0.75f, false);
    }

    final class Partition {
        final NearCachePolicy policy;
        final long generationNanos;
        final ReentrantLock lock = new ReentrantLock();
        final LinkedHashMap<String, ScopeStamp> scopes = new LinkedHashMap<>(16, 0.75f, true);
        final ConcurrentHashMap<String, ScopeStamp> fastScopes = new ConcurrentHashMap<>(16);
        final AtomicLongArray epochs = new AtomicLongArray(16);
        final Stripe[] stripes = new Stripe[16];
        final java.util.concurrent.atomic.AtomicInteger totalEntries = new java.util.concurrent.atomic.AtomicInteger();
        final AtomicLong totalBytes = new AtomicLong();
        final java.util.concurrent.atomic.AtomicInteger evictVictimCursor = new java.util.concurrent.atomic.AtomicInteger();

        Partition(CacheDbCacheConfiguration config) {
            policy = config.nearCache();
            generationNanos = TimeUnit.MILLISECONDS.toNanos(policy.enabled()
                    ? policy.ttlSeconds() * 1000L : Math.min(60000, config.ttl().toMillis()));
            for (int i = 0; i < stripes.length; i++) {
                stripes[i] = new Stripe();
            }
        }
        private int stripe(String encoded) { return encoded.hashCode() & 15; }
        private ScopeStamp current(String hash, long now) {
            ScopeStamp scope = scopes.get(hash);
            if (scope != null && now - scope.expires >= 0) { removeScope(hash); return null; }
            return scope;
        }
        private void removeScope(String hash) {
            ScopeStamp old = scopes.remove(hash);
            if (old != null) {
                old.live = false;
                fastScopes.remove(hash, old);
                scopeBudget.release();
                if (old.entriesByKey != null) {
                    if (!old.entriesByKey.isEmpty()) {
                        purgeDeadScopeEntriesLocked(old);
                    }
                    old.entriesByKey.clear();
                }
                if (old.entriesByRawKey != null) old.entriesByRawKey.clear();
            }
        }
        @SuppressWarnings("unchecked")
        private void purgeDeadScopeEntriesLocked(ScopeStamp dead) {
            java.util.ArrayList<String>[] byStripe = null;
            for (String encoded : dead.entriesByKey.keySet()) {
                int s = stripe(encoded);
                if (byStripe == null) {
                    byStripe = new java.util.ArrayList[16];
                }
                java.util.ArrayList<String> bucketKeys = byStripe[s];
                if (bucketKeys == null) {
                    bucketKeys = new java.util.ArrayList<>(4);
                    byStripe[s] = bucketKeys;
                }
                bucketKeys.add(encoded);
            }
            if (byStripe == null) {
                return;
            }
            for (int s = 0; s < 16; s++) {
                java.util.ArrayList<String> bucketKeys = byStripe[s];
                if (bucketKeys == null) {
                    continue;
                }
                Stripe bucket = stripes[s];
                bucket.lock.lock();
                try {
                    for (int i = 0, n = bucketKeys.size(); i < n; i++) {
                        removeFromStripeLocked(bucket, new NearKey(dead, bucketKeys.get(i)));
                    }
                } finally {
                    bucket.lock.unlock();
                }
            }
        }
        private ScopeStamp newScope(String hash, long now) {
            if (scopes.size() >= MAX_SCOPES_PER_CACHE)
                removeScope(scopes.keySet().iterator().next());
            if (!scopeBudget.tryAcquire()) {
                if (scopes.isEmpty()) return null;
                removeScope(scopes.keySet().iterator().next());
                if (!scopeBudget.tryAcquire()) return null;
            }
            ScopeStamp created = new ScopeStamp(hash, now + generationNanos, policy.enabled());
            scopes.put(hash, created);
            fastScopes.put(hash, created);
            return created;
        }
        Cached lookupRaw(String hash, Object rawKey) {
            if (!policy.enabled() || !CacheDbCacheKeys.isFastRawKey(rawKey)) return null;
            Session observed = session;
            if (!observed.ready) return null;
            ScopeStamp scope = fastScopes.get(hash);
            if (scope == null || !scope.live || scope.generation == null || scope.entriesByRawKey == null) return null;
            long now = System.nanoTime();
            if (now - scope.expires >= 0) {
                if (lock.tryLock()) {
                    try { current(hash, now); } finally { lock.unlock(); }
                }
                return null;
            }
            Cached entry = scope.entriesByRawKey.get(rawKey);
            if (entry == null) return null;
            if (now - entry.expires >= 0) {
                scope.entriesByRawKey.remove(rawKey, entry);
                return null;
            }
            if (now - entry.softExpires >= 0) return null;
            entry.markReferenced();
            return session == observed && scope.live ? entry : null;
        }
        Cached lookup(String hash, String encoded) {
            if (!policy.enabled()) return null;
            Session observed = session;
            if (!observed.ready) return null;
            ScopeStamp scope = fastScopes.get(hash);
            if (scope == null || !scope.live || scope.generation == null || scope.entriesByKey == null) return null;
            long now = System.nanoTime();
            if (now - scope.expires >= 0) {
                if (lock.tryLock()) {
                    try { current(hash, now); } finally { lock.unlock(); }
                }
                return null;
            }
            Cached entry = scope.entriesByKey.get(encoded);
            if (entry == null) return null;
            if (now - entry.expires >= 0) {
                Stripe bucket = stripes[stripe(encoded)];
                if (bucket.lock.tryLock()) {
                    try {
                        NearKey key = new NearKey(scope, encoded);
                        if (bucket.entries.get(key) == entry) removeFromStripeLocked(bucket, key);
                    } finally { bucket.lock.unlock(); }
                }
                return null;
            }
            if (now - entry.softExpires >= 0) return null;
            entry.markReferenced();
            return session == observed && scope.live ? entry : null;
        }
        Ticket beforeFetch(String hash, String encoded) {
            Session observed = session;
            boolean nearEnabled = policy.enabled();
            boolean nearReady = nearEnabled && observed.ready;
            // Lock-free steady-state fast path: always retain scope generation hints even when !session.ready
            // so Redis Lua routing stays 1-RTT without falling back to random UUID incarnation retries.
            ScopeStamp fast = fastScopes.get(hash);
            if (fast != null && fast.live && System.nanoTime() - fast.expires < 0) {
                long epoch = nearReady ? epochs.get(stripe(encoded)) : 0L;
                if (!nearReady || (session == observed && observed.ready && fast.live)) {
                    return new Ticket(this, observed, fast, encoded, epoch);
                }
            }
            lock.lock();
            try {
                long now = System.nanoTime();
                ScopeStamp scope = current(hash, now);
                if (scope == null) scope = newScope(hash, now);
                boolean liveReady = nearEnabled && session == observed && observed.ready;
                return new Ticket(this, observed, scope, encoded, liveReady ? epochs.get(stripe(encoded)) : 0L);
            } finally { lock.unlock(); }
        }
        private boolean current(Ticket ticket) {
            if (ticket.scope == null || !ticket.scope.live || scopes.get(ticket.scope.hash) != ticket.scope) {
                return false;
            }
            return !policy.enabled() || (ticket.session == session && session.ready);
        }
        private boolean scopeCurrentForRouting(Ticket ticket) {
            return ticket.scope != null && ticket.scope.live && scopes.get(ticket.scope.hash) == ticket.scope;
        }
        void observe(Ticket ticket, CacheDbCacheStore.Generation generation) {
            ScopeStamp fast = ticket.scope;
            if (fast == null) return;
            if (fast.live) {
                CacheDbCacheStore.Generation existing = fast.generation;
                if (existing != null && existing.equals(generation)) {
                    long now = System.nanoTime();
                    if (fast.expires - now < (generationNanos >>> 1)) {
                        fast.expires = now + generationNanos;
                    }
                    return;
                }
            }
            lock.lock();
            try {
                if (!scopeCurrentForRouting(ticket)) return;
                ScopeStamp scope = ticket.scope;
                if (scope.generation != null && !scope.generation.equals(generation)) {
                    removeScope(scope.hash);
                    scope = newScope(scope.hash, System.nanoTime());
                    if (scope == null) return;
                }
                scope.generation = generation;
                scope.expires = System.nanoTime() + generationNanos;
            } finally { lock.unlock(); }
        }
        Cached observeAndAdmit(Ticket ticket, CacheDbCacheStore.State state, String payload, long remainingMillis) {
            return observeAndAdmit(ticket, state, payload, remainingMillis, null);
        }
        Cached observeAndAdmit(Ticket ticket, CacheDbCacheStore.State state, String payload, long remainingMillis, Object rawKey) {
            CacheDbCacheStore.Generation generation = state.generation();
            if (!policy.enabled() || payload == null || remainingMillis <= 0) {
                observe(ticket, generation);
                return null;
            }
            // Fail-closed L1 admission without acquiring global Partition.lock when tracking session is not ready.
            if (!ticket.session.ready || !session.ready || ticket.session != session) {
                observe(ticket, generation);
                if (ticket.session.ready) {
                    rejectedFills.increment();
                }
                return null;
            }
            ScopeStamp scope = ticket.scope;
            // Steady-state lock-free scope validation: avoids global Partition.lock on hot L2 admissions!
            boolean scopeReady = scope != null && scope.live
                    && ticket.session == session && session.ready
                    && scope.generation != null && scope.generation.equals(generation);
            if (!scopeReady) {
                lock.lock();
                try {
                    if (!current(ticket)) {
                        rejectedFills.increment();
                        return null;
                    }
                    scope = ticket.scope;
                    if (scope.generation != null && !scope.generation.equals(generation)) {
                        removeScope(scope.hash);
                        ScopeStamp fresh = newScope(scope.hash, System.nanoTime());
                        if (fresh != null) {
                            fresh.generation = generation;
                            fresh.expires = System.nanoTime() + generationNanos;
                        }
                        rejectedFills.increment();
                        return null;
                    }
                    scope.generation = generation;
                    scope.expires = System.nanoTime() + generationNanos;
                } finally { lock.unlock(); }
            }
            int s = stripe(ticket.encoded);
            if (epochs.get(s) != ticket.epoch) {
                rejectedFills.increment();
                return null;
            }
            Stripe bucket = stripes[s];
            bucket.lock.lock();
            try {
                if (!scope.live || ticket.session != session || !session.ready || epochs.get(s) != ticket.epoch) {
                    rejectedFills.increment();
                    return null;
                }
                return admitStripeLocked(bucket, s, scope, ticket, state, payload, remainingMillis, rawKey);
            } finally { bucket.lock.unlock(); }
        }
        boolean admit(Ticket ticket, CacheDbCacheStore.State state, String payload, long remainingMillis) {
            return observeAndAdmit(ticket, state, payload, remainingMillis, null) != null;
        }
        private Cached admitStripeLocked(Stripe bucket, int s, ScopeStamp scope, Ticket ticket,
                CacheDbCacheStore.State state, String payload, long remainingMillis, Object rawKey) {
            long now = System.nanoTime();
            if (scope.expires - now < (generationNanos >>> 1)) {
                scope.expires = now + generationNanos;
            }
            long ttl = Math.min(remainingMillis, policy.ttlSeconds() * 1000L);
            long weight = 768L + 2L * (scope.hash.length() + ticket.encoded.length() + payload.length());
            if (weight > policy.maxBytes()) return null;
            drainStaleStripeLocked(bucket, now, 16);
            NearKey key = new NearKey(scope, ticket.encoded);
            removeFromStripeLocked(bucket, key);
            while (totalEntries.get() >= policy.maxEntries() || totalBytes.get() + weight > policy.maxBytes()) {
                if (evictClockFromStripeLocked(bucket, now)) continue;
                if (evictFromOtherStripe(s, now)) continue;
                break;
            }
            if (totalEntries.get() >= policy.maxEntries() || totalBytes.get() + weight > policy.maxBytes()) {
                return null;
            }
            long expires = now + TimeUnit.MILLISECONDS.toNanos(ttl);
            long soft = policy.softTtlSeconds() == 0 ? expires
                    : Math.min(expires, now + TimeUnit.SECONDS.toNanos(policy.softTtlSeconds()));
            Object fastRaw = (rawKey != null && !ticket.encoded.startsWith("h:") && CacheDbCacheKeys.isFastRawKey(rawKey))
                    ? rawKey : null;
            Cached inserted = new Cached(state, payload, expires, soft, weight, fastRaw);
            if (scope.entriesByKey != null) {
                scope.entriesByKey.put(ticket.encoded, inserted);
                if (fastRaw != null && scope.entriesByRawKey != null) {
                    scope.entriesByRawKey.put(fastRaw, inserted);
                }
                // Dekker fence against lock-free key() invalidation and scope closure.
                if (epochs.get(s) != ticket.epoch || !scope.live) {
                    scope.entriesByKey.remove(ticket.encoded, inserted);
                    if (fastRaw != null && scope.entriesByRawKey != null) {
                        scope.entriesByRawKey.remove(fastRaw, inserted);
                    }
                    rejectedFills.increment();
                    return null;
                }
            }
            bucket.entries.put(key, inserted);
            totalEntries.incrementAndGet();
            totalBytes.addAndGet(weight);
            return inserted;
        }
        private void drainStaleStripeLocked(Stripe bucket, long now, int limit) {
            var stale = bucket.entries.entrySet().iterator();
            for (int drained = 0; drained < limit && stale.hasNext(); drained++) {
                var oldest = stale.next();
                if (oldest.getKey().scope.live && now - oldest.getValue().expires < 0) break;
                Cached val = oldest.getValue();
                NearKey k = oldest.getKey();
                if (k.scope.entriesByKey != null) k.scope.entriesByKey.remove(k.encoded, val);
                if (val.rawKey != null && k.scope.entriesByRawKey != null) k.scope.entriesByRawKey.remove(val.rawKey, val);
                totalEntries.decrementAndGet();
                totalBytes.addAndGet(-val.bytes);
                stale.remove();
            }
        }
        private boolean evictClockFromStripeLocked(Stripe bucket, long now) {
            if (bucket.entries.isEmpty()) return false;
            int maxPromotions = Math.min(bucket.entries.size(), 32);
            for (int i = 0; i < maxPromotions; i++) {
                var it = bucket.entries.entrySet().iterator();
                var oldest = it.next();
                NearKey k = oldest.getKey();
                Cached val = oldest.getValue();
                if (!k.scope.live || now - val.expires >= 0 || !val.referenced) {
                    it.remove();
                    if (k.scope.entriesByKey != null) k.scope.entriesByKey.remove(k.encoded, val);
                    if (val.rawKey != null && k.scope.entriesByRawKey != null) k.scope.entriesByRawKey.remove(val.rawKey, val);
                    totalEntries.decrementAndGet();
                    totalBytes.addAndGet(-val.bytes);
                    return true;
                }
                // CLOCK second-chance: clear reference bit and rotate to tail.
                val.referenced = false;
                it.remove();
                bucket.entries.put(k, val);
            }
            // All scanned entries were hot: evict current head cleanly.
            var it = bucket.entries.entrySet().iterator();
            if (!it.hasNext()) return false;
            var victim = it.next();
            NearKey k = victim.getKey();
            Cached val = victim.getValue();
            it.remove();
            if (k.scope.entriesByKey != null) k.scope.entriesByKey.remove(k.encoded, val);
            if (val.rawKey != null && k.scope.entriesByRawKey != null) k.scope.entriesByRawKey.remove(val.rawKey, val);
            totalEntries.decrementAndGet();
            totalBytes.addAndGet(-val.bytes);
            return true;
        }
        private boolean evictFromOtherStripe(int selfStripe, long now) {
            int start = evictVictimCursor.getAndIncrement() & 15;
            for (int off = 0; off < 16; off++) {
                int idx = (start + off) & 15;
                if (idx == selfStripe) continue;
                Stripe victim = stripes[idx];
                if (victim.lock.tryLock()) {
                    try {
                        drainStaleStripeLocked(victim, now, 8);
                        if (evictClockFromStripeLocked(victim, now)) return true;
                    } finally { victim.lock.unlock(); }
                }
            }
            return false;
        }
        void key(String hash, String encoded) {
            if (!policy.enabled()) return;
            int s = stripe(encoded);
            long nextEpoch = epochs.incrementAndGet(s);
            if (nextEpoch == Long.MIN_VALUE) {
                reset();
                return;
            }
            ScopeStamp fast = fastScopes.get(hash);
            if (fast == null || fast.entriesByKey == null || !fast.entriesByKey.containsKey(encoded)) {
                return;
            }
            Stripe bucket = stripes[s];
            bucket.lock.lock();
            try {
                removeFromStripeLocked(bucket, new NearKey(fast, encoded));
            } finally { bucket.lock.unlock(); }
        }
        void scope(String hash) {
            lock.lock();
            try { removeScope(hash); } // Invalidates the scope epoch by identity; old entries are unreachable.
            finally { lock.unlock(); }
        }
        void generation(String hash, CacheDbCacheStore.Generation generation) {
            lock.lock();
            try {
                // Notifications never grow a tenant catalog for scopes this manager has not used.
                if (!scopes.containsKey(hash)) return;
                removeScope(hash);
                ScopeStamp fresh = newScope(hash, System.nanoTime());
                if (fresh != null) fresh.generation = generation;
            } finally { lock.unlock(); }
        }
        private void removeFromStripeLocked(Stripe bucket, NearKey key) {
            Cached old = bucket.entries.remove(key);
            if (old != null) {
                if (key.scope.entriesByKey != null) {
                    key.scope.entriesByKey.remove(key.encoded, old);
                }
                if (old.rawKey != null && key.scope.entriesByRawKey != null) {
                    key.scope.entriesByRawKey.remove(old.rawKey, old);
                }
                totalEntries.decrementAndGet();
                totalBytes.addAndGet(-old.bytes);
            }
        }
        private void resetLocked() {
            // Scope identities, not a reset numeric counter, protect outstanding tickets from ABA.
            for (ScopeStamp scope : scopes.values()) {
                scope.live = false;
                if (scope.entriesByKey != null) scope.entriesByKey.clear();
                if (scope.entriesByRawKey != null) scope.entriesByRawKey.clear();
            }
            scopeBudget.release(scopes.size());
            scopes.clear(); fastScopes.clear();
            for (int i = 0; i < stripes.length; i++) {
                stripes[i].lock.lock();
            }
            try {
                for (int i = 0; i < stripes.length; i++) {
                    stripes[i].entries.clear();
                    epochs.set(i, 0L);
                }
                totalEntries.set(0);
                totalBytes.set(0L);
            } finally {
                for (int i = stripes.length - 1; i >= 0; i--) {
                    stripes[i].lock.unlock();
                }
            }
        }
        int entryCount() { return totalEntries.get(); }
        long byteCount() { return totalBytes.get(); }
        void reset() {
            lock.lock();
            try { resetLocked(); } finally { lock.unlock(); }
        }
    }

    private final RedisClientOperations redis;
    private final String prefix;
    private final String channel;
    private final String threadName = "cachedb-scache-invalidation-" + SEQUENCE.incrementAndGet();
    private final Map<String, Partition> partitions = new HashMap<>();
    private final Semaphore scopeBudget = new Semaphore(MAX_SCOPES);
    private final ReentrantLock lifecycle = new ReentrantLock();
    private final AtomicBoolean started = new AtomicBoolean(), closed = new AtomicBoolean();
    private final LongAdder rejectedFills = new LongAdder(), notifications = new LongAdder(), disconnects = new LongAdder();
    private volatile Session session = new Session(false);
    private volatile Attempt attempt;
    private volatile Thread worker;
    private boolean pubsubHealthy, trackingRequired, trackingHealthy;
    private boolean frozen;
    private long closeUntil;
    private final AtomicReference<IllegalStateException> cleanupFailure = new AtomicReference<>();

    CacheDbCacheInvalidationCoordinator(RedisClientOperations redis, String prefix) {
        this.redis = Objects.requireNonNull(redis);
        this.prefix = prefix;
        channel = prefix + ":scache:invalidation";
    }
    Partition register(String name, CacheDbCacheConfiguration config) {
        if (frozen || partitions.size() >= 256 || partitions.containsKey(name))
            throw new IllegalStateException("Invalid or frozen Spring Cache invalidation registration");
        Partition partition = new Partition(config);
        partitions.put(name, partition);
        return partition;
    }
    void freezeAndStartIfNearEnabled() {
        frozen = true;
        if (partitions.values().stream().anyMatch(partition -> partition.policy.enabled())) start();
    }
    private void start() {
        if (closed.get() || !started.compareAndSet(false, true)) return;
        lifecycle.lock();
        try {
            if (closed.get()) return;
            Thread thread = Thread.ofVirtual().name(threadName).unstarted(this::listen);
            worker = thread;
            thread.start();
        } finally { lifecycle.unlock(); }
    }
    Ticket beforeFetch(Partition partition, String hash, String encoded) {
        if (partition.policy.enabled()) {
            start();
        }
        return partition.beforeFetch(hash, encoded);
    }
    String channel() { return channel; }
    public boolean connected() { return !closed.get() && session.ready; }
    public boolean listenerAlive() { Thread listener = worker; return listener != null && listener.isAlive(); }
    public boolean cleanupFailed() { return cleanupFailure.get() != null; }
    private IllegalStateException failCleanup(String reason) {
        cleanupFailure.compareAndSet(null, new IllegalStateException(reason));
        lifecycle.lock();
        try { closed.set(true); pubsubHealthy = false; transition(); }
        finally { lifecycle.unlock(); }
        return cleanupFailure.get();
    }
    public long rejectedFills() { return rejectedFills.sum(); }
    public long receivedNotifications() { return notifications.sum(); }
    public long disconnectCount() { return disconnects.sum(); }
    public int generationScopes() { return MAX_SCOPES - scopeBudget.availablePermits(); }

    static String message(String kind, String cacheName, String scope, String encoded) {
        if (!(kind.equals("K") || kind.equals("C")) || scope.length() != 64 || encoded.length() > 1024)
            throw new IllegalArgumentException("Invalid Spring Cache notification identity");
        CacheDbCacheKeys.checkName(cacheName);
        return "sc1|" + kind + "|" + cacheName + "|" + scope + "|" + encoded;
    }
    void key(String cacheName, String scope, String encoded) {
        Partition partition = partitions.get(cacheName);
        if (partition != null) partition.key(scope, encoded);
    }
    void scope(String cacheName, String scope) {
        Partition partition = partitions.get(cacheName);
        if (partition != null) partition.scope(scope);
    }
    private void notification(String message) {
        if (message == null || message.length() > 4096) { flush(); return; }
        int p1 = message.indexOf('|');
        if (p1 != 3 || !message.startsWith("sc1|")) { flush(); return; }
        int p2 = message.indexOf('|', p1 + 1);
        if (p2 != p1 + 2) { flush(); return; }
        int p3 = message.indexOf('|', p2 + 1);
        if (p3 < 0) { flush(); return; }
        int p4 = message.indexOf('|', p3 + 1);
        if (p4 < 0 || p4 - (p3 + 1) != 64 || message.indexOf('|', p4 + 1) >= 0) { flush(); return; }
        String scopeHash = message.substring(p3 + 1, p4);
        if (!hex(scopeHash)) { flush(); return; }
        String cacheName = message.substring(p2 + 1, p3);
        Partition partition = partitions.get(cacheName);
        char kind = message.charAt(p1 + 1);
        String tail = message.substring(p4 + 1);
        if (kind == 'K') {
            if (tail.isEmpty() || tail.length() > 1024 || !encoded(tail)) { flush(); return; }
            if (partition != null) partition.key(scopeHash, tail);
        } else if (kind == 'C') {
            if (tail.isEmpty()) {
                if (partition != null) partition.scope(scopeHash);
            } else {
                CacheDbCacheStore.Generation generation = generation(tail);
                if (generation == null) { flush(); return; }
                if (partition != null) partition.generation(scopeHash, generation);
            }
        } else { flush(); return; }
        if (partition != null) notifications.increment();
    }
    private static CacheDbCacheStore.Generation generation(String wire) {
        int split = wire.indexOf(',');
        if (split != 36 || wire.length() < 38 || wire.length() > 52) return null;
        String incarnation = wire.substring(0, split), counter = wire.substring(split + 1);
        for (int i = 0; i < incarnation.length(); i++) {
            char c = incarnation.charAt(i);
            if (i == 8 || i == 13 || i == 18 || i == 23) {
                if (c != '-') return null;
            } else if (!(c >= '0' && c <= '9' || c >= 'a' && c <= 'f')) return null;
        }
        for (int i = 0; i < counter.length(); i++)
            if (counter.charAt(i) < '0' || counter.charAt(i) > '9') return null;
        return new CacheDbCacheStore.Generation(incarnation, counter);
    }
    private static boolean hex(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (!(c >= '0' && c <= '9' || c >= 'a' && c <= 'f')) return false;
        }
        return true;
    }
    private static boolean encoded(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (!(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9'
                    || c == '-' || c == '_' || c == ':')) return false;
        }
        return true;
    }
    /** Called while lifecycle is locked; never performs Redis or source I/O. */
    private void transition() {
        session = new Session(false);
        for (Partition partition : partitions.values()) partition.reset();
        session = new Session(!closed.get() && pubsubHealthy && (!trackingRequired || trackingHealthy));
    }
    private void flush() {
        lifecycle.lock();
        try { transition(); } finally { lifecycle.unlock(); }
    }
    private void subscribed(Attempt current) {
        boolean reject;
        lifecycle.lock();
        try {
            reject = closed.get() || attempt != current || current.poisoned;
            if (!reject) { current.acknowledged = true; pubsubHealthy = true; transition(); }
        } finally { lifecycle.unlock(); }
        if (reject) {
            // Also covers a subscription established after close's bounded stop helper finished.
            try { current.listener.unsubscribe(); } catch (RuntimeException ignored) { }
        }
    }
    private void disconnected(Attempt current) {
        lifecycle.lock();
        try {
            if (attempt != current) return;
            pubsubHealthy = false; transition(); attempt = null; disconnects.increment();
        } finally { lifecycle.unlock(); }
    }
    void redisFailure() {
        lifecycle.lock();
        try {
            Attempt current = attempt;
            if (current != null) current.poisoned = true;
            pubsubHealthy = false; transition();
        } finally { lifecycle.unlock(); }
        Thread thread = worker;
        if (thread != null) thread.interrupt();
    }

    /** Once tracking is enabled, both tracking and pub/sub must be healthy. */
    public void trackingConnected() {
        lifecycle.lock();
        try { trackingRequired = true; trackingHealthy = true; transition(); }
        finally { lifecycle.unlock(); }
    }
    public void trackingDisconnected() {
        lifecycle.lock();
        try { trackingRequired = true; trackingHealthy = false; transition(); }
        finally { lifecycle.unlock(); }
    }
    /** Bounded key invalidation; transport callbacks must preserve ordering and forward failures. */
    public void trackingInvalidated(String redisKey) {
        if (redisKey == null) { flush(); return; } // Redis FLUSHDB/tracking reset.
        if (redisKey.length() > 4096) { flush(); return; }
        String head = prefix + ":scache:";
        if (!redisKey.startsWith(head)) return;
        int nameEnd = redisKey.indexOf(":{", head.length());
        if (nameEnd < 0) { flush(); return; }
        String name = redisKey.substring(head.length(), nameEnd);
        int scopeStart = nameEnd + 2, scopeEnd = redisKey.indexOf('}', scopeStart);
        if (scopeEnd != scopeStart + 64 || !hex(redisKey.substring(scopeStart, scopeEnd))) { flush(); return; }
        String hash = redisKey.substring(scopeStart, scopeEnd);
        String tail = redisKey.substring(scopeEnd + 1);
        if (tail.equals(":generation") || tail.equals(":state")) { scope(name, hash); return; }
        if (tail.startsWith(":revision:")) {
            String key = tail.substring(10);
            if (key.length() > 1024 || !encoded(key)) { flush(); return; }
            key(name, hash, key); return;
        }
        if (tail.startsWith(":g")) {
            int separator = tail.indexOf(':', 2);
            if (separator > 0) {
                String key = tail.substring(separator + 1);
                if (key.length() <= 1024 && encoded(key)) { key(name, hash, key); return; }
            }
        }
        flush();
    }
    private void listen() {
        int failures = 0;
        long backoff = 100;
        while (!closed.get() && failures < 32) {
            Attempt current = new Attempt();
            current.listener = new JedisPubSub() {
                @Override public void onSubscribe(String topic, int count) { subscribed(current); }
                @Override public void onMessage(String topic, String message) {
                    if (attempt == current && !current.poisoned && channel.equals(topic)) notification(message);
                }
            };
            lifecycle.lock();
            try { if (closed.get()) return; attempt = current; }
            finally { lifecycle.unlock(); }
            try { CacheDbCacheSubscription.listen(redis, current.listener, channel); }
            catch (CacheDbCacheSubscription.CleanupFailure failure) {
                failCleanup("Spring Cache owned subscription destruction was not confirmed");
            } catch (RuntimeException failure) {
                if (!closed.get()) System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING,
                        "Spring Cache invalidation disconnected; local hits and admission are disabled");
            } finally { disconnected(current); }
            if (closed.get()) return;
            failures = current.acknowledged ? 0 : failures + 1;
            if (current.acknowledged) backoff = 100;
            Thread.interrupted(); // This is the owned listener, not an application thread.
            try { Thread.sleep(backoff); }
            catch (InterruptedException interrupted) { if (closed.get()) return; }
            backoff = Math.min(5000, backoff * 2);
        }
        // Exhausted initial reconnect attempts: remain fail-closed; recreate the manager operationally.
    }
    @Override public void close() {
        Thread listener;
        long until;
        lifecycle.lock();
        try {
            if (closeUntil == 0) closeUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            closed.set(true);
            pubsubHealthy = false;
            transition();
            listener = worker;
            until = closeUntil;
        } finally { lifecycle.unlock(); }
        boolean interrupted = Thread.interrupted();
        try {
            if (listener == Thread.currentThread())
                throw failCleanup("Spring Cache subscription cannot confirm its own termination");
            if (listener != null) {
                listener.interrupt();
                while (listener.isAlive()) {
                    long remaining = until - System.nanoTime();
                    if (remaining <= 0) break;
                    try { listener.join(Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining))); }
                    catch (InterruptedException stopped) { interrupted = true; }
                }
                if (listener.isAlive())
                    failCleanup("Spring Cache owned subscription did not stop within the shared two-second close budget");
            }
            IllegalStateException failure = cleanupFailure.get();
            if (failure != null) throw failure;
        } finally { if (interrupted) Thread.currentThread().interrupt(); }
    }
}
