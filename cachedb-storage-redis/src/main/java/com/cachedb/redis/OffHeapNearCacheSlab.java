package com.reactor.cachedb.redis;

import com.reactor.cachedb.core.cache.OffHeapNearCacheConfig;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.StampedLock;

/**
 * Zero-GC striped native off-heap ring-slab L1 near-cache tier backed by standard Java 21
 * direct memory ({@link ByteBuffer#allocateDirect(int)}).
 *
 * <p>Architecture highlights:
 * <ul>
 *   <li><b>Zero per-entry Java heap objects:</b> Both the contiguous ring-slab payload storage
 *       and the open-addressed hash table live in native direct memory (O(1) constant Java heap
 *       footprint regardless of entry count).</li>
 *   <li><b>Lock-free optimistic reads:</b> Uses {@link StampedLock#tryOptimisticRead()} with
 *       Java 13+ absolute bulk {@link ByteBuffer#get(int, byte[], int, int)} intrinsics and
 *       strict stamp validation before returning. Zero {@code synchronized} carrier pinning on
 *       Virtual Threads.</li>
 *   <li><b>O(1) fragmentation-free eviction &amp; deletion:</b> Ring wrap-around eviction uses
 *       stored slot back-pointers and Knuth backward-shift deletion (zero tombstones, zero
 *       rehashing pauses).</li>
 * </ul>
 */
public final class OffHeapNearCacheSlab implements AutoCloseable {
    private static final int STRIPE_COUNT = 16;
    private static final int STRIPE_MASK = STRIPE_COUNT - 1;
    private static final int RECORD_HEADER_BYTES = 24;
    private static final int SLOT_BYTES = 48;
    private static final int OFF_HASH = 0;
    private static final int OFF_GEN = 8;
    private static final int OFF_EXPIRES = 16;
    private static final int OFF_SOFT_EXPIRES = 24;
    private static final int OFF_VERSION = 32;
    private static final int OFF_PHYS = 40;
    private static final int OFF_PAYLOAD_LEN = 44;
    private static final long EMPTY_HASH = 0L;
    private static final int MAX_KEY_BYTES = 4096;
    private static final int SCRATCH_BUF_SIZE = 4096;
    private static final int VT_SCRATCH_SLOTS = Math.min(
            1024, nextPowerOfTwo(Math.max(64, Runtime.getRuntime().availableProcessors() * 4)));
    private static final int VT_SCRATCH_MASK = VT_SCRATCH_SLOTS - 1;
    private static final int VT_SCRATCH_STRIDE_SHIFT = 4;
    private static final int VT_SCRATCH_PROBES = 4;
    private static final int MAX_CLOCK_PROMOTIONS_PER_PUT = 4;
    private static final java.lang.invoke.VarHandle LONG_LE =
            java.lang.invoke.MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final java.lang.invoke.VarHandle BYTE_ARRAY =
            java.lang.invoke.MethodHandles.arrayElementVarHandle(byte[].class);

    private static final class ReadScratchHolder {
        byte[] buf;
        boolean inUse;
    }

    private static final ThreadLocal<ReadScratchHolder> READ_SCRATCH =
            ThreadLocal.withInitial(ReadScratchHolder::new);
    private static final java.util.concurrent.atomic.AtomicReferenceArray<byte[]> VT_READ_SCRATCH =
            new java.util.concurrent.atomic.AtomicReferenceArray<>(VT_SCRATCH_SLOTS << VT_SCRATCH_STRIDE_SHIFT);
    private static final java.util.concurrent.atomic.AtomicLongArray VT_READ_SCRATCH_SEEDED =
            new java.util.concurrent.atomic.AtomicLongArray((VT_SCRATCH_SLOTS + 63) >>> 6);

    @FunctionalInterface
    public interface OffHeapDecoder<R> {
        R decode(byte[] payload, int offset, int length, long version, boolean softExpired);
    }

    private static int vtScratchBaseIndex() {
        long tid = Thread.currentThread().threadId();
        return (int) ((tid ^ (tid >>> 7) ^ (tid >>> 13)) & VT_SCRATCH_MASK);
    }

    private static byte[] trySeedVtScratch(int rawIdx) {
        int wordIdx = rawIdx >>> 6;
        long bit = 1L << (rawIdx & 63);
        long seen = VT_READ_SCRATCH_SEEDED.get(wordIdx);
        while ((seen & bit) == 0L) {
            if (VT_READ_SCRATCH_SEEDED.compareAndSet(wordIdx, seen, seen | bit)) {
                return new byte[SCRATCH_BUF_SIZE];
            }
            seen = VT_READ_SCRATCH_SEEDED.get(wordIdx);
        }
        return null;
    }

    public record LookupResult(byte[] payload, long expiresAtNanos, long softExpiresAtNanos, long version) {
        public boolean softExpired(long nowNanos) {
            return nowNanos - softExpiresAtNanos >= 0L;
        }
    }

    private final OffHeapNearCacheConfig config;
    private final Stripe[] stripes;
    private final LongAdder hits = new LongAdder();
    private final LongAdder misses = new LongAdder();
    private final LongAdder evictions = new LongAdder();
    private final long totalSlabCapacityBytes;
    private volatile boolean closed;

    public OffHeapNearCacheSlab(OffHeapNearCacheConfig config) {
        this.config = Objects.requireNonNull(config, "config");
        if (!config.enabled()) {
            throw new IllegalArgumentException("OffHeapNearCacheConfig must be enabled");
        }
        int perStripeMaxEntries = Math.max(16, (config.maxEntries() + STRIPE_COUNT - 1) / STRIPE_COUNT);
        int tableSlots = nextPowerOfTwo(Math.max(32, perStripeMaxEntries * 2));
        long rawPerStripeBytes = Math.max(4096L, config.maxBytes() / STRIPE_COUNT);
        // Clamp each stripe DirectByteBuffer to <= 128 MiB power-of-2 (16 * 128 MiB = 2 GiB total).
        int stripeSlabBytes = floorPowerOfTwo((int) Math.min(128L * 1024L * 1024L, rawPerStripeBytes));
        if (stripeSlabBytes < 4096) {
            stripeSlabBytes = 4096;
        }
        this.stripes = new Stripe[STRIPE_COUNT];
        for (int i = 0; i < STRIPE_COUNT; i++) {
            stripes[i] = new Stripe(perStripeMaxEntries, tableSlots, stripeSlabBytes);
        }
        this.totalSlabCapacityBytes = (long) stripeSlabBytes * STRIPE_COUNT;
    }

    public OffHeapNearCacheConfig config() {
        return config;
    }

    public long capacityBytes() {
        return totalSlabCapacityBytes;
    }

    public long hits() {
        return hits.sum();
    }

    public long misses() {
        return misses.sum();
    }

    public long evictions() {
        return evictions.sum();
    }

    public long liveEntries() {
        long sum = 0L;
        for (Stripe s : stripes) {
            sum += s.liveEntries;
        }
        return sum;
    }

    public long liveBytes() {
        long sum = 0L;
        for (Stripe s : stripes) {
            sum += s.livePayloadBytes;
        }
        return sum;
    }

    public boolean isClosed() {
        return closed;
    }

    public LookupResult lookup(String id, long minVersion, long nowNanos) {
        if (closed || id == null || id.isEmpty() || id.length() > MAX_KEY_BYTES) {
            return null;
        }
        long asciiHash = hash64Ascii(id);
        if (asciiHash != EMPTY_HASH) {
            Stripe stripe = stripeFor(asciiHash);
            LookupResult result = stripe.lookupAscii(id, asciiHash, minVersion, nowNanos);
            if (result != null) {
                hits.increment();
            } else {
                misses.increment();
            }
            return result;
        }
        byte[] keyBytes = encodeKey(id);
        return lookupBytes(keyBytes, minVersion, nowNanos);
    }

    public LookupResult lookupBytes(byte[] keyBytes, long minVersion, long nowNanos) {
        if (closed || keyBytes == null || keyBytes.length == 0 || keyBytes.length > MAX_KEY_BYTES) {
            return null;
        }
        long hash64 = hash64(keyBytes);
        Stripe stripe = stripeFor(hash64);
        LookupResult result = stripe.lookup(keyBytes, hash64, minVersion, nowNanos);
        if (result != null) {
            hits.increment();
        } else {
            misses.increment();
        }
        return result;
    }

    public <R> R lookupDecoded(String id, long minVersion, long nowNanos, OffHeapDecoder<R> decoder) {
        if (closed || id == null || id.isEmpty() || id.length() > MAX_KEY_BYTES || decoder == null) {
            return null;
        }
        long asciiHash = hash64Ascii(id);
        if (asciiHash != EMPTY_HASH) {
            Stripe stripe = stripeFor(asciiHash);
            R result = stripe.lookupDecodedAscii(id, asciiHash, minVersion, nowNanos, decoder);
            if (result != null) {
                hits.increment();
            } else {
                misses.increment();
            }
            return result;
        }
        byte[] keyBytes = encodeKey(id);
        long hash64 = hash64(keyBytes);
        Stripe stripe = stripeFor(hash64);
        R result = stripe.lookupDecodedBytes(keyBytes, hash64, minVersion, nowNanos, decoder);
        if (result != null) {
            hits.increment();
        } else {
            misses.increment();
        }
        return result;
    }

    public boolean put(String id, byte[] payload, long redisTtlMillis, long version) {
        if (closed || id == null || id.isEmpty() || id.length() > MAX_KEY_BYTES || payload == null) {
            return false;
        }
        if (redisTtlMillis == -2L || redisTtlMillis == 0L) {
            return false;
        }
        long asciiHash = hash64Ascii(id);
        if (asciiHash != EMPTY_HASH) {
            long ttlMillis = config.ttlSeconds() * 1000L;
            if (redisTtlMillis > 0L) {
                ttlMillis = Math.min(ttlMillis, redisTtlMillis);
            }
            long now = System.nanoTime();
            long expiresAt = now + ttlMillis * 1_000_000L;
            long softExpiresAt = config.softTtlSeconds() == 0
                    ? expiresAt
                    : Math.min(expiresAt, now + config.softTtlSeconds() * 1_000_000_000L);
            return stripeFor(asciiHash).putAscii(id, asciiHash, payload, expiresAt, softExpiresAt, version, evictions);
        }
        byte[] keyBytes = encodeKey(id);
        return putBytes(keyBytes, payload, redisTtlMillis, version);
    }

    public boolean putBytes(byte[] keyBytes, byte[] payload, long redisTtlMillis, long version) {
        if (closed || keyBytes == null || keyBytes.length == 0 || keyBytes.length > MAX_KEY_BYTES || payload == null) {
            return false;
        }
        if (redisTtlMillis == -2L || redisTtlMillis == 0L) {
            return false;
        }
        long ttlMillis = config.ttlSeconds() * 1000L;
        if (redisTtlMillis > 0L) {
            ttlMillis = Math.min(ttlMillis, redisTtlMillis);
        }
        long now = System.nanoTime();
        long expiresAt = now + ttlMillis * 1_000_000L;
        long softExpiresAt = config.softTtlSeconds() == 0
                ? expiresAt
                : Math.min(expiresAt, now + config.softTtlSeconds() * 1_000_000_000L);
        long hash64 = hash64(keyBytes);
        Stripe stripe = stripeFor(hash64);
        return stripe.put(keyBytes, hash64, payload, expiresAt, softExpiresAt, version, evictions);
    }

    public void invalidate(String id) {
        if (closed || id == null || id.isEmpty() || id.length() > MAX_KEY_BYTES) {
            return;
        }
        long asciiHash = hash64Ascii(id);
        if (asciiHash != EMPTY_HASH) {
            stripeFor(asciiHash).invalidateAscii(id, asciiHash);
            return;
        }
        byte[] keyBytes = encodeKey(id);
        long hash64 = hash64(keyBytes, 0, keyBytes.length);
        stripeFor(hash64).invalidate(keyBytes, 0, keyBytes.length, hash64);
    }

    /** Zero-allocation invalidation directly from a raw UTF-8 byte slice (e.g. RESP tracking key). */
    public void invalidateSlice(byte[] buf, int offset, int length) {
        if (closed || buf == null || offset < 0 || length <= 0 || length > MAX_KEY_BYTES
                || offset + length > buf.length) {
            return;
        }
        long hash64 = hash64(buf, offset, length);
        stripeFor(hash64).invalidate(buf, offset, length, hash64);
    }

    public void clear() {
        for (Stripe stripe : stripes) {
            stripe.clear();
        }
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        for (Stripe stripe : stripes) {
            stripe.close();
        }
    }

    private Stripe stripeFor(long hash64) {
        return stripes[(int) ((hash64 >>> 48) & STRIPE_MASK)];
    }

    private static byte[] encodeKey(String id) {
        int len = id.length();
        for (int i = 0; i < len; i++) {
            if (id.charAt(i) > 0x7F) {
                return id.getBytes(StandardCharsets.UTF_8);
            }
        }
        byte[] out = new byte[len];
        for (int i = 0; i < len; i++) {
            out[i] = (byte) id.charAt(i);
        }
        return out;
    }

    /**
     * Zero-allocation 64-bit hash for pure ASCII string keys; bit-identical to {@link #hash64(byte[])}.
     * Returns {@link #EMPTY_HASH} (0) if any character is non-ASCII, signalling UTF-8 fallback.
     */
    private static long hash64Ascii(String id) {
        int len = id.length();
        long h = 0x9E3779B97F4A7C15L ^ (len * 0xBF58476D1CE4E5B9L);
        int i = 0;
        for (; i + 8 <= len; i += 8) {
            char c0 = id.charAt(i), c1 = id.charAt(i + 1), c2 = id.charAt(i + 2), c3 = id.charAt(i + 3);
            char c4 = id.charAt(i + 4), c5 = id.charAt(i + 5), c6 = id.charAt(i + 6), c7 = id.charAt(i + 7);
            if (((c0 | c1 | c2 | c3 | c4 | c5 | c6 | c7) & ~0x7F) != 0) {
                return EMPTY_HASH;
            }
            long k = (long) c0
                    | ((long) c1 << 8)
                    | ((long) c2 << 16)
                    | ((long) c3 << 24)
                    | ((long) c4 << 32)
                    | ((long) c5 << 40)
                    | ((long) c6 << 48)
                    | ((long) c7 << 56);
            k *= 0xBF58476D1CE4E5B9L;
            k ^= k >>> 27;
            k *= 0x94D049BB133111EBL;
            h ^= k;
            h = Long.rotateLeft(h, 27) * 5 + 0x52DCE729L;
        }
        long tail = 0L;
        for (int shift = 0; i < len; i++, shift += 8) {
            char c = id.charAt(i);
            if (c > 0x7F) {
                return EMPTY_HASH;
            }
            tail |= (long) c << shift;
        }
        h ^= tail;
        h ^= h >>> 30;
        h *= 0xBF58476D1CE4E5B9L;
        h ^= h >>> 27;
        h *= 0x94D049BB133111EBL;
        h ^= h >>> 31;
        return h == EMPTY_HASH ? 1L : h;
    }

    private static long hash64(byte[] key) {
        return hash64(key, 0, key.length);
    }

    private static long hash64(byte[] key, int offset, int len) {
        long h = 0x9E3779B97F4A7C15L ^ (len * 0xBF58476D1CE4E5B9L);
        int i = 0;
        for (; i + 8 <= len; i += 8) {
            long k = (long) LONG_LE.get(key, offset + i);
            k *= 0xBF58476D1CE4E5B9L;
            k ^= k >>> 27;
            k *= 0x94D049BB133111EBL;
            h ^= k;
            h = Long.rotateLeft(h, 27) * 5 + 0x52DCE729L;
        }
        long tail = 0L;
        for (int shift = 0; i < len; i++, shift += 8) {
            tail |= ((long) key[offset + i] & 0xFFL) << shift;
        }
        h ^= tail;
        h ^= h >>> 30;
        h *= 0xBF58476D1CE4E5B9L;
        h ^= h >>> 27;
        h *= 0x94D049BB133111EBL;
        h ^= h >>> 31;
        return h == EMPTY_HASH ? 1L : h;
    }

    private static int align8(int n) {
        return (n + 7) & ~7;
    }

    private static int nextPowerOfTwo(int n) {
        int v = 1;
        while (v < n && v > 0) v <<= 1;
        return v > 0 ? v : (1 << 30);
    }

    private static int floorPowerOfTwo(int n) {
        return Integer.highestOneBit(Math.max(1, n));
    }

    private static final class Stripe {
        private final StampedLock lock = new StampedLock();
        private final int maxEntries;
        private final int tableSlots;
        private final int tableMask;
        private final int slabCap;
        private final int slabMask;
        private final int maxSingleRecordBytes;

        private ByteBuffer indexBuf;
        private ByteBuffer slabBuf;
        private final byte[] clockBits;
        private long headLogical;
        private long tailLogical;
        private long writeGen;
        private volatile int liveEntries;
        private volatile long livePayloadBytes;
        private volatile boolean closed;

        Stripe(int maxEntries, int tableSlots, int slabCap) {
            this.maxEntries = maxEntries;
            this.tableSlots = tableSlots;
            this.tableMask = tableSlots - 1;
            this.slabCap = slabCap;
            this.slabMask = slabCap - 1;
            // Any single record must fit well under half the stripe ring to prevent self-eviction.
            this.maxSingleRecordBytes = slabCap >>> 1;
            this.indexBuf = ByteBuffer.allocateDirect(tableSlots * SLOT_BYTES).order(ByteOrder.LITTLE_ENDIAN);
            this.slabBuf = ByteBuffer.allocateDirect(slabCap).order(ByteOrder.LITTLE_ENDIAN);
            this.clockBits = new byte[tableSlots];
        }

        private void markAccessed(int slot) {
            if ((byte) BYTE_ARRAY.getOpaque(clockBits, slot) == 0) {
                BYTE_ARRAY.setOpaque(clockBits, slot, (byte) 1);
            }
        }

        <R> R lookupDecodedAscii(String id, long hash64, long minVersion, long nowNanos, OffHeapDecoder<R> decoder) {
            ReadScratchHolder holder = null;
            int vtSlot = -1;
            byte[] scratch = null;
            if (!Thread.currentThread().isVirtual()) {
                ReadScratchHolder h = READ_SCRATCH.get();
                if (!h.inUse) {
                    h.inUse = true;
                    if (h.buf == null) h.buf = new byte[SCRATCH_BUF_SIZE];
                    holder = h;
                    scratch = h.buf;
                }
            } else {
                int base = vtScratchBaseIndex();
                for (int probe = 0; probe < VT_SCRATCH_PROBES; probe++) {
                    int rawIdx = (base + probe) & VT_SCRATCH_MASK;
                    int s = rawIdx << VT_SCRATCH_STRIDE_SHIFT;
                    byte[] p = VT_READ_SCRATCH.getOpaque(s) != null ? VT_READ_SCRATCH.getAndSet(s, null) : null;
                    if (p == null) p = trySeedVtScratch(rawIdx);
                    if (p != null) {
                        vtSlot = s;
                        scratch = p;
                        break;
                    }
                }
            }
            try {
                int payloadLen = -1;
                long version = 0L;
                long softExpiresAt = 0L;
                byte[] activeBuf = scratch;
                boolean hit = false;

                long stamp = lock.tryOptimisticRead();
                if (stamp != 0L) {
                    ByteBuffer idx = this.indexBuf;
                    ByteBuffer slab = this.slabBuf;
                    if (idx != null && slab != null && !closed) {
                        int keyLen = id.length();
                        int slot = (int) hash64 & tableMask;
                        int probes = 0;
                        while (probes < tableSlots) {
                            int slotOff = slot * SLOT_BYTES;
                            long h = idx.getLong(slotOff + OFF_HASH);
                            if (h == EMPTY_HASH) break;
                            if (h == hash64) {
                                long gen = idx.getLong(slotOff + OFF_GEN);
                                long expiresAt = idx.getLong(slotOff + OFF_EXPIRES);
                                long softExp = idx.getLong(slotOff + OFF_SOFT_EXPIRES);
                                long ver = idx.getLong(slotOff + OFF_VERSION);
                                int physOff = idx.getInt(slotOff + OFF_PHYS);
                                int pLen = idx.getInt(slotOff + OFF_PAYLOAD_LEN);
                                if (!lock.validate(stamp)) {
                                    break;
                                }
                                if (physOff >= 0 && pLen >= 0 && physOff + RECORD_HEADER_BYTES <= slabCap) {
                                    int storedKeyLen = slab.getInt(physOff + 8);
                                    int storedPayloadLen = slab.getInt(physOff + 12);
                                    long storedGen = slab.getLong(physOff + 16);
                                    if (storedGen == gen && storedKeyLen == keyLen && storedPayloadLen == pLen) {
                                        int keyOff = physOff + RECORD_HEADER_BYTES;
                                        int payloadOff = keyOff + storedKeyLen;
                                        if (payloadOff + pLen <= slabCap && keysEqualAscii(slab, keyOff, id)) {
                                            if (nowNanos - expiresAt >= 0L || ver < minVersion) {
                                                if (lock.validate(stamp)) return null;
                                                break;
                                            }
                                            byte[] target = (activeBuf != null && pLen <= activeBuf.length)
                                                    ? activeBuf : new byte[pLen];
                                            if (pLen > 0) {
                                                slab.get(payloadOff, target, 0, pLen);
                                            }
                                            if (lock.validate(stamp)) {
                                                activeBuf = target;
                                                payloadLen = pLen;
                                                version = ver;
                                                softExpiresAt = softExp;
                                                hit = true;
                                                markAccessed(slot);
                                            }
                                            break;
                                        }
                                    }
                                }
                            }
                            slot = (slot + 1) & tableMask;
                            probes++;
                        }
                        if (!hit && lock.validate(stamp)) {
                            return null;
                        }
                    }
                }
                if (!hit) {
                    long readStamp = lock.readLock();
                    try {
                        if (closed || indexBuf == null || slabBuf == null) return null;
                        int keyLen = id.length();
                        int slot = (int) hash64 & tableMask;
                        int probes = 0;
                        while (probes < tableSlots) {
                            int slotOff = slot * SLOT_BYTES;
                            long h = indexBuf.getLong(slotOff + OFF_HASH);
                            if (h == EMPTY_HASH) return null;
                            if (h == hash64) {
                                long gen = indexBuf.getLong(slotOff + OFF_GEN);
                                long expiresAt = indexBuf.getLong(slotOff + OFF_EXPIRES);
                                long softExp = indexBuf.getLong(slotOff + OFF_SOFT_EXPIRES);
                                long ver = indexBuf.getLong(slotOff + OFF_VERSION);
                                int physOff = indexBuf.getInt(slotOff + OFF_PHYS);
                                int pLen = indexBuf.getInt(slotOff + OFF_PAYLOAD_LEN);
                                if (physOff >= 0 && pLen >= 0 && physOff + RECORD_HEADER_BYTES <= slabCap) {
                                    int storedKeyLen = slabBuf.getInt(physOff + 8);
                                    int storedPayloadLen = slabBuf.getInt(physOff + 12);
                                    long storedGen = slabBuf.getLong(physOff + 16);
                                    if (storedGen == gen && storedKeyLen == keyLen && storedPayloadLen == pLen) {
                                        int keyOff = physOff + RECORD_HEADER_BYTES;
                                        int payloadOff = keyOff + storedKeyLen;
                                        if (payloadOff + pLen <= slabCap && keysEqualAscii(slabBuf, keyOff, id)) {
                                            if (nowNanos - expiresAt >= 0L || ver < minVersion) return null;
                                            byte[] target = (activeBuf != null && pLen <= activeBuf.length)
                                                    ? activeBuf : new byte[pLen];
                                            if (pLen > 0) {
                                                slabBuf.get(payloadOff, target, 0, pLen);
                                            }
                                            activeBuf = target;
                                            payloadLen = pLen;
                                            version = ver;
                                            softExpiresAt = softExp;
                                            hit = true;
                                            markAccessed(slot);
                                            break;
                                        }
                                    }
                                }
                            }
                            slot = (slot + 1) & tableMask;
                            probes++;
                        }
                    } finally {
                        lock.unlockRead(readStamp);
                    }
                }
                if (!hit) return null;
                return decoder.decode(activeBuf, 0, payloadLen, version, nowNanos - softExpiresAt >= 0L);
            } finally {
                if (holder != null) {
                    holder.inUse = false;
                } else if (vtSlot >= 0 && scratch != null) {
                    VT_READ_SCRATCH.lazySet(vtSlot, scratch);
                }
            }
        }

        <R> R lookupDecodedBytes(byte[] keyBytes, long hash64, long minVersion, long nowNanos, OffHeapDecoder<R> decoder) {
            LookupResult res = lookup(keyBytes, hash64, minVersion, nowNanos);
            if (res == null) return null;
            return decoder.decode(res.payload(), 0, res.payload().length, res.version(), res.softExpired(nowNanos));
        }

        LookupResult lookupAscii(String id, long hash64, long minVersion, long nowNanos) {
            long stamp = lock.tryOptimisticRead();
            if (stamp != 0L) {
                ByteBuffer idx = this.indexBuf;
                ByteBuffer slab = this.slabBuf;
                if (idx != null && slab != null && !closed) {
                    LookupResult res = readUnderStampAscii(idx, slab, id, hash64, minVersion, nowNanos, stamp, true);
                    if (lock.validate(stamp)) {
                        return res;
                    }
                }
            }
            long readStamp = lock.readLock();
            try {
                if (closed || indexBuf == null || slabBuf == null) {
                    return null;
                }
                return readUnderStampAscii(indexBuf, slabBuf, id, hash64, minVersion, nowNanos, readStamp, false);
            } finally {
                lock.unlockRead(readStamp);
            }
        }

        private LookupResult readUnderStampAscii(
                ByteBuffer idx,
                ByteBuffer slab,
                String id,
                long hash64,
                long minVersion,
                long nowNanos,
                long stamp,
                boolean optimistic) {
            int keyLen = id.length();
            int slot = (int) hash64 & tableMask;
            int probes = 0;
            while (probes < tableSlots) {
                int slotOff = slot * SLOT_BYTES;
                long h = idx.getLong(slotOff + OFF_HASH);
                if (h == EMPTY_HASH) {
                    return null;
                }
                if (h == hash64) {
                    long gen = idx.getLong(slotOff + OFF_GEN);
                    long expiresAt = idx.getLong(slotOff + OFF_EXPIRES);
                    long softExpiresAt = idx.getLong(slotOff + OFF_SOFT_EXPIRES);
                    long version = idx.getLong(slotOff + OFF_VERSION);
                    int physOff = idx.getInt(slotOff + OFF_PHYS);
                    int payloadLen = idx.getInt(slotOff + OFF_PAYLOAD_LEN);
                    if (optimistic && !lock.validate(stamp)) {
                        return null;
                    }
                    if (physOff < 0 || payloadLen < 0 || physOff + RECORD_HEADER_BYTES > slabCap) {
                        return null;
                    }
                    int storedKeyLen = slab.getInt(physOff + 8);
                    int storedPayloadLen = slab.getInt(physOff + 12);
                    long storedGen = slab.getLong(physOff + 16);
                    if (storedGen == gen && storedKeyLen == keyLen && storedPayloadLen == payloadLen) {
                        int keyOff = physOff + RECORD_HEADER_BYTES;
                        int payloadOff = keyOff + storedKeyLen;
                        if (payloadOff + payloadLen <= slabCap && keysEqualAscii(slab, keyOff, id)) {
                            if (nowNanos - expiresAt >= 0L || version < minVersion) {
                                return null;
                            }
                            byte[] out = new byte[payloadLen];
                            if (payloadLen > 0) {
                                slab.get(payloadOff, out, 0, payloadLen);
                            }
                            markAccessed(slot);
                            return new LookupResult(out, expiresAt, softExpiresAt, version);
                        }
                    }
                }
                slot = (slot + 1) & tableMask;
                probes++;
            }
            return null;
        }

        private static boolean keysEqualAscii(ByteBuffer slab, int offset, String expected) {
            int len = expected.length();
            int i = 0;
            for (; i + 8 <= len; i += 8) {
                long s = slab.getLong(offset + i);
                long e = (long) expected.charAt(i)
                        | ((long) expected.charAt(i + 1) << 8)
                        | ((long) expected.charAt(i + 2) << 16)
                        | ((long) expected.charAt(i + 3) << 24)
                        | ((long) expected.charAt(i + 4) << 32)
                        | ((long) expected.charAt(i + 5) << 40)
                        | ((long) expected.charAt(i + 6) << 48)
                        | ((long) expected.charAt(i + 7) << 56);
                if (s != e) return false;
            }
            for (; i < len; i++) {
                if ((slab.get(offset + i) & 0xFF) != expected.charAt(i)) return false;
            }
            return true;
        }

        private boolean optimisticallyAbsent(long hash64) {
            if (liveEntries == 0) {
                return true;
            }
            long opt = lock.tryOptimisticRead();
            if (opt == 0L) {
                return false;
            }
            ByteBuffer idx = this.indexBuf;
            if (idx == null || closed) {
                return true;
            }
            int slot = (int) hash64 & tableMask;
            int probes = 0;
            while (probes < tableSlots) {
                long h = idx.getLong(slot * SLOT_BYTES + OFF_HASH);
                if (h == EMPTY_HASH) {
                    return lock.validate(opt);
                }
                if (h == hash64) {
                    return false;
                }
                slot = (slot + 1) & tableMask;
                probes++;
            }
            return lock.validate(opt);
        }

        void invalidateAscii(String id, long hash64) {
            if (optimisticallyAbsent(hash64)) {
                return;
            }
            long stamp = lock.writeLock();
            try {
                if (closed || indexBuf == null || slabBuf == null) {
                    return;
                }
                int slot = findSlotLockedAscii(id, hash64);
                if (slot >= 0) {
                    int oldPayloadLen = indexBuf.getInt(slot * SLOT_BYTES + OFF_PAYLOAD_LEN);
                    deleteSlotBackwardShiftLocked(slot);
                    liveEntries--;
                    livePayloadBytes -= oldPayloadLen;
                }
            } finally {
                lock.unlockWrite(stamp);
            }
        }

        private int findSlotLockedAscii(String id, long hash64) {
            int keyLen = id.length();
            int slot = (int) hash64 & tableMask;
            int probes = 0;
            while (probes < tableSlots) {
                int slotOff = slot * SLOT_BYTES;
                long h = indexBuf.getLong(slotOff + OFF_HASH);
                if (h == EMPTY_HASH) {
                    return -1;
                }
                if (h == hash64) {
                    int physOff = indexBuf.getInt(slotOff + OFF_PHYS);
                    int storedKeyLen = slabBuf.getInt(physOff + 8);
                    long storedGen = slabBuf.getLong(physOff + 16);
                    long gen = indexBuf.getLong(slotOff + OFF_GEN);
                    if (storedGen == gen && storedKeyLen == keyLen
                            && keysEqualAscii(slabBuf, physOff + RECORD_HEADER_BYTES, id)) {
                        return slot;
                    }
                }
                slot = (slot + 1) & tableMask;
                probes++;
            }
            return -1;
        }

        LookupResult lookup(byte[] keyBytes, long hash64, long minVersion, long nowNanos) {
            // Fast path: 100% lock-free optimistic read using StampedLock + direct absolute reads.
            long stamp = lock.tryOptimisticRead();
            if (stamp != 0L) {
                ByteBuffer idx = this.indexBuf;
                ByteBuffer slab = this.slabBuf;
                if (idx != null && slab != null && !closed) {
                    LookupResult res = readUnderStamp(idx, slab, keyBytes, hash64, minVersion, nowNanos, stamp, true);
                    if (lock.validate(stamp)) {
                        return res;
                    }
                }
            }
            // Fallback: brief shared read lock when a concurrent writer overlapped the read.
            long readStamp = lock.readLock();
            try {
                if (closed || indexBuf == null || slabBuf == null) {
                    return null;
                }
                return readUnderStamp(indexBuf, slabBuf, keyBytes, hash64, minVersion, nowNanos, readStamp, false);
            } finally {
                lock.unlockRead(readStamp);
            }
        }

        private LookupResult readUnderStamp(
                ByteBuffer idx,
                ByteBuffer slab,
                byte[] keyBytes,
                long hash64,
                long minVersion,
                long nowNanos,
                long stamp,
                boolean optimistic) {
            int slot = (int) hash64 & tableMask;
            int probes = 0;
            while (probes < tableSlots) {
                int slotOff = slot * SLOT_BYTES;
                long h = idx.getLong(slotOff + OFF_HASH);
                if (h == EMPTY_HASH) {
                    return null;
                }
                if (h == hash64) {
                    long gen = idx.getLong(slotOff + OFF_GEN);
                    long expiresAt = idx.getLong(slotOff + OFF_EXPIRES);
                    long softExpiresAt = idx.getLong(slotOff + OFF_SOFT_EXPIRES);
                    long version = idx.getLong(slotOff + OFF_VERSION);
                    int physOff = idx.getInt(slotOff + OFF_PHYS);
                    int payloadLen = idx.getInt(slotOff + OFF_PAYLOAD_LEN);
                    if (optimistic && !lock.validate(stamp)) {
                        return null;
                    }
                    if (physOff < 0 || payloadLen < 0 || physOff + RECORD_HEADER_BYTES > slabCap) {
                        return null;
                    }
                    int storedKeyLen = slab.getInt(physOff + 8);
                    int storedPayloadLen = slab.getInt(physOff + 12);
                    long storedGen = slab.getLong(physOff + 16);
                    if (storedGen == gen && storedKeyLen == keyBytes.length && storedPayloadLen == payloadLen) {
                        int keyOff = physOff + RECORD_HEADER_BYTES;
                        int payloadOff = keyOff + storedKeyLen;
                        if (payloadOff + payloadLen <= slabCap && keysEqual(slab, keyOff, keyBytes)) {
                            if (nowNanos - expiresAt >= 0L || version < minVersion) {
                                return null;
                            }
                            byte[] out = new byte[payloadLen];
                            if (payloadLen > 0) {
                                slab.get(payloadOff, out, 0, payloadLen);
                            }
                            markAccessed(slot);
                            return new LookupResult(out, expiresAt, softExpiresAt, version);
                        }
                    }
                }
                slot = (slot + 1) & tableMask;
                probes++;
            }
            return null;
        }

        private static boolean keysEqual(ByteBuffer slab, int offset, byte[] expected) {
            return keysEqualSlice(slab, offset, expected, 0, expected.length);
        }

        private static boolean keysEqualSlice(
                ByteBuffer slab, int slabOff, byte[] expected, int expOff, int len) {
            int i = 0;
            for (; i + 8 <= len; i += 8) {
                if (slab.getLong(slabOff + i) != (long) LONG_LE.get(expected, expOff + i)) return false;
            }
            for (; i < len; i++) {
                if (slab.get(slabOff + i) != expected[expOff + i]) return false;
            }
            return true;
        }

        boolean putAscii(
                String id,
                long hash64,
                byte[] payload,
                long expiresAt,
                long softExpiresAt,
                long version,
                LongAdder evictions) {
            int keyLen = id.length();
            int recordLen = align8(RECORD_HEADER_BYTES + keyLen + payload.length);
            if (recordLen > maxSingleRecordBytes) {
                return false;
            }
            long stamp = lock.writeLock();
            try {
                if (closed || indexBuf == null || slabBuf == null) {
                    return false;
                }
                int existingSlot = findSlotLockedAscii(id, hash64);
                if (existingSlot >= 0) {
                    long existingVer = indexBuf.getLong(existingSlot * SLOT_BYTES + OFF_VERSION);
                    if (existingVer > version) {
                        return false;
                    }
                    int oldPayloadLen = indexBuf.getInt(existingSlot * SLOT_BYTES + OFF_PAYLOAD_LEN);
                    deleteSlotBackwardShiftLocked(existingSlot);
                    liveEntries--;
                    livePayloadBytes -= oldPayloadLen;
                }
                int clockPromotions = 0;
                while (liveEntries >= maxEntries && tailLogical < headLogical) {
                    if (evictOneFromTailLocked(evictions, clockPromotions < MAX_CLOCK_PROMOTIONS_PER_PUT)) {
                        clockPromotions++;
                    }
                }
                int headPhys = (int) (headLogical & slabMask);
                int remainingAtEnd = slabCap - headPhys;
                if (recordLen > remainingAtEnd) {
                    clockPromotions = ensureRingSpaceLocked(remainingAtEnd, evictions, clockPromotions);
                    slabBuf.putInt(headPhys, -remainingAtEnd);
                    headLogical += remainingAtEnd;
                    headPhys = 0;
                }
                ensureRingSpaceLocked(recordLen, evictions, clockPromotions);
                while (liveEntries >= maxEntries && tailLogical < headLogical) {
                    evictOneFromTailLocked(evictions, false);
                }
                headPhys = (int) (headLogical & slabMask);
                if (recordLen > slabCap - headPhys) {
                    int rem = slabCap - headPhys;
                    ensureRingSpaceLocked(rem, evictions, MAX_CLOCK_PROMOTIONS_PER_PUT);
                    slabBuf.putInt(headPhys, -rem);
                    headLogical += rem;
                    headPhys = 0;
                    ensureRingSpaceLocked(recordLen, evictions, MAX_CLOCK_PROMOTIONS_PER_PUT);
                }
                int targetSlot = findEmptySlotLocked(hash64);
                if (targetSlot < 0) {
                    return false;
                }
                long gen = ++writeGen;
                slabBuf.putInt(headPhys, recordLen);
                slabBuf.putInt(headPhys + 4, targetSlot);
                slabBuf.putInt(headPhys + 8, keyLen);
                slabBuf.putInt(headPhys + 12, payload.length);
                slabBuf.putLong(headPhys + 16, gen);
                int keyOff = headPhys + RECORD_HEADER_BYTES;
                int i = 0;
                for (; i + 8 <= keyLen; i += 8) {
                    long word = (long) id.charAt(i)
                            | ((long) id.charAt(i + 1) << 8)
                            | ((long) id.charAt(i + 2) << 16)
                            | ((long) id.charAt(i + 3) << 24)
                            | ((long) id.charAt(i + 4) << 32)
                            | ((long) id.charAt(i + 5) << 40)
                            | ((long) id.charAt(i + 6) << 48)
                            | ((long) id.charAt(i + 7) << 56);
                    slabBuf.putLong(keyOff + i, word);
                }
                for (; i < keyLen; i++) {
                    slabBuf.put(keyOff + i, (byte) id.charAt(i));
                }
                if (payload.length > 0) {
                    slabBuf.put(keyOff + keyLen, payload, 0, payload.length);
                }
                headLogical += recordLen;
                int slotOff = targetSlot * SLOT_BYTES;
                indexBuf.putLong(slotOff + OFF_HASH, hash64);
                indexBuf.putLong(slotOff + OFF_GEN, gen);
                indexBuf.putLong(slotOff + OFF_EXPIRES, expiresAt);
                indexBuf.putLong(slotOff + OFF_SOFT_EXPIRES, softExpiresAt);
                indexBuf.putLong(slotOff + OFF_VERSION, version);
                indexBuf.putInt(slotOff + OFF_PHYS, headPhys);
                indexBuf.putInt(slotOff + OFF_PAYLOAD_LEN, payload.length);
                BYTE_ARRAY.setOpaque(clockBits, targetSlot, (byte) 0);
                liveEntries++;
                livePayloadBytes += payload.length;
                return true;
            } finally {
                lock.unlockWrite(stamp);
            }
        }

        boolean put(
                byte[] keyBytes,
                long hash64,
                byte[] payload,
                long expiresAt,
                long softExpiresAt,
                long version,
                LongAdder evictions) {
            int recordLen = align8(RECORD_HEADER_BYTES + keyBytes.length + payload.length);
            if (recordLen > maxSingleRecordBytes) {
                return false;
            }
            long stamp = lock.writeLock();
            try {
                if (closed || indexBuf == null || slabBuf == null) {
                    return false;
                }
                // Check existing entry: enforce monotonic version guard and reclaim old table slot.
                int existingSlot = findSlotLocked(keyBytes, 0, keyBytes.length, hash64);
                if (existingSlot >= 0) {
                    long existingVer = indexBuf.getLong(existingSlot * SLOT_BYTES + OFF_VERSION);
                    if (existingVer > version) {
                        return false;
                    }
                    int oldPayloadLen = indexBuf.getInt(existingSlot * SLOT_BYTES + OFF_PAYLOAD_LEN);
                    deleteSlotBackwardShiftLocked(existingSlot);
                    liveEntries--;
                    livePayloadBytes -= oldPayloadLen;
                }

                // Enforce maxEntries cap via ring-tail eviction before inserting.
                int clockPromotions = 0;
                while (liveEntries >= maxEntries && tailLogical < headLogical) {
                    if (evictOneFromTailLocked(evictions, clockPromotions < MAX_CLOCK_PROMOTIONS_PER_PUT)) {
                        clockPromotions++;
                    }
                }

                // Wrap ring cleanly if contiguous space at end of physical buffer is insufficient.
                int headPhys = (int) (headLogical & slabMask);
                int remainingAtEnd = slabCap - headPhys;
                if (recordLen > remainingAtEnd) {
                    clockPromotions = ensureRingSpaceLocked(remainingAtEnd, evictions, clockPromotions);
                    // Write negative sentinel length so tail evictor skips straight to offset 0.
                    slabBuf.putInt(headPhys, -remainingAtEnd);
                    headLogical += remainingAtEnd;
                    headPhys = 0;
                }

                ensureRingSpaceLocked(recordLen, evictions, clockPromotions);
                // Re-check maxEntries in case space check didn't evict enough slots
                while (liveEntries >= maxEntries && tailLogical < headLogical) {
                    evictOneFromTailLocked(evictions, false);
                }
                headPhys = (int) (headLogical & slabMask);
                if (recordLen > slabCap - headPhys) {
                    int rem = slabCap - headPhys;
                    ensureRingSpaceLocked(rem, evictions, MAX_CLOCK_PROMOTIONS_PER_PUT);
                    slabBuf.putInt(headPhys, -rem);
                    headLogical += rem;
                    headPhys = 0;
                    ensureRingSpaceLocked(recordLen, evictions, MAX_CLOCK_PROMOTIONS_PER_PUT);
                }

                int targetSlot = findEmptySlotLocked(hash64);
                if (targetSlot < 0) {
                    return false;
                }

                long gen = ++writeGen;
                // Write contiguous record into native ring slab.
                slabBuf.putInt(headPhys, recordLen);
                slabBuf.putInt(headPhys + 4, targetSlot);
                slabBuf.putInt(headPhys + 8, keyBytes.length);
                slabBuf.putInt(headPhys + 12, payload.length);
                slabBuf.putLong(headPhys + 16, gen);
                int keyOff = headPhys + RECORD_HEADER_BYTES;
                slabBuf.put(keyOff, keyBytes, 0, keyBytes.length);
                if (payload.length > 0) {
                    slabBuf.put(keyOff + keyBytes.length, payload, 0, payload.length);
                }
                headLogical += recordLen;

                // Publish hash-table slot pointing to this record.
                int slotOff = targetSlot * SLOT_BYTES;
                indexBuf.putLong(slotOff + OFF_HASH, hash64);
                indexBuf.putLong(slotOff + OFF_GEN, gen);
                indexBuf.putLong(slotOff + OFF_EXPIRES, expiresAt);
                indexBuf.putLong(slotOff + OFF_SOFT_EXPIRES, softExpiresAt);
                indexBuf.putLong(slotOff + OFF_VERSION, version);
                indexBuf.putInt(slotOff + OFF_PHYS, headPhys);
                indexBuf.putInt(slotOff + OFF_PAYLOAD_LEN, payload.length);
                BYTE_ARRAY.setOpaque(clockBits, targetSlot, (byte) 0);

                liveEntries++;
                livePayloadBytes += payload.length;
                return true;
            } finally {
                lock.unlockWrite(stamp);
            }
        }

        void invalidate(byte[] keyBytes, int offset, int length, long hash64) {
            if (optimisticallyAbsent(hash64)) {
                return;
            }
            long stamp = lock.writeLock();
            try {
                if (closed || indexBuf == null || slabBuf == null) {
                    return;
                }
                int slot = findSlotLocked(keyBytes, offset, length, hash64);
                if (slot >= 0) {
                    int oldPayloadLen = indexBuf.getInt(slot * SLOT_BYTES + OFF_PAYLOAD_LEN);
                    deleteSlotBackwardShiftLocked(slot);
                    liveEntries--;
                    livePayloadBytes -= oldPayloadLen;
                }
            } finally {
                lock.unlockWrite(stamp);
            }
        }

        void clear() {
            long stamp = lock.writeLock();
            try {
                if (closed || indexBuf == null) {
                    return;
                }
                for (int s = 0; s < tableSlots; s++) {
                    indexBuf.putLong(s * SLOT_BYTES + OFF_HASH, EMPTY_HASH);
                    clockBits[s] = 0;
                }
                headLogical = 0L;
                tailLogical = 0L;
                liveEntries = 0;
                livePayloadBytes = 0L;
            } finally {
                lock.unlockWrite(stamp);
            }
        }

        void close() {
            long stamp = lock.writeLock();
            try {
                closed = true;
                indexBuf = null;
                slabBuf = null;
                liveEntries = 0;
                livePayloadBytes = 0L;
            } finally {
                lock.unlockWrite(stamp);
            }
        }

        private int ensureRingSpaceLocked(int neededBytes, LongAdder evictions, int clockPromotions) {
            while ((headLogical + neededBytes) - tailLogical > slabCap && tailLogical < headLogical) {
                boolean allowSecondChance = clockPromotions < MAX_CLOCK_PROMOTIONS_PER_PUT;
                if (evictOneFromTailLocked(evictions, allowSecondChance)) {
                    clockPromotions++;
                }
            }
            return clockPromotions;
        }

        /** Returns {@code true} if the tail record received a CLOCK second-chance promotion instead of eviction. */
        private boolean evictOneFromTailLocked(LongAdder evictions, boolean allowSecondChance) {
            int tailPhys = (int) (tailLogical & slabMask);
            int recLen = slabBuf.getInt(tailPhys);
            if (recLen < 0) {
                tailLogical += (-recLen);
                return false;
            }
            if (recLen == 0) {
                // Defensive guard against unexpected empty tail state.
                tailLogical = headLogical;
                return false;
            }
            int slot = slabBuf.getInt(tailPhys + 4);
            long recGen = slabBuf.getLong(tailPhys + 16);
            if (slot >= 0 && slot < tableSlots) {
                int slotOff = slot * SLOT_BYTES;
                if (indexBuf.getLong(slotOff + OFF_HASH) != EMPTY_HASH
                        && indexBuf.getLong(slotOff + OFF_GEN) == recGen) {
                    if (allowSecondChance && (byte) BYTE_ARRAY.getOpaque(clockBits, slot) != 0) {
                        int headPhys = (int) (headLogical & slabMask);
                        boolean fitsWithoutWrap = recLen <= slabCap - headPhys;
                        if (fitsWithoutWrap) {
                            BYTE_ARRAY.setOpaque(clockBits, slot, (byte) 0);
                            long newGen = ++writeGen;
                            if (headPhys == tailPhys) {
                                // Ring is full and record already sits at headPhys: logical O(1) zero-copy promotion.
                                slabBuf.putLong(headPhys + 16, newGen);
                            } else if ((headLogical - tailLogical) + recLen <= slabCap) {
                                // Non-overlapping region: direct native-to-native bulk copy.
                                slabBuf.put(headPhys, slabBuf, tailPhys, recLen);
                                slabBuf.putLong(headPhys + 16, newGen);
                            } else {
                                // Partial overlap with tail region being vacated: stage through bounded array.
                                byte[] staged = new byte[recLen];
                                slabBuf.get(tailPhys, staged, 0, recLen);
                                slabBuf.put(headPhys, staged, 0, recLen);
                                slabBuf.putLong(headPhys + 16, newGen);
                            }
                            indexBuf.putLong(slotOff + OFF_GEN, newGen);
                            indexBuf.putInt(slotOff + OFF_PHYS, headPhys);
                            headLogical += recLen;
                            tailLogical += recLen;
                            return true;
                        }
                    }
                    int oldPayloadLen = indexBuf.getInt(slotOff + OFF_PAYLOAD_LEN);
                    deleteSlotBackwardShiftLocked(slot);
                    liveEntries--;
                    livePayloadBytes -= oldPayloadLen;
                    evictions.increment();
                }
            }
            tailLogical += recLen;
            return false;
        }

        private int findSlotLocked(byte[] keyBytes, int offset, int length, long hash64) {
            int slot = (int) hash64 & tableMask;
            for (int probes = 0; probes < tableSlots; probes++) {
                int slotOff = slot * SLOT_BYTES;
                long h = indexBuf.getLong(slotOff + OFF_HASH);
                if (h == EMPTY_HASH) {
                    return -1;
                }
                if (h == hash64) {
                    int physOff = indexBuf.getInt(slotOff + OFF_PHYS);
                    int storedKeyLen = slabBuf.getInt(physOff + 8);
                    if (storedKeyLen == length
                            && keysEqualSlice(slabBuf, physOff + RECORD_HEADER_BYTES, keyBytes, offset, length)) {
                        return slot;
                    }
                }
                slot = (slot + 1) & tableMask;
            }
            return -1;
        }

        private int findEmptySlotLocked(long hash64) {
            int slot = (int) hash64 & tableMask;
            for (int probes = 0; probes < tableSlots; probes++) {
                if (indexBuf.getLong(slot * SLOT_BYTES + OFF_HASH) == EMPTY_HASH) {
                    return slot;
                }
                slot = (slot + 1) & tableMask;
            }
            return -1;
        }

        /** Knuth Algorithm R backward-shift deletion: zero tombstones, zero rehashing. */
        private void deleteSlotBackwardShiftLocked(int hole) {
            int cur = hole;
            int probe = (cur + 1) & tableMask;
            while (true) {
                int probeOff = probe * SLOT_BYTES;
                long nextHash = indexBuf.getLong(probeOff + OFF_HASH);
                if (nextHash == EMPTY_HASH) {
                    indexBuf.putLong(cur * SLOT_BYTES + OFF_HASH, EMPTY_HASH);
                    BYTE_ARRAY.setOpaque(clockBits, cur, (byte) 0);
                    break;
                }
                int ideal = (int) nextHash & tableMask;
                if (((probe - ideal) & tableMask) >= ((probe - cur) & tableMask)) {
                    int curOff = cur * SLOT_BYTES;
                    indexBuf.putLong(curOff + OFF_HASH, nextHash);
                    indexBuf.putLong(curOff + OFF_GEN, indexBuf.getLong(probeOff + OFF_GEN));
                    indexBuf.putLong(curOff + OFF_EXPIRES, indexBuf.getLong(probeOff + OFF_EXPIRES));
                    indexBuf.putLong(curOff + OFF_SOFT_EXPIRES, indexBuf.getLong(probeOff + OFF_SOFT_EXPIRES));
                    indexBuf.putLong(curOff + OFF_VERSION, indexBuf.getLong(probeOff + OFF_VERSION));
                    int movedPhysOff = indexBuf.getInt(probeOff + OFF_PHYS);
                    indexBuf.putInt(curOff + OFF_PHYS, movedPhysOff);
                    indexBuf.putInt(curOff + OFF_PAYLOAD_LEN, indexBuf.getInt(probeOff + OFF_PAYLOAD_LEN));
                    BYTE_ARRAY.setOpaque(clockBits, cur, (byte) BYTE_ARRAY.getOpaque(clockBits, probe));
                    // Keep ring-slab back-pointer synchronized with the shifted hash-table slot.
                    slabBuf.putInt(movedPhysOff + 4, cur);
                    cur = probe;
                }
                probe = (probe + 1) & tableMask;
            }
        }
    }
}
