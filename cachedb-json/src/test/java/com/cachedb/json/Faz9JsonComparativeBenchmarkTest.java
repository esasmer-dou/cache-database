package com.reactor.cachedb.json;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.management.ThreadMXBean;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.StringWriter;
import java.lang.management.ManagementFactory;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/**
 * Deterministic JDK 21 comparative benchmark for Faz 9 JSON items:
 * - F12 JSON: JsonCodecLimits.defaults() singleton, JsonTokenWriter direct StringBuilder sink,
 *             trustedAsciiString, trustedPreQuotedString enum LUT, trustedNumber
 * - F10 JSON: Striped platform ThreadLocal + 64-slot VT pools in JsonArrayEncoding & JsonUtf8Writer
 */
class Faz9JsonComparativeBenchmarkTest {

    private static final ThreadMXBean THREAD_MX =
            (ThreadMXBean) ManagementFactory.getThreadMXBean();

    private static long allocBytes() {
        return THREAD_MX.getCurrentThreadAllocatedBytes();
    }

    enum Status { ACTIVE, PENDING, CLOSED }

    record OrderDto(UUID id, Status status, Instant createdAt, BigDecimal amount, double rate, long seq) {}

    private static final String[] STATUS_QUOTED = JsonValues.preQuoteEnumConstants(Status.values());

    @Test
    void benchmarkF12AndF10_JsonDirectSinkTrustedPrimitivesAndStripedPools() throws Exception {
        assertSame(JsonCodecLimits.defaults(), JsonCodecLimits.defaults(), "defaults() must return singleton");
        JsonCodecLimits limits = JsonCodecLimits.defaults();
        OrderDto dto = new OrderDto(
                UUID.fromString("123e4567-e89b-12d3-a456-426614174000"),
                Status.ACTIVE,
                Instant.parse("2026-04-12T10:15:30Z"),
                new BigDecimal("199.95"),
                1.0875,
                42_001L);

        StreamingJsonCodec<OrderDto> legacyStyleCodec = new StreamingJsonCodec<>() {
            @Override public Class<OrderDto> valueType() { return OrderDto.class; }
            @Override public OrderDto readValue(com.google.gson.stream.JsonReader r, JsonCodecLimits l) { throw new UnsupportedOperationException(); }
            @Override public void writeValue(com.google.gson.stream.JsonWriter w, OrderDto v, JsonCodecLimits l) throws IOException {
                w.beginObject();
                w.name("id"); JsonValues.string(w, v.id().toString(), l);
                w.name("status"); JsonValues.string(w, v.status().name(), l);
                w.name("createdAt"); JsonValues.string(w, v.createdAt().toString(), l);
                w.name("amount"); JsonValues.number(w, v.amount(), l);
                w.name("rate"); JsonValues.number(w, v.rate(), l);
                w.name("seq"); JsonValues.number(w, v.seq(), l);
                w.endObject();
            }
        };

        final class Faz9Codec extends StreamingJsonCodec<OrderDto> implements GeneratedJsonWriter<OrderDto> {
            @Override public Class<OrderDto> valueType() { return OrderDto.class; }
            @Override public OrderDto readValue(com.google.gson.stream.JsonReader r, JsonCodecLimits l) { throw new UnsupportedOperationException(); }
            @Override public void writeValue(com.google.gson.stream.JsonWriter w, OrderDto v, JsonCodecLimits l) throws IOException {
                legacyStyleCodec.writeValue(w, v, l);
            }
            @Override public void writeValue(JsonTokenWriter w, OrderDto v, JsonCodecLimits l) throws IOException {
                w.beginObject();
                w.trustedAsciiField(2, "\"id\":", ",\"id\":");
                JsonValues.trustedAsciiString(w, v.id().toString(), l);
                w.trustedAsciiField(6, "\"status\":", ",\"status\":");
                JsonValues.enumValue(w, v.status(), STATUS_QUOTED, l);
                w.trustedAsciiField(9, "\"createdAt\":", ",\"createdAt\":");
                JsonValues.trustedAsciiString(w, v.createdAt().toString(), l);
                w.trustedAsciiField(6, "\"amount\":", ",\"amount\":");
                JsonValues.number(w, v.amount(), l);
                w.trustedAsciiField(4, "\"rate\":", ",\"rate\":");
                JsonValues.number(w, v.rate(), l);
                w.trustedAsciiField(3, "\"seq\":", ",\"seq\":");
                JsonValues.number(w, v.seq(), l);
                w.endObject();
            }
        }
        Faz9Codec faz9Codec = new Faz9Codec();

        // Compare legacy Writer-backed JsonTokenWriter (v0.19.9) vs Faz 9 direct-StringBuilder + trusted primitives
        String expected = JsonArrayEncoding.encodeSingle(faz9Codec, limits, dto);
        assertEquals(JsonArrayEncoding.encodeSingle(legacyStyleCodec, limits, dto), expected);

        int iters = 60_000;
        for (int i = 0; i < 5_000; i++) {
            writeViaLegacyWriter(dto, limits);
            JsonArrayEncoding.encodeSingle(faz9Codec, limits, dto);
        }

        long a0 = allocBytes();
        long t0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            if (!expected.equals(writeViaLegacyWriter(dto, limits))) throw new AssertionError();
        }
        long beforeNs = System.nanoTime() - t0;
        long beforeAlloc = allocBytes() - a0;

        long a1 = allocBytes();
        long t1 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            if (!expected.equals(JsonArrayEncoding.encodeSingle(faz9Codec, limits, dto))) throw new AssertionError();
        }
        long afterNs = System.nanoTime() - t1;
        long afterAlloc = allocBytes() - a1;

        // Multi-VT concurrency throughput for striped JsonArrayEncoding + JsonUtf8Writer pools
        int vtThreads = 8;
        int vtOps = 3_000;
        long vtStart = System.nanoTime();
        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> fs = new ArrayList<>();
            for (int t = 0; t < vtThreads; t++) {
                fs.add(exec.submit(() -> {
                    ByteArrayOutputStream baos = new ByteArrayOutputStream(256);
                    for (int i = 0; i < vtOps; i++) {
                        String s = JsonArrayEncoding.encodeSingle(faz9Codec, limits, dto);
                        baos.reset();
                        try (var enc = JsonArrayEncoding.open(faz9Codec, limits, baos, () -> {})) {
                            enc.writeArray(List.of(dto));
                        }
                        if (baos.size() < s.length()) throw new AssertionError();
                    }
                    return null;
                }));
            }
            for (var f : fs) f.get();
        }
        long vtNs = System.nanoTime() - vtStart;
        double vtRps = (vtThreads * vtOps) / (vtNs / 1e9);

        System.out.printf(Locale.ROOT,
                "[FAZ9-F12/F10-JSON] encodeSingle (%d ops): BEFORE=%.3f us (%.1f B) | AFTER=%.3f us (%.1f B) | speedup=%.2fx | alloc=-%.1f%% | VT-8 striped encode+utf8=%.0f ops/s%n",
                iters, beforeNs / 1000.0 / iters, (double) beforeAlloc / iters,
                afterNs / 1000.0 / iters, (double) afterAlloc / iters,
                (double) beforeNs / Math.max(1L, afterNs),
                (1.0 - (double) afterAlloc / beforeAlloc) * 100.0, vtRps);

        assertTrue(afterAlloc < beforeAlloc, "Direct StringBuilder sink + pooled slot must reduce heap allocation");
    }

    private static String writeViaLegacyWriter(OrderDto v, JsonCodecLimits l) throws IOException {
        StringWriter sw = new StringWriter(256);
        JsonTokenWriter w = new JsonTokenWriter(sw, new JsonCodecLimits(64, 100_000, 1024, 16 * 1024 * 1024));
        w.beginObject();
        w.trustedAsciiField(2, "\"id\":", ",\"id\":");
        w.value(v.id().toString());
        w.trustedAsciiField(6, "\"status\":", ",\"status\":");
        w.value(v.status().name());
        w.trustedAsciiField(9, "\"createdAt\":", ",\"createdAt\":");
        w.value(v.createdAt().toString());
        w.trustedAsciiField(6, "\"amount\":", ",\"amount\":");
        w.value(v.amount(), l);
        w.trustedAsciiField(4, "\"rate\":", ",\"rate\":");
        w.value(v.rate());
        w.trustedAsciiField(3, "\"seq\":", ",\"seq\":");
        w.value(v.seq());
        w.endObject();
        w.close();
        return sw.toString();
    }
}
