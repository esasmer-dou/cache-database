package com.reactor.cachedb.spring.boot.cache;

import com.reactor.cachedb.core.cache.SingleFlightLoader;
import com.reactor.cachedb.core.causal.CacheCausalContext;
import com.reactor.cachedb.core.codec.CacheValueCodec;
import com.reactor.cachedb.core.exception.CacheTenantAccessDeniedException;
import com.reactor.cachedb.core.tenant.CacheTenantContext;
import java.io.IOException;
import java.util.ConcurrentModificationException;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.LongAdder;
import org.springframework.cache.Cache;
import org.springframework.cache.support.SimpleValueWrapper;

/** Synchronous method cache: local hits do not contact Redis; misses are atomically validated. */
public final class CacheDbCache implements Cache {
    private static final int MAX_ATTEMPTS = 3;
    private static final ValueWrapper NULL_WRAPPER = new SimpleValueWrapper(null);
    private record Lookup(CacheDbCacheStore.State state, String payload, CacheDbCacheInvalidationCoordinator.Cached nearEntry) {
        Lookup(CacheDbCacheStore.State state, String payload) { this(state, payload, null); }
    }
    public record Statistics(long hits, long nearHits, long misses, long puts, long evictions, long clears,
            long failures, long fencedLoads, int inFlight, int waiters, boolean invalidationConnected) {}

    private final CacheDbCacheManager manager;
    private final String name;
    private final CacheDbCacheConfiguration config;
    private final CacheValueCodec<Object> codec;
    private final CacheDbCacheStore.Scope globalScope;
    private final java.util.Map<String, CacheDbCacheStore.Scope> tenantScopes =
            new java.util.concurrent.ConcurrentHashMap<>(16);
    private final CacheDbCacheStore store;
    private final CacheDbCacheInvalidationCoordinator.Partition near;
    private final LongAdder hits = new LongAdder(), nearHits = new LongAdder(), misses = new LongAdder(), puts = new LongAdder();
    private final LongAdder evictions = new LongAdder(), clears = new LongAdder(), failures = new LongAdder();
    private final LongAdder fencedLoads = new LongAdder();

    CacheDbCache(CacheDbCacheManager manager, String name, CacheDbCacheConfiguration config,
            CacheValueCodec<Object> codec, CacheDbCacheInvalidationCoordinator.Partition near) {
        this.manager = manager; this.name = name; this.config = config; this.codec = codec; this.near = near;
        store = new CacheDbCacheStore(manager.redis(), config, manager.invalidationCoordinator());
        globalScope = config.tenantScoped() ? null : scoped("global");
    }

    @Override public String getName() { return name; }
    @Override public Object getNativeCache() { return manager.redis().commands(); }

    @Override public ValueWrapper get(Object key) {
        var scope = scope();
        // Zero-allocation raw-key L1 probe skips surrogate scan, UTF-8, and Base64 encoding on hot hits!
        var rawHit = localRawEntry(scope, key);
        if (rawHit != null) {
            try { return wrapper(rawHit.payload(), rawHit); }
            catch (RuntimeException failure) { failures.increment(); throw failure; }
        }
        String encoded = CacheDbCacheKeys.encode(key);
        // Pure in-memory L1 hit bypasses Lookup, SimpleValueWrapper, Redis semaphore, and lambda allocation.
        var nearEntry = localEntry(scope, encoded);
        if (nearEntry != null) {
            try { return wrapper(nearEntry.payload(), nearEntry); }
            catch (RuntimeException failure) { failures.increment(); throw failure; }
        }
        return operation(() -> {
            Lookup lookup = read(scope, key, encoded);
            return wrapper(lookup.payload, lookup.nearEntry);
        });
    }
    @Override public <T> T get(Object key, Class<T> type) {
        ValueWrapper wrapper = get(key);
        Object value = wrapper == null ? null : wrapper.get();
        if (value != null && type != null && !type.isInstance(value))
            throw new IllegalStateException("Spring Cache value type does not match the requested type");
        @SuppressWarnings("unchecked") T result = (T) value;
        return result;
    }

    @Override public <T> T get(Object key, Callable<T> valueLoader) {
        Objects.requireNonNull(valueLoader, "valueLoader");
        var scope = scope();
        var rawHit = localRawEntry(scope, key);
        if (rawHit != null) {
            try { return decoded(rawHit.payload(), rawHit); }
            catch (RuntimeException failure) { failures.increment(); throw failure; }
        }
        String encoded = CacheDbCacheKeys.encode(key);
        // Check L1 before wrapping valueLoader in tenant/causal lambdas or acquiring the Redis semaphore.
        var nearEntry = localEntry(scope, encoded);
        if (nearEntry != null) {
            try { return decoded(nearEntry.payload(), nearEntry); }
            catch (RuntimeException failure) { failures.increment(); throw failure; }
        }
        // Register before Redis so a delayed miss can consume an already-finished concurrent load.
        try (var call = manager.enterLoad(scope.stem() + ":" + encoded)) {
            Lookup initial = operation(() -> read(scope, key, encoded));
            if (initial.payload != null) {
                try { return decoded(initial.payload, initial.nearEntry); }
                catch (RuntimeException failure) { failures.increment(); throw failure; }
            }
            Callable<T> contextual = CacheCausalContext.wrap(CacheTenantContext.wrapCallable(valueLoader));
            @SuppressWarnings("unchecked")
            T[] leaderValue = (T[]) new Object[1];
            boolean[] isLeader = new boolean[1];
            String payload = call.load(initial.state.nearKey(scope, encoded), () -> {
                // Only the local cache is rechecked; no second Redis miss is issued.
                Lookup local = local(scope, encoded);
                if (local != null) { call.checkPayload(local.payload); return local.payload; }
                manager.requireOpen();
                T loaded;
                try { loaded = contextual.call(); }
                catch (Exception failure) { throw new ValueRetrievalException("<redacted>", () -> null, failure); }
                manager.requireOpen();
                String wire = encode(loaded);
                call.checkPayload(wire);
                String mode = loaded == null && !config.allowNullValues() ? "CHECK" : "LOAD";
                // Acquire the global Redis operation semaphore ONLY around Redis I/O, never across slow user loaders.
                operation(() -> {
                    invalidateLocal(scope, encoded);
                    try {
                        var result = store.execute(scope, encoded, initial.state.generation(), initial.state, mode, wire);
                        if (result.status() != 1) {
                            fencedLoads.increment();
                            throw new ConcurrentModificationException("Spring Cache changed while loading; stale result was not cached");
                        }
                        if (!mode.equals("CHECK")) puts.increment();
                        return null;
                    } finally { invalidateLocal(scope, encoded); }
                });
                leaderValue[0] = loaded;
                isLeader[0] = true;
                return wire;
            });
            if (isLeader[0] && (leaderValue[0] == null || isImmutableScalar(leaderValue[0]))) {
                return leaderValue[0];
            }
            try { return decoded(payload); }
            catch (RuntimeException failure) { failures.increment(); throw failure; }
        }
    }

    @Override public void put(Object key, Object value) { write(key, value, false); }
    @Override public ValueWrapper putIfAbsent(Object key, Object value) { return write(key, value, true); }
    private ValueWrapper write(Object key, Object value, boolean absent) {
        var scope = scope();
        String encoded = CacheDbCacheKeys.encode(key);
        if (value == null && !config.allowNullValues())
            throw new IllegalArgumentException("Null values are disabled for this Spring cache");
        return operation(() -> {
            String wire = encode(value);
            CacheDbCacheStore.Generation carry = null;
            invalidateLocal(scope, encoded);
            try {
                for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
                    var ticket = manager.invalidationCoordinator().beforeFetch(near, scope.hash(), encoded);
                    var result = store.execute(scope, encoded, carry == null ? ticket.hint() : carry,
                            null, absent ? "NX" : "PUT", wire);
                    near.observe(ticket, result.hint());
                    if (result.status() == 0) { carry = result.hint(); continue; }
                    if (result.status() == 2) { validateWire(result.payload()); return wrapper(result.payload()); }
                    if (result.status() != 1) throw contention();
                    puts.increment();
                    return null;
                }
                throw contention();
            } finally { invalidateLocal(scope, encoded); }
        });
    }
    @Override public void evict(Object key) { evictIfPresent(key); }
    @Override public boolean evictIfPresent(Object key) {
        var scope = scope();
        String encoded = CacheDbCacheKeys.encode(key);
        return operation(() -> {
            CacheDbCacheStore.Generation carry = null;
            invalidateLocal(scope, encoded);
            try {
                for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
                    var ticket = manager.invalidationCoordinator().beforeFetch(near, scope.hash(), encoded);
                    var result = store.execute(scope, encoded, carry == null ? ticket.hint() : carry, null, "EVICT", "");
                    near.observe(ticket, result.hint());
                    if (result.status() == 0) { carry = result.hint(); continue; }
                    if (result.status() != 1) throw contention();
                    evictions.increment();
                    return result.removed();
                }
                throw contention();
            } finally { invalidateLocal(scope, encoded); }
        });
    }
    @Override public void clear() {
        var scope = scope();
        operation(() -> {
            manager.invalidationCoordinator().scope(name, scope.hash());
            try { store.clear(scope); clears.increment(); return null; }
            finally { manager.invalidationCoordinator().scope(name, scope.hash()); }
        });
    }
    @Override public boolean invalidate() { clear(); return false; }

    private CacheDbCacheInvalidationCoordinator.Cached localRawEntry(CacheDbCacheStore.Scope scope, Object rawKey) {
        var entry = near.lookupRaw(scope.hash(), rawKey);
        if (entry == null) return null;
        nearHits.increment(); hits.increment();
        return entry;
    }
    private CacheDbCacheInvalidationCoordinator.Cached localEntry(CacheDbCacheStore.Scope scope, String encoded) {
        var entry = near.lookup(scope.hash(), encoded);
        if (entry == null) return null;
        nearHits.increment(); hits.increment();
        return entry;
    }
    private Lookup local(CacheDbCacheStore.Scope scope, String encoded) {
        var entry = localEntry(scope, encoded);
        return entry == null ? null : new Lookup(entry.state(), entry.payload(), entry);
    }
    private Lookup read(CacheDbCacheStore.Scope scope, Object rawKey, String encoded) {
        Lookup cached = local(scope, encoded);
        if (cached != null) return cached; // Genuine zero-RTT path: no metadata/client/Redis calls.
        CacheDbCacheStore.Generation carry = null;
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            long started = System.nanoTime();
            // Captured before EVAL, never after the fetch: KEY/CLEAR/disconnect reject late fill.
            var ticket = manager.invalidationCoordinator().beforeFetch(near, scope.hash(), encoded);
            var result = store.execute(scope, encoded, carry == null ? ticket.hint() : carry, null, "READ", "");
            if (result.status() == 0) {
                near.observe(ticket, result.hint());
                carry = result.hint();
                continue;
            }
            if (result.status() != 2) {
                near.observe(ticket, result.hint());
                throw new IllegalStateException("Invalid Spring Cache read status");
            }
            if (result.payload() == null) {
                near.observe(ticket, result.hint());
                misses.increment();
                return new Lookup(result.state(), null);
            }
            validateWire(result.payload());
            long elapsed = (System.nanoTime() - started + 999999) / 1000000;
            var admitted = near.observeAndAdmit(ticket, result.state(), result.payload(), result.ttlMillis() - elapsed, rawKey);
            hits.increment();
            return new Lookup(result.state(), result.payload(), admitted);
        }
        throw contention();
    }

    private CacheDbCacheStore.Scope scope() {
        manager.requireOpen();
        if (CacheCausalContext.hasRequirements())
            throw new IllegalStateException("Spring Cache cannot satisfy an entity causal context; use the versioned repository");
        if (globalScope != null) return globalScope;
        String tenant = CacheTenantContext.currentTenant().orElseThrow(() -> new CacheTenantAccessDeniedException(name));
        var cached = tenantScopes.get(tenant);
        if (cached != null) return cached;
        CacheDbCacheKeys.unicode(tenant);
        var resolved = scoped("t:" + tenant);
        if (tenantScopes.size() < 1024) tenantScopes.putIfAbsent(tenant, resolved);
        return resolved;
    }
    private CacheDbCacheStore.Scope scoped(String owner) {
        String hash = CacheDbCacheKeys.hash(name.length() + ":" + name + ":" + owner);
        return new CacheDbCacheStore.Scope(name, hash, manager.prefix() + ":scache:" + name + ":{" + hash + "}");
    }
    private void invalidateLocal(CacheDbCacheStore.Scope scope, String key) {
        manager.invalidationCoordinator().key(name, scope.hash(), key);
    }

    private String encode(Object value) {
        if (value == null) return "0";
        try {
            if (codec instanceof CacheDbJsonCacheValueCodec jsonCodec) {
                return jsonCodec.encodeWireValue(value, config.maxValueBytes());
            }
            String json = Objects.requireNonNull(codec.encodeValue(value), "Cache codec returned null");
            if (json.length() >= config.maxValueBytes())
                throw new IllegalArgumentException("Spring Cache value exceeds configured byte limit");
            String wire = "1" + json;
            validateWire(wire);
            return wire;
        } catch (IOException failure) { throw new IllegalArgumentException("Spring Cache value encoding failed", failure); }
    }
    private void validateWire(String wire) {
        if (wire.isEmpty() || wire.length() > config.maxValueBytes()
                || !(wire.equals("0") || wire.charAt(0) == '1'))
            throw new IllegalArgumentException("Invalid or oversized Spring Cache wire value");
        int bytes = 0;
        for (int i = 0; i < wire.length(); i++) {
            char c = wire.charAt(i);
            if (c < 128) bytes++;
            else if (c < 2048) bytes += 2;
            else if (Character.isHighSurrogate(c)) {
                if (++i == wire.length() || !Character.isLowSurrogate(wire.charAt(i)))
                    throw new IllegalArgumentException("Malformed Unicode cache value");
                bytes += 4;
            } else if (Character.isLowSurrogate(c)) throw new IllegalArgumentException("Malformed Unicode cache value");
            else bytes += 3;
            if (bytes > config.maxValueBytes())
                throw new IllegalArgumentException("Spring Cache value exceeds configured UTF-8 byte limit");
        }
        if (wire.equals("0") && !config.allowNullValues())
            throw new IllegalStateException("Stored null is incompatible with this Spring cache configuration");
    }
    private <T> T decoded(String wire) {
        return decoded(wire, null);
    }
    private <T> T decoded(String wire, CacheDbCacheInvalidationCoordinator.Cached nearEntry) {
        if (wire.equals("0")) return null;
        if (nearEntry != null) {
            Object cached = nearEntry.decodedScalar();
            if (cached != null) {
                @SuppressWarnings("unchecked") T reused = (T) cached;
                return reused;
            }
        }
        // L1 and single-flight wire values are immutable and were validated before admission/publication.
        try {
            Object raw = (codec instanceof CacheDbJsonCacheValueCodec jsonCodec)
                    ? jsonCodec.decodeValue(wire, 1)
                    : codec.decodeValue(wire.substring(1));
            @SuppressWarnings("unchecked") T value = (T) Objects.requireNonNull(raw,
                    "Non-null cache wire decoded to null");
            if (nearEntry != null && isImmutableScalar(value)) {
                nearEntry.cacheDecodedScalar(value);
            }
            return value;
        } catch (IOException failure) { throw new IllegalStateException("Spring Cache value decoding failed", failure); }
    }
    private static boolean isImmutableScalar(Object value) {
        return value instanceof String
                || value instanceof Integer
                || value instanceof Long
                || value instanceof Boolean
                || value instanceof Double
                || value instanceof Float
                || value instanceof Short
                || value instanceof Byte
                || value instanceof Character
                || (value instanceof java.math.BigDecimal && value.getClass() == java.math.BigDecimal.class)
                || (value instanceof java.math.BigInteger && value.getClass() == java.math.BigInteger.class)
                || value instanceof java.util.UUID
                || value instanceof java.time.Instant
                || value instanceof java.time.LocalDate
                || value instanceof java.time.LocalDateTime
                || value instanceof java.time.LocalTime
                || value instanceof java.time.OffsetDateTime
                || value instanceof java.time.ZonedDateTime
                || value instanceof java.time.Duration
                || value instanceof java.time.Period
                || value instanceof Enum<?>;
    }
    private ValueWrapper wrapper(String wire) { return wrapper(wire, null); }
    private ValueWrapper wrapper(String wire, CacheDbCacheInvalidationCoordinator.Cached nearEntry) {
        if (wire == null) return null;
        if (wire.equals("0")) return NULL_WRAPPER;
        if (nearEntry != null) {
            ValueWrapper cached = nearEntry.cachedWrapper();
            if (cached != null) return cached;
            Object value = decoded(wire, nearEntry);
            ValueWrapper built = new SimpleValueWrapper(value);
            if (isImmutableScalar(value)) {
                nearEntry.cacheWrapper(built);
            }
            return built;
        }
        return new SimpleValueWrapper(decoded(wire, null));
    }
    private <T> T operation(java.util.function.Supplier<T> task) {
        try { return manager.operation(task); }
        catch (RuntimeException failure) { failures.increment(); throw failure; }
    }
    private static ConcurrentModificationException contention() {
        return new ConcurrentModificationException("Spring Cache scope changed during 3 attempts; retry at the application boundary");
    }
    public Statistics statistics() {
        SingleFlightLoader<String, String> flights = manager.flights();
        return new Statistics(hits.sum(), nearHits.sum(), misses.sum(), puts.sum(), evictions.sum(), clears.sum(), failures.sum(),
                fencedLoads.sum(), flights.inFlightCount(), flights.waiterCount(), manager.invalidationConnected());
    }
}
