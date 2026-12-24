package com.reactor.cachedb.spring.data;

import com.reactor.cachedb.core.query.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.Base64;

/** Structural, typed operand hashing. No entity reflection, serialization proxy or generic toString. */
final class SpringDataQueryFingerprint {
    private static final long MAX_BYTES = 16L * 1024 * 1024;
    private static final int POOL_STRIPES = 64;
    private static final int POOL_MASK = POOL_STRIPES - 1;
    private static final int POOL_STRIDE = 16; // 64B cache-line padding between stripe references
    private static final Base64.Encoder URL_ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final java.util.concurrent.atomic.AtomicReferenceArray<DigestSlot> SLOT_POOL =
            new java.util.concurrent.atomic.AtomicReferenceArray<>(POOL_STRIPES * POOL_STRIDE);
    private static final ThreadLocal<DigestSlot> PLATFORM_SLOT = ThreadLocal.withInitial(DigestSlot::new);
    private final MessageDigest digest;
    private final byte[] scratch;
    private long bytes;

    private static final byte[] B64_URL =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_".getBytes(java.nio.charset.StandardCharsets.US_ASCII);

    private static final class DigestSlot {
        final MessageDigest digest = initSha256();
        final byte[] scratch = new byte[256];
        final byte[] digest32 = new byte[32];
        final byte[] b64Out = new byte[44];
        boolean threadLocalInUse;
        int poolIndex = -1;
    }

    private static void encodeBase64Url32(byte[] in32, byte[] out44) {
        int oi = 0;
        for (int i = 0; i < 30; i += 3) {
            int b = ((in32[i] & 0xFF) << 16) | ((in32[i + 1] & 0xFF) << 8) | (in32[i + 2] & 0xFF);
            out44[oi++] = B64_URL[(b >>> 18) & 0x3F];
            out44[oi++] = B64_URL[(b >>> 12) & 0x3F];
            out44[oi++] = B64_URL[(b >>> 6) & 0x3F];
            out44[oi++] = B64_URL[b & 0x3F];
        }
        int last = ((in32[30] & 0xFF) << 16) | ((in32[31] & 0xFF) << 8);
        out44[oi++] = B64_URL[(last >>> 18) & 0x3F];
        out44[oi++] = B64_URL[(last >>> 12) & 0x3F];
        out44[oi++] = B64_URL[(last >>> 6) & 0x3F];
    }

    private static MessageDigest initSha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException("SHA-256 unavailable", impossible); }
    }

    private static int poolStripe() {
        long tid = Thread.currentThread().threadId();
        return (int) ((tid ^ (tid >>> 7)) & POOL_MASK);
    }

    private static DigestSlot borrowSlot() {
        if (!Thread.currentThread().isVirtual()) {
            DigestSlot local = PLATFORM_SLOT.get();
            if (!local.threadLocalInUse) {
                local.threadLocalInUse = true;
                local.poolIndex = -1;
                return local;
            }
        }
        int s = poolStripe();
        int idx0 = s * POOL_STRIDE;
        DigestSlot slot = SLOT_POOL.getOpaque(idx0) != null ? SLOT_POOL.getAndSet(idx0, null) : null;
        if (slot != null) {
            slot.poolIndex = idx0;
            return slot;
        }
        int idx1 = ((s + 1) & POOL_MASK) * POOL_STRIDE;
        slot = SLOT_POOL.getOpaque(idx1) != null ? SLOT_POOL.getAndSet(idx1, null) : null;
        if (slot != null) {
            slot.poolIndex = idx1;
            return slot;
        }
        slot = new DigestSlot();
        slot.poolIndex = idx0;
        return slot;
    }

    private static void releaseSlot(DigestSlot slot) {
        slot.digest.reset();
        if (slot.poolIndex < 0) {
            slot.threadLocalInUse = false;
            return;
        }
        int idx0 = slot.poolIndex;
        if (SLOT_POOL.getOpaque(idx0) == null && SLOT_POOL.compareAndSet(idx0, null, slot)) {
            return;
        }
        int alt = (((idx0 / POOL_STRIDE) + 1) & POOL_MASK) * POOL_STRIDE;
        if (SLOT_POOL.getOpaque(alt) == null) {
            SLOT_POOL.compareAndSet(alt, null, slot);
        }
    }

    private SpringDataQueryFingerprint(DigestSlot slot) {
        this.digest = slot.digest;
        this.scratch = slot.scratch;
    }

    static String of(QuerySpec query) {
        SpringDataQueries.bounded(query);
        return ofChecked(query);
    }

    static String ofChecked(QuerySpec query) {
        DigestSlot slot = borrowSlot();
        try {
            var fingerprint = new SpringDataQueryFingerprint(slot);
            fingerprint.hashQuery(query);
            return URL_ENCODER.encodeToString(fingerprint.digest.digest());
        } finally {
            releaseSlot(slot);
        }
    }

    private void hashQuery(QuerySpec query) {
        QueryGroup root = query.rootGroup();
        var rootNodes = root.nodes();
        int rootSize = rootNodes.size();
        boolean flat = true;
        for (int i = 0; i < rootSize; i++) {
            if (!(rootNodes.get(i) instanceof QueryFilter)) {
                flat = false;
                break;
            }
        }
        if (flat) {
            if (rootSize + 1 > 4096) throw new IllegalArgumentException("Fingerprint node budget exceeded");
            field("group");
            field(root.operator().name());
            field(Integer.toString(rootSize));
            for (int i = 0; i < rootSize; i++) {
                hashFilter((QueryFilter) rootNodes.get(i));
            }
            return;
        }
        var pending = new ArrayDeque<QueryNode>();
        pending.add(root);
        int nodes = 0;
        while (!pending.isEmpty()) {
            if (++nodes > 4096) throw new IllegalArgumentException("Fingerprint node budget exceeded");
            QueryNode node = pending.removeLast();
            if (node instanceof QueryGroup group) {
                field("group");
                field(group.operator().name());
                field(Integer.toString(group.nodes().size()));
                if (pending.size() + group.nodes().size() > 4096)
                    throw new IllegalArgumentException("Fingerprint pending-node budget exceeded");
                for (int i = group.nodes().size() - 1; i >= 0; i--) pending.addLast(group.nodes().get(i));
            } else if (node instanceof QueryFilter filter) {
                hashFilter(filter);
            } else throw new IllegalArgumentException("Unsupported query node");
        }
    }

    private void hashFilter(QueryFilter filter) {
        field("filter");
        field(filter.column());
        field(filter.operator().name());
        field(SpringDataQueries.scalar(filter.value()));
        var vals = filter.values();
        int vSize = vals.size();
        field(Integer.toString(vSize));
        for (int i = 0; i < vSize; i++) field(SpringDataQueries.scalar(vals.get(i)));
    }

    private void fieldAsciiBytes(byte[] ascii, int len) {
        bytes = Math.addExact(bytes, 4L + 3L * len);
        if (bytes > MAX_BYTES) throw new IllegalArgumentException("Query fingerprint exceeds 16 MiB");
        int byteLen = 2 * len;
        scratch[0] = (byte) (byteLen >>> 24);
        scratch[1] = (byte) (byteLen >>> 16);
        scratch[2] = (byte) (byteLen >>> 8);
        scratch[3] = (byte) byteLen;
        digest.update(scratch, 0, 4);
        int pos = 0;
        for (int i = 0; i < len; i++) {
            if (pos > scratch.length - 2) {
                digest.update(scratch, 0, pos);
                pos = 0;
            }
            scratch[pos++] = 0;
            scratch[pos++] = ascii[i];
        }
        if (pos > 0) digest.update(scratch, 0, pos);
    }

    /**
     * Single-borrow, zero-intermediate-String fused window fingerprint: produces byte-identical output
     * to {@code WindowCursor.contractFingerprintUncached(contractChecked(...))} with 1 slot borrow and
     * zero intermediate Base64/UTF-8 allocations.
     */
    static String windowFingerprintChecked(
            QuerySpec query,
            String route,
            String scope,
            java.util.List<QuerySort> sorts,
            com.reactor.cachedb.core.model.EntityMetadata<?, ?> metadata,
            com.reactor.cachedb.core.model.EntityCodec<?> codec,
            java.util.List<String> cachedProtectedHeader) {
        java.util.Objects.requireNonNull(metadata, "metadata");
        java.util.Objects.requireNonNull(codec, "codec");
        if (com.reactor.cachedb.core.crypto.EncryptedStorageChecks.protectedEntity(metadata)) {
            String expected = contractProtected(query, route, scope, sorts, metadata, codec, true, cachedProtectedHeader);
            return com.reactor.cachedb.core.repository.WindowCursor.contractFingerprintUncached(expected);
        }
        if (codec.encryptedMapping()) throw com.reactor.cachedb.core.crypto.EncryptedCodecSupport.unbound();
        DigestSlot slot = borrowSlot();
        try {
            var fp = new SpringDataQueryFingerprint(slot);
            fp.hashQuery(query);
            slot.digest.digest(slot.digest32, 0, 32);
            encodeBase64Url32(slot.digest32, slot.b64Out);
            fp.bytes = 0L;
            fp.field("window-contract-v1");
            fp.field(route);
            fp.field(scope);
            fp.field(Integer.toString(sorts.size()));
            for (int i = 0, n = sorts.size(); i < n; i++) {
                var sort = sorts.get(i);
                fp.field(sort.column());
                fp.field(sort.direction().name());
            }
            fp.fieldAsciiBytes(slot.b64Out, 43);
            slot.digest.digest(slot.digest32, 0, 32);
            encodeBase64Url32(slot.digest32, slot.b64Out);
            slot.digest.update(slot.b64Out, 0, 43);
            slot.digest.digest(slot.digest32, 0, 32);
            encodeBase64Url32(slot.digest32, slot.b64Out);
            return new String(slot.b64Out, 0, 43, java.nio.charset.StandardCharsets.US_ASCII);
        } catch (java.security.DigestException impossible) {
            throw new IllegalStateException("SHA-256 digest failed", impossible);
        } finally {
            releaseSlot(slot);
        }
    }

    static java.util.List<String> buildProtectedMetadataHeader(
            com.reactor.cachedb.core.model.EntityMetadata<?, ?> metadata) {
        com.reactor.cachedb.core.crypto.EncryptedStorageChecks.validateMetadata(metadata);
        var parts = new ProtectedParts();
        parts.add("spring-data-protected-window-v1");
        parts.add(metadata.entityName()); parts.add(metadata.entityType().getName());
        parts.add(metadata.tableName()); parts.add(metadata.redisNamespace());
        parts.add(metadata.idColumn()); parts.add(metadata.versionColumn()); parts.add(metadata.deletedColumn());
        parts.add(metadata.tenantFieldName()); parts.add(Integer.toString(metadata.schemaVersion()));
        parts.add(metadata.activeMarkerValue()); parts.add(metadata.deletedMarkerValue());
        parts.add(Integer.toString(metadata.columns().size()));
        for (String column : metadata.columns()) {
            parts.add(column); parts.add(metadata.columnTypes().get(column));
            var encrypted = metadata.encryptedColumns().get(column);
            parts.add(encrypted == null ? "logical" : "encrypted");
            if (encrypted != null) {
                parts.add(encrypted.keyRing()); parts.add(encrypted.scope().name()); parts.add(Boolean.toString(encrypted.blindIndex()));
            }
        }
        return java.util.Collections.unmodifiableList(parts.values);
    }

    static String contract(QuerySpec query, String route, String scope, java.util.List<QuerySort> sorts) {
        SpringDataQueries.bounded(query);
        return contractChecked(query, route, scope, sorts);
    }

    static String contractChecked(QuerySpec query, String route, String scope, java.util.List<QuerySort> sorts) {
        String queryHash = ofChecked(query);
        DigestSlot slot = borrowSlot();
        try {
            var fingerprint = new SpringDataQueryFingerprint(slot);
            fingerprint.field("window-contract-v1");
            fingerprint.field(route);
            fingerprint.field(scope);
            fingerprint.field(Integer.toString(sorts.size()));
            for (var sort : sorts) {
                fingerprint.field(sort.column());
                fingerprint.field(sort.direction().name());
            }
            fingerprint.field(queryHash);
            return URL_ENCODER.encodeToString(fingerprint.digest.digest());
        } finally {
            releaseSlot(slot);
        }
    }

    /** The protected branch must never invoke of(query), which hashes raw logical operands. */
    static String contract(QuerySpec query, String route, String scope, java.util.List<QuerySort> sorts,
            com.reactor.cachedb.core.model.EntityMetadata<?, ?> metadata,
            com.reactor.cachedb.core.model.EntityCodec<?> codec) {
        return contract(query, route, scope, sorts, metadata, codec, false);
    }

    static String contractChecked(QuerySpec query, String route, String scope, java.util.List<QuerySort> sorts,
            com.reactor.cachedb.core.model.EntityMetadata<?, ?> metadata,
            com.reactor.cachedb.core.model.EntityCodec<?> codec) {
        return contract(query, route, scope, sorts, metadata, codec, true);
    }

    private static String contract(QuerySpec query, String route, String scope, java.util.List<QuerySort> sorts,
            com.reactor.cachedb.core.model.EntityMetadata<?, ?> metadata,
            com.reactor.cachedb.core.model.EntityCodec<?> codec,
            boolean alreadyBounded) {
        java.util.Objects.requireNonNull(metadata, "metadata");
        java.util.Objects.requireNonNull(codec, "codec");
        if (!com.reactor.cachedb.core.crypto.EncryptedStorageChecks.protectedEntity(metadata)) {
            if (codec.encryptedMapping()) throw com.reactor.cachedb.core.crypto.EncryptedCodecSupport.unbound();
            return alreadyBounded ? contractChecked(query, route, scope, sorts) : contract(query, route, scope, sorts);
        }
        return contractProtected(query, route, scope, sorts, metadata, codec, alreadyBounded, null);
    }

    private static String contractProtected(QuerySpec query, String route, String scope, java.util.List<QuerySort> sorts,
            com.reactor.cachedb.core.model.EntityMetadata<?, ?> metadata,
            com.reactor.cachedb.core.model.EntityCodec<?> codec,
            boolean alreadyBounded,
            java.util.List<String> cachedHeader) {
        try {
            com.reactor.cachedb.core.crypto.EncryptedStorageChecks.requireBound(metadata, codec);
            if (cachedHeader == null) {
                com.reactor.cachedb.core.crypto.EncryptedStorageChecks.validateMetadata(metadata);
            }
            com.reactor.cachedb.core.crypto.EncryptedStorageChecks.validateQuery(metadata, query);
            if (!alreadyBounded) {
                SpringDataQueries.bounded(query);
            }
            if (sorts == null || sorts.size() > 16) throw com.reactor.cachedb.core.crypto.EncryptedCodecSupport.invalidValue();
            var parts = new ProtectedParts();
            if (cachedHeader != null) {
                for (int i = 0, n = cachedHeader.size(); i < n; i++) parts.add(cachedHeader.get(i));
            } else {
                parts.add("spring-data-protected-window-v1");
                parts.add(metadata.entityName()); parts.add(metadata.entityType().getName());
                parts.add(metadata.tableName()); parts.add(metadata.redisNamespace());
                parts.add(metadata.idColumn()); parts.add(metadata.versionColumn()); parts.add(metadata.deletedColumn());
                parts.add(metadata.tenantFieldName()); parts.add(Integer.toString(metadata.schemaVersion()));
                parts.add(metadata.activeMarkerValue()); parts.add(metadata.deletedMarkerValue());
                parts.add(Integer.toString(metadata.columns().size()));
                for (String column : metadata.columns()) {
                    parts.add(column); parts.add(metadata.columnTypes().get(column));
                    var encrypted = metadata.encryptedColumns().get(column);
                    parts.add(encrypted == null ? "logical" : "encrypted");
                    if (encrypted != null) {
                        parts.add(encrypted.keyRing()); parts.add(encrypted.scope().name()); parts.add(Boolean.toString(encrypted.blindIndex()));
                    }
                }
            }
            parts.add(route); parts.add(scope); parts.add(Integer.toString(sorts.size()));
            for (var sort : sorts) {
                com.reactor.cachedb.core.crypto.EncryptedStorageChecks.rejectProtectedRole(metadata, sort.column());
                parts.add(sort.column()); parts.add(sort.direction().name());
            }
            var pending = new ArrayDeque<QueryNode>(); pending.add(query.rootGroup()); int nodes = 0;
            while (!pending.isEmpty()) {
                if (++nodes > 4096) throw com.reactor.cachedb.core.crypto.EncryptedCodecSupport.invalidValue();
                QueryNode node = pending.removeLast();
                if (node instanceof QueryGroup group) {
                    parts.add("group"); parts.add(group.operator().name()); parts.add(Integer.toString(group.nodes().size()));
                    if (pending.size() + group.nodes().size() > 4096)
                        throw com.reactor.cachedb.core.crypto.EncryptedCodecSupport.invalidValue();
                    for (int i = group.nodes().size() - 1; i >= 0; i--) pending.addLast(group.nodes().get(i));
                } else if (node instanceof QueryFilter filter) {
                    parts.add("filter"); parts.add(filter.column()); parts.add(filter.operator().name());
                    parts.add(SpringDataQueries.scalar(filter.value()));
                    if (com.reactor.cachedb.core.crypto.EncryptedStorageChecks.descriptor(metadata, filter.column()) != null) {
                        parts.add("blind-eq");
                        parts.add((String) com.reactor.cachedb.core.crypto.EncryptedStorageChecks.indexLiteral(
                                metadata, codec, filter.column(), filter.value()));
                    }
                    parts.add(Integer.toString(filter.values().size()));
                    for (Object value : filter.values()) parts.add(SpringDataQueries.scalar(value));
                } else throw com.reactor.cachedb.core.crypto.EncryptedCodecSupport.invalidValue();
            }
            return checkedProtectedToken(codec.encryptionIntentFingerprint(parts.values));
        } catch (com.reactor.cachedb.core.crypto.CacheEncryptionException safe) {
            throw new com.reactor.cachedb.core.crypto.CacheEncryptionException(safe.code());
        } catch (RuntimeException unsafe) {
            throw com.reactor.cachedb.core.crypto.EncryptedCodecSupport.invalidValue();
        }
    }

    private static final class ProtectedParts {
        private final java.util.List<String> values = new java.util.ArrayList<>();
        private long bytes;
        void add(String value) {
            if (value != null && value.length() > 4098)
                throw com.reactor.cachedb.core.crypto.EncryptedCodecSupport.invalidValue();
            // Conservative admission before any MAC encoding or retained part-list growth.
            bytes += 4L + (value == null ? 0 : 3L * value.length());
            if (values.size() >= com.reactor.cachedb.core.crypto.JcaFieldEncryption.MAX_INTENT_PARTS
                    || bytes > com.reactor.cachedb.core.crypto.JcaFieldEncryption.MAX_INTENT_BYTES - 1024)
                throw new com.reactor.cachedb.core.crypto.CacheEncryptionException(
                        com.reactor.cachedb.core.crypto.CacheEncryptionException.Code.FIELD_LIMIT);
            values.add(value);
        }
    }

    private static String checkedProtectedToken(String token) {
        if (token == null || token.length() != 47 || !token.startsWith("~I1:"))
            throw new com.reactor.cachedb.core.crypto.CacheEncryptionException(
                    com.reactor.cachedb.core.crypto.CacheEncryptionException.Code.INTENT_KEY_UNAVAILABLE);
        for (int i = 4; i < token.length(); i++) {
            char c = token.charAt(i);
            if (!(c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '-' || c == '_'))
                throw new com.reactor.cachedb.core.crypto.CacheEncryptionException(
                        com.reactor.cachedb.core.crypto.CacheEncryptionException.Code.INTENT_KEY_UNAVAILABLE);
        }
        if ("AEIMQUYcgkosw048".indexOf(token.charAt(46)) < 0)
            throw new com.reactor.cachedb.core.crypto.CacheEncryptionException(
                    com.reactor.cachedb.core.crypto.CacheEncryptionException.Code.INTENT_KEY_UNAVAILABLE);
        return token;
    }

    private void field(String value) {
        if (value == null || value.length() > 4098) throw new IllegalArgumentException("Invalid fingerprint field");
        // Charge before encoding: UTF-8 uses at most three bytes per Java UTF-16 code unit.
        bytes = Math.addExact(bytes, 4L + 3L * value.length());
        if (bytes > MAX_BYTES) throw new IllegalArgumentException("Query fingerprint exceeds 16 MiB");
        // Hash exact UTF-16 code units, including unpaired surrogates; replacement encoding would alias '?'.
        int length = 2 * value.length();
        scratch[0] = (byte) (length >>> 24);
        scratch[1] = (byte) (length >>> 16);
        scratch[2] = (byte) (length >>> 8);
        scratch[3] = (byte) length;
        digest.update(scratch, 0, 4);
        int pos = 0;
        for (int i = 0; i < value.length(); i++) {
            if (pos > scratch.length - 2) {
                digest.update(scratch, 0, pos);
                pos = 0;
            }
            char unit = value.charAt(i);
            scratch[pos++] = (byte) (unit >>> 8);
            scratch[pos++] = (byte) unit;
        }
        if (pos > 0) {
            digest.update(scratch, 0, pos);
        }
    }
}
