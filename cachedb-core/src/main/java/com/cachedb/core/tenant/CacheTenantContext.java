package com.reactor.cachedb.core.tenant;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.function.Supplier;

/** Explicit lexical ownership; never inheritable across executor threads. */
public final class CacheTenantContext {
    private static final ThreadLocal<Scope> CURRENT = new ThreadLocal<>();
    private static final Captured EMPTY = new Captured(null, false);
    private static final Captured ADMIN = new Captured(null, true);
    private CacheTenantContext() {}
    private record Captured(String tenant, boolean administrative) {}
    public static Optional<String> currentTenant() {
        Scope scope = CURRENT.get(); return scope == null ? Optional.empty() : Optional.ofNullable(scope.tenant);
    }
    public static String currentTenantOrNull() {
        Scope scope = CURRENT.get(); return scope == null ? null : scope.tenant;
    }
    public static boolean isEmpty() {
        Scope scope = CURRENT.get();
        return scope == null || (scope.tenant == null && !scope.administrative);
    }
    public static boolean isAdministrative() { Scope scope = CURRENT.get(); return scope != null && scope.administrative; }

    /** Single ThreadLocal read resolving the active tenant (or null when administrative), throwing if unauthorized. */
    static String resolveActiveTenantOrThrow(String entityName) {
        Scope scope = CURRENT.get();
        if (scope == null) {
            throw new com.reactor.cachedb.core.exception.CacheTenantAccessDeniedException(entityName);
        }
        if (scope.tenant != null) {
            return scope.tenant;
        }
        if (scope.administrative) {
            return null;
        }
        throw new com.reactor.cachedb.core.exception.CacheTenantAccessDeniedException(entityName);
    }
    private static String checked(String tenant) {
        if (tenant == null || tenant.isBlank() || tenant.length() > 256) throw new IllegalArgumentException("Invalid tenant identity");
        return tenant;
    }
    public static Scope withTenant(String tenant) { return bind(checked(tenant), false); }
    /** Masks ambient tenant AND administrative authority for a lexical bridge invocation. */
    public static Scope empty() { return bind(null, false); }
    /** Trusted maintenance entry point; never derive this permission from request data. */
    public static Scope administrative() { return bind(null, true); }
    private static Captured capture() {
        Scope scope = CURRENT.get();
        if (scope == null) return EMPTY;
        if (scope.tenant == null) return scope.administrative ? ADMIN : EMPTY;
        return new Captured(scope.tenant, scope.administrative);
    }
    private static Scope bind(Captured captured) {
        return bind(captured.tenant, captured.administrative);
    }
    private static Scope bind(String tenant, boolean administrative) {
        Scope previous = CURRENT.get();
        if (previous != null && previous.depth >= 64) throw new IllegalStateException("Tenant scope nesting exceeds 64");
        Scope scope = new Scope(tenant, administrative, previous); CURRENT.set(scope); return scope;
    }
    private static void restore(Scope scope) {
        scope.closed = true;
        if (scope.previous == null) CURRENT.remove(); else CURRENT.set(scope.previous);
    }

    /** Restores a captured async scope unconditionally, scrubbing any leaked inner scopes. */
    public static void restoreForce(Scope scope) {
        if (scope != null) {
            restore(scope);
        } else if (CURRENT.get() != null) {
            CURRENT.remove();
        }
    }
    public static void runWithTenant(String tenant, Runnable task) {
        Objects.requireNonNull(task);
        Scope scope = bind(checked(tenant), false);
        try { task.run(); }
        finally { restore(scope); }
    }
    public static <V> V callWithTenant(String tenant, Callable<V> task) throws Exception {
        Objects.requireNonNull(task);
        Scope scope = withTenant(tenant);
        try { return task.call(); }
        finally { restore(scope); }
    }
    public static Runnable wrap(Runnable task) {
        Captured captured = capture();
        Objects.requireNonNull(task);
        return () -> runCaptured(captured, task);
    }
    public static <V> Supplier<V> wrapSupplier(Supplier<V> task) {
        Captured captured = capture();
        Objects.requireNonNull(task);
        return () -> {
            if (captured == EMPTY && CURRENT.get() == null) {
                try { return task.get(); }
                finally { if (CURRENT.get() != null) CURRENT.remove(); }
            }
            Scope scope = bind(captured);
            try { return task.get(); }
            finally { restore(scope); }
        };
    }
    public static <V> Callable<V> wrapCallable(Callable<V> task) {
        Captured captured = capture();
        Objects.requireNonNull(task);
        return () -> {
            if (captured == EMPTY && CURRENT.get() == null) {
                try { return task.call(); }
                finally { if (CURRENT.get() != null) CURRENT.remove(); }
            }
            Scope scope = bind(captured);
            try { return task.call(); }
            finally { restore(scope); }
        };
    }
    private static void runCaptured(Captured captured, Runnable task) {
        if (captured == EMPTY && CURRENT.get() == null) {
            try { task.run(); }
            finally { if (CURRENT.get() != null) CURRENT.remove(); }
            return;
        }
        Scope scope = bind(captured);
        try { task.run(); }
        finally { restore(scope); }
    }
    public static final class Scope implements AutoCloseable {
        private final String tenant;
        private final boolean administrative;
        private final Scope previous;
        private final Thread owner = Thread.currentThread();
        private final int depth;
        private boolean closed;
        private Scope(String tenant, boolean administrative, Scope previous) {
            this.tenant = tenant; this.administrative = administrative; this.previous = previous;
            depth = previous == null ? 1 : previous.depth + 1;
        }
        public void close() {
            if (Thread.currentThread() != owner) throw new IllegalStateException("Tenant scope belongs to another thread");
            if (closed) return;
            if (CURRENT.get() != this) throw new IllegalStateException("Tenant scopes must close in reverse order");
            closed = true;
            if (previous == null) CURRENT.remove(); else CURRENT.set(previous);
        }
    }
}
