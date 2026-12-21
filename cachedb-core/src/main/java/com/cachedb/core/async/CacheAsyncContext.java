package com.reactor.cachedb.core.async;

import com.reactor.cachedb.core.causal.CacheCausalContext;
import com.reactor.cachedb.core.observe.CacheObservationContext;
import com.reactor.cachedb.core.route.RouteCacheContext;
import com.reactor.cachedb.core.route.RouteCacheContract;
import com.reactor.cachedb.core.tenant.CacheTenantContext;
import com.reactor.cachedb.core.trace.TraceContextPropagator;
import com.reactor.cachedb.core.trace.TraceContexts;
import java.util.Map;
import java.util.Objects;

/** Capture at registration, invoke at completion; empty captures mask pooled-worker state. */
public final class CacheAsyncContext {
    private CacheAsyncContext() {}

    /**
     * Returns true when all 5 contextual channels are empty and the propagator is the built-in
     * thread-local propagator, so a fresh unpooled Virtual Thread (with inheritInheritableThreadLocals=false)
     * needs zero context wrapping or ThreadLocalMap allocations.
     */
    public static boolean isAllEmpty(TraceContextPropagator propagator) {
        return propagator == TraceContexts.threadLocal()
                && TraceContexts.isEmpty()
                && CacheTenantContext.isEmpty()
                && !CacheCausalContext.hasRequirements()
                && RouteCacheContext.currentContract() == null
                && CacheObservationContext.isEmpty();
    }

    /**
     * Flat 5-channel captured context replacing nested {@code CacheTenantContext.wrap(CacheCausalContext.wrap(body))}
     * lambdas with a single reusable object (and zero allocation when {@link CapturedContext#EMPTY}).
     */
    public static final class CapturedContext {
        public static final CapturedContext EMPTY = new CapturedContext(
                TraceContexts.threadLocal(),
                true,
                Map.of(),
                null,
                false,
                CacheCausalContext.Snapshot.EMPTY,
                null,
                true,
                CacheObservationContext.capture());

        private final TraceContextPropagator propagator;
        private final boolean defaultTrace;
        private final Map<String, String> traceMetadata;
        private final String tenant;
        private final boolean administrative;
        private final CacheCausalContext.Snapshot causal;
        private final RouteCacheContract route;
        private final boolean emptyObs;
        private final CacheObservationContext.Snapshot observation;

        private CapturedContext(
                TraceContextPropagator propagator,
                boolean defaultTrace,
                Map<String, String> traceMetadata,
                String tenant,
                boolean administrative,
                CacheCausalContext.Snapshot causal,
                RouteCacheContract route,
                boolean emptyObs,
                CacheObservationContext.Snapshot observation) {
            this.propagator = propagator;
            this.defaultTrace = defaultTrace;
            this.traceMetadata = traceMetadata;
            this.tenant = tenant;
            this.administrative = administrative;
            this.causal = causal;
            this.route = route;
            this.emptyObs = emptyObs;
            this.observation = observation;
        }

        public boolean isEmpty() {
            return this == EMPTY;
        }

        public static CapturedContext capture(TraceContextPropagator propagator) {
            Objects.requireNonNull(propagator, "propagator");
            if (isAllEmpty(propagator)) {
                return EMPTY;
            }
            boolean defaultTrace = propagator == TraceContexts.threadLocal();
            Map<String, String> metadata = defaultTrace && TraceContexts.isEmpty()
                    ? Map.of()
                    : TraceContexts.boundedCopy(propagator.capture());
            String tenant = CacheTenantContext.currentTenantOrNull();
            boolean administrative = tenant == null && CacheTenantContext.isAdministrative();
            CacheCausalContext.Snapshot causal = CacheCausalContext.captureSnapshot();
            RouteCacheContract route = RouteCacheContext.currentContract();
            boolean emptyObs = CacheObservationContext.isEmpty();
            CacheObservationContext.Snapshot observation = CacheObservationContext.capture();
            return new CapturedContext(
                    propagator, defaultTrace, metadata, tenant, administrative, causal, route, emptyObs, observation);
        }

        public void run(Runnable task) {
            Objects.requireNonNull(task, "task");
            if (this == EMPTY
                    && TraceContexts.isEmpty()
                    && CacheTenantContext.isEmpty()
                    && !CacheCausalContext.hasRequirements()
                    && RouteCacheContext.currentContract() == null
                    && CacheObservationContext.isEmpty()) {
                try {
                    task.run();
                } finally {
                    if (!CacheTenantContext.isEmpty()) CacheTenantContext.restoreForce(null);
                    if (CacheCausalContext.hasRequirements()) CacheCausalContext.restoreForce(null);
                }
                return;
            }
            CacheTenantContext.Scope tenantScope = restoreTenant(tenant, administrative);
            CacheCausalContext.Scope causalScope = null;
            try {
                causalScope = CacheCausalContext.restoreSnapshot(causal);
                try (var traceScope = (defaultTrace && traceMetadata.isEmpty() && TraceContexts.isEmpty())
                                ? null
                                : propagator.restore(traceMetadata);
                        var obsScope = (emptyObs && CacheObservationContext.isEmpty())
                                ? null
                                : observation.restore()) {
                    if (route == null && RouteCacheContext.currentContract() == null) {
                        task.run();
                    } else {
                        RouteCacheContext.runWithContract(route, task);
                    }
                }
            } finally {
                CacheCausalContext.restoreForce(causalScope);
                CacheTenantContext.restoreForce(tenantScope);
            }
        }

        private static CacheTenantContext.Scope restoreTenant(String tenant, boolean administrative) {
            if (tenant != null) {
                return CacheTenantContext.withTenant(tenant);
            }
            if (administrative) {
                return CacheTenantContext.administrative();
            }
            return CacheTenantContext.isEmpty() ? null : CacheTenantContext.empty();
        }
    }

    public static Runnable wrap(TraceContextPropagator propagator, Runnable task) {
        Objects.requireNonNull(propagator, "propagator");
        Objects.requireNonNull(task, "task");
        CapturedContext captured = CapturedContext.capture(propagator);
        return () -> captured.run(task);
    }
}
