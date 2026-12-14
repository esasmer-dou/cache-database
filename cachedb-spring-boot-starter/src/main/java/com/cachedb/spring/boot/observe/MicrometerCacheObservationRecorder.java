package com.reactor.cachedb.spring.boot.observe;

import com.reactor.cachedb.core.observe.*;
import io.micrometer.common.KeyValue;
import io.micrometer.observation.*;
import java.util.*;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantLock;

/** Optional adapter using only the starter's existing Micrometer Observation dependency. */
public final class MicrometerCacheObservationRecorder implements CacheObservationRecorder {
    private static final RuntimeException SANITIZED_FAILURE =
            new ObservationFailure();
    private static final int LOCK_STRIPES = 128;
    private static final int LOCK_MASK = LOCK_STRIPES - 1;
    private static final KeyValue DB_SYSTEM_REDIS = KeyValue.of("db.system", "redis");
    private static final KeyValue DB_SYSTEM_POSTGRESQL = KeyValue.of("db.system", "postgresql");
    private static final KeyValue DB_SYSTEM_MSSQL = KeyValue.of("db.system", "mssql");
    private static final KeyValue DB_SYSTEM_ORACLE = KeyValue.of("db.system", "oracle");
    private static final KeyValue DB_SYSTEM_OTHER = KeyValue.of("db.system", "other");
    private static final KeyValue ENTITY_UNKNOWN = KeyValue.of("cachedb.entity", "unknown");
    private static final KeyValue[] OPERATION_TAGS = buildOperationTags();
    private static final KeyValue[] TIER_TAGS = buildTierTags();
    private static final KeyValue[] OUTCOME_TAGS = buildOutcomeTags();

    private static KeyValue dbSystemKeyValue(String normalized) {
        return switch (normalized) {
            case "redis" -> DB_SYSTEM_REDIS;
            case "postgresql" -> DB_SYSTEM_POSTGRESQL;
            case "mssql" -> DB_SYSTEM_MSSQL;
            case "oracle" -> DB_SYSTEM_ORACLE;
            case "other" -> DB_SYSTEM_OTHER;
            default -> KeyValue.of("db.system", normalized);
        };
    }

    private static KeyValue[] buildOperationTags() {
        CacheOperation[] values = CacheOperation.values();
        KeyValue[] result = new KeyValue[values.length];
        for (int i = 0; i < values.length; i++) {
            result[i] = KeyValue.of("cachedb.operation", values[i].tag());
        }
        return result;
    }

    private static KeyValue[] buildTierTags() {
        Tier[] values = Tier.values();
        KeyValue[] result = new KeyValue[values.length];
        for (int i = 0; i < values.length; i++) {
            result[i] = KeyValue.of("cachedb.tier", values[i].name());
        }
        return result;
    }

    private static KeyValue[] buildOutcomeTags() {
        Outcome[] values = Outcome.values();
        KeyValue[] result = new KeyValue[values.length];
        for (int i = 0; i < values.length; i++) {
            result[i] = KeyValue.of("cachedb.outcome", values[i].tag());
        }
        return result;
    }

    private final ObservationRegistry registry;
    private final CacheObservationTagPolicy tags;
    private final LongAdder instrumentationFailures = new LongAdder();
    private final ReentrantLock[] scopeLocks = buildScopeLocks();
    private final Map<String, KeyValue> entityTagMap;
    private final Map<String, KeyValue> routeTagMap;

    private static ReentrantLock[] buildScopeLocks() {
        ReentrantLock[] locks = new ReentrantLock[LOCK_STRIPES];
        for (int i = 0; i < LOCK_STRIPES; i++) {
            locks[i] = new ReentrantLock();
        }
        return locks;
    }

    private KeyValue entityKeyValue(String entity) {
        if (entity == null || entity.length() > 128) return ENTITY_UNKNOWN;
        return entityTagMap.getOrDefault(entity, ENTITY_UNKNOWN);
    }

    private KeyValue routeKeyValue(String route) {
        if (route == null || route.length() > 128) return null;
        return routeTagMap.get(route);
    }

    public MicrometerCacheObservationRecorder(ObservationRegistry registry) {
        this(registry, CacheObservationTagPolicy.defaults());
    }
    public MicrometerCacheObservationRecorder(ObservationRegistry registry, CacheObservationTagPolicy tags) {
        this.registry = Objects.requireNonNull(registry, "registry");
        this.tags = Objects.requireNonNull(tags, "tags");
        Set<String> allowedEntities = tags.allowedEntities();
        if (allowedEntities.isEmpty()) {
            this.entityTagMap = Map.of();
        } else {
            HashMap<String, KeyValue> map = HashMap.newHashMap(allowedEntities.size());
            for (String entity : allowedEntities) {
                map.put(entity, KeyValue.of("cachedb.entity", entity));
            }
            this.entityTagMap = Map.copyOf(map);
        }
        Set<String> allowedRoutes = tags.allowedRoutes();
        if (allowedRoutes.isEmpty()) {
            this.routeTagMap = Map.of();
        } else {
            HashMap<String, KeyValue> map = HashMap.newHashMap(allowedRoutes.size());
            for (String route : allowedRoutes) {
                map.put(route, KeyValue.of("cachedb.route", route));
            }
            this.routeTagMap = Map.copyOf(map);
        }
    }
    @Override public boolean enabled() { return !registry.isNoop(); }
    public long instrumentationFailures() { return instrumentationFailures.sum(); }
    @Override public Scope start(CacheOperation operation) {
        return enabled() ? new MicrometerScope(Objects.requireNonNull(operation, "operation")) : NoOpCacheObservationRecorder.SCOPE;
    }
    private static final class ObservationFailure extends RuntimeException {
        ObservationFailure() { super("CacheDB operation failed", null, false, false); }
    }
    private static final class ScopeBinding implements Binding {
        private final ObservationRegistry registry;
        private final LongAdder instrumentationFailures;
        private final Observation.Scope previous;
        private final Observation.Scope nativeScope;
        private final Thread owner;
        private boolean released;

        ScopeBinding(
                ObservationRegistry registry,
                LongAdder instrumentationFailures,
                Observation.Scope previous,
                Observation.Scope nativeScope,
                Thread owner) {
            this.registry = registry;
            this.instrumentationFailures = instrumentationFailures;
            this.previous = previous;
            this.nativeScope = nativeScope;
            this.owner = owner;
        }

        @Override
        public void close() {
            if (released) return;
            if (owner != Thread.currentThread()) throw new IllegalStateException("Observation binding owner mismatch");
            released = true;
            try {
                nativeScope.close();
            } catch (RuntimeException instrumentationFailure) {
                instrumentationFailures.increment();
                registry.setCurrentObservationScope(previous);
            }
        }
    }

    private final class MicrometerScope implements Scope {
        private final ReentrantLock lock;
        private final CacheMicrometerObservationContext context;
        private Observation observation;
        private boolean started, closed;
        private KeyValue dbSystemTag = DB_SYSTEM_REDIS;
        private KeyValue entityTag = ENTITY_UNKNOWN;
        private KeyValue routeTag;
        private Outcome outcome;
        private Tier deepestTier;

        MicrometerScope(CacheOperation operation) {
            this.lock = scopeLocks[System.identityHashCode(this) & LOCK_MASK];
            this.context = new CacheMicrometerObservationContext(operation);
        }
        @Override public void entity(String entity) {
            lock.lock(); try { if (!closed && !started) entityTag = entityKeyValue(entity); } finally { lock.unlock(); }
        }
        @Override public void route(String route) {
            lock.lock();
            try {
                if (!closed && !started) {
                    KeyValue kv = routeKeyValue(route);
                    if (kv != null) routeTag = kv;
                }
            } finally { lock.unlock(); }
        }
        @Override public void databaseSystem(String system) {
            lock.lock();
            try {
                if (!closed) {
                    String normalized = CacheObservationTagPolicy.databaseSystem(system);
                    dbSystemTag = dbSystemKeyValue(normalized);
                    if (started) context.addLowCardinalityKeyValue(dbSystemTag);
                }
            } finally { lock.unlock(); }
        }
        @Override public void tier(Tier tier) {
            Objects.requireNonNull(tier, "tier");
            lock.lock();
            try {
                if (!closed && (deepestTier == null || tier.ordinal() > deepestTier.ordinal())) {
                    deepestTier = tier;
                    if (started) context.addLowCardinalityKeyValue(TIER_TAGS[tier.ordinal()]);
                }
            } finally { lock.unlock(); }
        }
        @Override public void outcome(Outcome value) {
            Objects.requireNonNull(value, "outcome");
            lock.lock();
            try {
                if (!closed && outcome != Outcome.ERROR) {
                    outcome = value;
                    if (started) context.addLowCardinalityKeyValue(OUTCOME_TAGS[value.ordinal()]);
                }
            } finally { lock.unlock(); }
        }
        @Override public void outcomeIfAbsent(Outcome value) {
            Objects.requireNonNull(value, "outcome");
            lock.lock();
            try {
                if (!closed && outcome == null) {
                    outcome = value;
                    if (started) context.addLowCardinalityKeyValue(OUTCOME_TAGS[value.ordinal()]);
                }
            } finally { lock.unlock(); }
        }
        @Override public void error(Throwable failure) {
            Objects.requireNonNull(failure, "failure");
            lock.lock();
            try {
                if (closed || outcome == Outcome.ERROR) return;
                outcome = Outcome.ERROR;
                if (started) {
                    context.addLowCardinalityKeyValue(OUTCOME_TAGS[Outcome.ERROR.ordinal()]);
                    observation.error(SANITIZED_FAILURE);
                } else {
                    context.setError(SANITIZED_FAILURE);
                }
            } catch (RuntimeException instrumentationFailure) { instrumentationFailures.increment(); }
            finally { lock.unlock(); }
        }
        @Override public void originLinks(List<CacheSpanLink> links) {
            Objects.requireNonNull(links, "links");
            if (links.size() > CacheTraceparent.MAX_LINKS) throw new IllegalArgumentException("At most 32 origin links");
            var bounded = new ArrayList<CacheSpanLink>(Math.min(links.size(), CacheTraceparent.MAX_LINKS));
            for (CacheSpanLink link : links) {
                if (bounded.size() == CacheTraceparent.MAX_LINKS) throw new IllegalArgumentException("At most 32 origin links");
                bounded.add(Objects.requireNonNull(link, "link"));
            }
            lock.lock();
            try {
                if (closed || started) throw new IllegalStateException("Set origins before binding the operation");
                if (context.operation() != CacheOperation.FLUSH_BATCH && !links.isEmpty())
                    throw new IllegalArgumentException("Origin links belong to a flush-batch observation");
                context.originLinks(bounded);
            } finally { lock.unlock(); }
        }
        private void flushInitialTags() {
            context.addLowCardinalityKeyValue(dbSystemTag);
            context.addLowCardinalityKeyValue(entityTag);
            context.addLowCardinalityKeyValue(OPERATION_TAGS[context.operation().ordinal()]);
            if (routeTag != null) context.addLowCardinalityKeyValue(routeTag);
            if (deepestTier != null) context.addLowCardinalityKeyValue(TIER_TAGS[deepestTier.ordinal()]);
            if (outcome != null) context.addLowCardinalityKeyValue(OUTCOME_TAGS[outcome.ordinal()]);
        }
        private void ensureStarted() {
            if (started || closed) return;
            flushInitialTags();
            observation = Observation.createNotStarted("cachedb.operation", () -> context, registry);
            if (context.operation() == CacheOperation.FLUSH_BATCH) observation.parentObservation(null);
            started = true;
            try {
                observation.start();
                if (context.getError() != null) observation.error(SANITIZED_FAILURE);
            } catch (RuntimeException failure) {
                closed = true;
                try { observation.stop(); } catch (RuntimeException ignored) { instrumentationFailures.increment(); }
                throw failure;
            }
        }
        @Override public Binding makeCurrent() {
            lock.lock();
            Observation.Scope previous = registry.getCurrentObservationScope();
            try {
                if (closed) return NoOpCacheObservationRecorder.BINDING;
                ensureStarted();
                Observation.Scope nativeScope = observation.openScope();
                return new ScopeBinding(registry, instrumentationFailures, previous, nativeScope, Thread.currentThread());
            } catch (RuntimeException instrumentationFailure) {
                instrumentationFailures.increment();
                registry.setCurrentObservationScope(previous);
                boolean stop = !closed && observation != null;
                closed = true;
                if (stop) {
                    try { observation.stop(); } catch (RuntimeException ignored) { instrumentationFailures.increment(); }
                }
                return NoOpCacheObservationRecorder.BINDING;
            } finally { lock.unlock(); }
        }
        @Override public void close() {
            lock.lock();
            try {
                if (closed) return;
                if (outcome == null) {
                    outcome = Outcome.HIT;
                    if (started) context.addLowCardinalityKeyValue(OUTCOME_TAGS[Outcome.HIT.ordinal()]);
                }
                try { ensureStarted(); } finally { closed = true; }
                observation.stop();
            } catch (RuntimeException instrumentationFailure) { instrumentationFailures.increment(); }
            finally { lock.unlock(); }
        }
    }
}
