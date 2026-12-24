package com.reactor.cachedb.core.codec;

import com.reactor.cachedb.core.exception.CacheCodecException;
import com.reactor.cachedb.core.model.EntityCodec;
import com.reactor.cachedb.core.model.EntityMetadata;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;

/** Shared framing for repository, page, projection-source and write-envelope hydration. */
public final class PayloadEntityCodec<T> implements EntityCodec<T> {
    private final EntityCodec<T> delegate;
    private final EntityMetadata<T, ?> metadata;
    private final int version;
    private final int threshold;
    private final CachePayloadUpcaster upcaster;

    public PayloadEntityCodec(EntityCodec<T> delegate, EntityMetadata<T, ?> metadata, int threshold) {
        this.delegate = Objects.requireNonNull(delegate);
        this.metadata = Objects.requireNonNull(metadata);
        this.version = metadata.schemaVersion();
        this.upcaster = Objects.requireNonNull(metadata.payloadUpcaster());
        if (version < 1 || threshold < 0 || threshold > PayloadCompressionCodec.MAX_PAYLOAD_BYTES)
            throw new IllegalArgumentException("Invalid payload framing configuration");
        if (version > 1 && upcaster.targetVersion() != version)
            throw new IllegalArgumentException("Schema upcaster target must match entity schema version");
        this.threshold = threshold;
    }

    @SuppressWarnings("unchecked")
    public static <T> EntityCodec<T> wrap(EntityCodec<T> codec, EntityMetadata<T, ?> metadata, int threshold) {
        if (codec instanceof PayloadEntityCodec<?> framed) {
            if (framed.metadata == metadata && framed.threshold == threshold) return codec;
            codec = (EntityCodec<T>) framed.delegate;
        }
        return new PayloadEntityCodec<>(codec, metadata, threshold);
    }

    public static EntityCodec<?> unwrap(EntityCodec<?> codec) {
        while (codec instanceof PayloadEntityCodec<?> framed) {
            codec = framed.delegate;
        }
        return codec;
    }

    @Override
    public boolean binaryWireCodec() {
        return delegate.binaryWireCodec();
    }

    @Override
    public byte[] toWireBytes(T entity) {
        if (delegate.binaryWireCodec()) {
            byte[] raw = delegate.toWireBytes(entity);
            if (raw == null) return null;
            if (version > 1) {
                byte[] header = new byte[7];
                header[0] = BinaryPayloadCodec.MAGIC_0;
                header[1] = BinaryPayloadCodec.VERSION_3_ENVELOPE;
                int pos = 2;
                int v = version;
                while ((v & ~0x7F) != 0) {
                    header[pos++] = (byte) ((v & 0x7F) | 0x80);
                    v >>>= 7;
                }
                header[pos++] = (byte) v;
                return PayloadCompressionCodec.compressVersionedBytesIfBeneficial(header, pos, raw, threshold);
            }
            return PayloadCompressionCodec.compressBytesIfBeneficial(raw, threshold);
        }
        String text = toRedisValue(entity);
        return text == null ? null : text.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public T fromWireBytes(byte[] wire) {
        if (wire == null) throw new CacheCodecException("Null entity payload");
        return fromWireBytes(wire, 0, wire.length);
    }

    @Override
    public T fromWireBytes(byte[] wire, int offset, int length) {
        if (wire == null) throw new CacheCodecException("Null entity payload");
        if (offset < 0 || length < 0 || offset + length > wire.length) {
            throw new CacheCodecException("Invalid entity payload slice");
        }
        if (delegate.binaryWireCodec() && BinaryPayloadCodec.isBinaryFrame(wire, offset, length)) {
            byte[] raw;
            int rawOff;
            int rawLen;
            if (PayloadCompressionCodec.isBinaryCompressed(wire, offset, length)) {
                raw = PayloadCompressionCodec.decompressBytesIfNeeded(
                        wire, offset, length, PayloadCompressionCodec.MAX_PAYLOAD_BYTES);
                rawOff = 0;
                rawLen = raw.length;
            } else {
                if (length > PayloadCompressionCodec.MAX_PAYLOAD_BYTES) {
                    throw new CacheCodecException("Payload exceeds byte budget");
                }
                raw = wire;
                rawOff = offset;
                rawLen = length;
            }
            int rawEnd = rawOff + rawLen;
            if (rawLen >= 4 && raw[rawOff] == BinaryPayloadCodec.MAGIC_0
                    && raw[rawOff + 1] == BinaryPayloadCodec.VERSION_3_ENVELOPE) {
                int idx = rawOff + 2;
                int from = 0;
                int shift = 0;
                while (true) {
                    if (idx >= rawEnd || shift > 28) {
                        throw new CacheCodecException("Malformed binary schema version header");
                    }
                    int b = raw[idx++] & 0xFF;
                    from |= (b & 0x7F) << shift;
                    if ((b & 0x80) == 0) break;
                    shift += 7;
                }
                if (from < 1) throw new CacheCodecException("Invalid schema version");
                if (from > version) throw new CacheCodecException("Future payload schema is not supported by this reader");
                if (from == version) {
                    return delegate.fromWireBytes(raw, idx, rawEnd - idx);
                }
                return fromRedisValue("~v" + from + ':' + new String(raw, idx, rawEnd - idx, StandardCharsets.UTF_8));
            }
            if (version == 1) {
                return delegate.fromWireBytes(raw, rawOff, rawLen);
            }
            throw new CacheCodecException("Unversioned binary payload cannot bypass schema upcaster for v" + version);
        }
        return fromRedisValue(new String(wire, offset, length, StandardCharsets.UTF_8));
    }

    private static byte[] wrapBinaryVersionEnvelope(int schemaVersion, byte[] inner) {
        int v = schemaVersion;
        int varLen = 1;
        while ((v >>>= 7) != 0) varLen++;
        byte[] framed = new byte[2 + varLen + inner.length];
        framed[0] = BinaryPayloadCodec.MAGIC_0;
        framed[1] = BinaryPayloadCodec.VERSION_3_ENVELOPE;
        int pos = 2;
        v = schemaVersion;
        while ((v & ~0x7F) != 0) {
            framed[pos++] = (byte) ((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        framed[pos++] = (byte) v;
        System.arraycopy(inner, 0, framed, pos, inner.length);
        return framed;
    }

    @Override
    public String toBinaryRedisValue(T entity) {
        return delegate.toBinaryRedisValue(entity);
    }

    @Override
    public T fromBinaryRedisValue(String encoded) {
        return delegate.fromBinaryRedisValue(encoded);
    }

    @Override
    public EncodedWrite encodeWrite(T entity) {
        EncodedWrite inner = delegate.encodeWrite(entity);
        String body = inner.wireText() != null ? inner.wireText() : toRedisValue(entity);
        if (body != null) {
            if (version > 1 && !body.startsWith("~v") && !body.startsWith("~Z:")) {
                body = "~v" + version + ':' + body;
            }
            body = PayloadCompressionCodec.compressIfBeneficial(body, threshold);
        }
        return new EncodedWrite(inner.wireBytes(), body, inner.queuedColumns());
    }

    @Override
    public String toRedisValue(T entity) {
        String body = binaryWireCodec() ? delegate.toBinaryRedisValue(entity) : delegate.toRedisValue(entity);
        if (body == null) return null;
        if (version > 1) body = "~v" + version + ':' + body;
        return PayloadCompressionCodec.compressIfBeneficial(body, threshold);
    }

    @Override
    public T fromRedisValue(String payload) {
        String body = PayloadCompressionCodec.decompressIfNeeded(payload, PayloadCompressionCodec.MAX_PAYLOAD_BYTES);
        int from = 1;
        if (body.startsWith("~v")) {
            int end = body.indexOf(':', 2);
            if (end < 3 || end > 11) throw new CacheCodecException("Invalid schema header");
            try { from = Integer.parseInt(body, 2, end, 10); }
            catch (NumberFormatException malformed) { throw new CacheCodecException("Invalid schema version", malformed); }
            if (from < 1) throw new CacheCodecException("Invalid schema version");
            body = body.substring(end + 1);
        }
        if (from > version) throw new CacheCodecException("Future payload schema is not supported by this reader");
        if (from < version) body = Objects.requireNonNull(upcaster.upcast(body, from, version), "upcast payload");
        if (body.length() > PayloadCompressionCodec.MAX_PAYLOAD_BYTES / 3
                && Utf8Length.of(body) > PayloadCompressionCodec.MAX_PAYLOAD_BYTES)
            throw new CacheCodecException("Upcast payload exceeds budget");
        if (from == version && BinaryPayloadCodec.isBinaryString(body)) {
            return delegate.fromBinaryRedisValue(body);
        }
        return delegate.fromRedisValue(body);
    }

    public Map<String, Object> toColumns(T entity) { return delegate.toColumns(entity); }
    public EntityCodec<T> bindEncryption(com.reactor.cachedb.core.crypto.CacheKeyProvider provider) {
        return new PayloadEntityCodec<>(delegate.bindEncryption(provider), metadata, threshold);
    }
    public boolean encryptionBound() { return delegate.encryptionBound(); }
    public boolean encryptedMapping() { return delegate.encryptedMapping() || !metadata.encryptedColumns().isEmpty(); }
    public String encryptionIntentToken(T entity, java.util.Set<String> columns) { return delegate.encryptionIntentToken(entity, columns); }
    public String encryptionIntentFingerprint(java.util.List<String> parts) { return delegate.encryptionIntentFingerprint(parts); }
    public Map<String, Object> toIndexColumns(T entity) { return delegate.toIndexColumns(entity); }
    public Object indexQueryValue(String column, Object value) { return delegate.indexQueryValue(column, value); }
    public Map<String, Object> toSourceColumns(T entity) { return delegate.toSourceColumns(entity); }
    public T fromLogicalColumns(Map<String, Object> columns) { return delegate.fromLogicalColumns(columns); }
    public Map<String, Object> toQueuedColumns(T entity) { return delegate.toQueuedColumns(entity); }
    public Map<String, Object> toQueuedColumns(T entity, Map<String, Object> assignments) {
        return delegate.toQueuedColumns(entity, assignments);
    }
    public Map<String, Object> toQueuedPatchColumns(String id, String verifiedTenant, Map<String, Object> assignments) {
        return delegate.toQueuedPatchColumns(id, verifiedTenant, assignments);
    }
    public Map<String, String> sourceColumnsFromQueued(String id, Map<String, String> queued) {
        return delegate.sourceColumnsFromQueued(id, queued);
    }
    @Override public T applyPatch(T current, Map<String, Object> normalizedDelta) {
        return delegate.applyPatch(current, normalizedDelta);
    }
    public T fromColumns(Map<String, Object> columns) { return delegate.fromColumns(columns); }
    @Override public boolean directResultSetAccess() { return delegate.directResultSetAccess(); }
    @Override public int[] resolveResultSetOrdinals(String[] columnLabels) { return delegate.resolveResultSetOrdinals(columnLabels); }
    @Override public T fromResultSet(java.sql.ResultSet resultSet, int[] ordinals) throws java.sql.SQLException {
        return delegate.fromResultSet(resultSet, ordinals);
    }
    public boolean directColumnAccess() { return delegate.directColumnAccess(); }
    public Object entityColumnValue(T entity, String column) { return delegate.entityColumnValue(entity, column); }
    @Override public boolean ordinalColumnAccess() { return delegate.ordinalColumnAccess(); }
    @Override public Object entityColumnValueAt(T entity, int columnIndex) {
        return delegate.entityColumnValueAt(entity, columnIndex);
    }
    public Object columnValue(Map<String, Object> columns, String column) { return delegate.columnValue(columns, column); }
    public Map<String, Object> normalizePatchColumns(Map<String, Object> updates) { return delegate.normalizePatchColumns(updates); }
}
