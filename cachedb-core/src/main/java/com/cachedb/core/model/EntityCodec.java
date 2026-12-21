package com.reactor.cachedb.core.model;

import java.nio.charset.StandardCharsets;
import java.util.Map;

public interface EntityCodec<T> {
    record EncodedWrite(byte[] wireBytes, String wireText, Map<String, Object> queuedColumns) {}

    String toRedisValue(T entity);
    T fromRedisValue(String encoded);
    Map<String, Object> toColumns(T entity);

    /** True when this codec supports clean-break BINARY_V2 schema-ordinal wire encoding. */
    default boolean binaryWireCodec() {
        return false;
    }

    /** UTF-8-clean schema-ordinal BINARY_V2 string representation ("~B2:...") for Redis String channels. */
    default String toBinaryRedisValue(T entity) {
        return toRedisValue(entity);
    }

    /** Deserializes a UTF-8-clean schema-ordinal BINARY_V2 string ("~B2:..."). */
    default T fromBinaryRedisValue(String encoded) {
        return fromRedisValue(encoded);
    }

    /** Direct binary wire serialization without ASCII column-name repetition or UTF-16 String copies. */
    default byte[] toWireBytes(T entity) {
        String text = toRedisValue(entity);
        return text == null ? null : text.getBytes(StandardCharsets.UTF_8);
    }

    /** Direct binary wire deserialization. */
    default T fromWireBytes(byte[] wire) {
        return fromRedisValue(wire == null ? null : new String(wire, StandardCharsets.UTF_8));
    }

    /** Direct binary wire deserialization from a slice without intermediate byte[] copy. */
    default T fromWireBytes(byte[] wire, int offset, int length) {
        if (wire == null) return fromWireBytes(null);
        if (offset == 0 && length == wire.length) return fromWireBytes(wire);
        return fromWireBytes(java.util.Arrays.copyOfRange(wire, offset, offset + length));
    }

    /**
     * Combined Redis wire + write-behind queue encoding so encrypted entities perform AES-GCM
     * encryption once per write instead of encrypting separately for Redis and the queue.
     */
    default EncodedWrite encodeWrite(T entity) {
        Map<String, Object> queued = toQueuedColumns(entity);
        String text = binaryWireCodec() ? toBinaryRedisValue(entity) : toRedisValue(entity);
        return new EncodedWrite(text == null ? null : text.getBytes(StandardCharsets.UTF_8), text, queued);
    }

    /** Return a new per-runtime codec for encrypted bindings. Legacy codecs remain unchanged. */
    default EntityCodec<T> bindEncryption(com.reactor.cachedb.core.crypto.CacheKeyProvider provider) {
        return this;
    }

    /** Protected metadata requires true before acceptance; legacy/custom defaults cannot claim binding. */
    default boolean encryptionBound() { return false; }

    /** True for encrypted mappings even when their generated static codec is not bound yet. */
    default boolean encryptedMapping() { return encryptionBound(); }

    /** Index-only representation; SQL columns must not be reused for protected index metadata. */
    default Map<String, Object> toIndexColumns(T entity) { return toColumns(entity); }

    /** Transform one typed EQ literal, exactly once. Other operators need metadata validation. */
    default Object indexQueryValue(String column, Object value) { return value; }

    /** Canonical selected logical values, authenticated with a key separate from AES. No ciphertext inputs. */
    default String encryptionIntentToken(T entity, java.util.Set<String> columns) {
        throw new com.reactor.cachedb.core.crypto.CacheEncryptionException(
                com.reactor.cachedb.core.crypto.CacheEncryptionException.Code.INTENT_KEY_UNAVAILABLE);
    }

    /** Domain-separated keyed fingerprint for one complete ordered atomic business intent. */
    default String encryptionIntentFingerprint(java.util.List<String> parts) {
        throw new com.reactor.cachedb.core.crypto.CacheEncryptionException(
                com.reactor.cachedb.core.crypto.CacheEncryptionException.Code.INTENT_KEY_UNAVAILABLE);
    }

    /** SQL persistence values, distinct from logical/business toColumns. */
    default Map<String, Object> toSourceColumns(T entity) { return toColumns(entity); }

    /** Hydrate logical patch/policy values, never a source-storage fallback. */
    default T fromLogicalColumns(Map<String, Object> columns) { return fromColumns(columns); }

    /** Redis-persisted write-behind values, before stream/compaction/DLQ serialization. */
    default Map<String, Object> toQueuedColumns(T entity) { return toColumns(entity); }

    /** Resolved partial assignments against the complete accepted entity state. */
    default Map<String, Object> toQueuedColumns(T entity, Map<String, Object> assignments) {
        return new java.util.LinkedHashMap<>(assignments);
    }

    /** Assignment-only Redis command. Caller supplies canonical ID and an already verified tenant, not an entity. */
    default Map<String, Object> toQueuedPatchColumns(String id, String verifiedTenant, Map<String, Object> assignments) {
        if (encryptedMapping()) throw com.reactor.cachedb.core.crypto.EncryptedCodecSupport.unbound();
        return new java.util.LinkedHashMap<>(assignments);
    }

    /** Transport NULL/PATCH framing must already be decoded. Call before JDBC fence/DML. */
    default Map<String, String> sourceColumnsFromQueued(String id, Map<String, String> queued) {
        return new java.util.LinkedHashMap<>(queued);
    }

    default boolean directColumnAccess() {
        return false;
    }

    default Map<String, Object> normalizePatchColumns(Map<String, Object> updates) {
        return new java.util.LinkedHashMap<>(updates);
    }

    /**
     * Applies already-normalized logical patch column updates onto {@code current} and returns
     * the updated entity instance. Generated codecs override this directly without materializing
     * a full-entity column Map.
     */
    default T applyPatch(T current, Map<String, Object> normalizedDelta) {
        var full = new java.util.LinkedHashMap<String, Object>(toColumns(current));
        full.putAll(normalizedDelta);
        return fromLogicalColumns(full);
    }

    /** Generated codecs override this without materializing an entity-wide map. */
    default Object entityColumnValue(T entity, String columnName) {
        return columnValue(toColumns(entity), columnName);
    }

    /** True when {@link #entityColumnValueAt(Object, int)} provides O(1) ordinal column access. */
    default boolean ordinalColumnAccess() {
        return false;
    }

    /** O(1) ordinal column lookup matching {@code EntityMetadata.columns()} order. */
    default Object entityColumnValueAt(T entity, int columnIndex) {
        throw new UnsupportedOperationException(
                getClass().getName() + " does not support ordinal column access.");
    }

    default boolean directResultSetAccess() {
        return false;
    }

    /** Resolves 1-based JDBC column ordinals once per ResultSet; missing columns map to -1. */
    default int[] resolveResultSetOrdinals(String[] columnLabels) {
        return null;
    }

    /** Direct typed JDBC ResultSet hydration avoiding per-row Map allocation and boxing. */
    default T fromResultSet(java.sql.ResultSet resultSet, int[] ordinals) throws java.sql.SQLException {
        throw new UnsupportedOperationException(
                getClass().getName() + " does not support direct ResultSet hydration.");
    }

    default T fromColumns(Map<String, Object> columns) {
        throw new UnsupportedOperationException(
                getClass().getName() + " does not support JDBC row hydration. "
                        + "Use a generated CacheBinding codec or implement EntityCodec.fromColumns(Map<String, Object>)."
        );
    }

    default Object columnValue(Map<String, Object> columns, String columnName) {
        if (columns == null || columnName == null) {
            return null;
        }
        Object direct = columns.get(columnName);
        if (direct != null || columns.containsKey(columnName)) {
            return direct;
        }
        for (Map.Entry<String, Object> entry : columns.entrySet()) {
            String key = entry.getKey();
            if (key != null && key.equalsIgnoreCase(columnName)) {
                return entry.getValue();
            }
        }
        return null;
    }
}
