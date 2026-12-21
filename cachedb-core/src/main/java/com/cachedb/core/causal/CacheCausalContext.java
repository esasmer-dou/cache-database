package com.reactor.cachedb.core.causal;

import com.reactor.cachedb.core.model.WriteReceipt;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** Explicit bounded minimum-version requirements, not authentication or a distributed transaction. */
public final class CacheCausalContext {
    private static final int MAX_ENTRIES = 128, MAX_TOKEN = 4096;
    private static final Map<Key, Long> EMPTY_VALUES = Map.of();
    private static final ThreadLocal<Scope> CURRENT = new ThreadLocal<>();
    private record Key(String namespace, String id) {}
    private CacheCausalContext() {}

    private static Key key(String namespace, Object id) {
        String value = Objects.requireNonNull(id, "id").toString();
        if (namespace == null || namespace.isBlank() || namespace.length() > MAX_TOKEN || value.length() > MAX_TOKEN)
            throw new IllegalArgumentException("Invalid causal identity");
        checkUnicode(namespace); checkUnicode(value);
        return new Key(namespace, value);
    }

    public static Scope withMinVersion(String namespace, Object id, long version) {
        if (version <= 0) throw new IllegalArgumentException("Causal version must be positive");
        var values = currentValues();
        values.merge(key(namespace, id), version, Math::max);
        return bindValidated(values, true);
    }

    public static Scope withReceipt(String namespace, WriteReceipt<?, ?> receipt) {
        Objects.requireNonNull(receipt, "receipt");
        if (!receipt.redisNamespace().equals(namespace)) throw new IllegalArgumentException("Receipt namespace mismatch");
        return withMinVersion(namespace, receipt.id(), receipt.version());
    }

    public static long requiredVersion(String namespace, Object id) {
        Scope scope = CURRENT.get();
        if (scope == null || scope.values.isEmpty()) return 0;
        return scope.values.getOrDefault(key(namespace, id), 0L);
    }

    /** Isolates subscriber requirements instead of merging a pooled worker's ambient token. */
    public static Scope empty() { return bindEmpty(); }

    public static Scope withToken(String token) {
        if (token == null || token.length() > MAX_TOKEN) throw new IllegalArgumentException("Invalid causal token size");
        Scope existing = CURRENT.get();
        if (token.isEmpty() && (existing == null || existing.values.isEmpty())) {
            return bindEmpty();
        }
        var values = currentValues();
        if (!token.isEmpty()) {
            int count = 0;
            int start = 0;
            while (start <= token.length()) {
                int semi = token.indexOf(';', start);
                int end = semi < 0 ? token.length() : semi;
                if (++count > MAX_ENTRIES) throw new IllegalArgumentException("Too many causal entries");
                int p1 = token.indexOf('|', start);
                int p2 = p1 < 0 || p1 >= end ? -1 : token.indexOf('|', p1 + 1);
                if (p1 < 0 || p2 < 0 || p2 >= end || token.indexOf('|', p2 + 1) >= 0 && token.indexOf('|', p2 + 1) < end)
                    throw new IllegalArgumentException("Malformed causal token");
                long version;
                try { version = Long.parseLong(token, p2 + 1, end, 10); }
                catch (NumberFormatException invalid) { throw new IllegalArgumentException("Invalid causal version", invalid); }
                if (version <= 0) throw new IllegalArgumentException("Causal version must be positive");
                values.merge(key(decodeSlice(token, start, p1), decodeSlice(token, p1 + 1, p2)), version, Math::max);
                if (semi < 0) break;
                start = semi + 1;
            }
        }
        return bindValidated(values, true);
    }

    public static boolean hasRequirements() {
        Scope scope = CURRENT.get();
        return scope != null && !scope.values.isEmpty();
    }

    /** Checks only the bounded current scope; does not encode or copy its requirements. */
    public static boolean hasRequirements(String namespace) {
        Objects.requireNonNull(namespace, "namespace");
        Scope scope = CURRENT.get();
        if (scope == null || scope.values.isEmpty()) return false;
        for (Key identity : scope.values.keySet())
            if (identity.namespace.equals(namespace)) return true;
        return false;
    }

    public static String encodeToken() {
        Scope scope = CURRENT.get();
        if (scope == null || scope.values.isEmpty()) return "";
        String cached = scope.encodedToken;
        if (cached != null) return cached;
        String encoded = encode(scope.values);
        scope.encodedToken = encoded;
        return encoded;
    }

    private static LinkedHashMap<Key, Long> currentValues() {
        Scope scope = CURRENT.get();
        return scope == null || scope.values.isEmpty() ? new LinkedHashMap<>() : new LinkedHashMap<>(scope.values);
    }

    private static Scope bindEmpty() {
        Scope previous = CURRENT.get();
        if (previous != null && previous.depth >= 64) throw new IllegalStateException("Causal scope nesting exceeds 64");
        Scope scope = new Scope(EMPTY_VALUES, previous, "");
        CURRENT.set(scope);
        return scope;
    }

    private static Scope bindValidated(LinkedHashMap<Key, Long> ownedValues, boolean validateTokenLength) {
        if (ownedValues.isEmpty()) return bindEmpty();
        if (ownedValues.size() > MAX_ENTRIES) throw new IllegalArgumentException("Too many causal entries");
        String encoded = validateTokenLength ? encode(ownedValues) : null;
        Scope previous = CURRENT.get();
        if (previous != null && previous.depth >= 64) throw new IllegalStateException("Causal scope nesting exceeds 64");
        Scope scope = new Scope(Collections.unmodifiableMap(ownedValues), previous, encoded);
        CURRENT.set(scope);
        return scope;
    }

    /** Immutable snapshot of the current causal requirements for flat async context capture. */
    public static final class Snapshot {
        public static final Snapshot EMPTY = new Snapshot(EMPTY_VALUES, "");
        private final Map<Key, Long> values;
        private final String encodedToken;

        private Snapshot(Map<Key, Long> values, String encodedToken) {
            this.values = values;
            this.encodedToken = encodedToken;
        }

        public boolean isEmpty() {
            return values.isEmpty();
        }
    }

    public static Snapshot captureSnapshot() {
        Scope scope = CURRENT.get();
        if (scope == null || scope.values.isEmpty()) return Snapshot.EMPTY;
        return new Snapshot(scope.values, scope.encodedToken);
    }

    /** Restores a captured snapshot, returning {@code null} when both captured and ambient scopes are empty. */
    public static Scope restoreSnapshot(Snapshot snapshot) {
        if (snapshot == null || snapshot.values.isEmpty()) {
            return CURRENT.get() == null ? null : bindEmpty();
        }
        Scope previous = CURRENT.get();
        if (previous != null && previous.depth >= 64) throw new IllegalStateException("Causal scope nesting exceeds 64");
        Scope scope = new Scope(snapshot.values, previous, snapshot.encodedToken);
        CURRENT.set(scope);
        return scope;
    }

    private static Map<Key, Long> captureValues() {
        Scope scope = CURRENT.get();
        if (scope == null || scope.values.isEmpty()) return EMPTY_VALUES;
        return scope.values;
    }

    /** Captures bounded immutable requirements; an empty capture masks the worker's scope too. */
    public static Runnable wrap(Runnable task) {
        Objects.requireNonNull(task, "task");
        Map<Key, Long> captured = captureValues();
        if (captured.isEmpty()) {
            return () -> {
                if (CURRENT.get() == null) {
                    try { task.run(); }
                    finally { if (CURRENT.get() != null) CURRENT.remove(); }
                    return;
                }
                Scope scope = bindEmpty();
                try { task.run(); } finally { restore(scope); }
            };
        }
        return () -> {
            Scope previous = CURRENT.get();
            if (previous != null && previous.depth >= 64) throw new IllegalStateException("Causal scope nesting exceeds 64");
            Scope scope = new Scope(captured, previous, null);
            CURRENT.set(scope);
            try { task.run(); } finally { restore(scope); }
        };
    }

    public static <V> java.util.concurrent.Callable<V> wrap(java.util.concurrent.Callable<V> task) {
        Objects.requireNonNull(task, "task");
        Map<Key, Long> captured = captureValues();
        if (captured.isEmpty()) {
            return () -> {
                if (CURRENT.get() == null) {
                    return task.call();
                }
                Scope scope = bindEmpty();
                try { return task.call(); } finally { restore(scope); }
            };
        }
        return () -> {
            Scope previous = CURRENT.get();
            if (previous != null && previous.depth >= 64) throw new IllegalStateException("Causal scope nesting exceeds 64");
            Scope scope = new Scope(captured, previous, null);
            CURRENT.set(scope);
            try { return task.call(); } finally { restore(scope); }
        };
    }

    public static <V> java.util.function.Supplier<V> wrap(java.util.function.Supplier<V> task) {
        Objects.requireNonNull(task, "task");
        Map<Key, Long> captured = captureValues();
        if (captured.isEmpty()) {
            return () -> {
                if (CURRENT.get() == null) {
                    return task.get();
                }
                Scope scope = bindEmpty();
                try { return task.get(); } finally { restore(scope); }
            };
        }
        return () -> {
            Scope previous = CURRENT.get();
            if (previous != null && previous.depth >= 64) throw new IllegalStateException("Causal scope nesting exceeds 64");
            Scope scope = new Scope(captured, previous, null);
            CURRENT.set(scope);
            try { return task.get(); } finally { restore(scope); }
        };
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

    private static String encode(Map<Key, Long> values) {
        if (values.isEmpty()) return "";
        StringBuilder token = new StringBuilder(values.size() * 32);
        values.entrySet().stream().sorted(Map.Entry.comparingByKey(
                java.util.Comparator.comparing(Key::namespace).thenComparing(Key::id))).forEach(entry -> {
            if (!token.isEmpty()) token.append(';');
            token.append(encode(entry.getKey().namespace)).append('|').append(encode(entry.getKey().id))
                    .append('|').append(entry.getValue());
            if (token.length() > MAX_TOKEN) throw new IllegalArgumentException("Causal token exceeds 4096 characters");
        });
        return token.toString();
    }

    private static String encode(String value) { return URLEncoder.encode(value, StandardCharsets.UTF_8); }

    private static void checkUnicode(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (++i == value.length() || !Character.isLowSurrogate(value.charAt(i))) throw new IllegalArgumentException("Invalid causal Unicode");
            } else if (Character.isLowSurrogate(c)) throw new IllegalArgumentException("Invalid causal Unicode");
        }
    }

    private static String decodeSlice(String value, int start, int end) {
        int len = end - start;
        boolean special = false;
        for (int i = start; i < end; i++) {
            char c = value.charAt(i);
            if (c > 127) throw new IllegalArgumentException("Causal identities must be URL encoded");
            if (c == '%' || c == '+') {
                special = true;
            }
        }
        if (!special) {
            return value.substring(start, end);
        }
        byte[] buf = new byte[len];
        int pos = 0;
        boolean nonAscii = false;
        for (int i = start; i < end; i++) {
            char c = value.charAt(i);
            if (c == '%') {
                if (i + 2 >= end) throw new IllegalArgumentException("Malformed causal encoding");
                int high = Character.digit(value.charAt(++i), 16), low = Character.digit(value.charAt(++i), 16);
                if (high < 0 || low < 0) throw new IllegalArgumentException("Malformed causal encoding");
                int b = (high << 4) | low;
                if (b >= 0x80) nonAscii = true;
                buf[pos++] = (byte) b;
            } else {
                buf[pos++] = (byte) (c == '+' ? ' ' : c);
            }
        }
        if (!nonAscii) {
            return new String(buf, 0, pos, StandardCharsets.US_ASCII);
        }
        try { return StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(buf, 0, pos)).toString(); }
        catch (java.nio.charset.CharacterCodingException invalid) { throw new IllegalArgumentException("Invalid causal UTF-8", invalid); }
    }

    public static final class Scope implements AutoCloseable {
        private final Map<Key, Long> values;
        private final Scope previous;
        private final Thread owner = Thread.currentThread();
        private final int depth;
        private volatile String encodedToken;
        private boolean closed;
        private Scope(Map<Key, Long> values, Scope previous, String encodedToken) {
            this.values = values; this.previous = previous; depth = previous == null ? 1 : previous.depth + 1;
            this.encodedToken = encodedToken;
        }
        @Override public void close() {
            if (Thread.currentThread() != owner) throw new IllegalStateException("Causal scope belongs to another thread");
            if (closed) return;
            if (CURRENT.get() != this) throw new IllegalStateException("Causal scopes must close in reverse order");
            closed = true;
            if (previous == null) CURRENT.remove(); else CURRENT.set(previous);
        }
    }
}
