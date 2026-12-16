package com.reactor.cachedb.json;

import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonWriter;
import com.reactor.cachedb.core.codec.PayloadCompressionCodec;
import com.reactor.cachedb.core.crypto.CacheKeyProvider;
import com.reactor.cachedb.core.crypto.JcaFieldEncryption;
import com.reactor.cachedb.core.crypto.KeyMaterial;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies Faz 7 Proposal 5 (Öneri E — JSON + Crypto + Compression):
 * - Zero-copy JsonTokenReader + GeneratedJsonReader strict RFC-8259 decoding
 * - Resettable JsonTokenWriter + fused trustedAsciiField across multiple roots
 * - Intrusive Treiber-stack JcaFieldEncryption with zeroized reusable 512 B buffers & LUT Base64Url
 * - Intrusive Treiber-stack PayloadCompressionCodec with zero-copy slice compression
 */
class Faz7Proposal5JsonCryptoTest {

    record Sample(long id, String name, double amount, boolean active, BigDecimal fee, List<Integer> scores) {}

    static final class SampleCodec extends StreamingJsonCodec<Sample>
            implements GeneratedJsonWriter<Sample>, GeneratedJsonReader<Sample> {
        SampleCodec() { super(); }
        SampleCodec(JsonCodecLimits limits) { super(limits); }

        @Override public Class<Sample> valueType() { return Sample.class; }

        @Override public Sample readValue(JsonReader reader, JsonCodecLimits limits) {
            throw new AssertionError("GeneratedJsonReader must bypass Gson JsonReader!");
        }

        @Override public Sample readValue(JsonTokenReader reader, JsonCodecLimits limits) throws IOException {
            if (reader.isNull()) return null;
            long v0 = 0L; String v1 = null; double v2 = 0D; boolean v3 = false; BigDecimal v4 = null; List<Integer> v5 = null;
            reader.beginObject();
            while (reader.hasNextInObject()) {
                reader.readName();
                switch (reader.nameLength()) {
                    case 2 -> { if (reader.nameEquals("id")) v0 = JsonValues.longPrimitive(reader, limits); else reader.skipValue(); }
                    case 3 -> { if (reader.nameEquals("fee")) v4 = JsonValues.decimal(reader, limits); else reader.skipValue(); }
                    case 4 -> { if (reader.nameEquals("name")) v1 = JsonStrings.read(reader, limits); else reader.skipValue(); }
                    case 6 -> {
                        if (reader.nameEquals("amount")) v2 = JsonValues.doublePrimitive(reader, limits);
                        else if (reader.nameEquals("active")) v3 = JsonValues.booleanPrimitive(reader, limits);
                        else if (reader.nameEquals("scores")) v5 = JsonValues.list(reader, limits, JsonValues::integer);
                        else reader.skipValue();
                    }
                    default -> reader.skipValue();
                }
                reader.afterObjectValue();
            }
            reader.endObject();
            return new Sample(v0, v1, v2, v3, v4, v5);
        }

        @Override public void writeValue(JsonWriter writer, Sample value, JsonCodecLimits limits) {
            throw new AssertionError("GeneratedJsonWriter must bypass Gson JsonWriter!");
        }

        @Override public void writeValue(JsonTokenWriter writer, Sample value, JsonCodecLimits limits) throws IOException {
            if (value == null) { writer.nullValue(); return; }
            writer.beginObject();
            writer.trustedAsciiField(2, "\"id\":", ",\"id\":");
            JsonValues.number(writer, value.id(), limits);
            writer.trustedAsciiField(4, "\"name\":", ",\"name\":");
            JsonStrings.write(writer, value.name(), limits);
            writer.trustedAsciiField(6, "\"amount\":", ",\"amount\":");
            JsonValues.number(writer, value.amount(), limits);
            writer.trustedAsciiField(6, "\"active\":", ",\"active\":");
            JsonValues.bool(writer, value.active(), limits);
            writer.trustedAsciiField(3, "\"fee\":", ",\"fee\":");
            JsonValues.number(writer, value.fee(), limits);
            writer.trustedAsciiField(6, "\"scores\":", ",\"scores\":");
            JsonValues.list(writer, value.scores(), limits, JsonValues::number);
            writer.endObject();
        }
    }

    @Test
    void generatedTokenReaderAndResettableWriterRoundTripAndEnforceStrictRfc8259() throws Exception {
        SampleCodec codec = new SampleCodec();
        Sample s1 = new Sample(42L, "hello \"Türkçe\" \n🚀", 19.75d, true, new BigDecimal("1.2500"), List.of(10, 20, -3));
        Sample s2 = new Sample(-9999999999999L, null, 0.0d, false, null, List.of());

        String singleJson = codec.encodeValue(s1);
        assertEquals(s1, codec.decodeValue(singleJson));

        // Reuse single JsonTokenWriter across multiple roots in JsonArrayEncoding.open()
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (var encoder = codec.openEncoder(out, () -> {})) {
            encoder.writeArray(List.of(s1, s2));
            String firstRoot = out.toString(StandardCharsets.UTF_8);
            assertEquals(List.of(s1, s2), codec.decodeArray(firstRoot));

            out.reset();
            encoder.writeArray(List.of(s2));
            String secondRoot = out.toString(StandardCharsets.UTF_8);
            assertEquals(List.of(s2), codec.decodeArray(secondRoot));
        }

        // Unknown nested object skipping
        Sample withUnknown = codec.decodeValue(
                "{\"extra\":{\"nested\":[1,true,null,\"abc\"]},\"id\":7,\"name\":\"ok\",\"active\":true,\"scores\":[1]}");
        assertEquals(7L, withUnknown.id());
        assertEquals("ok", withUnknown.name());

        // Strict RFC-8259 rejections
        assertThrows(IOException.class, () -> codec.decodeValue("{\"id\":01}"));
        assertThrows(IOException.class, () -> codec.decodeValue("{\"id\":1,}"));
        assertThrows(IOException.class, () -> codec.decodeValue("{\"id\":1} trailing"));
        assertThrows(IOException.class, () -> codec.decodeValue("{\"name\":\"bad\nctrl\"}"));
        assertThrows(IOException.class, () -> codec.decodeArray("[{\"id\":1},]"));

        // Nesting depth enforcement
        SampleCodec shallow = new SampleCodec(new JsonCodecLimits(2, 100, 128, 4096));
        assertThrows(IOException.class, () -> shallow.decodeValue("{\"extra\":{\"deep\":{\"tooDeep\":1}}}"));
    }

    @Test
    void treiberStackEncryptionAndCompressionWorkForSmallAndLargePayloads() {
        byte[] aesBytes = new byte[32];
        byte[] macBytes = new byte[32];
        Arrays.fill(aesBytes, (byte) 0x3A);
        Arrays.fill(macBytes, (byte) 0x5C);
        KeyMaterial key = new KeyMaterial("k1", aesBytes, macBytes);
        CacheKeyProvider provider = new CacheKeyProvider() {
            @Override public KeyMaterial current(String ring) { return key; }
            @Override public Optional<KeyMaterial> byId(String ring, String id) {
                return "k1".equals(id) ? Optional.of(key) : Optional.empty();
            }
        };
        JcaFieldEncryption enc = new JcaFieldEncryption(provider);

        // Small <= 512 B (reusable zeroized buffers)
        String smallPlain = "alice@example.com — Türkçe 🔐";
        String smallCipher = enc.encrypt("pii", "users", "u-1", "email", smallPlain);
        assertTrue(smallCipher.startsWith("~E1:k1:"));
        assertEquals(smallPlain, enc.decrypt("pii", "users", "u-1", "email", smallCipher));

        // Large > 512 B (heap fallback)
        String largePlain = "x".repeat(2048);
        String largeCipher = enc.encrypt("pii", "users", "u-1", "bio", largePlain);
        assertEquals(largePlain, enc.decrypt("pii", "users", "u-1", "bio", largeCipher));

        // Blind index & intent MAC
        String b1 = enc.blindIndex("pii", "users", "email", smallPlain);
        assertTrue(b1.startsWith("~B1:"));
        assertEquals(47, b1.length());
        assertEquals(b1, enc.blindIndex("pii", "users", "email", smallPlain));

        String i1 = enc.intentMac("pii", "users", "batch", List.of("a", "b"));
        assertTrue(i1.startsWith("~I1:"));
        assertEquals(47, i1.length());

        // Zero-copy slice compression round-trip
        byte[] padded = ("____" + "compressible-payload-".repeat(40) + "____").getBytes(StandardCharsets.UTF_8);
        byte[] compressed = PayloadCompressionCodec.compressBytesIfBeneficial(padded, 4, padded.length - 8, 64);
        assertTrue(PayloadCompressionCodec.isBinaryCompressed(compressed));
        assertTrue(compressed.length < padded.length - 8);
        byte[] restored = PayloadCompressionCodec.decompressBytesIfNeeded(compressed, 65_536);
        assertArrayEquals(Arrays.copyOfRange(padded, 4, padded.length - 4), restored);
    }
}
