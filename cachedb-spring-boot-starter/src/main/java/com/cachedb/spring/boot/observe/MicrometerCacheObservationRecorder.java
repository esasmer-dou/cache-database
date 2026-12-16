package com.reactor.cachedb.spring.boot.observe;

import com.reactor.cachedb.core.observe.*;
import io.micrometer.common.KeyValue;
import io.micrometer.observation.*;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.*;
import java.util.concurrent.atomic.LongAdder;

/**
 * Optional adapter using only the starter's existing Micrometer Observation dependency.
 * Uses a lock-free VarHandle state machine (NEW -> STARTING -> STARTED -> CLOSING -> CLOSED)
 * so concurrent virtual threads never contend on striped locks or hold locks across user
 * ObservationHandler callbacks.
 */
public final class MicrometerCacheObservationRecorder implements CacheObservationRecorder {
    private static final RuntimeException SANITIZED_FAILURE =
            new ObservationFailure();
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
    private final Map<String, KeyValue> entityTagMap;
    private final Map<String, KeyValue> routeTagMap;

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
        private static final int STATE_NEW = 0;
        private static final int STATE_STARTING = 1;
        private static final int STATE_STARTED = 2;
        private static final int STATE_CLOSING = 3;
        private static final int STATE_CLOSED = 4;

        private static final VarHandle STATE_VH;
        private static final VarHandle DEEPEST_TIER_VH;
        private static final VarHandle OUTCOME_VH;
        private static final VarHandle ERROR_REPORTED_VH;

        static {
            try {
                MethodHandles.Lookup lookup = MethodHandles.lookup();
                STATE_VH = lookup.findVarHandle(MicrometerScope.class, "state", int.class);
                DEEPEST_TIER_VH = lookup.findVarHandle(MicrometerScope.class, "deepestTier", Tier.class);
                OUTCOME_VH = lookup.findVarHandle(MicrometerScope.class, "outcome", Outcome.class);
                ERROR_REPORTED_VH = lookup.findVarHandle(MicrometerScope.class, "errorReported", boolean.class);
            } catch (ReflectiveOperationException impossible) {
                throw new ExceptionInInitializerError(impossible);
            }
        }

        private final CacheMicrometerObservationContext context;
        private volatile Observation observation;
        private volatile int state = STATE_NEW;
        private volatile KeyValue dbSystemTag = DB_SYSTEM_REDIS;
        private volatile KeyValue entityTag = ENTITY_UNKNOWN;
        private volatile KeyValue routeTag;
        private volatile Outcome outcome;
        private volatile Tier deepestTier;
        private volatile boolean errorReported;

        MicrometerScope(CacheOperation operation) {
            this.context = new CacheMicrometerObservationContext(operation);
        }

        @Override public void entity(String entity) {
            if (state == STATE_NEW) {
                entityTag = entityKeyValue(entity);
            }
        }

        @Override public void route(String route) {
            if (state == STATE_NEW) {
                KeyValue kv = routeKeyValue(route);
                if (kv != null) routeTag = kv;
            }
        }

        @Override public void databaseSystem(String system) {
            if (state >= STATE_CLOSING) return;
            String normalized = CacheObservationTagPolicy.databaseSystem(system);
            KeyValue kv = dbSystemKeyValue(normalized);
            dbSystemTag = kv;
            if (state == STATE_STARTED) {
                context.addLowCardinalityKeyValue(kv);
            }
        }

        @Override public void tier(Tier tier) {
            Objects.requireNonNull(tier, "tier");
            while (state < STATE_CLOSING) {
                Tier current = deepestTier;
                if (current != null && tier.ordinal() <= current.ordinal()) {
                    return;
                }
                if (DEEPEST_TIER_VH.compareAndSet(this, current, tier)) {
                    if (state == STATE_STARTED) {
                        context.addLowCardinalityKeyValue(TIER_TAGS[tier.ordinal()]);
                    }
                    return;
                }
            }
        }

        @Override public void outcome(Outcome value) {
            Objects.requireNonNull(value, "outcome");
            while (state < STATE_CLOSING) {
                Outcome current = outcome;
                if (current == Outcome.ERROR) return;
                if (OUTCOME_VH.compareAndSet(this, current, value)) {
                    if (state == STATE_STARTED) {
                        context.addLowCardinalityKeyValue(OUTCOME_TAGS[value.ordinal()]);
                    }
                    return;
                }
            }
        }

        @Override public void outcomeIfAbsent(Outcome value) {
            Objects.requireNonNull(value, "outcome");
            if (state < STATE_CLOSING && OUTCOME_VH.compareAndSet(this, null, value)) {
                if (state == STATE_STARTED) {
                    context.addLowCardinalityKeyValue(OUTCOME_TAGS[value.ordinal()]);
                }
            }
        }

        @Override public void error(Throwable failure) {
            Objects.requireNonNull(failure, "failure");
            try {
                while (state < STATE_CLOSING) {
                    Outcome current = outcome;
                    if (current == Outcome.ERROR) return;
                    if (OUTCOME_VH.compareAndSet(this, current, Outcome.ERROR)) {
                        if (state == STATE_STARTED) {
                            context.addLowCardinalityKeyValue(OUTCOME_TAGS[Outcome.ERROR.ordinal()]);
                            reportErrorOnce(observation);
                        } else {
                            context.setError(SANITIZED_FAILURE);
                        }
                        return;
                    }
                }
            } catch (RuntimeException instrumentationFailure) {
                instrumentationFailures.increment();
            }
        }

        private void reportErrorOnce(Observation obs) {
            if (obs != null && ERROR_REPORTED_VH.compareAndSet(this, false, true)) {
                obs.error(SANITIZED_FAILURE);
            }
        }

        @Override public void originLinks(List<CacheSpanLink> links) {
            Objects.requireNonNull(links, "links");
            if (links.size() > CacheTraceparent.MAX_LINKS) throw new IllegalArgumentException("At most 32 origin links");
            var bounded = new ArrayList<CacheSpanLink>(Math.min(links.size(), CacheTraceparent.MAX_LINKS));
            for (CacheSpanLink link : links) {
                if (bounded.size() == CacheTraceparent.MAX_LINKS) throw new IllegalArgumentException("At most 32 origin links");
                bounded.add(Objects.requireNonNull(link, "link"));
            }
            if (state != STATE_NEW) throw new IllegalStateException("Set origins before binding the operation");
            if (context.operation() != CacheOperation.FLUSH_BATCH && !links.isEmpty())
                throw new IllegalArgumentException("Origin links belong to a flush-batch observation");
            context.originLinks(bounded);
            if (state != STATE_NEW) throw new IllegalStateException("Set origins before binding the operation");
        }

        private void flushInitialTags() {
            context.addLowCardinalityKeyValue(dbSystemTag);
            context.addLowCardinalityKeyValue(entityTag);
            context.addLowCardinalityKeyValue(OPERATION_TAGS[context.operation().ordinal()]);
            KeyValue route = routeTag;
            if (route != null) context.addLowCardinalityKeyValue(route);
            Tier tier = deepestTier;
            if (tier != null) context.addLowCardinalityKeyValue(TIER_TAGS[tier.ordinal()]);
            Outcome out = outcome;
            if (out != null) context.addLowCardinalityKeyValue(OUTCOME_TAGS[out.ordinal()]);
        }

        private boolean ensureStarted() {
            while (true) {
                int s = state;
                if (s == STATE_STARTED) return true;
                if (s >= STATE_CLOSING) return false;
                if (s == STATE_STARTING) {
                    Thread.onSpinWait();
                    continue;
                }
                if (STATE_VH.compareAndSet(this, STATE_NEW, STATE_STARTING)) {
                    flushInitialTags();
                    Observation created = Observation.createNotStarted("cachedb.operation", () -> context, registry);
                    if (context.operation() == CacheOperation.FLUSH_BATCH) created.parentObservation(null);
                    this.observation = created;
                    try {
                        created.start();
                        if (context.getError() != null || outcome == Outcome.ERROR) {
                            reportErrorOnce(created);
                        }
                    } catch (RuntimeException failure) {
                        state = STATE_CLOSED;
                        try { created.stop(); } catch (RuntimeException ignored) { instrumentationFailures.increment(); }
                        throw failure;
                    }
                    state = STATE_STARTED;
                    // Re-sync any tags updated concurrently while in STATE_STARTING.
                    context.addLowCardinalityKeyValue(dbSystemTag);
                    Tier t = deepestTier;
                    if (t != null) context.addLowCardinalityKeyValue(TIER_TAGS[t.ordinal()]);
                    Outcome o = outcome;
                    if (o != null) {
                        context.addLowCardinalityKeyValue(OUTCOME_TAGS[o.ordinal()]);
                        if (o == Outcome.ERROR) reportErrorOnce(created);
                    }
                    return true;
                }
            }
        }

        @Override public Binding makeCurrent() {
            Observation.Scope previous = registry.getCurrentObservationScope();
            try {
                if (!ensureStarted()) return NoOpCacheObservationRecorder.BINDING;
                Observation obs = this.observation;
                if (obs == null || state >= STATE_CLOSING) return NoOpCacheObservationRecorder.BINDING;
                Observation.Scope nativeScope = obs.openScope();
                return new ScopeBinding(registry, instrumentationFailures, previous, nativeScope, Thread.currentThread());
            } catch (RuntimeException instrumentationFailure) {
                instrumentationFailures.increment();
                registry.setCurrentObservationScope(previous);
                Observation obs = this.observation;
                if (obs != null && STATE_VH.compareAndSet(this, STATE_STARTED, STATE_CLOSING)) {
                    try { obs.stop(); } catch (RuntimeException ignored) { instrumentationFailures.increment(); }
                    finally { state = STATE_CLOSED; }
                }
                return NoOpCacheObservationRecorder.BINDING;
            }
        }

        @Override public void close() {
            try {
                if (state >= STATE_CLOSING) return;
                OUTCOME_VH.compareAndSet(this, null, Outcome.HIT);
                if (!ensureStarted()) return;
                while (true) {
                    int s = state;
                    if (s >= STATE_CLOSING) return;
                    if (s == STATE_STARTING) {
                        Thread.onSpinWait();
                        continue;
                    }
                    if (STATE_VH.compareAndSet(this, STATE_STARTED, STATE_CLOSING)) {
                        try {
                            Observation obs = this.observation;
                            // Flush final tags before stopping so any late tier/outcome/dbSystem update is captured.
                            context.addLowCardinalityKeyValue(dbSystemTag);
                            Tier t = deepestTier;
                            if (t != null) context.addLowCardinalityKeyValue(TIER_TAGS[t.ordinal()]);
                            Outcome o = outcome;
                            if (o != null) {
                                context.addLowCardinalityKeyValue(OUTCOME_TAGS[o.ordinal()]);
                                if (o == Outcome.ERROR) reportErrorOnce(obs);
                            }
                            if (obs != null) obs.stop();
                        } finally {
                            state = STATE_CLOSED;
                        }
                        return;
                    }
                }
            } catch (RuntimeException instrumentationFailure) {
                instrumentationFailures.increment();
            }
        }
    }
}
