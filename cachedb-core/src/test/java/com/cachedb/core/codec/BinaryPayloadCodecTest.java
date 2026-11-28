package com.reactor.cachedb.core.codec;

import static org.junit.jupiter.api.Assertions.*;

import com.reactor.cachedb.core.exception.CacheCodecException;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class BinaryPayloadCodecTest {

    enum SampleState {
        CREATED,
        SETTLED
    }

    @Test
    void byteAndStringFramesRoundTripAllSupportedTypesAndCompactPayloadSize() {
        UUID uuid = UUID.fromString("123e4567-e89b-12d3-a456-426614174000");
        Instant instant = Instant.parse("2026-11-28T10:15:30.123456789Z");
        LocalDate date = LocalDate.of(2026, 11, 28);
        LocalTime time = LocalTime.of(14, 35, 59, 987_654_321);
        LocalDateTime dateTime = LocalDateTime.of(date, time);
        OffsetDateTime offsetDateTime = OffsetDateTime.of(dateTime, ZoneOffset.ofHoursMinutes(3, 0));
        BigDecimal compactDec = new BigDecimal("98765.4321");
        BigDecimal hugeDec = new BigDecimal("123456789012345678901234567890.0987654321");
        String unicode = "Sipariş #42 — ğüşiöç 🚀";

        var bw = BinaryPayloadCodec.writer(18, 256);
        bw.writeBoolean(0, true);
        bw.writeByte(1, (byte) -42);
        bw.writeShort(2, (short) -31_000);
        bw.writeInt(3, -123_456_789);
        bw.writeLong(4, 9_123_456_789_012_345L);
        bw.writeFloat(5, -3.14159f);
        bw.writeDouble(6, -0.0d);
        bw.writeUuid(7, uuid);
        bw.writeInstant(8, instant);
        bw.writeLocalDate(9, date);
        bw.writeLocalTime(10, time);
        bw.writeLocalDateTime(11, dateTime);
        bw.writeOffsetDateTime(12, offsetDateTime);
        bw.writeBigDecimal(13, compactDec);
        bw.writeBigDecimal(14, hugeDec);
        bw.writeEnum(15, SampleState.SETTLED);
        bw.writeString(16, unicode);
        bw.writeString(17, null);
        byte[] raw = bw.toByteArray();
        assertTrue(BinaryPayloadCodec.isBinaryFrame(raw));

        var br = BinaryPayloadCodec.reader(raw, 18);
        assertTrue(br.readPrimitiveBoolean(0));
        assertEquals((byte) -42, br.readPrimitiveByte(1));
        assertEquals((short) -31_000, br.readPrimitiveShort(2));
        assertEquals(-123_456_789, br.readPrimitiveInt(3));
        assertEquals(9_123_456_789_012_345L, br.readPrimitiveLong(4));
        assertEquals(-3.14159f, br.readPrimitiveFloat(5));
        assertEquals(Double.doubleToRawLongBits(-0.0d), Double.doubleToRawLongBits(br.readPrimitiveDouble(6)));
        assertEquals(uuid, br.readUuid(7));
        assertEquals(instant, br.readInstant(8));
        assertEquals(date, br.readLocalDate(9));
        assertEquals(time, br.readLocalTime(10));
        assertEquals(dateTime, br.readLocalDateTime(11));
        assertEquals(offsetDateTime, br.readOffsetDateTime(12));
        assertEquals(compactDec, br.readBigDecimal(13));
        assertEquals(hugeDec, br.readBigDecimal(14));
        assertEquals(SampleState.SETTLED, br.readEnum(15, SampleState.class));
        assertEquals(unicode, br.readString(16));
        assertNull(br.readString(17));
        br.finish();

        var sw = BinaryPayloadCodec.stringWriter(18, 256);
        sw.writeBoolean(0, true);
        sw.writeByte(1, (byte) -42);
        sw.writeShort(2, (short) -31_000);
        sw.writeInt(3, -123_456_789);
        sw.writeLong(4, 9_123_456_789_012_345L);
        sw.writeFloat(5, -3.14159f);
        sw.writeDouble(6, -0.0d);
        sw.writeUuid(7, uuid);
        sw.writeInstant(8, instant);
        sw.writeLocalDate(9, date);
        sw.writeLocalTime(10, time);
        sw.writeLocalDateTime(11, dateTime);
        sw.writeOffsetDateTime(12, offsetDateTime);
        sw.writeBigDecimal(13, compactDec);
        sw.writeBigDecimal(14, hugeDec);
        sw.writeEnum(15, SampleState.SETTLED);
        sw.writeString(16, unicode);
        sw.writeString(17, null);
        String wireText = sw.toString();
        assertTrue(BinaryPayloadCodec.isBinaryString(wireText));

        var sr = BinaryPayloadCodec.stringReader(wireText, 18);
        assertTrue(sr.readPrimitiveBoolean(0));
        assertEquals((byte) -42, sr.readPrimitiveByte(1));
        assertEquals((short) -31_000, sr.readPrimitiveShort(2));
        assertEquals(-123_456_789, sr.readPrimitiveInt(3));
        assertEquals(9_123_456_789_012_345L, sr.readPrimitiveLong(4));
        assertEquals(-3.14159f, sr.readPrimitiveFloat(5));
        assertEquals(Double.doubleToRawLongBits(-0.0d), Double.doubleToRawLongBits(sr.readPrimitiveDouble(6)));
        assertEquals(uuid, sr.readUuid(7));
        assertEquals(instant, sr.readInstant(8));
        assertEquals(date, sr.readLocalDate(9));
        assertEquals(time, sr.readLocalTime(10));
        assertEquals(dateTime, sr.readLocalDateTime(11));
        assertEquals(offsetDateTime, sr.readOffsetDateTime(12));
        assertEquals(compactDec, sr.readBigDecimal(13));
        assertEquals(hugeDec, sr.readBigDecimal(14));
        assertEquals(SampleState.SETTLED, sr.readEnum(15, SampleState.class));
        assertEquals(unicode, sr.readString(16));
        assertNull(sr.readString(17));
        sr.finish();
    }

    @Test
    void malformedFramesFailClosed() {
        var sw = BinaryPayloadCodec.stringWriter(2, 16);
        sw.writeLong(0, 42L);
        sw.writeString(1, "ok");
        String valid = sw.toString();

        assertThrows(CacheCodecException.class, () -> BinaryPayloadCodec.stringReader("~B2:", 2));
        assertThrows(CacheCodecException.class, () -> BinaryPayloadCodec.stringReader(valid + "x", 2).finish());
        assertThrows(
                CacheCodecException.class,
                () -> {
                    var r = BinaryPayloadCodec.stringReader(valid.substring(0, valid.length() - 1), 2);
                    r.readPrimitiveLong(0);
                    r.readString(1);
                });
    }
}
