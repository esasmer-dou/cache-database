package com.reactor.cachedb.core.crypto;

import static com.reactor.cachedb.core.crypto.CacheEncryptionException.Code.*;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReferenceArray;
import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Thread-safe bounded string-field engine using cache-line-padded striped JCA context pools,
 * row-scoped {@link BatchSession} reuse, per-slot DRBGs, and reusable zeroized buffers.
 * Eliminates Treiber-stack CAS bouncing, per-field permit/slot churn, repeated AAD prefix
 * encoding, and per-field provider lookups across multi-column encrypted entities.
 */
public final class JcaFieldEncryption {
    public static final int MAX_FIELD_BYTES = 64 * 1024;
    public static final int NONCE_BYTES = 12;
    public static final int TAG_BITS = 128;
    public static final int TAG_BYTES = TAG_BITS / 8;
    public static final int DEFAULT_MAX_CONCURRENT = 64;
    public static final int HARD_MAX_CONCURRENT = 256;
    public static final int MAX_KEY_ID_CHARS = CryptoSupport.MAX_NAME_CHARS;
    public static final int MAX_NAMESPACE_BYTES = CryptoSupport.MAX_NAMESPACE_BYTES;
    public static final int MAX_ID_BYTES = CryptoSupport.MAX_ID_BYTES;
    public static final int MAX_COLUMN_BYTES = CryptoSupport.MAX_COLUMN_BYTES;
    private static final String PREFIX = "~E1:";
    private static final int REUSABLE_CLEAR_BYTES = 512;
    private static final int REUSABLE_WORK_BYTES = NONCE_BYTES + REUSABLE_CLEAR_BYTES + TAG_BYTES;
    private static final int AAD_PREFIX_MAX_BYTES = MAX_NAMESPACE_BYTES + MAX_ID_BYTES + 2;
    private static final int HMAC_SHA256_BYTES = 32;
    private static final int POOL_SLOTS = 256;
    private static final int POOL_MASK = POOL_SLOTS - 1;
    private static final int POOL_STRIDE_SHIFT = 4;
    private static final int POOL_PROBES = 8;
    private static final int MAX_PERMIT_STRIPES = 16;

    private static final class PaddedPermitCounter {
        @SuppressWarnings("unused")
        long p0, p1, p2, p3, p4, p5, p6, p7;
        final int quota;
        volatile int permits;
        @SuppressWarnings("unused")
        long q0, q1, q2, q3, q4, q5, q6, q7;
        static final VarHandle PERMITS;
        static {
            try {
                PERMITS = MethodHandles.lookup().findVarHandle(PaddedPermitCounter.class, "permits", int.class);
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
        }
        PaddedPermitCounter(int quota) {
            this.quota = quota;
        }
    }

    private static final class CryptoSlot {
        private Cipher cipher;
        private Mac mac;
        private SecureRandom random;
        final byte[] nonce = new byte[NONCE_BYTES];
        final byte[] aadPrefixBuf = new byte[AAD_PREFIX_MAX_BYTES];
        final byte[] scratch = new byte[1024];
        final byte[] clearBuf = new byte[REUSABLE_CLEAR_BYTES];
        final byte[] workBuf = new byte[REUSABLE_WORK_BYTES];
        javax.crypto.SecretKey lastMacKey;
        int aadPrefixDirty;
        int scratchDirty;
        int clearDirty;
        int workDirty;
        boolean nonceDirty;
        int poolStripe = -1;
        boolean threadLocalOwned;
        boolean threadLocalInUse;

        CryptoSlot() {}

        Cipher cipher() throws GeneralSecurityException {
            Cipher c = this.cipher;
            if (c == null) {
                c = Cipher.getInstance("AES/GCM/NoPadding");
                this.cipher = c;
            }
            return c;
        }

        Mac mac() throws GeneralSecurityException {
            Mac m = this.mac;
            if (m == null) {
                m = Mac.getInstance("HmacSHA256");
                this.mac = m;
            }
            return m;
        }

        SecureRandom random() {
            SecureRandom r = this.random;
            if (r == null) {
                r = new SecureRandom();
                this.random = r;
            }
            return r;
        }

        Mac initMacIfNeeded(javax.crypto.SecretKey key) throws GeneralSecurityException {
            Mac m = mac();
            if (lastMacKey != key) {
                m.init(key);
                lastMacKey = key;
            }
            return m;
        }
    }

    private final CacheKeyProvider provider;
    private final int maxConcurrent;
    private final PaddedPermitCounter[] permitStripes;
    private final int permitStripeMask;
    private final ThreadLocal<CryptoSlot> platformSlot = new ThreadLocal<>();
    private final AtomicReferenceArray<CryptoSlot> slotPool =
            new AtomicReferenceArray<>(POOL_SLOTS << POOL_STRIDE_SHIFT);

    public JcaFieldEncryption(CacheKeyProvider provider) { this(provider, DEFAULT_MAX_CONCURRENT); }

    public JcaFieldEncryption(CacheKeyProvider provider, int maxConcurrent) {
        if (provider == null || maxConcurrent < 1 || maxConcurrent > HARD_MAX_CONCURRENT) {
            throw new CacheEncryptionException(INVALID_CONFIGURATION);
        }
        this.provider = provider;
        this.maxConcurrent = maxConcurrent;
        int stripes = maxConcurrent >= MAX_PERMIT_STRIPES
                ? MAX_PERMIT_STRIPES
                : Integer.highestOneBit(maxConcurrent);
        this.permitStripes = new PaddedPermitCounter[stripes];
        this.permitStripeMask = stripes - 1;
        int base = maxConcurrent / stripes;
        int rem = maxConcurrent % stripes;
        for (int i = 0; i < stripes; i++) {
            this.permitStripes[i] = new PaddedPermitCounter(base + (i < rem ? 1 : 0));
        }
    }

    private static int poolStripe() {
        long tid = Thread.currentThread().threadId();
        return ((int) ((tid ^ (tid >>> 6)) & POOL_MASK)) << POOL_STRIDE_SHIFT;
    }

    private static int nextPoolStripe(int stripe) {
        return (((stripe >>> POOL_STRIDE_SHIFT) + 1) & POOL_MASK) << POOL_STRIDE_SHIFT;
    }

    private CryptoSlot borrowSlot() {
        if (!Thread.currentThread().isVirtual()) {
            CryptoSlot local = platformSlot.get();
            if (local == null) {
                local = new CryptoSlot();
                local.threadLocalOwned = true;
                local.threadLocalInUse = true;
                platformSlot.set(local);
                return local;
            }
            if (!local.threadLocalInUse) {
                local.threadLocalInUse = true;
                return local;
            }
        }
        int start = poolStripe();
        int stripe = start;
        for (int p = 0; p < POOL_PROBES; p++) {
            CryptoSlot slot = slotPool.getOpaque(stripe) != null ? slotPool.getAndSet(stripe, null) : null;
            if (slot != null) {
                slot.poolStripe = stripe;
                return slot;
            }
            stripe = nextPoolStripe(stripe);
        }
        CryptoSlot fresh = new CryptoSlot();
        fresh.poolStripe = start;
        return fresh;
    }

    private void discardBrokenSlot(CryptoSlot slot) {
        if (slot != null && slot.threadLocalOwned) {
            platformSlot.remove();
        }
    }

    private void releaseSlot(CryptoSlot slot) {
        if (slot != null) {
            if (slot.nonceDirty) {
                Arrays.fill(slot.nonce, (byte) 0);
                slot.nonceDirty = false;
            }
            if (slot.aadPrefixDirty > 0) {
                Arrays.fill(slot.aadPrefixBuf, 0, slot.aadPrefixDirty, (byte) 0);
                slot.aadPrefixDirty = 0;
            }
            if (slot.scratchDirty > 0) {
                Arrays.fill(slot.scratch, 0, slot.scratchDirty, (byte) 0);
                slot.scratchDirty = 0;
            }
            if (slot.clearDirty > 0) {
                Arrays.fill(slot.clearBuf, 0, slot.clearDirty, (byte) 0);
                slot.clearDirty = 0;
            }
            if (slot.workDirty > 0) {
                Arrays.fill(slot.workBuf, 0, slot.workDirty, (byte) 0);
                slot.workDirty = 0;
            }
            if (slot.threadLocalOwned) {
                slot.threadLocalInUse = false;
                return;
            }
            int stripe = slot.poolStripe;
            slot.poolStripe = -1;
            if (stripe >= 0) {
                for (int p = 0; p < POOL_PROBES; p++) {
                    if (slotPool.getOpaque(stripe) == null && slotPool.compareAndSet(stripe, null, slot)) {
                        return;
                    }
                    stripe = nextPoolStripe(stripe);
                }
            }
        }
    }

    /**
     * Opens a row-scoped encryption/decryption session for {@code (namespace, rowId)}.
     * Validates {@code namespace} and {@code rowId} once, acquires at most one concurrency permit
     * and one {@link CryptoSlot} lazily on first non-null field, pre-encodes the {@code namespace|rowId|}
     * AAD prefix once, caches {@link KeyMaterial} across fields, and zeroizes all buffers once on {@link BatchSession#close()}.
     */
    public BatchSession openSession(String namespace, String rowId) {
        CryptoSupport.component(namespace, MAX_NAMESPACE_BYTES);
        CryptoSupport.component(rowId, MAX_ID_BYTES);
        return new BatchSession(namespace, null, rowId);
    }

    /**
     * Opens a row-scoped multi-tenant encryption/decryption session encoding
     * {@code baseNamespace:tenant:<base64url(tenant)>|rowId|} directly into the slot's reusable
     * AAD byte buffer with zero intermediate {@code String} or {@code byte[]} allocations.
     */
    public BatchSession openTenantSession(String baseNamespace, String tenant, String rowId) {
        EncryptedCodecSupport.validateTenantNamespace(baseNamespace, tenant);
        CryptoSupport.component(rowId, MAX_ID_BYTES);
        return new BatchSession(baseNamespace, tenant, rowId);
    }

    /** Opens a row-scoped blind-index session reusing one permit, Mac slot, and key lookup across columns. */
    public BatchSession openBlindIndexSession(String namespace) {
        CryptoSupport.component(namespace, MAX_NAMESPACE_BYTES);
        return new BatchSession(namespace, null, null);
    }

    /** Opens a zero-String multi-tenant blind-index session. */
    public BatchSession openTenantBlindIndexSession(String baseNamespace, String tenant) {
        EncryptedCodecSupport.validateTenantNamespace(baseNamespace, tenant);
        return new BatchSession(baseNamespace, tenant, null);
    }

    /** Row-scoped reusable crypto context for multi-column encrypted entity codecs. */
    public final class BatchSession implements AutoCloseable {
        private final String namespace;
        private final String tenant;
        private final String rowId;
        private int permitStripe = -1;
        private CryptoSlot slot;
        private int aadPrefixLen;
        private String cachedCurrentRing;
        private KeyMaterial cachedCurrentKey;
        private String cachedByIdRing;
        private String cachedByIdKeyId;
        private KeyMaterial cachedByIdKey;
        private boolean closed;

        private BatchSession(String namespace, String tenant, String rowId) {
            this.namespace = namespace;
            this.tenant = tenant;
            this.rowId = rowId;
        }

        private CryptoSlot ensureSlot() {
            if (closed) throw new IllegalStateException("BatchSession is closed");
            if (slot == null) {
                if (permitStripe < 0) {
                    permitStripe = acquirePermit();
                }
                CryptoSlot borrowed = borrowSlot();
                if (tenant != null) {
                    long packed = rowId != null
                            ? CryptoSupport.encodeTenantAadPrefix(namespace, tenant, rowId, borrowed.aadPrefixBuf, borrowed.scratch)
                            : CryptoSupport.encodeTenantNamespaceInto(namespace, tenant, borrowed.aadPrefixBuf, borrowed.scratch);
                    int scratchUsed = (int) (packed >>> 32);
                    this.aadPrefixLen = (int) packed;
                    borrowed.aadPrefixDirty = this.aadPrefixLen;
                    borrowed.scratchDirty = Math.max(borrowed.scratchDirty, scratchUsed);
                } else if (rowId != null) {
                    this.aadPrefixLen = CryptoSupport.encodeAadPrefix(namespace, rowId, borrowed.aadPrefixBuf);
                    borrowed.aadPrefixDirty = this.aadPrefixLen;
                }
                this.slot = borrowed;
            }
            return slot;
        }

        private KeyMaterial resolveCurrent(String keyRing) {
            if (keyRing.equals(cachedCurrentRing) && cachedCurrentKey != null) {
                return cachedCurrentKey;
            }
            KeyMaterial resolved = current(keyRing);
            cachedCurrentRing = keyRing;
            cachedCurrentKey = resolved;
            return resolved;
        }

        private KeyMaterial resolveById(String keyRing, String keyId) {
            if (keyRing.equals(cachedByIdRing) && keyId.equals(cachedByIdKeyId) && cachedByIdKey != null) {
                return cachedByIdKey;
            }
            KeyMaterial resolved = byId(keyRing, keyId);
            cachedByIdRing = keyRing;
            cachedByIdKeyId = keyId;
            cachedByIdKey = resolved;
            return resolved;
        }

        public String encrypt(String keyRing, String column, String plaintext) {
            if (rowId == null) throw new IllegalStateException("BatchSession requires rowId for encrypt");
            if (!keyRing.equals(cachedCurrentRing)) {
                CryptoSupport.name(keyRing);
            }
            CryptoSupport.component(column, MAX_COLUMN_BYTES);
            if (plaintext == null) return null;
            int byteLength = CryptoSupport.textLength(plaintext, MAX_FIELD_BYTES);
            byte[] heapClear = null;
            try {
                CryptoSlot s = ensureSlot();
                KeyMaterial key = resolveCurrent(keyRing);
                if (byteLength > maxPlaintextBytes(key.keyId())) throw new CacheEncryptionException(FIELD_LIMIT);
                s.random().nextBytes(s.nonce);
                s.nonceDirty = true;
                int packedLen = NONCE_BYTES + byteLength + TAG_BYTES;
                byte[] clear;
                byte[] packed;
                if (byteLength <= REUSABLE_CLEAR_BYTES) {
                    clear = s.clearBuf;
                    packed = s.workBuf;
                    CryptoSupport.encodeUtf8(plaintext, clear);
                    s.clearDirty = Math.max(s.clearDirty, byteLength);
                    s.workDirty = Math.max(s.workDirty, packedLen);
                } else {
                    heapClear = plaintext.getBytes(StandardCharsets.UTF_8);
                    clear = heapClear;
                    packed = new byte[packedLen];
                }
                System.arraycopy(s.nonce, 0, packed, 0, NONCE_BYTES);
                Cipher cipher = s.cipher();
                cipher.init(Cipher.ENCRYPT_MODE, key.encryptionKey(), new GCMParameterSpec(TAG_BITS, s.nonce));
                cipher.updateAAD(s.aadPrefixBuf, 0, aadPrefixLen);
                s.scratchDirty = Math.max(s.scratchDirty,
                        CryptoSupport.updateAadColumn(cipher, column, s.scratch));
                int written = cipher.doFinal(clear, 0, byteLength, packed, NONCE_BYTES);
                if (written != byteLength + TAG_BYTES) throw new CacheEncryptionException(CRYPTO_FAILURE);
                String keyId = key.keyId();
                int b64Len = (packedLen * 4 + 2) / 3;
                int prefixLen = PREFIX.length() + keyId.length() + 1;
                int totalLen = prefixLen + b64Len;
                if (totalLen > MAX_FIELD_BYTES) throw new CacheEncryptionException(FIELD_LIMIT);
                if (totalLen <= s.scratch.length) {
                    byte[] out = s.scratch;
                    out[0] = '~'; out[1] = 'E'; out[2] = '1'; out[3] = ':';
                    for (int i = 0; i < keyId.length(); i++) out[4 + i] = (byte) keyId.charAt(i);
                    out[prefixLen - 1] = ':';
                    CryptoSupport.encodeBase64Url(packed, 0, packedLen, out, prefixLen);
                    s.scratchDirty = Math.max(s.scratchDirty, totalLen);
                    return new String(out, 0, totalLen, StandardCharsets.US_ASCII);
                }
                byte[] out = new byte[totalLen];
                out[0] = '~'; out[1] = 'E'; out[2] = '1'; out[3] = ':';
                for (int i = 0; i < keyId.length(); i++) out[4 + i] = (byte) keyId.charAt(i);
                out[prefixLen - 1] = ':';
                CryptoSupport.encodeBase64Url(packed, 0, packedLen, out, prefixLen);
                return new String(out, StandardCharsets.US_ASCII);
            } catch (GeneralSecurityException | java.security.ProviderException failure) {
                discardBrokenSlot(this.slot);
                this.slot = null;
                throw new CacheEncryptionException(CRYPTO_FAILURE);
            } finally {
                if (heapClear != null) Arrays.fill(heapClear, (byte) 0);
            }
        }

        public String decrypt(String keyRing, String column, String envelope) {
            if (rowId == null) throw new IllegalStateException("BatchSession requires rowId for decrypt");
            if (!keyRing.equals(cachedByIdRing)) {
                CryptoSupport.name(keyRing);
            }
            CryptoSupport.component(column, MAX_COLUMN_BYTES);
            if (envelope == null) return null;
            if (envelope.length() > MAX_FIELD_BYTES) throw new CacheEncryptionException(FIELD_LIMIT);
            if (!envelope.startsWith(PREFIX)) throw new CacheEncryptionException(INVALID_ENVELOPE);
            int separator = envelope.indexOf(':', PREFIX.length());
            if (separator <= PREFIX.length() || separator > PREFIX.length() + MAX_KEY_ID_CHARS) {
                throw new CacheEncryptionException(INVALID_ENVELOPE);
            }
            try { CryptoSupport.nameSlice(envelope, PREFIX.length(), separator); }
            catch (CacheEncryptionException invalid) { throw new CacheEncryptionException(INVALID_ENVELOPE); }
            int keyIdLen = separator - PREFIX.length();
            KeyMaterial cachedKey = null;
            if (keyRing.equals(cachedByIdRing)
                    && cachedByIdKey != null
                    && cachedByIdKeyId != null
                    && cachedByIdKeyId.length() == keyIdLen
                    && envelope.regionMatches(PREFIX.length(), cachedByIdKeyId, 0, keyIdLen)) {
                cachedKey = cachedByIdKey;
            }
            int packedLen = CryptoSupport.decodedBase64UrlLength(envelope, separator + 1);
            if (packedLen < NONCE_BYTES + TAG_BYTES) throw new CacheEncryptionException(INVALID_ENVELOPE);
            int plainLen = packedLen - NONCE_BYTES - TAG_BYTES;
            byte[] heapClear = null;
            try {
                CryptoSlot s = ensureSlot();
                byte[] packed;
                byte[] clear;
                boolean reusable = packedLen <= REUSABLE_WORK_BYTES && plainLen <= REUSABLE_CLEAR_BYTES;
                if (reusable) {
                    packed = s.workBuf;
                    clear = s.clearBuf;
                    s.workDirty = Math.max(s.workDirty, packedLen);
                    CryptoSupport.decodeCanonicalBase64UrlInto(envelope, separator + 1, packed);
                } else {
                    packed = new byte[packedLen];
                    clear = null;
                    CryptoSupport.decodeCanonicalBase64UrlInto(envelope, separator + 1, packed);
                }
                KeyMaterial key = cachedKey != null ? cachedKey : resolveById(keyRing, envelope.substring(PREFIX.length(), separator));
                Cipher cipher = s.cipher();
                cipher.init(Cipher.DECRYPT_MODE, key.encryptionKey(), new GCMParameterSpec(TAG_BITS, packed, 0, NONCE_BYTES));
                cipher.updateAAD(s.aadPrefixBuf, 0, aadPrefixLen);
                s.scratchDirty = Math.max(s.scratchDirty,
                        CryptoSupport.updateAadColumn(cipher, column, s.scratch));
                if (reusable) {
                    int written = cipher.doFinal(packed, NONCE_BYTES, packedLen - NONCE_BYTES, clear, 0);
                    s.clearDirty = Math.max(s.clearDirty, written);
                    return decodeStrictUtf8(clear, written);
                } else {
                    heapClear = cipher.doFinal(packed, NONCE_BYTES, packedLen - NONCE_BYTES);
                    return decodeStrictUtf8(heapClear, heapClear.length);
                }
            } catch (AEADBadTagException failure) {
                throw new CacheEncryptionException(AUTHENTICATION_FAILED);
            } catch (CharacterCodingException invalid) {
                throw new CacheEncryptionException(INVALID_TEXT);
            } catch (IllegalArgumentException invalid) {
                throw new CacheEncryptionException(INVALID_ENVELOPE);
            } catch (GeneralSecurityException | java.security.ProviderException failure) {
                discardBrokenSlot(this.slot);
                this.slot = null;
                throw new CacheEncryptionException(CRYPTO_FAILURE);
            } finally {
                if (heapClear != null) Arrays.fill(heapClear, (byte) 0);
            }
        }

        public String blindIndex(String keyRing, String column, String plaintext) {
            if (!keyRing.equals(cachedCurrentRing)) {
                CryptoSupport.name(keyRing);
            }
            CryptoSupport.component(column, MAX_COLUMN_BYTES);
            if (plaintext == null) return null;
            CryptoSupport.textLength(plaintext, MAX_FIELD_BYTES);
            try {
                CryptoSlot s = ensureSlot();
                KeyMaterial key = resolveCurrent(keyRing);
                Mac mac = s.initMacIfNeeded(key.blindIndexKey());
                int domainUsed = tenant != null
                        ? CryptoSupport.updateBlindDomainBytes(mac, keyRing, s.aadPrefixBuf, aadPrefixLen, column, s.scratch)
                        : CryptoSupport.updateBlindDomain(mac, keyRing, namespace, column, s.scratch);
                s.scratchDirty = Math.max(s.scratchDirty, domainUsed);
                s.scratchDirty = Math.max(s.scratchDirty,
                        CryptoSupport.updateMacUtf8(mac, plaintext, s.scratch));
                mac.doFinal(s.scratch, 0);
                int outLen = 4 + ((HMAC_SHA256_BYTES * 4 + 2) / 3);
                int outOff = HMAC_SHA256_BYTES;
                byte[] scratch = s.scratch;
                scratch[outOff] = '~'; scratch[outOff + 1] = 'B'; scratch[outOff + 2] = '1'; scratch[outOff + 3] = ':';
                CryptoSupport.encodeBase64Url(scratch, 0, HMAC_SHA256_BYTES, scratch, outOff + 4);
                s.scratchDirty = Math.max(s.scratchDirty, outOff + outLen);
                return new String(scratch, outOff, outLen, StandardCharsets.US_ASCII);
            } catch (GeneralSecurityException | java.security.ProviderException failure) {
                discardBrokenSlot(this.slot);
                this.slot = null;
                throw new CacheEncryptionException(CRYPTO_FAILURE);
            }
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            CryptoSlot s = this.slot;
            this.slot = null;
            releaseSlot(s);
            if (permitStripe >= 0) {
                int st = permitStripe;
                permitStripe = -1;
                releasePermit(st);
            }
        }
    }

    /** The 64 KiB cap includes the entire ASCII envelope, not just decoded plaintext. */
    public static int maxPlaintextBytes(String keyId) {
        CryptoSupport.name(keyId);
        int encodedBudget = MAX_FIELD_BYTES - PREFIX.length() - keyId.length() - 1;
        return encodedBudget * 3 / 4 - NONCE_BYTES - TAG_BYTES;
    }

    public String encrypt(String keyRing, String namespace, String id, String column, String plaintext) {
        CryptoSupport.name(keyRing);
        CryptoSupport.context(namespace, id, column);
        if (plaintext == null) return null;
        int byteLength = CryptoSupport.textLength(plaintext, MAX_FIELD_BYTES);
        int permitStripe = acquirePermit();
        byte[] heapClear = null;
        CryptoSlot slot = null;
        try {
            KeyMaterial key = current(keyRing);
            if (byteLength > maxPlaintextBytes(key.keyId())) throw new CacheEncryptionException(FIELD_LIMIT);
            slot = borrowSlot();
            slot.random().nextBytes(slot.nonce);
            slot.nonceDirty = true;
            int packedLen = NONCE_BYTES + byteLength + TAG_BYTES;
            byte[] clear;
            byte[] packed;
            if (byteLength <= REUSABLE_CLEAR_BYTES) {
                clear = slot.clearBuf;
                packed = slot.workBuf;
                CryptoSupport.encodeUtf8(plaintext, clear);
                slot.clearDirty = Math.max(slot.clearDirty, byteLength);
                slot.workDirty = Math.max(slot.workDirty, packedLen);
            } else {
                heapClear = plaintext.getBytes(StandardCharsets.UTF_8);
                clear = heapClear;
                packed = new byte[packedLen];
            }
            System.arraycopy(slot.nonce, 0, packed, 0, NONCE_BYTES);
            Cipher cipher = slot.cipher();
            cipher.init(Cipher.ENCRYPT_MODE, key.encryptionKey(), new GCMParameterSpec(TAG_BITS, slot.nonce));
            slot.scratchDirty = Math.max(slot.scratchDirty,
                    CryptoSupport.updateAad(cipher, namespace, id, column, slot.scratch));
            int written = cipher.doFinal(clear, 0, byteLength, packed, NONCE_BYTES);
            if (written != byteLength + TAG_BYTES) throw new CacheEncryptionException(CRYPTO_FAILURE);
            String keyId = key.keyId();
            int b64Len = (packedLen * 4 + 2) / 3;
            int prefixLen = PREFIX.length() + keyId.length() + 1;
            int totalLen = prefixLen + b64Len;
            if (totalLen > MAX_FIELD_BYTES) throw new CacheEncryptionException(FIELD_LIMIT);
            if (totalLen <= slot.scratch.length) {
                byte[] out = slot.scratch;
                out[0] = '~'; out[1] = 'E'; out[2] = '1'; out[3] = ':';
                for (int i = 0; i < keyId.length(); i++) out[4 + i] = (byte) keyId.charAt(i);
                out[prefixLen - 1] = ':';
                CryptoSupport.encodeBase64Url(packed, 0, packedLen, out, prefixLen);
                slot.scratchDirty = Math.max(slot.scratchDirty, totalLen);
                return new String(out, 0, totalLen, StandardCharsets.US_ASCII);
            }
            byte[] out = new byte[totalLen];
            out[0] = '~'; out[1] = 'E'; out[2] = '1'; out[3] = ':';
            for (int i = 0; i < keyId.length(); i++) out[4 + i] = (byte) keyId.charAt(i);
            out[prefixLen - 1] = ':';
            CryptoSupport.encodeBase64Url(packed, 0, packedLen, out, prefixLen);
            return new String(out, StandardCharsets.US_ASCII);
        } catch (GeneralSecurityException | java.security.ProviderException failure) {
            discardBrokenSlot(slot);
            slot = null;
            throw new CacheEncryptionException(CRYPTO_FAILURE);
        } finally {
            if (heapClear != null) Arrays.fill(heapClear, (byte) 0);
            releaseSlot(slot);
            releasePermit(permitStripe);
        }
    }

    public String decrypt(String keyRing, String namespace, String id, String column, String envelope) {
        CryptoSupport.name(keyRing);
        CryptoSupport.context(namespace, id, column);
        if (envelope == null) return null;
        if (envelope.length() > MAX_FIELD_BYTES) throw new CacheEncryptionException(FIELD_LIMIT);
        if (!envelope.startsWith(PREFIX)) throw new CacheEncryptionException(INVALID_ENVELOPE);
        int separator = envelope.indexOf(':', PREFIX.length());
        if (separator <= PREFIX.length() || separator > PREFIX.length() + MAX_KEY_ID_CHARS) {
            throw new CacheEncryptionException(INVALID_ENVELOPE);
        }
        try { CryptoSupport.nameSlice(envelope, PREFIX.length(), separator); }
        catch (CacheEncryptionException invalid) { throw new CacheEncryptionException(INVALID_ENVELOPE); }
        String keyId = envelope.substring(PREFIX.length(), separator);
        int packedLen = CryptoSupport.decodedBase64UrlLength(envelope, separator + 1);
        if (packedLen < NONCE_BYTES + TAG_BYTES) throw new CacheEncryptionException(INVALID_ENVELOPE);
        int plainLen = packedLen - NONCE_BYTES - TAG_BYTES;
        int permitStripe = acquirePermit();
        byte[] heapClear = null;
        CryptoSlot slot = null;
        try {
            slot = borrowSlot();
            byte[] packed;
            byte[] clear;
            boolean reusable = packedLen <= REUSABLE_WORK_BYTES && plainLen <= REUSABLE_CLEAR_BYTES;
            if (reusable) {
                packed = slot.workBuf;
                clear = slot.clearBuf;
                slot.workDirty = Math.max(slot.workDirty, packedLen);
                CryptoSupport.decodeCanonicalBase64UrlInto(envelope, separator + 1, packed);
            } else {
                packed = new byte[packedLen];
                clear = null;
                CryptoSupport.decodeCanonicalBase64UrlInto(envelope, separator + 1, packed);
            }
            KeyMaterial key = byId(keyRing, keyId);
            Cipher cipher = slot.cipher();
            cipher.init(Cipher.DECRYPT_MODE, key.encryptionKey(), new GCMParameterSpec(TAG_BITS, packed, 0, NONCE_BYTES));
            slot.scratchDirty = Math.max(slot.scratchDirty,
                    CryptoSupport.updateAad(cipher, namespace, id, column, slot.scratch));
            if (reusable) {
                int written = cipher.doFinal(packed, NONCE_BYTES, packedLen - NONCE_BYTES, clear, 0);
                slot.clearDirty = Math.max(slot.clearDirty, written);
                return decodeStrictUtf8(clear, written);
            } else {
                heapClear = cipher.doFinal(packed, NONCE_BYTES, packedLen - NONCE_BYTES);
                return decodeStrictUtf8(heapClear, heapClear.length);
            }
        } catch (AEADBadTagException failure) {
            throw new CacheEncryptionException(AUTHENTICATION_FAILED);
        } catch (CharacterCodingException invalid) {
            throw new CacheEncryptionException(INVALID_TEXT);
        } catch (IllegalArgumentException invalid) {
            throw new CacheEncryptionException(INVALID_ENVELOPE);
        } catch (GeneralSecurityException | java.security.ProviderException failure) {
            discardBrokenSlot(slot);
            slot = null;
            throw new CacheEncryptionException(CRYPTO_FAILURE);
        } finally {
            if (heapClear != null) Arrays.fill(heapClear, (byte) 0);
            releaseSlot(slot);
            releasePermit(permitStripe);
        }
    }

    private static String decodeStrictUtf8(byte[] clear, int length) throws CharacterCodingException {
        for (int i = 0; i < length; i++) {
            if (clear[i] < 0) {
                return StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(clear, 0, length))
                        .toString();
            }
        }
        return new String(clear, 0, length, StandardCharsets.US_ASCII);
    }

    /** EQ-only token: no row id, no AES key id. Ring/namespace/column are domain-separated. */
    public String blindIndex(String keyRing, String namespace, String column, String plaintext) {
        CryptoSupport.name(keyRing);
        CryptoSupport.component(namespace, MAX_NAMESPACE_BYTES);
        CryptoSupport.component(column, MAX_COLUMN_BYTES);
        if (plaintext == null) return null;
        CryptoSupport.textLength(plaintext, MAX_FIELD_BYTES);
        int permitStripe = acquirePermit();
        CryptoSlot slot = null;
        try {
            KeyMaterial key = current(keyRing);
            slot = borrowSlot();
            Mac mac = slot.initMacIfNeeded(key.blindIndexKey());
            slot.scratchDirty = Math.max(slot.scratchDirty,
                    CryptoSupport.updateBlindDomain(mac, keyRing, namespace, column, slot.scratch));
            slot.scratchDirty = Math.max(slot.scratchDirty,
                    CryptoSupport.updateMacUtf8(mac, plaintext, slot.scratch));
            mac.doFinal(slot.scratch, 0);
            int outLen = 4 + ((HMAC_SHA256_BYTES * 4 + 2) / 3);
            int outOff = HMAC_SHA256_BYTES;
            byte[] scratch = slot.scratch;
            scratch[outOff] = '~'; scratch[outOff + 1] = 'B'; scratch[outOff + 2] = '1'; scratch[outOff + 3] = ':';
            CryptoSupport.encodeBase64Url(scratch, 0, HMAC_SHA256_BYTES, scratch, outOff + 4);
            slot.scratchDirty = Math.max(slot.scratchDirty, outOff + outLen);
            return new String(scratch, outOff, outLen, StandardCharsets.US_ASCII);
        } catch (GeneralSecurityException | java.security.ProviderException failure) {
            discardBrokenSlot(slot);
            slot = null;
            throw new CacheEncryptionException(CRYPTO_FAILURE);
        } finally {
            releaseSlot(slot);
            releasePermit(permitStripe);
        }
    }

    public static final int MAX_INTENT_PARTS = 16_384;
    public static final int MAX_INTENT_BYTES = 4 * 1024 * 1024;

    /** Length framing distinguishes null/empty/delimiters. AES key ids and nonces are deliberately absent. */
    public String intentMac(String ring, String namespace, String purpose, java.util.List<String> parts) {
        CryptoSupport.name(ring);
        CryptoSupport.component(namespace, MAX_NAMESPACE_BYTES);
        CryptoSupport.name(purpose);
        if (parts == null || parts.size() > MAX_INTENT_PARTS) throw new CacheEncryptionException(FIELD_LIMIT);
        int permitStripe = acquirePermit();
        CryptoSlot slot = null;
        try {
            KeyMaterial material;
            try { material = provider.current(ring); }
            catch (RuntimeException unavailable) { throw new CacheEncryptionException(INTENT_KEY_UNAVAILABLE); }
            if (material == null || material.blindIndexKey() == null)
                throw new CacheEncryptionException(INTENT_KEY_UNAVAILABLE);
            slot = borrowSlot();
            Mac mac = slot.initMacIfNeeded(material.blindIndexKey());
            slot.scratchDirty = slot.scratch.length;
            int bytes = intentPart(mac, "cachedb:protected-intent:v1", 0, slot.scratch);
            bytes = intentPart(mac, ring, bytes, slot.scratch);
            bytes = intentPart(mac, namespace, bytes, slot.scratch);
            bytes = intentPart(mac, purpose, bytes, slot.scratch);
            intentLength(mac, parts.size(), slot.scratch);
            bytes += 4;
            for (String part : parts) bytes = intentPart(mac, part, bytes, slot.scratch);
            mac.doFinal(slot.scratch, 0);
            int outLen = 4 + ((HMAC_SHA256_BYTES * 4 + 2) / 3);
            int outOff = HMAC_SHA256_BYTES;
            byte[] scratch = slot.scratch;
            scratch[outOff] = '~'; scratch[outOff + 1] = 'I'; scratch[outOff + 2] = '1'; scratch[outOff + 3] = ':';
            CryptoSupport.encodeBase64Url(scratch, 0, HMAC_SHA256_BYTES, scratch, outOff + 4);
            return new String(scratch, outOff, outLen, StandardCharsets.US_ASCII);
        } catch (CacheEncryptionException safe) { throw safe; }
        catch (GeneralSecurityException | java.security.ProviderException unsafe) {
            discardBrokenSlot(slot);
            slot = null;
            throw new CacheEncryptionException(INTENT_KEY_UNAVAILABLE);
        } catch (RuntimeException unsafe) { throw new CacheEncryptionException(INVALID_TEXT); }
        finally {
            releaseSlot(slot);
            releasePermit(permitStripe);
        }
    }

    private static int intentPart(Mac mac, String value, int previous, byte[] scratch) {
        if (previous > MAX_INTENT_BYTES - 4) throw new CacheEncryptionException(FIELD_LIMIT);
        if (value == null) { intentLength(mac, -1, scratch); return previous + 4; }
        int length = CryptoSupport.textLength(value, MAX_INTENT_BYTES - previous - 4);
        intentLength(mac, length, scratch);
        CryptoSupport.updateMacUtf8(mac, value, scratch);
        return previous + 4 + length;
    }

    private static void intentLength(Mac mac, int value, byte[] scratch) {
        scratch[0] = (byte) (value >>> 24);
        scratch[1] = (byte) (value >>> 16);
        scratch[2] = (byte) (value >>> 8);
        scratch[3] = (byte) value;
        mac.update(scratch, 0, 4);
    }

    private int acquirePermit() {
        long tid = Thread.currentThread().threadId();
        int start = ((int) (tid ^ (tid >>> 5))) & permitStripeMask;
        int stripes = permitStripes.length;
        for (int i = 0; i < stripes; i++) {
            int idx = (start + i) & permitStripeMask;
            PaddedPermitCounter counter = permitStripes[idx];
            while (true) {
                int current = counter.permits;
                if (current >= counter.quota) {
                    break;
                }
                if (PaddedPermitCounter.PERMITS.compareAndSet(counter, current, current + 1)) {
                    return idx;
                }
            }
        }
        throw new CacheEncryptionException(SATURATED);
    }

    private void releasePermit(int stripe) {
        PaddedPermitCounter.PERMITS.getAndAdd(permitStripes[stripe], -1);
    }

    private KeyMaterial current(String ring) {
        KeyMaterial material;
        try { material = provider.current(ring); }
        catch (RuntimeException failure) { throw new CacheEncryptionException(PROVIDER_FAILURE); }
        if (material == null) throw new CacheEncryptionException(PROVIDER_FAILURE);
        return material;
    }

    private KeyMaterial byId(String ring, String id) {
        Optional<KeyMaterial> material;
        try { material = provider.byId(ring, id); }
        catch (RuntimeException failure) { throw new CacheEncryptionException(PROVIDER_FAILURE); }
        if (material == null) throw new CacheEncryptionException(PROVIDER_FAILURE);
        if (material.isEmpty()) throw new CacheEncryptionException(UNKNOWN_KEY);
        KeyMaterial resolved = material.get();
        if (resolved == null || !id.equals(resolved.keyId())) throw new CacheEncryptionException(PROVIDER_FAILURE);
        return resolved;
    }
}
