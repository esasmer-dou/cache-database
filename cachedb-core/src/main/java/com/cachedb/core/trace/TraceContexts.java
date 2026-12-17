package com.reactor.cachedb.core.trace;

import java.util.LinkedHashMap;
import java.util.Map;

public final class TraceContexts {
    private static final ThreadLocal<Map<String, String>> CURRENT = new ThreadLocal<>();
    private static final TraceContextPropagator.Scope NO_OP_SCOPE = () -> {};
    private static final TraceContextPropagator LOCAL = new TraceContextPropagator() {
        public Map<String, String> capture() { return current(); }
        public Scope restore(Map<String, String> metadata) { return withMetadata(metadata); }
    };

    /** Marker immutable map indicating entries already passed {@link #boundedCopy(Map)} validation. */
    private static final class ValidatedTraceMap extends java.util.AbstractMap<String, String> {
        private final Map<String, String> delegate;

        ValidatedTraceMap(Map<String, String> delegate) {
            this.delegate = delegate;
        }

        @Override public int size() { return delegate.size(); }
        @Override public boolean isEmpty() { return delegate.isEmpty(); }
        @Override public boolean containsKey(Object key) { return delegate.containsKey(key); }
        @Override public boolean containsValue(Object value) { return delegate.containsValue(value); }
        @Override public String get(Object key) { return delegate.get(key); }
        @Override public java.util.Set<Entry<String, String>> entrySet() { return delegate.entrySet(); }
        @Override public java.util.Set<String> keySet() { return delegate.keySet(); }
        @Override public java.util.Collection<String> values() { return delegate.values(); }
        @Override public void forEach(java.util.function.BiConsumer<? super String, ? super String> action) {
            delegate.forEach(action);
        }
    }

    private TraceContexts() {}
    public static TraceContextPropagator threadLocal() { return LOCAL; }
    public static Map<String, String> current() {
        Map<String, String> value = CURRENT.get();
        return value == null ? Map.of() : value;
    }

    public static boolean isEmpty() {
        Map<String, String> value = CURRENT.get();
        return value == null || value.isEmpty();
    }

    public static Map<String, String> boundedCopy(Map<String, String> metadata) {
        if (metadata == null || metadata.isEmpty()) return Map.of();
        if (metadata instanceof ValidatedTraceMap validated) return validated;
        if (metadata.size() > 8) throw new IllegalArgumentException("Trace context supports at most eight entries");
        var result = LinkedHashMap.<String, String>newLinkedHashMap(metadata.size());
        metadata.forEach((key, value) -> {
            if (key == null || key.isBlank() || key.length() > 512 || value == null || value.length() > 512)
                throw new IllegalArgumentException("Invalid trace context entry");
            for (int i = 0; i < key.length(); i++) if (Character.isISOControl(key.charAt(i)))
                throw new IllegalArgumentException("Control characters in trace key");
            for (int i = 0; i < value.length(); i++) if (Character.isISOControl(value.charAt(i)))
                throw new IllegalArgumentException("Control characters in trace value");
            result.put(key, value);
        });
        return new ValidatedTraceMap(Map.copyOf(result));
    }

    public static TraceContextPropagator.Scope withMetadata(Map<String, String> metadata) {
        Map<String, String> next = boundedCopy(metadata);
        Map<String, String> previous = CURRENT.get();
        if (next.isEmpty()) {
            if (previous == null) return NO_OP_SCOPE;
            CURRENT.remove();
        } else {
            CURRENT.set(next);
        }
        return () -> { if (previous == null) CURRENT.remove(); else CURRENT.set(previous); };
    }
}
