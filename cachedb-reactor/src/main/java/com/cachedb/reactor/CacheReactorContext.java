package com.reactor.cachedb.reactor;

import com.reactor.cachedb.core.causal.CacheCausalContext;
import com.reactor.cachedb.core.tenant.CacheTenantContext;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import reactor.util.context.ContextView;

/** Keys are subscriber data, not authorization. Never derive administrative authority from them. */
public final class CacheReactorContext {
    public static final String TENANT = "cachedb.tenant";
    public static final String CAUSAL_TOKEN = "cachedb.causal-token";
    private CacheReactorContext() {}

    static <V> CompletableFuture<V> call(ContextView context, Supplier<CompletableFuture<V>> operation) {
        String tenant = string(context, TENANT);
        String token = string(context, CAUSAL_TOKEN);
        boolean ambientTenantActive = CacheTenantContext.currentTenant().isPresent() || CacheTenantContext.isAdministrative();
        boolean ambientCausalActive = CacheCausalContext.hasRequirements();
        if (tenant == null && token == null && !ambientTenantActive && !ambientCausalActive) {
            return Objects.requireNonNull(operation.get(), "async repository returned null future");
        }
        // withTenant already replaces ambient tenant and clears administrative authority.
        try (var tenantScope = tenant != null ? CacheTenantContext.withTenant(tenant)
                : (ambientTenantActive ? CacheTenantContext.empty() : null);
                var emptyCausal = ambientCausalActive ? CacheCausalContext.empty() : null;
                var appliedCausal = token == null ? null : CacheCausalContext.withToken(token)) {
            return Objects.requireNonNull(operation.get(), "async repository returned null future");
        }
    }

    private static String string(ContextView context, String key) {
        if (!context.hasKey(key)) return null;
        Object value = context.get(key);
        if (!(value instanceof String string)) throw new IllegalArgumentException("Expected String Reactor context: " + key);
        return string;
    }
}
