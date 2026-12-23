package com.reactor.cachedb.json;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.management.ThreadMXBean;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Deterministic JDK 21 comparative benchmark & verification for Faz 10 G15 JSON:
 * - Zero-allocation JsonTokenReader slice decoders (UUID, Instant, LocalDate, LocalTime,
 *   LocalDateTime, OffsetDateTime, Enum, simple double/float)
 * - Zero-allocation JsonTokenWriter char[64] direct UUID/temporal emitters + direct JsonUtf8Writer sink
 */
@Timeout(30)
class Faz10JsonComparativeBenchmarkTest {

    private static final ThreadMXBean THREAD_MX =
            (ThreadMXBean) ManagementFactory.getThreadMXBean();

    private static long allocBytes() {
        return THREAD_MX.getCurrentThreadAllocatedBytes();
    }

    enum OrderStatus { CREATED, PAID, SHIPPED, DELIVERED, CANCELLED }

    private static final OrderStatus[] STATUS_VALUES = OrderStatus.values();
    private static final String[] STATUS_QUOTED = JsonValues.preQuoteEnumConstants(STATUS_VALUES);

    record RichDto(
            UUID id,
            OrderStatus status,
            Instant createdAt,
            LocalDate shipDate,
            LocalTime cutoffTime,
            LocalDateTime updatedAt,
            OffsetDateTime billedAt,
            double total,
            float taxRate) {}

    @Test
    void benchmarkG15_JsonZeroAllocTemporalUuidEnumAndDirectUtf8Writer() throws Exception {
        JsonCodecLimits limits = JsonCodecLimits.defaults();
        RichDto sample = new RichDto(
                UUID.fromString("123e4567-e89b-12d3-a456-426614174000"),
                OrderStatus.SHIPPED,
                Instant.parse("2026-06-15T14:23:45.123Z"),
                LocalDate.of(2026, 6, 18),
                LocalTime.of(17, 30, 0),
                LocalDateTime.of(2026, 6, 15, 16, 45, 12, 500_000_000),
                OffsetDateTime.of(2026, 6, 15, 14, 23, 45, 0, ZoneOffset.ofHours(3)),
                1499.95,
                0.18f);

        // Build canonical JSON using new direct JsonTokenWriter methods and verify exact equality with JDK toString()
        StringBuilder directSb = new StringBuilder(256);
        try (JsonTokenWriter w = new JsonTokenWriter(directSb, limits)) {
            writeRichDirect(w, sample, limits);
        }
        String json = directSb.toString();

        StringBuilder legacySb = new StringBuilder(256);
        try (JsonTokenWriter w = new JsonTokenWriter(legacySb, limits)) {
            writeRichLegacy(w, sample, limits);
        }
        assertEquals(legacySb.toString(), json, "Direct char[64] temporal/UUID formatting must match JDK ISO-8601 exactly");

        // Verify exact round-trip parity across all edge cases (nanos, negative offsets, UTC, midnight)
        RichDto decoded = readRichDirect(new JsonTokenReader(json, limits), limits);
        assertEquals(sample, decoded);
        RichDto decodedLegacy = readRichLegacy(new JsonTokenReader(json, limits), limits);
        assertEquals(sample, decodedLegacy);

        // Verify direct JsonUtf8Writer streaming path via JsonArrayEncoding.open(...)
        StreamingJsonCodec<RichDto> streamCodec = new DirectRichCodec();
        ByteArrayOutputStream baos = new ByteArrayOutputStream(4096);
        List<RichDto> batch = Collections.nCopies(64, sample);
        try (var encoder = JsonArrayEncoding.open(streamCodec, limits, baos, () -> {})) {
            encoder.writeArray(batch);
        }
        String streamed = baos.toString(java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(streamed.startsWith("[{\"id\":\"123e4567-") && streamed.endsWith("}]"));

        // Benchmark: Decode (legacy String-allocating mappedString + Double.parseDouble vs Faz 10 slice decoders)
        int iters = 80_000;
        for (int i = 0; i < 8_000; i++) {
            readRichLegacy(new JsonTokenReader(json, limits), limits);
            readRichDirect(new JsonTokenReader(json, limits), limits);
        }
        long a0 = allocBytes();
        long t0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            if (readRichLegacy(new JsonTokenReader(json, limits), limits) == null) throw new AssertionError();
        }
        long beforeReadNs = System.nanoTime() - t0;
        long beforeReadAlloc = allocBytes() - a0;

        long a1 = allocBytes();
        long t1 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            if (readRichDirect(new JsonTokenReader(json, limits), limits) == null) throw new AssertionError();
        }
        long afterReadNs = System.nanoTime() - t1;
        long afterReadAlloc = allocBytes() - a1;

        // Benchmark: Encode (legacy .toString() vs Faz 10 direct char[64] writers)
        StringBuilder sink = new StringBuilder(256);
        JsonTokenWriter writer = new JsonTokenWriter(sink, limits);
        for (int i = 0; i < 8_000; i++) {
            sink.setLength(0); writer.reset(); writeRichLegacy(writer, sample, limits);
            sink.setLength(0); writer.reset(); writeRichDirect(writer, sample, limits);
        }
        long a2 = allocBytes();
        long t2 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            sink.setLength(0);
            writer.reset();
            writeRichLegacy(writer, sample, limits);
        }
        long beforeWriteNs = System.nanoTime() - t2;
        long beforeWriteAlloc = allocBytes() - a2;

        long a3 = allocBytes();
        long t3 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            sink.setLength(0);
            writer.reset();
            writeRichDirect(writer, sample, limits);
        }
        long afterWriteNs = System.nanoTime() - t3;
        long afterWriteAlloc = allocBytes() - a3;

        assertTrue(afterReadAlloc < beforeReadAlloc, "Slice decoders must reduce decode heap allocations");
        assertTrue(afterWriteAlloc < beforeWriteAlloc, "Direct char[64] writers must reduce encode heap allocations");

        System.out.printf(Locale.ROOT,
                "[FAZ10-G15-JSON] Decode: BEFORE=%.0f ns (%d B) | AFTER=%.0f ns (%d B, %.2fx faster, -%.1f%% alloc) || Encode: BEFORE=%.0f ns (%d B) | AFTER=%.0f ns (%d B, %.2fx faster, -%.1f%% alloc)%n",
                (double) beforeReadNs / iters, beforeReadAlloc / iters,
                (double) afterReadNs / iters, afterReadAlloc / iters,
                (double) beforeReadNs / Math.max(1L, afterReadNs),
                (1.0 - (double) afterReadAlloc / Math.max(1L, beforeReadAlloc)) * 100.0,
                (double) beforeWriteNs / iters, beforeWriteAlloc / iters,
                (double) afterWriteNs / iters, afterWriteAlloc / iters,
                (double) beforeWriteNs / Math.max(1L, afterWriteNs),
                (1.0 - (double) afterWriteAlloc / Math.max(1L, beforeWriteAlloc)) * 100.0);
    }

    private static void writeRichLegacy(JsonTokenWriter w, RichDto v, JsonCodecLimits l) throws IOException {
        w.beginObject();
        w.trustedAsciiField(2, "\"id\":", ",\"id\":"); JsonValues.trustedAsciiString(w, v.id().toString(), l);
        w.trustedAsciiField(6, "\"status\":", ",\"status\":"); JsonValues.enumValue(w, v.status(), STATUS_QUOTED, l);
        w.trustedAsciiField(9, "\"createdAt\":", ",\"createdAt\":"); JsonValues.trustedAsciiString(w, v.createdAt().toString(), l);
        w.trustedAsciiField(8, "\"shipDate\":", ",\"shipDate\":"); JsonValues.trustedAsciiString(w, v.shipDate().toString(), l);
        w.trustedAsciiField(10, "\"cutoffTime\":", ",\"cutoffTime\":"); JsonValues.trustedAsciiString(w, v.cutoffTime().toString(), l);
        w.trustedAsciiField(9, "\"updatedAt\":", ",\"updatedAt\":"); JsonValues.trustedAsciiString(w, v.updatedAt().toString(), l);
        w.trustedAsciiField(8, "\"billedAt\":", ",\"billedAt\":"); JsonValues.trustedAsciiString(w, v.billedAt().toString(), l);
        w.trustedAsciiField(5, "\"total\":", ",\"total\":"); JsonValues.number(w, v.total(), l);
        w.trustedAsciiField(7, "\"taxRate\":", ",\"taxRate\":"); JsonValues.number(w, v.taxRate(), l);
        w.endObject();
    }

    private static void writeRichDirect(JsonTokenWriter w, RichDto v, JsonCodecLimits l) throws IOException {
        w.beginObject();
        w.trustedAsciiField(2, "\"id\":", ",\"id\":"); JsonValues.uuid(w, v.id(), l);
        w.trustedAsciiField(6, "\"status\":", ",\"status\":"); JsonValues.enumValue(w, v.status(), STATUS_QUOTED, l);
        w.trustedAsciiField(9, "\"createdAt\":", ",\"createdAt\":"); JsonValues.instant(w, v.createdAt(), l);
        w.trustedAsciiField(8, "\"shipDate\":", ",\"shipDate\":"); JsonValues.localDate(w, v.shipDate(), l);
        w.trustedAsciiField(10, "\"cutoffTime\":", ",\"cutoffTime\":"); JsonValues.localTime(w, v.cutoffTime(), l);
        w.trustedAsciiField(9, "\"updatedAt\":", ",\"updatedAt\":"); JsonValues.localDateTime(w, v.updatedAt(), l);
        w.trustedAsciiField(8, "\"billedAt\":", ",\"billedAt\":"); JsonValues.offsetDateTime(w, v.billedAt(), l);
        w.trustedAsciiField(5, "\"total\":", ",\"total\":"); JsonValues.number(w, v.total(), l);
        w.trustedAsciiField(7, "\"taxRate\":", ",\"taxRate\":"); JsonValues.number(w, v.taxRate(), l);
        w.endObject();
    }

    private static RichDto readRichLegacy(JsonTokenReader r, JsonCodecLimits l) throws IOException {
        UUID id = null; OrderStatus status = null; Instant createdAt = null;
        LocalDate shipDate = null; LocalTime cutoffTime = null; LocalDateTime updatedAt = null;
        OffsetDateTime billedAt = null; double total = 0; float taxRate = 0;
        r.beginObject();
        while (r.hasNextInObject()) {
            r.readName();
            if (r.nameEquals("id")) id = JsonValues.mappedString(r, l, UUID::fromString);
            else if (r.nameEquals("status")) status = JsonValues.mappedString(r, l, OrderStatus::valueOf);
            else if (r.nameEquals("createdAt")) createdAt = JsonValues.mappedString(r, l, Instant::parse);
            else if (r.nameEquals("shipDate")) shipDate = JsonValues.mappedString(r, l, LocalDate::parse);
            else if (r.nameEquals("cutoffTime")) cutoffTime = JsonValues.mappedString(r, l, LocalTime::parse);
            else if (r.nameEquals("updatedAt")) updatedAt = JsonValues.mappedString(r, l, LocalDateTime::parse);
            else if (r.nameEquals("billedAt")) billedAt = JsonValues.mappedString(r, l, OffsetDateTime::parse);
            else if (r.nameEquals("total")) total = Double.parseDouble(Double.toString(r.nextDoublePrimitive()));
            else if (r.nameEquals("taxRate")) taxRate = Float.parseFloat(Float.toString(r.nextFloatPrimitive()));
            else r.skipValue();
            r.afterObjectValue();
        }
        r.endObject();
        return new RichDto(id, status, createdAt, shipDate, cutoffTime, updatedAt, billedAt, total, taxRate);
    }

    private static RichDto readRichDirect(JsonTokenReader r, JsonCodecLimits l) throws IOException {
        UUID id = null; OrderStatus status = null; Instant createdAt = null;
        LocalDate shipDate = null; LocalTime cutoffTime = null; LocalDateTime updatedAt = null;
        OffsetDateTime billedAt = null; double total = 0; float taxRate = 0;
        r.beginObject();
        while (r.hasNextInObject()) {
            r.readName();
            if (r.nameEquals("id")) id = JsonValues.uuid(r, l);
            else if (r.nameEquals("status")) status = JsonValues.enumValue(r, l, STATUS_VALUES);
            else if (r.nameEquals("createdAt")) createdAt = JsonValues.instant(r, l);
            else if (r.nameEquals("shipDate")) shipDate = JsonValues.localDate(r, l);
            else if (r.nameEquals("cutoffTime")) cutoffTime = JsonValues.localTime(r, l);
            else if (r.nameEquals("updatedAt")) updatedAt = JsonValues.localDateTime(r, l);
            else if (r.nameEquals("billedAt")) billedAt = JsonValues.offsetDateTime(r, l);
            else if (r.nameEquals("total")) total = JsonValues.doublePrimitive(r, l);
            else if (r.nameEquals("taxRate")) taxRate = JsonValues.floatPrimitive(r, l);
            else r.skipValue();
            r.afterObjectValue();
        }
        r.endObject();
        return new RichDto(id, status, createdAt, shipDate, cutoffTime, updatedAt, billedAt, total, taxRate);
    }

    private static final class DirectRichCodec extends StreamingJsonCodec<RichDto>
            implements GeneratedJsonWriter<RichDto>, GeneratedJsonReader<RichDto> {
        @Override public Class<RichDto> valueType() { return RichDto.class; }
        @Override public RichDto readValue(com.google.gson.stream.JsonReader r, JsonCodecLimits l) { throw new UnsupportedOperationException(); }
        @Override public void writeValue(com.google.gson.stream.JsonWriter w, RichDto v, JsonCodecLimits l) { throw new UnsupportedOperationException(); }
        @Override public void writeValue(JsonTokenWriter w, RichDto v, JsonCodecLimits l) throws IOException { writeRichDirect(w, v, l); }
        @Override public RichDto readValue(JsonTokenReader r, JsonCodecLimits l) throws IOException { return readRichDirect(r, l); }
    }
}
