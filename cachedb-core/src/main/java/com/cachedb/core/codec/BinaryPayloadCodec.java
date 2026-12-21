package com.reactor.cachedb.core.codec;

import com.reactor.cachedb.core.exception.CacheCodecException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.UUID;

/**
 * Clean-break v0.20 schema-ordinal binary wire protocol ({@code BINARY_V2}).
 *
 * <p>Layout: {@code [0xCB, 0x02, varint(fieldCount), presenceBitset(ceil(fieldCount/8)), fields...]}.
 * Eliminates per-row ASCII column-name repetition, {@code String.substring} allocations,
 * {@code String.valueOf} formatting, and ISO-8601 / decimal text parsing on the Redis hot path.
 */
public final class BinaryPayloadCodec {
    public static final byte MAGIC_0 = (byte) 0xCB;
    public static final byte VERSION_2 = (byte) 0x02;
    public static final byte VERSION_3_ENVELOPE = (byte) 0x03;
    public static final byte VERSION_4_TYPED = (byte) 0x04;
    public static final String STRING_HEADER = "~B2:";
    public static final String TYPED_STRING_HEADER = "~B3:";
    public static final int MAX_FIELDS = 4096;
    public static final int MAX_WIRE_BYTES = PayloadCompressionCodec.MAX_PAYLOAD_BYTES;

    private static final int POOLED_BYTE_BUF_SIZE = 4096;
    private static final int POOLED_CHAR_BUF_SIZE = 4096;
    private static final int VT_POOL_SLOTS = 64;
    private static final int VT_POOL_MASK = VT_POOL_SLOTS - 1;
    // 16-reference stride (>= 64 bytes) prevents cross-core L1 cache-line false sharing.
    private static final int VT_POOL_STRIDE_SHIFT = 4;

    private static final class ScratchHolder {
        byte[] byteBuf;
        boolean byteInUse;
        char[] charBuf;
        boolean charInUse;
    }

    private static final ThreadLocal<ScratchHolder> SCRATCH = ThreadLocal.withInitial(ScratchHolder::new);
    private static final java.util.concurrent.atomic.AtomicReferenceArray<byte[]> VT_BYTE_POOL =
            new java.util.concurrent.atomic.AtomicReferenceArray<>(VT_POOL_SLOTS << VT_POOL_STRIDE_SHIFT);
    private static final java.util.concurrent.atomic.AtomicReferenceArray<char[]> VT_CHAR_POOL =
            new java.util.concurrent.atomic.AtomicReferenceArray<>(VT_POOL_SLOTS << VT_POOL_STRIDE_SHIFT);
    private static final java.util.concurrent.atomic.AtomicLong VT_BYTE_SEEDED =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong VT_CHAR_SEEDED =
            new java.util.concurrent.atomic.AtomicLong();

    private static int vtStripe() {
        long tid = Thread.currentThread().threadId();
        return ((int) ((tid ^ (tid >>> 6)) & VT_POOL_MASK)) << VT_POOL_STRIDE_SHIFT;
    }

    private static int vtNextStripe(int slot) {
        return (((slot >>> VT_POOL_STRIDE_SHIFT) + 1) & VT_POOL_MASK) << VT_POOL_STRIDE_SHIFT;
    }

    private static byte[] trySeedVtByteSlot(int slot) {
        int rawIndex = slot >>> VT_POOL_STRIDE_SHIFT;
        long bit = 1L << rawIndex;
        long seen = VT_BYTE_SEEDED.get();
        while ((seen & bit) == 0L) {
            if (VT_BYTE_SEEDED.compareAndSet(seen, seen | bit)) {
                return new byte[POOLED_BYTE_BUF_SIZE];
            }
            seen = VT_BYTE_SEEDED.get();
        }
        return null;
    }

    private static char[] trySeedVtCharSlot(int slot) {
        int rawIndex = slot >>> VT_POOL_STRIDE_SHIFT;
        long bit = 1L << rawIndex;
        long seen = VT_CHAR_SEEDED.get();
        while ((seen & bit) == 0L) {
            if (VT_CHAR_SEEDED.compareAndSet(seen, seen | bit)) {
                return new char[POOLED_CHAR_BUF_SIZE];
            }
            seen = VT_CHAR_SEEDED.get();
        }
        return null;
    }

    private static ScratchHolder tryClaimByteScratch(int minSize) {
        if (minSize <= POOLED_BYTE_BUF_SIZE && !Thread.currentThread().isVirtual()) {
            ScratchHolder holder = SCRATCH.get();
            if (!holder.byteInUse) {
                holder.byteInUse = true;
                if (holder.byteBuf == null) {
                    holder.byteBuf = new byte[POOLED_BYTE_BUF_SIZE];
                }
                return holder;
            }
        }
        return null;
    }

    private static ScratchHolder tryClaimCharScratch(int minSize) {
        if (minSize <= POOLED_CHAR_BUF_SIZE && !Thread.currentThread().isVirtual()) {
            ScratchHolder holder = SCRATCH.get();
            if (!holder.charInUse) {
                holder.charInUse = true;
                if (holder.charBuf == null) {
                    holder.charBuf = new char[POOLED_CHAR_BUF_SIZE];
                }
                return holder;
            }
        }
        return null;
    }

    private static final VarHandle INT_LE =
            MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle LONG_LE =
            MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

    private BinaryPayloadCodec() {}

    public static boolean isBinaryFrame(byte[] wire) {
        return wire != null && isBinaryFrame(wire, 0, wire.length);
    }

    public static boolean isBinaryFrame(byte[] wire, int offset, int length) {
        return wire != null
                && offset >= 0
                && length >= 3
                && offset + length <= wire.length
                && wire[offset] == MAGIC_0
                && (wire[offset + 1] == VERSION_2
                        || wire[offset + 1] == VERSION_3_ENVELOPE
                        || wire[offset + 1] == VERSION_4_TYPED
                        || wire[offset + 1] == PayloadCompressionCodec.BINARY_COMPRESSED_MAGIC_1);
    }

    public static boolean isTypedBinaryFrame(byte[] wire, int offset, int length) {
        return wire != null
                && offset >= 0
                && length >= 3
                && offset + length <= wire.length
                && wire[offset] == MAGIC_0
                && wire[offset + 1] == VERSION_4_TYPED;
    }

    public static boolean isBinaryString(String encoded) {
        return isBinaryString(encoded, 0);
    }

    public static boolean isBinaryString(String encoded, int startOffset) {
        return encoded != null
                && startOffset >= 0
                && encoded.length() - startOffset >= 5
                && encoded.charAt(startOffset) == '~'
                && encoded.charAt(startOffset + 1) == 'B'
                && encoded.charAt(startOffset + 2) == '2'
                && encoded.charAt(startOffset + 3) == ':';
    }

    public static boolean isTypedBinaryString(String encoded) {
        return isTypedBinaryString(encoded, 0);
    }

    public static boolean isTypedBinaryString(String encoded, int startOffset) {
        return encoded != null
                && startOffset >= 0
                && encoded.length() - startOffset >= 5
                && encoded.charAt(startOffset) == '~'
                && encoded.charAt(startOffset + 1) == 'B'
                && encoded.charAt(startOffset + 2) == '3'
                && encoded.charAt(startOffset + 3) == ':';
    }

    public static Writer writer(int fieldCount, int estimatedPayloadBytes) {
        return new Writer(fieldCount, estimatedPayloadBytes, VERSION_2);
    }

    public static Writer typedWriter(int fieldCount, int estimatedPayloadBytes) {
        return new Writer(fieldCount, estimatedPayloadBytes, VERSION_4_TYPED);
    }

    public static Reader reader(byte[] wire, int expectedFields) {
        return new Reader(wire, 0, wire == null ? 0 : wire.length, expectedFields, VERSION_2);
    }

    public static Reader reader(byte[] wire, int offset, int length, int expectedFields) {
        return new Reader(wire, offset, length, expectedFields, VERSION_2);
    }

    public static Reader typedReader(byte[] wire, int offset, int length, int expectedFields) {
        return new Reader(wire, offset, length, expectedFields, VERSION_4_TYPED);
    }

    public static StringWriter stringWriter(int fieldCount, int estimatedPayloadChars) {
        return new StringWriter(fieldCount, estimatedPayloadChars, '2');
    }

    public static StringWriter typedStringWriter(int fieldCount, int estimatedPayloadChars) {
        return new StringWriter(fieldCount, estimatedPayloadChars, '3');
    }

    public static StringReader stringReader(String encoded, int expectedFields) {
        return new StringReader(encoded, 0, expectedFields, '2');
    }

    public static StringReader stringReader(String encoded, int startOffset, int expectedFields) {
        return new StringReader(encoded, startOffset, expectedFields, '2');
    }

    public static StringReader typedStringReader(String encoded, int expectedFields) {
        return new StringReader(encoded, 0, expectedFields, '3');
    }

    public static final class Writer {
        private final int fieldCount;
        private final int bitsetOffset;
        private final int bitsetBytes;
        private ScratchHolder scratchOwner;
        private int vtPoolSlot = -1;
        private byte[] buf;
        private int pos;

        public Writer(int fieldCount, int estimatedPayloadBytes) {
            this(fieldCount, estimatedPayloadBytes, VERSION_2);
        }

        private Writer(int fieldCount, int estimatedPayloadBytes, byte versionByte) {
            if (fieldCount < 0 || fieldCount > MAX_FIELDS) {
                throw new IllegalArgumentException("Invalid binary field count: " + fieldCount);
            }
            this.fieldCount = fieldCount;
            this.bitsetBytes = (fieldCount + 7) >>> 3;
            int initial = Math.max(32, 4 + bitsetBytes + Math.max(16, estimatedPayloadBytes));
            this.scratchOwner = tryClaimByteScratch(initial);
            if (scratchOwner != null) {
                this.buf = scratchOwner.byteBuf;
            } else if (initial <= POOLED_BYTE_BUF_SIZE && Thread.currentThread().isVirtual()) {
                int slot = vtStripe();
                byte[] pooled = VT_BYTE_POOL.getOpaque(slot) != null ? VT_BYTE_POOL.getAndSet(slot, null) : null;
                if (pooled == null) {
                    pooled = trySeedVtByteSlot(slot);
                }
                if (pooled == null) {
                    int alt = vtNextStripe(slot);
                    if (VT_BYTE_POOL.getOpaque(alt) != null) {
                        pooled = VT_BYTE_POOL.getAndSet(alt, null);
                        if (pooled != null) {
                            slot = alt;
                        }
                    }
                    if (pooled == null) {
                        pooled = trySeedVtByteSlot(alt);
                        if (pooled != null) {
                            slot = alt;
                        }
                    }
                }
                if (pooled != null) {
                    this.vtPoolSlot = slot;
                    this.buf = pooled;
                } else {
                    // Sized allocation avoids wasting 4 KiB on virtual-thread stripe collision.
                    this.vtPoolSlot = -1;
                    this.buf = new byte[Math.max(64, initial)];
                }
            } else {
                this.buf = new byte[Math.min(initial, 65_536)];
            }
            buf[0] = MAGIC_0;
            buf[1] = versionByte;
            this.pos = 2;
            writeUnsignedVarInt(fieldCount);
            this.bitsetOffset = this.pos;
            ensureCapacity(bitsetBytes);
            Arrays.fill(buf, pos, pos + bitsetBytes, (byte) 0);
            this.pos += bitsetBytes;
        }

        private void ensureCapacity(int additional) {
            long required = (long) pos + additional;
            if (required > MAX_WIRE_BYTES) {
                releaseScratchOnly();
                throw new CacheCodecException("Binary payload exceeds byte limit");
            }
            if (required <= buf.length) {
                return;
            }
            int next = buf.length;
            while (next < required) {
                next = next >= MAX_WIRE_BYTES / 2 ? MAX_WIRE_BYTES : next << 1;
            }
            byte[] previous = buf;
            buf = Arrays.copyOf(previous, next);
            if (scratchOwner != null) {
                scratchOwner.byteInUse = false;
                scratchOwner = null;
            } else if (vtPoolSlot >= 0) {
                int slot = vtPoolSlot;
                vtPoolSlot = -1;
                if (previous.length == POOLED_BYTE_BUF_SIZE) {
                    VT_BYTE_POOL.lazySet(slot, previous);
                }
            }
        }

        private void releaseScratchOnly() {
            if (scratchOwner != null) {
                scratchOwner.byteInUse = false;
                scratchOwner = null;
            } else if (vtPoolSlot >= 0) {
                int slot = vtPoolSlot;
                vtPoolSlot = -1;
                byte[] pooled = this.buf;
                if (pooled != null && pooled.length == POOLED_BYTE_BUF_SIZE) {
                    VT_BYTE_POOL.lazySet(slot, pooled);
                }
            }
        }

        public void markPresent(int ordinal) {
            buf[bitsetOffset + (ordinal >>> 3)] |= (byte) (1 << (ordinal & 7));
        }

        public void writeBoolean(int ordinal, boolean value) {
            markPresent(ordinal);
            ensureCapacity(1);
            buf[pos++] = (byte) (value ? 1 : 0);
        }

        public void writeBoxedBoolean(int ordinal, Boolean value) {
            if (value != null) writeBoolean(ordinal, value.booleanValue());
        }

        public void writeByte(int ordinal, byte value) {
            markPresent(ordinal);
            ensureCapacity(1);
            buf[pos++] = value;
        }

        public void writeBoxedByte(int ordinal, Byte value) {
            if (value != null) writeByte(ordinal, value.byteValue());
        }

        public void writeShort(int ordinal, short value) {
            markPresent(ordinal);
            writeZigZagInt(value);
        }

        public void writeBoxedShort(int ordinal, Short value) {
            if (value != null) writeShort(ordinal, value.shortValue());
        }

        public void writeInt(int ordinal, int value) {
            markPresent(ordinal);
            writeZigZagInt(value);
        }

        public void writeBoxedInt(int ordinal, Integer value) {
            if (value != null) writeInt(ordinal, value.intValue());
        }

        public void writeLong(int ordinal, long value) {
            markPresent(ordinal);
            writeZigZagLong(value);
        }

        public void writeBoxedLong(int ordinal, Long value) {
            if (value != null) writeLong(ordinal, value.longValue());
        }

        public void writeFloat(int ordinal, float value) {
            markPresent(ordinal);
            ensureCapacity(4);
            INT_LE.set(buf, pos, Float.floatToRawIntBits(value));
            pos += 4;
        }

        public void writeBoxedFloat(int ordinal, Float value) {
            if (value != null) writeFloat(ordinal, value.floatValue());
        }

        public void writeDouble(int ordinal, double value) {
            markPresent(ordinal);
            ensureCapacity(8);
            LONG_LE.set(buf, pos, Double.doubleToRawLongBits(value));
            pos += 8;
        }

        public void writeBoxedDouble(int ordinal, Double value) {
            if (value != null) writeDouble(ordinal, value.doubleValue());
        }

        public void writeUuid(int ordinal, UUID value) {
            if (value == null) return;
            markPresent(ordinal);
            ensureCapacity(16);
            LONG_LE.set(buf, pos, value.getMostSignificantBits());
            LONG_LE.set(buf, pos + 8, value.getLeastSignificantBits());
            pos += 16;
        }

        public void writeInstant(int ordinal, Instant value) {
            if (value == null) return;
            markPresent(ordinal);
            writeZigZagLong(value.getEpochSecond());
            writeUnsignedVarInt(value.getNano());
        }

        public void writeLocalDate(int ordinal, LocalDate value) {
            if (value == null) return;
            markPresent(ordinal);
            writeZigZagLong(value.toEpochDay());
        }

        public void writeLocalTime(int ordinal, LocalTime value) {
            if (value == null) return;
            markPresent(ordinal);
            writeUnsignedVarLong(value.toNanoOfDay());
        }

        public void writeLocalDateTime(int ordinal, LocalDateTime value) {
            if (value == null) return;
            markPresent(ordinal);
            writeZigZagLong(value.toLocalDate().toEpochDay());
            writeUnsignedVarLong(value.toLocalTime().toNanoOfDay());
        }

        public void writeOffsetDateTime(int ordinal, OffsetDateTime value) {
            if (value == null) return;
            markPresent(ordinal);
            writeZigZagLong(value.toEpochSecond());
            writeUnsignedVarInt(value.getNano());
            writeZigZagInt(value.getOffset().getTotalSeconds());
        }

        public void writeBigDecimal(int ordinal, BigDecimal value) {
            if (value == null) return;
            markPresent(ordinal);
            int scale = value.scale();
            writeZigZagInt(scale);
            if (value.signum() == 0) {
                ensureCapacity(1);
                buf[pos++] = 0;
                writeZigZagLong(0L);
                return;
            }
            if (value.precision() <= 18) {
                long unscaledLong = scale == 0 ? value.longValue() : value.movePointRight(scale).longValue();
                ensureCapacity(1);
                buf[pos++] = 0;
                writeZigZagLong(unscaledLong);
                return;
            }
            BigInteger unscaled = value.unscaledValue();
            if (unscaled.bitLength() <= 63) {
                ensureCapacity(1);
                buf[pos++] = 0;
                writeZigZagLong(unscaled.longValue());
            } else {
                byte[] raw = unscaled.toByteArray();
                ensureCapacity(6 + raw.length);
                buf[pos++] = 1;
                writeUnsignedVarInt(raw.length);
                System.arraycopy(raw, 0, buf, pos, raw.length);
                pos += raw.length;
            }
        }

        public void writeEnum(int ordinal, Enum<?> value) {
            if (value != null) {
                writeString(ordinal, value.name());
            }
        }

        public void writeString(int ordinal, String value) {
            if (value == null) return;
            markPresent(ordinal);
            int charLen = value.length();
            if (charLen < 128) {
                ensureCapacity(1 + charLen);
                int lenPos = pos;
                int p = pos + 1;
                for (int i = 0; i < charLen; i++) {
                    char c = value.charAt(i);
                    if (c >= 0x80) {
                        writeStringUtf8Slow(value, lenPos, p, i, charLen);
                        return;
                    }
                    buf[p++] = (byte) c;
                }
                buf[lenPos] = (byte) charLen;
                pos = p;
                return;
            }
            writeStringLong(value, charLen);
        }

        private void writeStringUtf8Slow(String value, int lenPos, int p, int i, int charLen) {
            int start = lenPos + 1;
            int remaining = charLen - i;
            // Ensure room for worst-case 3 bytes per remaining char + up to 2 extra varint header bytes.
            ensureCapacity((p - pos) + remaining * 3 + 2);
            for (; i < charLen; i++) {
                char c = value.charAt(i);
                if (c < 0x80) {
                    buf[p++] = (byte) c;
                } else if (c < 0x800) {
                    buf[p++] = (byte) (0xC0 | (c >>> 6));
                    buf[p++] = (byte) (0x80 | (c & 0x3F));
                } else if (Character.isHighSurrogate(c) && i + 1 < charLen) {
                    int cp = Character.toCodePoint(c, value.charAt(++i));
                    buf[p++] = (byte) (0xF0 | (cp >>> 18));
                    buf[p++] = (byte) (0x80 | ((cp >>> 12) & 0x3F));
                    buf[p++] = (byte) (0x80 | ((cp >>> 6) & 0x3F));
                    buf[p++] = (byte) (0x80 | (cp & 0x3F));
                } else {
                    buf[p++] = (byte) (0xE0 | (c >>> 12));
                    buf[p++] = (byte) (0x80 | ((c >>> 6) & 0x3F));
                    buf[p++] = (byte) (0x80 | (c & 0x3F));
                }
            }
            int byteLen = p - start;
            if (byteLen < 128) {
                buf[lenPos] = (byte) byteLen;
                pos = p;
            } else {
                int varLen = byteLen < 16_384 ? 2 : 3;
                System.arraycopy(buf, start, buf, lenPos + varLen, byteLen);
                pos = lenPos;
                writeUnsignedVarInt(byteLen);
                pos += byteLen;
            }
        }

        private void writeStringLong(String value, int charLen) {
            if (charLen > MAX_WIRE_BYTES) {
                releaseScratchOnly();
                throw new CacheCodecException("String field exceeds wire limit");
            }
            // Optimistic single-pass ASCII encoding directly into buf, falling back to UTF-8 only on first char >= 0x80.
            int varLen = varIntSize(charLen);
            ensureCapacity(varLen + charLen);
            int lenPos = pos;
            int start = pos + varLen;
            int p = start;
            for (int i = 0; i < charLen; i++) {
                char c = value.charAt(i);
                if (c >= 0x80) {
                    writeStringLongUtf8Fallback(value, lenPos, varLen, p, i, charLen);
                    return;
                }
                buf[p++] = (byte) c;
            }
            pos = lenPos;
            writeUnsignedVarInt(charLen);
            pos = p;
        }

        private static int varIntSize(int value) {
            if (value < 128) return 1;
            if (value < 16_384) return 2;
            if (value < 2_097_152) return 3;
            if (value < 268_435_456) return 4;
            return 5;
        }

        private void writeStringLongUtf8Fallback(
                String value, int lenPos, int reservedVarLen, int p, int firstNonAscii, int charLen) {
            int prefixBytes = p - (lenPos + reservedVarLen);
            long remainingUtf8 = 0L;
            for (int i = firstNonAscii; i < charLen; i++) {
                char c = value.charAt(i);
                if (c < 0x80) remainingUtf8++;
                else if (c < 0x800) remainingUtf8 += 2;
                else if (Character.isHighSurrogate(c) && i + 1 < charLen
                        && Character.isLowSurrogate(value.charAt(i + 1))) {
                    remainingUtf8 += 4;
                    i++;
                } else {
                    remainingUtf8 += 3;
                }
            }
            long totalUtf8 = prefixBytes + remainingUtf8;
            if (totalUtf8 > MAX_WIRE_BYTES) {
                releaseScratchOnly();
                throw new CacheCodecException("String field exceeds wire limit");
            }
            int byteLen = (int) totalUtf8;
            int actualVarLen = varIntSize(byteLen);
            int extraVar = actualVarLen - reservedVarLen;
            pos = lenPos;
            ensureCapacity(actualVarLen + byteLen);
            if (extraVar > 0 && prefixBytes > 0) {
                System.arraycopy(buf, lenPos + reservedVarLen, buf, lenPos + actualVarLen, prefixBytes);
            }
            writeUnsignedVarInt(byteLen);
            pos = lenPos + actualVarLen + prefixBytes;
            for (int i = firstNonAscii; i < charLen; i++) {
                char c = value.charAt(i);
                if (c < 0x80) {
                    buf[pos++] = (byte) c;
                } else if (c < 0x800) {
                    buf[pos++] = (byte) (0xC0 | (c >>> 6));
                    buf[pos++] = (byte) (0x80 | (c & 0x3F));
                } else if (Character.isHighSurrogate(c) && i + 1 < charLen
                        && Character.isLowSurrogate(value.charAt(i + 1))) {
                    int cp = Character.toCodePoint(c, value.charAt(++i));
                    buf[pos++] = (byte) (0xF0 | (cp >>> 18));
                    buf[pos++] = (byte) (0x80 | ((cp >>> 12) & 0x3F));
                    buf[pos++] = (byte) (0x80 | ((cp >>> 6) & 0x3F));
                    buf[pos++] = (byte) (0x80 | (cp & 0x3F));
                } else {
                    buf[pos++] = (byte) (0xE0 | (c >>> 12));
                    buf[pos++] = (byte) (0x80 | ((c >>> 6) & 0x3F));
                    buf[pos++] = (byte) (0x80 | (c & 0x3F));
                }
            }
        }

        private void writeZigZagInt(int value) {
            writeUnsignedVarInt((value << 1) ^ (value >> 31));
        }

        private void writeZigZagLong(long value) {
            writeUnsignedVarLong((value << 1) ^ (value >> 63));
        }

        private void writeUnsignedVarInt(int value) {
            ensureCapacity(5);
            int v = value;
            while ((v & ~0x7F) != 0) {
                buf[pos++] = (byte) ((v & 0x7F) | 0x80);
                v >>>= 7;
            }
            buf[pos++] = (byte) v;
        }

        private void writeUnsignedVarLong(long value) {
            ensureCapacity(10);
            long v = value;
            while ((v & ~0x7FL) != 0L) {
                buf[pos++] = (byte) (((int) v & 0x7F) | 0x80);
                v >>>= 7;
            }
            buf[pos++] = (byte) v;
        }

        public byte[] toByteArray() {
            byte[] out = Arrays.copyOf(buf, pos);
            if (scratchOwner != null) {
                scratchOwner.byteInUse = false;
                scratchOwner = null;
                this.buf = out;
                this.pos = out.length;
            } else if (vtPoolSlot >= 0) {
                int slot = vtPoolSlot;
                vtPoolSlot = -1;
                byte[] pooled = this.buf;
                this.buf = out;
                this.pos = out.length;
                if (pooled.length == POOLED_BYTE_BUF_SIZE) {
                    VT_BYTE_POOL.lazySet(slot, pooled);
                }
            }
            return out;
        }
    }

    public static final class Reader {
        private final byte[] buf;
        private final int end;
        private final int expectedFields;
        private final int wireFieldCount;
        private final int bitsetOffset;
        private final long lowPresenceMask;
        private int pos;

        public Reader(byte[] wire, int expectedFields) {
            this(wire, 0, wire == null ? 0 : wire.length, expectedFields, VERSION_2);
        }

        public Reader(byte[] wire, int offset, int length, int expectedFields) {
            this(wire, offset, length, expectedFields, VERSION_2);
        }

        private Reader(byte[] wire, int offset, int length, int expectedFields, byte expectedVersion) {
            if (wire == null || offset < 0 || length < 3 || offset + length > wire.length) {
                throw new CacheCodecException("Malformed or null BINARY_V2 payload");
            }
            if (length > MAX_WIRE_BYTES) {
                throw new CacheCodecException("Binary payload exceeds byte limit");
            }
            if (wire[offset] != MAGIC_0 || wire[offset + 1] != expectedVersion) {
                throw new CacheCodecException("Unsupported wire format: expected BINARY_V2 header");
            }
            this.buf = wire;
            this.end = offset + length;
            this.expectedFields = expectedFields;
            this.pos = offset + 2;
            this.wireFieldCount = readUnsignedVarInt();
            if (wireFieldCount < 0 || wireFieldCount > MAX_FIELDS) {
                throw new CacheCodecException("Invalid wire field count: " + wireFieldCount);
            }
            int bitsetBytes = (wireFieldCount + 7) >>> 3;
            if (pos + bitsetBytes > end) {
                throw new CacheCodecException("Truncated BINARY_V2 presence bitset");
            }
            this.bitsetOffset = pos;
            long mask = 0L;
            int lowBytes = Math.min(8, bitsetBytes);
            for (int i = 0; i < lowBytes; i++) {
                mask |= (buf[pos + i] & 0xFFL) << (i << 3);
            }
            this.lowPresenceMask = mask;
            this.pos += bitsetBytes;
        }

        public int wireFieldCount() {
            return wireFieldCount;
        }

        public void finish() {
            if (wireFieldCount <= expectedFields && pos != end) {
                throw new CacheCodecException("Trailing bytes in BINARY_V2 payload");
            }
        }

        public boolean isPresent(int ordinal) {
            if (ordinal >= wireFieldCount) return false;
            if (ordinal < 64) return (lowPresenceMask & (1L << ordinal)) != 0L;
            return (buf[bitsetOffset + (ordinal >>> 3)] & (1 << (ordinal & 7))) != 0;
        }

        public <E extends Enum<E>> E readEnum(int ordinal, E[] constants) {
            if (!isPresent(ordinal)) return null;
            int len = readUnsignedVarInt();
            if (len < 0 || pos + len > end) {
                throw new CacheCodecException("Truncated enum in BINARY_V2 payload");
            }
            int start = pos;
            pos += len;
            for (E constant : constants) {
                String name = constant.name();
                if (name.length() == len) {
                    boolean match = true;
                    for (int i = 0; i < len; i++) {
                        if ((buf[start + i] & 0xFF) != name.charAt(i)) {
                            match = false;
                            break;
                        }
                    }
                    if (match) return constant;
                }
            }
            String text = new String(buf, start, len, StandardCharsets.UTF_8);
            throw new CacheCodecException("Unknown enum constant: " + text);
        }

        public boolean readPrimitiveBoolean(int ordinal) {
            if (!isPresent(ordinal)) return false;
            requireBytes(1);
            byte b = buf[pos++];
            if (b != 0 && b != 1) throw new CacheCodecException("Invalid boolean byte");
            return b == 1;
        }

        public Boolean readBoxedBoolean(int ordinal) {
            return isPresent(ordinal) ? Boolean.valueOf(readPrimitiveBoolean(ordinal)) : null;
        }

        public byte readPrimitiveByte(int ordinal) {
            if (!isPresent(ordinal)) return 0;
            requireBytes(1);
            return buf[pos++];
        }

        public Byte readBoxedByte(int ordinal) {
            return isPresent(ordinal) ? Byte.valueOf(readPrimitiveByte(ordinal)) : null;
        }

        public short readPrimitiveShort(int ordinal) {
            if (!isPresent(ordinal)) return 0;
            int v = readZigZagInt();
            if (v < Short.MIN_VALUE || v > Short.MAX_VALUE) {
                throw new CacheCodecException("Short overflow in BINARY_V2 field");
            }
            return (short) v;
        }

        public Short readBoxedShort(int ordinal) {
            return isPresent(ordinal) ? Short.valueOf(readPrimitiveShort(ordinal)) : null;
        }

        public int readPrimitiveInt(int ordinal) {
            return isPresent(ordinal) ? readZigZagInt() : 0;
        }

        public Integer readBoxedInt(int ordinal) {
            return isPresent(ordinal) ? Integer.valueOf(readZigZagInt()) : null;
        }

        public long readPrimitiveLong(int ordinal) {
            return isPresent(ordinal) ? readZigZagLong() : 0L;
        }

        public Long readBoxedLong(int ordinal) {
            return isPresent(ordinal) ? Long.valueOf(readZigZagLong()) : null;
        }

        public float readPrimitiveFloat(int ordinal) {
            if (!isPresent(ordinal)) return 0F;
            requireBytes(4);
            int bits = (int) INT_LE.get(buf, pos);
            pos += 4;
            return Float.intBitsToFloat(bits);
        }

        public Float readBoxedFloat(int ordinal) {
            return isPresent(ordinal) ? Float.valueOf(readPrimitiveFloat(ordinal)) : null;
        }

        public double readPrimitiveDouble(int ordinal) {
            if (!isPresent(ordinal)) return 0D;
            requireBytes(8);
            long bits = (long) LONG_LE.get(buf, pos);
            pos += 8;
            return Double.longBitsToDouble(bits);
        }

        public Double readBoxedDouble(int ordinal) {
            return isPresent(ordinal) ? Double.valueOf(readPrimitiveDouble(ordinal)) : null;
        }

        public UUID readUuid(int ordinal) {
            if (!isPresent(ordinal)) return null;
            requireBytes(16);
            long msb = (long) LONG_LE.get(buf, pos);
            long lsb = (long) LONG_LE.get(buf, pos + 8);
            pos += 16;
            return new UUID(msb, lsb);
        }

        public Instant readInstant(int ordinal) {
            if (!isPresent(ordinal)) return null;
            long sec = readZigZagLong();
            int nano = readUnsignedVarInt();
            return Instant.ofEpochSecond(sec, nano);
        }

        public LocalDate readLocalDate(int ordinal) {
            return isPresent(ordinal) ? LocalDate.ofEpochDay(readZigZagLong()) : null;
        }

        public LocalTime readLocalTime(int ordinal) {
            return isPresent(ordinal) ? LocalTime.ofNanoOfDay(readUnsignedVarLong()) : null;
        }

        public LocalDateTime readLocalDateTime(int ordinal) {
            if (!isPresent(ordinal)) return null;
            LocalDate date = LocalDate.ofEpochDay(readZigZagLong());
            LocalTime time = LocalTime.ofNanoOfDay(readUnsignedVarLong());
            return LocalDateTime.of(date, time);
        }

        public OffsetDateTime readOffsetDateTime(int ordinal) {
            if (!isPresent(ordinal)) return null;
            Instant instant = Instant.ofEpochSecond(readZigZagLong(), readUnsignedVarInt());
            ZoneOffset offset = ZoneOffset.ofTotalSeconds(readZigZagInt());
            return OffsetDateTime.ofInstant(instant, offset);
        }

        public BigDecimal readBigDecimal(int ordinal) {
            if (!isPresent(ordinal)) return null;
            int scale = readZigZagInt();
            requireBytes(1);
            byte mode = buf[pos++];
            if (mode == 0) {
                return BigDecimal.valueOf(readZigZagLong(), scale);
            }
            if (mode == 1) {
                int len = readUnsignedVarInt();
                requireBytes(len);
                byte[] mag = Arrays.copyOfRange(buf, pos, pos + len);
                pos += len;
                return new BigDecimal(new BigInteger(mag), scale);
            }
            throw new CacheCodecException("Invalid BigDecimal encoding mode: " + mode);
        }

        public String readString(int ordinal) {
            if (!isPresent(ordinal)) return null;
            int len = readUnsignedVarInt();
            requireBytes(len);
            String s = new String(buf, pos, len, StandardCharsets.UTF_8);
            pos += len;
            return s;
        }

        public <E extends Enum<E>> E readEnum(int ordinal, Class<E> enumType) {
            String name = readString(ordinal);
            return name == null ? null : Enum.valueOf(enumType, name);
        }

        private void requireBytes(int n) {
            if (n < 0 || pos + n > end) {
                throw new CacheCodecException("Truncated BINARY_V2 payload");
            }
        }

        private int readZigZagInt() {
            int raw = readUnsignedVarInt();
            return (raw >>> 1) ^ -(raw & 1);
        }

        private long readZigZagLong() {
            long raw = readUnsignedVarLong();
            return (raw >>> 1) ^ -(raw & 1L);
        }

        private int readUnsignedVarInt() {
            int result = 0;
            int shift = 0;
            while (true) {
                if (pos >= end || shift > 28) {
                    throw new CacheCodecException("Malformed varint32 in BINARY_V2 payload");
                }
                int b = buf[pos++] & 0xFF;
                result |= (b & 0x7F) << shift;
                if ((b & 0x80) == 0) return result;
                shift += 7;
            }
        }

        private long readUnsignedVarLong() {
            long result = 0L;
            int shift = 0;
            while (true) {
                if (pos >= end || shift > 63) {
                    throw new CacheCodecException("Malformed varint64 in BINARY_V2 payload");
                }
                long b = buf[pos++] & 0xFFL;
                result |= (b & 0x7FL) << shift;
                if ((b & 0x80L) == 0L) return result;
                shift += 7;
            }
        }
    }

    /**
     * UTF-8-clean schema-ordinal {@code BINARY_V2} writer ({@code "~B2:"} header) for {@code String}
     * wire channels. Packs bitsets, varints, IEEE-754 floats/doubles, UUIDs, and temporals into
     * 6-bit printable ASCII ({@code '0'..'o'}, 1 byte per char in Java CompactStrings and UTF-8)
     * and writes length-prefixed {@code String} values directly with zero column-name repetition.
     */
    public static final class StringWriter {
        private final int bitsetOffset;
        private ScratchHolder scratchOwner;
        private int vtPoolSlot = -1;
        private char[] buf;
        private int pos;

        public StringWriter(int fieldCount, int estimatedPayloadChars) {
            this(fieldCount, estimatedPayloadChars, '2');
        }

        private StringWriter(int fieldCount, int estimatedPayloadChars, char versionChar) {
            if (fieldCount < 0 || fieldCount > MAX_FIELDS) {
                throw new IllegalArgumentException("Invalid binary field count: " + fieldCount);
            }
            int bitsetChars = (fieldCount + 5) / 6;
            int initial = Math.max(32, 8 + bitsetChars + Math.max(16, estimatedPayloadChars));
            this.scratchOwner = tryClaimCharScratch(initial);
            if (scratchOwner != null) {
                this.buf = scratchOwner.charBuf;
            } else if (initial <= POOLED_CHAR_BUF_SIZE && Thread.currentThread().isVirtual()) {
                int slot = vtStripe();
                char[] pooled = VT_CHAR_POOL.getOpaque(slot) != null ? VT_CHAR_POOL.getAndSet(slot, null) : null;
                if (pooled == null) {
                    pooled = trySeedVtCharSlot(slot);
                }
                if (pooled == null) {
                    int alt = vtNextStripe(slot);
                    if (VT_CHAR_POOL.getOpaque(alt) != null) {
                        pooled = VT_CHAR_POOL.getAndSet(alt, null);
                        if (pooled != null) {
                            slot = alt;
                        }
                    }
                    if (pooled == null) {
                        pooled = trySeedVtCharSlot(alt);
                        if (pooled != null) {
                            slot = alt;
                        }
                    }
                }
                if (pooled != null) {
                    this.vtPoolSlot = slot;
                    this.buf = pooled;
                } else {
                    // Sized allocation avoids wasting 8 KiB on virtual-thread stripe collision.
                    this.vtPoolSlot = -1;
                    this.buf = new char[Math.max(64, initial)];
                }
            } else {
                this.buf = new char[Math.min(initial, 65_536)];
            }
            buf[0] = '~';
            buf[1] = 'B';
            buf[2] = versionChar;
            buf[3] = ':';
            this.pos = 4;
            writeUnsignedVarInt(fieldCount);
            this.bitsetOffset = this.pos;
            ensureCapacity(bitsetChars);
            Arrays.fill(buf, pos, pos + bitsetChars, '0');
            this.pos += bitsetChars;
        }

        private void ensureCapacity(int additional) {
            long required = (long) pos + additional;
            if (required > MAX_WIRE_BYTES) {
                releaseCharScratchOnly();
                throw new CacheCodecException("Binary string payload exceeds character limit");
            }
            if (required <= buf.length) {
                return;
            }
            int next = buf.length;
            while (next < required) {
                next = next >= MAX_WIRE_BYTES / 2 ? MAX_WIRE_BYTES : next << 1;
            }
            char[] previous = buf;
            buf = Arrays.copyOf(previous, next);
            if (scratchOwner != null) {
                scratchOwner.charInUse = false;
                scratchOwner = null;
            } else if (vtPoolSlot >= 0) {
                int slot = vtPoolSlot;
                vtPoolSlot = -1;
                if (previous.length == POOLED_CHAR_BUF_SIZE) {
                    VT_CHAR_POOL.lazySet(slot, previous);
                }
            }
        }

        private void releaseCharScratchOnly() {
            if (scratchOwner != null) {
                scratchOwner.charInUse = false;
                scratchOwner = null;
            } else if (vtPoolSlot >= 0) {
                int slot = vtPoolSlot;
                vtPoolSlot = -1;
                char[] pooled = this.buf;
                if (pooled != null && pooled.length == POOLED_CHAR_BUF_SIZE) {
                    VT_CHAR_POOL.lazySet(slot, pooled);
                }
            }
        }

        public void markPresent(int ordinal) {
            int idx = bitsetOffset + (ordinal / 6);
            buf[idx] = (char) ('0' + ((buf[idx] - '0') | (1 << (ordinal % 6))));
        }

        public void writeBoolean(int ordinal, boolean value) {
            markPresent(ordinal);
            ensureCapacity(1);
            buf[pos++] = value ? '1' : '0';
        }

        public void writeBoxedBoolean(int ordinal, Boolean value) {
            if (value != null) writeBoolean(ordinal, value.booleanValue());
        }

        public void writeByte(int ordinal, byte value) {
            markPresent(ordinal);
            writeZigZagInt(value);
        }

        public void writeBoxedByte(int ordinal, Byte value) {
            if (value != null) writeByte(ordinal, value.byteValue());
        }

        public void writeShort(int ordinal, short value) {
            markPresent(ordinal);
            writeZigZagInt(value);
        }

        public void writeBoxedShort(int ordinal, Short value) {
            if (value != null) writeShort(ordinal, value.shortValue());
        }

        public void writeInt(int ordinal, int value) {
            markPresent(ordinal);
            writeZigZagInt(value);
        }

        public void writeBoxedInt(int ordinal, Integer value) {
            if (value != null) writeInt(ordinal, value.intValue());
        }

        public void writeLong(int ordinal, long value) {
            markPresent(ordinal);
            writeZigZagLong(value);
        }

        public void writeBoxedLong(int ordinal, Long value) {
            if (value != null) writeLong(ordinal, value.longValue());
        }

        public void writeFloat(int ordinal, float value) {
            markPresent(ordinal);
            writeFixed32(Float.floatToRawIntBits(value));
        }

        public void writeBoxedFloat(int ordinal, Float value) {
            if (value != null) writeFloat(ordinal, value.floatValue());
        }

        public void writeDouble(int ordinal, double value) {
            markPresent(ordinal);
            writeFixed64(Double.doubleToRawLongBits(value));
        }

        public void writeBoxedDouble(int ordinal, Double value) {
            if (value != null) writeDouble(ordinal, value.doubleValue());
        }

        public void writeUuid(int ordinal, UUID value) {
            if (value == null) return;
            markPresent(ordinal);
            writeFixed64(value.getMostSignificantBits());
            writeFixed64(value.getLeastSignificantBits());
        }

        public void writeInstant(int ordinal, Instant value) {
            if (value == null) return;
            markPresent(ordinal);
            writeZigZagLong(value.getEpochSecond());
            writeUnsignedVarInt(value.getNano());
        }

        public void writeLocalDate(int ordinal, LocalDate value) {
            if (value == null) return;
            markPresent(ordinal);
            writeZigZagLong(value.toEpochDay());
        }

        public void writeLocalTime(int ordinal, LocalTime value) {
            if (value == null) return;
            markPresent(ordinal);
            writeUnsignedVarLong(value.toNanoOfDay());
        }

        public void writeLocalDateTime(int ordinal, LocalDateTime value) {
            if (value == null) return;
            markPresent(ordinal);
            writeZigZagLong(value.toLocalDate().toEpochDay());
            writeUnsignedVarLong(value.toLocalTime().toNanoOfDay());
        }

        public void writeOffsetDateTime(int ordinal, OffsetDateTime value) {
            if (value == null) return;
            markPresent(ordinal);
            writeZigZagLong(value.toEpochSecond());
            writeUnsignedVarInt(value.getNano());
            writeZigZagInt(value.getOffset().getTotalSeconds());
        }

        public void writeBigDecimal(int ordinal, BigDecimal value) {
            if (value == null) return;
            markPresent(ordinal);
            int scale = value.scale();
            writeZigZagInt(scale);
            if (value.signum() == 0) {
                ensureCapacity(1);
                buf[pos++] = '0';
                writeZigZagLong(0L);
                return;
            }
            if (value.precision() <= 18) {
                long unscaledLong = scale == 0 ? value.longValue() : value.movePointRight(scale).longValue();
                ensureCapacity(1);
                buf[pos++] = '0';
                writeZigZagLong(unscaledLong);
                return;
            }
            BigInteger unscaled = value.unscaledValue();
            if (unscaled.bitLength() <= 63) {
                ensureCapacity(1);
                buf[pos++] = '0';
                writeZigZagLong(unscaled.longValue());
            } else {
                byte[] raw = unscaled.toByteArray();
                ensureCapacity(2);
                buf[pos++] = '1';
                writeBytes6(raw);
            }
        }

        /** Writes an unboxed {@code int} as a decimal string ordinal without intermediate {@code String} allocation. */
        public void writeIntAsString(int ordinal, int value) {
            writeLongAsString(ordinal, value);
        }

        /** Writes an unboxed {@code long} as a decimal string ordinal without intermediate {@code String} allocation. */
        public void writeLongAsString(int ordinal, long value) {
            markPresent(ordinal);
            if (value == Long.MIN_VALUE) {
                writeUnsignedVarInt(20);
                ensureCapacity(20);
                "-9223372036854775808".getChars(0, 20, buf, pos);
                pos += 20;
                return;
            }
            boolean neg = value < 0L;
            long v = neg ? -value : value;
            int digits = decimalLength(v) + (neg ? 1 : 0);
            writeUnsignedVarInt(digits);
            ensureCapacity(digits);
            int end = pos + digits;
            int p = end;
            do {
                buf[--p] = (char) ('0' + (v % 10L));
                v /= 10L;
            } while (v != 0L);
            if (neg) {
                buf[--p] = '-';
            }
            pos = end;
        }

        /** Writes an unboxed {@code boolean} as {@code "true"}/{@code "false"} without allocation. */
        public void writeBooleanAsString(int ordinal, boolean value) {
            markPresent(ordinal);
            if (value) {
                writeUnsignedVarInt(4);
                ensureCapacity(4);
                buf[pos++] = 't'; buf[pos++] = 'r'; buf[pos++] = 'u'; buf[pos++] = 'e';
            } else {
                writeUnsignedVarInt(5);
                ensureCapacity(5);
                buf[pos++] = 'f'; buf[pos++] = 'a'; buf[pos++] = 'l'; buf[pos++] = 's'; buf[pos++] = 'e';
            }
        }

        private static int decimalLength(long positiveOrZero) {
            long p = 10L;
            for (int i = 1; i < 19; i++) {
                if (positiveOrZero < p) return i;
                p *= 10L;
            }
            return 19;
        }

        public void writeEnum(int ordinal, Enum<?> value) {
            if (value != null) {
                writeString(ordinal, value.name());
            }
        }

        public void writeString(int ordinal, String value) {
            if (value == null) return;
            markPresent(ordinal);
            int charLen = value.length();
            if (charLen > MAX_WIRE_BYTES / 3 && Utf8Length.of(value) > MAX_WIRE_BYTES) {
                throw new CacheCodecException("String field exceeds wire limit");
            }
            writeUnsignedVarInt(charLen);
            ensureCapacity(charLen);
            value.getChars(0, charLen, buf, pos);
            pos += charLen;
        }

        private void writeBytes6(byte[] raw) {
            writeUnsignedVarInt(raw.length);
            int full = (raw.length / 3) * 3;
            ensureCapacity(((raw.length + 2) / 3) * 4);
            int i = 0;
            while (i < full) {
                int b0 = raw[i++] & 0xFF;
                int b1 = raw[i++] & 0xFF;
                int b2 = raw[i++] & 0xFF;
                int triple = (b0 << 16) | (b1 << 8) | b2;
                buf[pos++] = (char) ('0' + (triple & 0x3F));
                buf[pos++] = (char) ('0' + ((triple >>> 6) & 0x3F));
                buf[pos++] = (char) ('0' + ((triple >>> 12) & 0x3F));
                buf[pos++] = (char) ('0' + ((triple >>> 18) & 0x3F));
            }
            int rem = raw.length - full;
            if (rem == 1) {
                int b0 = raw[i] & 0xFF;
                buf[pos++] = (char) ('0' + (b0 & 0x3F));
                buf[pos++] = (char) ('0' + ((b0 >>> 6) & 0x03));
            } else if (rem == 2) {
                int pair = ((raw[i] & 0xFF) << 8) | (raw[i + 1] & 0xFF);
                buf[pos++] = (char) ('0' + (pair & 0x3F));
                buf[pos++] = (char) ('0' + ((pair >>> 6) & 0x3F));
                buf[pos++] = (char) ('0' + ((pair >>> 12) & 0x0F));
            }
        }

        private void writeFixed32(int bits) {
            ensureCapacity(6);
            int v = bits;
            for (int i = 0; i < 6; i++) {
                buf[pos++] = (char) ('0' + (v & 0x3F));
                v >>>= 6;
            }
        }

        private void writeFixed64(long bits) {
            ensureCapacity(11);
            long v = bits;
            for (int i = 0; i < 11; i++) {
                buf[pos++] = (char) ('0' + ((int) v & 0x3F));
                v >>>= 6;
            }
        }

        private void writeZigZagInt(int value) {
            writeUnsignedVarInt((value << 1) ^ (value >> 31));
        }

        private void writeZigZagLong(long value) {
            writeUnsignedVarLong((value << 1) ^ (value >> 63));
        }

        private void writeUnsignedVarInt(int value) {
            ensureCapacity(7);
            int v = value;
            while ((v & ~0x1F) != 0) {
                buf[pos++] = (char) ('0' + ((v & 0x1F) | 0x20));
                v >>>= 5;
            }
            buf[pos++] = (char) ('0' + v);
        }

        private void writeUnsignedVarLong(long value) {
            ensureCapacity(13);
            long v = value;
            while ((v & ~0x1FL) != 0L) {
                buf[pos++] = (char) ('0' + (((int) v & 0x1F) | 0x20));
                v >>>= 5;
            }
            buf[pos++] = (char) ('0' + (int) v);
        }

        /**
         * Encodes {@code prefixBytes} followed by this {@code ~B2:} frame directly into UTF-8 bytes
         * in one pass without creating intermediate {@code String} or prefix-concatenation copies.
         */
        public byte[] toUtf8BytesWithPrefix(byte[] prefixBytes) {
            int prefixLen = prefixBytes == null ? 0 : prefixBytes.length;
            char[] chars = this.buf;
            int charCount = this.pos;
            try {
                // Single-pass optimistic ASCII copy: falls back cleanly on first non-ASCII char.
                byte[] out = new byte[prefixLen + charCount];
                if (prefixLen > 0) {
                    System.arraycopy(prefixBytes, 0, out, 0, prefixLen);
                }
                int outPos = prefixLen;
                for (int i = 0; i < charCount; i++) {
                    char c = chars[i];
                    if (c >= 0x80) {
                        return finishUtf8Slow(chars, charCount, out, outPos, i, prefixLen);
                    }
                    out[outPos++] = (byte) c;
                }
                return out;
            } finally {
                releaseCharScratchOnly();
                this.buf = null;
            }
        }

        private static byte[] finishUtf8Slow(
                char[] chars, int charCount, byte[] asciiPrefix, int asciiWritten, int firstNonAscii, int prefixLen) {
            int extraLen = 0;
            for (int i = firstNonAscii; i < charCount; i++) {
                char c = chars[i];
                if (c < 0x80) {
                    extraLen++;
                } else if (c < 0x800) {
                    extraLen += 2;
                } else if (Character.isHighSurrogate(c) && i + 1 < charCount
                        && Character.isLowSurrogate(chars[i + 1])) {
                    extraLen += 4;
                    i++;
                } else {
                    extraLen += 3;
                }
            }
            byte[] out = new byte[asciiWritten + extraLen];
            System.arraycopy(asciiPrefix, 0, out, 0, asciiWritten);
            int outPos = asciiWritten;
            for (int i = firstNonAscii; i < charCount; i++) {
                char c = chars[i];
                if (c < 0x80) {
                    out[outPos++] = (byte) c;
                } else if (c < 0x800) {
                    out[outPos++] = (byte) (0xC0 | (c >>> 6));
                    out[outPos++] = (byte) (0x80 | (c & 0x3F));
                } else if (Character.isHighSurrogate(c) && i + 1 < charCount
                        && Character.isLowSurrogate(chars[i + 1])) {
                    int cp = Character.toCodePoint(c, chars[++i]);
                    out[outPos++] = (byte) (0xF0 | (cp >>> 18));
                    out[outPos++] = (byte) (0x80 | ((cp >>> 12) & 0x3F));
                    out[outPos++] = (byte) (0x80 | ((cp >>> 6) & 0x3F));
                    out[outPos++] = (byte) (0x80 | (cp & 0x3F));
                } else {
                    out[outPos++] = (byte) (0xE0 | (c >>> 12));
                    out[outPos++] = (byte) (0x80 | ((c >>> 6) & 0x3F));
                    out[outPos++] = (byte) (0x80 | (c & 0x3F));
                }
            }
            return out;
        }

        private String cachedString;

        @Override
        public String toString() {
            if (cachedString != null) {
                return cachedString;
            }
            String out = new String(buf, 0, pos);
            cachedString = out;
            releaseCharScratchOnly();
            this.buf = null;
            return out;
        }
    }

    /**
     * Zero-buffer {@code "~B2:"} schema-ordinal reader operating directly on {@link String#charAt}
     * and {@link String#substring}.
     */
    public static final class StringReader {
        private final String encoded;
        private final int length;
        private final int expectedFields;
        private final int wireFieldCount;
        private final int bitsetOffset;
        private final long lowPresenceMask;
        private int pos;

        public StringReader(String encoded, int expectedFields) {
            this(encoded, 0, expectedFields, '2');
        }

        public StringReader(String encoded, int startOffset, int expectedFields) {
            this(encoded, startOffset, expectedFields, '2');
        }

        private StringReader(String encoded, int startOffset, int expectedFields, char expectedVersion) {
            boolean headerOk = expectedVersion == '3'
                    ? isTypedBinaryString(encoded, startOffset)
                    : isBinaryString(encoded, startOffset);
            if (!headerOk) {
                throw new CacheCodecException("Unsupported wire format: expected ~B" + expectedVersion + ": header");
            }
            this.encoded = encoded;
            this.length = encoded.length();
            if (length - startOffset > MAX_WIRE_BYTES) {
                throw new CacheCodecException("Binary string payload exceeds limit");
            }
            this.expectedFields = expectedFields;
            this.pos = startOffset + 4;
            this.wireFieldCount = readUnsignedVarInt();
            if (wireFieldCount < 0 || wireFieldCount > MAX_FIELDS) {
                throw new CacheCodecException("Invalid wire field count: " + wireFieldCount);
            }
            int bitsetChars = (wireFieldCount + 5) / 6;
            if (pos + bitsetChars > length) {
                throw new CacheCodecException("Truncated ~B2: presence bitset");
            }
            long mask = 0L;
            for (int i = 0; i < bitsetChars; i++) {
                int bits = decode6(encoded.charAt(pos + i));
                int shift = i * 6;
                if (shift < 64) {
                    mask |= ((long) bits) << shift;
                }
            }
            this.lowPresenceMask = mask;
            this.bitsetOffset = pos;
            this.pos += bitsetChars;
        }

        public int wireFieldCount() {
            return wireFieldCount;
        }

        public void finish() {
            if (wireFieldCount <= expectedFields && pos != length) {
                throw new CacheCodecException("Trailing characters in ~B2: payload");
            }
        }

        public boolean isPresent(int ordinal) {
            if (ordinal >= wireFieldCount) return false;
            if (ordinal < 60) return (lowPresenceMask & (1L << ordinal)) != 0L;
            int bits = encoded.charAt(bitsetOffset + (ordinal / 6)) - '0';
            return (bits & (1 << (ordinal % 6))) != 0;
        }

        public <E extends Enum<E>> E readEnum(int ordinal, E[] constants) {
            if (!isPresent(ordinal)) return null;
            int charLen = readUnsignedVarInt();
            requireChars(charLen);
            int start = pos;
            pos += charLen;
            for (E constant : constants) {
                String name = constant.name();
                if (name.length() == charLen && encoded.regionMatches(start, name, 0, charLen)) {
                    return constant;
                }
            }
            throw new CacheCodecException("Unknown enum constant: " + encoded.substring(start, start + charLen));
        }

        public boolean readPrimitiveBoolean(int ordinal) {
            if (!isPresent(ordinal)) return false;
            requireChars(1);
            char c = encoded.charAt(pos++);
            if (c != '0' && c != '1') throw new CacheCodecException("Invalid boolean char");
            return c == '1';
        }

        public Boolean readBoxedBoolean(int ordinal) {
            return isPresent(ordinal) ? Boolean.valueOf(readPrimitiveBoolean(ordinal)) : null;
        }

        public byte readPrimitiveByte(int ordinal) {
            if (!isPresent(ordinal)) return 0;
            int v = readZigZagInt();
            if (v < Byte.MIN_VALUE || v > Byte.MAX_VALUE) {
                throw new CacheCodecException("Byte overflow in ~B2: field");
            }
            return (byte) v;
        }

        public Byte readBoxedByte(int ordinal) {
            return isPresent(ordinal) ? Byte.valueOf(readPrimitiveByte(ordinal)) : null;
        }

        public short readPrimitiveShort(int ordinal) {
            if (!isPresent(ordinal)) return 0;
            int v = readZigZagInt();
            if (v < Short.MIN_VALUE || v > Short.MAX_VALUE) {
                throw new CacheCodecException("Short overflow in ~B2: field");
            }
            return (short) v;
        }

        public Short readBoxedShort(int ordinal) {
            return isPresent(ordinal) ? Short.valueOf(readPrimitiveShort(ordinal)) : null;
        }

        public int readPrimitiveInt(int ordinal) {
            return isPresent(ordinal) ? readZigZagInt() : 0;
        }

        public Integer readBoxedInt(int ordinal) {
            return isPresent(ordinal) ? Integer.valueOf(readZigZagInt()) : null;
        }

        public long readPrimitiveLong(int ordinal) {
            return isPresent(ordinal) ? readZigZagLong() : 0L;
        }

        public Long readBoxedLong(int ordinal) {
            return isPresent(ordinal) ? Long.valueOf(readZigZagLong()) : null;
        }

        public float readPrimitiveFloat(int ordinal) {
            return isPresent(ordinal) ? Float.intBitsToFloat(readFixed32()) : 0F;
        }

        public Float readBoxedFloat(int ordinal) {
            return isPresent(ordinal) ? Float.valueOf(Float.intBitsToFloat(readFixed32())) : null;
        }

        public double readPrimitiveDouble(int ordinal) {
            return isPresent(ordinal) ? Double.longBitsToDouble(readFixed64()) : 0D;
        }

        public Double readBoxedDouble(int ordinal) {
            return isPresent(ordinal) ? Double.valueOf(Double.longBitsToDouble(readFixed64())) : null;
        }

        public UUID readUuid(int ordinal) {
            if (!isPresent(ordinal)) return null;
            long msb = readFixed64();
            long lsb = readFixed64();
            return new UUID(msb, lsb);
        }

        public Instant readInstant(int ordinal) {
            if (!isPresent(ordinal)) return null;
            long sec = readZigZagLong();
            int nano = readUnsignedVarInt();
            return Instant.ofEpochSecond(sec, nano);
        }

        public LocalDate readLocalDate(int ordinal) {
            return isPresent(ordinal) ? LocalDate.ofEpochDay(readZigZagLong()) : null;
        }

        public LocalTime readLocalTime(int ordinal) {
            return isPresent(ordinal) ? LocalTime.ofNanoOfDay(readUnsignedVarLong()) : null;
        }

        public LocalDateTime readLocalDateTime(int ordinal) {
            if (!isPresent(ordinal)) return null;
            LocalDate date = LocalDate.ofEpochDay(readZigZagLong());
            LocalTime time = LocalTime.ofNanoOfDay(readUnsignedVarLong());
            return LocalDateTime.of(date, time);
        }

        public OffsetDateTime readOffsetDateTime(int ordinal) {
            if (!isPresent(ordinal)) return null;
            Instant instant = Instant.ofEpochSecond(readZigZagLong(), readUnsignedVarInt());
            ZoneOffset offset = ZoneOffset.ofTotalSeconds(readZigZagInt());
            return OffsetDateTime.ofInstant(instant, offset);
        }

        public BigDecimal readBigDecimal(int ordinal) {
            if (!isPresent(ordinal)) return null;
            int scale = readZigZagInt();
            requireChars(1);
            char mode = encoded.charAt(pos++);
            if (mode == '0') {
                return BigDecimal.valueOf(readZigZagLong(), scale);
            }
            if (mode == '1') {
                return new BigDecimal(new BigInteger(readBytes6()), scale);
            }
            throw new CacheCodecException("Invalid BigDecimal encoding mode: " + mode);
        }

        public String readString(int ordinal) {
            if (!isPresent(ordinal)) return null;
            int charLen = readUnsignedVarInt();
            requireChars(charLen);
            String s = charLen == 0 ? "" : encoded.substring(pos, pos + charLen);
            pos += charLen;
            return s;
        }

        public <E extends Enum<E>> E readEnum(int ordinal, Class<E> enumType) {
            String name = readString(ordinal);
            return name == null ? null : Enum.valueOf(enumType, name);
        }

        private byte[] readBytes6() {
            int byteLen = readUnsignedVarInt();
            if (byteLen < 0 || byteLen > MAX_WIRE_BYTES) {
                throw new CacheCodecException("Invalid BigDecimal magnitude length");
            }
            byte[] out = new byte[byteLen];
            int full = (byteLen / 3) * 3;
            int i = 0;
            while (i < full) {
                requireChars(4);
                int c0 = decode6(encoded.charAt(pos++));
                int c1 = decode6(encoded.charAt(pos++));
                int c2 = decode6(encoded.charAt(pos++));
                int c3 = decode6(encoded.charAt(pos++));
                int triple = c0 | (c1 << 6) | (c2 << 12) | (c3 << 18);
                out[i++] = (byte) (triple >>> 16);
                out[i++] = (byte) (triple >>> 8);
                out[i++] = (byte) triple;
            }
            int rem = byteLen - full;
            if (rem == 1) {
                requireChars(2);
                int c0 = decode6(encoded.charAt(pos++));
                int c1 = decode6(encoded.charAt(pos++));
                out[i] = (byte) (c0 | ((c1 & 0x03) << 6));
            } else if (rem == 2) {
                requireChars(3);
                int c0 = decode6(encoded.charAt(pos++));
                int c1 = decode6(encoded.charAt(pos++));
                int c2 = decode6(encoded.charAt(pos++));
                int pair = c0 | (c1 << 6) | ((c2 & 0x0F) << 12);
                out[i] = (byte) (pair >>> 8);
                out[i + 1] = (byte) pair;
            }
            return out;
        }

        private int readFixed32() {
            requireChars(6);
            long acc = 0L;
            for (int i = 0; i < 6; i++) {
                acc |= (long) decode6(encoded.charAt(pos++)) << (i * 6);
            }
            if ((acc >>> 32) != 0L) {
                throw new CacheCodecException("Overflow in ~B2: fixed32");
            }
            return (int) acc;
        }

        private long readFixed64() {
            requireChars(11);
            long acc = 0L;
            for (int i = 0; i < 10; i++) {
                acc |= (long) decode6(encoded.charAt(pos++)) << (i * 6);
            }
            int last = decode6(encoded.charAt(pos++));
            if ((last & ~0x0F) != 0) {
                throw new CacheCodecException("Overflow in ~B2: fixed64");
            }
            return acc | ((long) last << 60);
        }

        private void requireChars(int n) {
            if (n < 0 || pos + n > length) {
                throw new CacheCodecException("Truncated ~B2: payload");
            }
        }

        private int readZigZagInt() {
            int raw = readUnsignedVarInt();
            return (raw >>> 1) ^ -(raw & 1);
        }

        private long readZigZagLong() {
            long raw = readUnsignedVarLong();
            return (raw >>> 1) ^ -(raw & 1L);
        }

        private int readUnsignedVarInt() {
            long result = 0L;
            int shift = 0;
            while (true) {
                if (pos >= length || shift > 30) {
                    throw new CacheCodecException("Malformed varint32 in ~B2: payload");
                }
                int b = decode6(encoded.charAt(pos++));
                result |= (long) (b & 0x1F) << shift;
                if ((b & 0x20) == 0) {
                    if (result > 0xFFFF_FFFFL) {
                        throw new CacheCodecException("Overflow varint32 in ~B2: payload");
                    }
                    return (int) result;
                }
                shift += 5;
            }
        }

        private long readUnsignedVarLong() {
            long result = 0L;
            int shift = 0;
            while (true) {
                if (pos >= length || shift > 60) {
                    throw new CacheCodecException("Malformed varint64 in ~B2: payload");
                }
                int b = decode6(encoded.charAt(pos++));
                if (shift == 60 && (b & ~0x0F) != 0) {
                    throw new CacheCodecException("Overflow varint64 in ~B2: payload");
                }
                result |= (long) (b & 0x1F) << shift;
                if ((b & 0x20) == 0) return result;
                shift += 5;
            }
        }

        private static int decode6(char c) {
            int v = c - '0';
            if ((v & ~0x3F) != 0) {
                throw new CacheCodecException("Invalid ~B2: 6-bit character");
            }
            return v;
        }
    }
}
