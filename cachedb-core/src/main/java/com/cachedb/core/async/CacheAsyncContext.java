package com.reactor.cachedb.core.async;

import com.reactor.cachedb.core.causal.CacheCausalContext;
import com.reactor.cachedb.core.route.RouteCacheContext;
import com.reactor.cachedb.core.tenant.CacheTenantContext;
import com.reactor.cachedb.core.trace.TraceContextPropagator;
import com.reactor.cachedb.core.trace.TraceContexts;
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
                && com.reactor.cachedb.core.observe.CacheObservationContext.isEmpty();
    }

    public static Runnable wrap(TraceContextPropagator propagator, Runnable task) {
        Objects.requireNonNull(propagator, "propagator");
        Objects.requireNonNull(task, "task");
        boolean defaultTrace = propagator == TraceContexts.threadLocal();
        var metadata = defaultTrace && TraceContexts.isEmpty()
                ? java.util.Map.<String, String>of()
                : TraceContexts.boundedCopy(propagator.capture());
        var route = RouteCacheContext.currentContract();
        boolean emptyObs = com.reactor.cachedb.core.observe.CacheObservationContext.isEmpty();
        var observation = com.reactor.cachedb.core.observe.CacheObservationContext.capture();
        Runnable body = () -> {
            try (var traceScope = (defaultTrace && metadata.isEmpty() && TraceContexts.isEmpty())
                            ? null
                            : propagator.restore(metadata);
                    var obsScope = (emptyObs
                            && com.reactor.cachedb.core.observe.CacheObservationContext.isEmpty())
                            ? null
                            : observation.restore()) {
                if (route == null && RouteCacheContext.currentContract() == null) {
                    task.run();
                } else {
                    RouteCacheContext.runWithContract(route, task);
                }
            }
        };
        return CacheTenantContext.wrap(CacheCausalContext.wrap(body));
    }
}
