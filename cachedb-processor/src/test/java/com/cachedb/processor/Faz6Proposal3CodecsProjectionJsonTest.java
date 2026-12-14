package com.reactor.cachedb.processor;

import static org.junit.jupiter.api.Assertions.*;

import com.reactor.cachedb.core.codec.BinaryPayloadCodec;
import com.reactor.cachedb.core.codec.PayloadCompressionCodec;
import com.reactor.cachedb.core.codec.PayloadEntityCodec;
import com.reactor.cachedb.core.crypto.CacheEncryptionException;
import com.reactor.cachedb.core.crypto.CacheKeyProvider;
import com.reactor.cachedb.core.crypto.EncryptedCodecSupport;
import com.reactor.cachedb.core.crypto.JcaFieldEncryption;
import com.reactor.cachedb.core.model.EntityCodec;
import com.reactor.cachedb.core.model.EntityMetadata;
import com.reactor.cachedb.core.projection.ProjectionSchema;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class Faz6Proposal3CodecsProjectionJsonTest {

    @TempDir Path temp;

    @Test
    @SuppressWarnings("unchecked")
    void projectionRecordGeneratesDirectTypedBinaryCodecAndDecodesLegacyV2AndV1() throws Exception {
        Map<String, String> sources = Map.of(
                "sample/OrderView.java", """
                        package sample;
                        import com.reactor.cachedb.annotations.CacheProjectionRecord;
                        import java.math.BigDecimal;
                        import java.time.*;
                        import java.util.UUID;
                        @CacheProjectionRecord
                        public record OrderView(
                                long id,
                                String title,
                                Integer count,
                                short rank,
                                double score,
                                Float ratio,
                                boolean active,
                                BigDecimal amount,
                                UUID traceId,
                                Instant createdAt,
                                LocalDate bizDate,
                                LocalDateTime updatedAt,
                                LocalTime cutoff
                        ) {}
                        """
        );
        var compiled = EncryptionCompilerFixture.compile(temp, sources);
        assertTrue(compiled.success(), compiled.diagnostics());
        String generated = compiled.source("sample/OrderViewProjectionSchema.java");
        assertTrue(generated.contains("DirectBinaryCodec"), generated);
        assertTrue(generated.contains("typedWriter"), generated);
        assertTrue(generated.contains("typedStringWriter"), generated);

        try (var loader = new java.net.URLClassLoader(
                new java.net.URL[] {compiled.classes().toUri().toURL()},
                getClass().getClassLoader())) {
            Class<?> viewType = loader.loadClass("sample.OrderView");
            Class<?> schemaClass = loader.loadClass("sample.OrderViewProjectionSchema");
            ProjectionSchema<Object> schema =
                    (ProjectionSchema<Object>) schemaClass.getField("SCHEMA").get(null);

            Object row = viewType.getConstructors()[0].newInstance(
                    42L, "İstanbul-🚀", 17, (short) 3, 98.5d, 0.75f, true,
                    new BigDecimal("1234.5600"),
                    UUID.fromString("98f482ac-4b22-4dce-b68a-44e882aee197"),
                    Instant.parse("2026-08-13T09:15:30.123Z"),
                    LocalDate.parse("2026-08-13"),
                    LocalDateTime.parse("2026-08-13T09:15:30.123"),
                    LocalTime.parse("09:15:30.123"));

            byte[] typedWire = schema.toWireBytes(row);
            assertEquals(BinaryPayloadCodec.MAGIC_0, typedWire[0]);
            assertEquals(BinaryPayloadCodec.VERSION_4_TYPED, typedWire[1]);
            assertEquals(row, schema.fromWireBytes(typedWire));

            // Offset-sliced decode without intermediate copy
            byte[] padded = new byte[typedWire.length + 7];
            System.arraycopy(typedWire, 0, padded, 4, typedWire.length);
            assertEquals(row, schema.fromWireBytes(padded, 4, typedWire.length));

            String typedStr = schema.toBinaryRedisValue(row);
            assertTrue(typedStr.startsWith("~B3:"), typedStr);
            assertEquals(row, schema.fromBinaryRedisValue(typedStr));
            assertEquals(row, schema.fromRedisValue(typedStr));

            // Legacy V1 payload still decodes cleanly
            String v1 = schema.toRedisValue(row);
            assertEquals(row, schema.fromRedisValue(v1));
            assertTrue(typedWire.length < v1.getBytes(StandardCharsets.UTF_8).length,
                    "Typed binary projection should be smaller than V1");

            // Legacy v0.19.6 ~B2: string-encoded projection frame still decodes transparently
            BinaryPayloadCodec.StringWriter legacyWriter = BinaryPayloadCodec.stringWriter(13, 256);
            legacyWriter.writeString(0, "42");
            legacyWriter.writeString(1, "İstanbul-🚀");
            legacyWriter.writeString(2, "17");
            legacyWriter.writeString(3, "3");
            legacyWriter.writeString(4, "98.5");
            legacyWriter.writeString(5, "0.75");
            legacyWriter.writeString(6, "true");
            legacyWriter.writeString(7, "1234.5600");
            legacyWriter.writeString(8, "98f482ac-4b22-4dce-b68a-44e882aee197");
            legacyWriter.writeString(9, "2026-08-13T09:15:30.123Z");
            legacyWriter.writeString(10, "2026-08-13");
            legacyWriter.writeString(11, "2026-08-13T09:15:30.123");
            legacyWriter.writeString(12, "09:15:30.123");
            assertEquals(row, schema.fromRedisValue(legacyWriter.toString()));

            // Direct columnValue switch lookup
            assertEquals(42L, schema.columnValue(row, "id"));
            assertEquals("İstanbul-🚀", schema.columnValue(row, "title"));
            assertNull(schema.columnValue(row, "nonexistent"));

            // Null boxed fields round-trip cleanly
            Object withNulls = viewType.getConstructors()[0].newInstance(
                    7L, null, null, (short) 0, 0.0d, null, false, null, null, null, null, null, null);
            assertEquals(withNulls, schema.fromWireBytes(schema.toWireBytes(withNulls)));
            assertEquals(withNulls, schema.fromRedisValue(schema.toBinaryRedisValue(withNulls)));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void encryptedEntityUsesCompactB2InEncodeWriteAndZeroAllocContextValidation() throws Exception {
        var compiled = EncryptionCompilerFixture.compile(temp, EncryptionCompilerFixture.recordSources(true));
        assertTrue(compiled.success(), compiled.diagnostics());
        String bindingSource = compiled.source("sample/ProtectedRowCacheBinding.java");
        assertFalse(bindingSource.contains("synchronized (this)"), "Generated binding must not use synchronized");
        assertTrue(bindingSource.contains("validateTenantNamespace"), bindingSource);

        try (var fixture = EncryptionCompilerFixture.load(compiled)) {
            EntityCodec<Object> codec = fixture.codec();
            EntityMetadata<Object, Object> metadata = fixture.metadata();
            assertTrue(codec.binaryWireCodec());
            assertSame(metadata.columns(), metadata.columns());
            assertSame(metadata.relations(), metadata.relations());

            EntityCodec.EncodedWrite write = codec.encodeWrite(fixture.entity());
            assertNull(write.wireBytes(), "Encrypted Redis payload stays UTF-8 compatible");
            assertNotNull(write.wireText());
            assertTrue(write.wireText().startsWith("~B2:"), write.wireText());
            assertEquals(fixture.entity(), codec.fromRedisValue(write.wireText()));

            String v1 = codec.toRedisValue(fixture.entity());
            assertTrue(write.wireText().length() < v1.length(),
                    "~B2: encrypted write should be smaller than V1");

            // Framed PayloadEntityCodec also produces ~B2:
            var framed = PayloadEntityCodec.wrap(fixture.unbound(), metadata, 0)
                    .bindEncryption(EncryptionCompilerFixture.keys("k1", EncryptionCompilerFixture.key("k1", 1)));
            String framedWire = framed.toRedisValue(fixture.entity());
            assertTrue(framedWire.startsWith("~B2:"), framedWire);
            assertEquals(fixture.entity(), framed.fromRedisValue(framedWire));

            // Offset-based fromWireBytes slice
            byte[] bin = codec.toWireBytes(fixture.entity());
            byte[] padded = new byte[bin.length + 5];
            System.arraycopy(bin, 0, padded, 3, bin.length);
            assertEquals(fixture.entity(), codec.fromWireBytes(padded, 3, bin.length));

            // Zero-alloc validation still fails closed on invalid tenant
            Map<String, Object> badTenant = codec.toColumns(fixture.entity());
            badTenant.put("tenant_id", "");
            assertThrows(CacheEncryptionException.class, () -> codec.fromLogicalColumns(badTenant));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void compressionPoolCryptoBase64JsonRecordAndBinaryCodecOffsetPathsRoundTrip() throws Exception {
        // 1. Pooled Deflater/Inflater ASCII & UTF-8 round-trip (text + raw binary)
        String asciiLarge = "order-status=ACTIVE;region=eu-west-1;".repeat(80);
        String utf8Large = "Müşteri-İstanbul-🚀-Ödeme-Başarılı;".repeat(80);
        String compAscii = PayloadCompressionCodec.compressIfBeneficial(asciiLarge, 64);
        String compUtf8 = PayloadCompressionCodec.compressIfBeneficial(utf8Large, 64);
        assertTrue(compAscii.startsWith("~Z:"));
        assertTrue(compUtf8.startsWith("~Z:"));
        assertEquals(asciiLarge, PayloadCompressionCodec.decompressIfNeeded(compAscii, 1024 * 1024));
        assertEquals(utf8Large, PayloadCompressionCodec.decompressIfNeeded(compUtf8, 1024 * 1024));

        byte[] rawLarge = utf8Large.getBytes(StandardCharsets.UTF_8);
        byte[] compBytes = PayloadCompressionCodec.compressBytesIfBeneficial(rawLarge, 64);
        assertEquals(PayloadCompressionCodec.BINARY_MAGIC_0, compBytes[0]);
        assertEquals(PayloadCompressionCodec.BINARY_COMPRESSED_MAGIC_1, compBytes[1]);
        assertArrayEquals(rawLarge, PayloadCompressionCodec.decompressBytesIfNeeded(compBytes, 1024 * 1024));

        // 2. Direct single-pass Base64url encryption/decryption + MAC key reuse across multiple values
        CacheKeyProvider provider = EncryptionCompilerFixture.keys(
                "k1", EncryptionCompilerFixture.key("k1", 1), EncryptionCompilerFixture.key("k2", 2));
        JcaFieldEncryption enc = EncryptedCodecSupport.bind(provider, Set.of("default"));
        for (String plain : List.of("", "a", "ab", "abc", "abcd", "hello-world", "İstanbul-🚀-1234567890")) {
            String cipher = enc.encrypt("default", "ns", "id-1", "col", plain);
            assertTrue(cipher.startsWith("~E1:k1:"));
            assertEquals(plain, enc.decrypt("default", "ns", "id-1", "col", cipher));
            String idx1 = enc.blindIndex("default", "ns", "col", plain);
            String idx2 = enc.blindIndex("default", "ns", "col", plain);
            assertEquals(idx1, idx2);
        }

        // 3. BinaryPayloadCodec.StringWriter.toUtf8BytesWithPrefix + offset StringReader
        BinaryPayloadCodec.StringWriter sw = BinaryPayloadCodec.stringWriter(2, 32);
        sw.writeString(0, "abc");
        sw.writeString(1, "İstanbul-🚀");
        byte[] prefix = "~C2:\u0000".getBytes(StandardCharsets.UTF_8);
        byte[] combined = sw.toUtf8BytesWithPrefix(prefix);
        String combinedStr = new String(combined, StandardCharsets.UTF_8);
        assertTrue(combinedStr.startsWith("~C2:\u0000~B2:"));
        BinaryPayloadCodec.StringReader sr = BinaryPayloadCodec.stringReader(combinedStr, 5, 2);
        assertEquals("abc", sr.readString(0));
        assertEquals("İstanbul-🚀", sr.readString(1));
        sr.finish();

        // 4. @CacheJsonRecord single-pass surrogate check via GeneratedJsonWriter + JsonArrayEncoding
        var compiled = EncryptionCompilerFixture.compile(temp, Map.of(
                "sample/JsonNote.java", """
                        package sample;
                        import com.reactor.cachedb.annotations.CacheJsonRecord;
                        @CacheJsonRecord
                        public record JsonNote(String text) {}
                        """
        ));
        assertTrue(compiled.success(), compiled.diagnostics());
        try (var loader = new java.net.URLClassLoader(
                new java.net.URL[] {compiled.classes().toUri().toURL()},
                getClass().getClassLoader())) {
            Class<?> noteType = loader.loadClass("sample.JsonNote");
            Class<?> codecType = loader.loadClass("sample.JsonNoteJsonCodec");
            @SuppressWarnings("unchecked")
            var jsonCodec = (com.reactor.cachedb.json.StreamingJsonCodec<Object>)
                    codecType.getField("INSTANCE").get(null);

            Object validNote = noteType.getConstructors()[0].newInstance("İstanbul-🚀");
            String encodedSingle = jsonCodec.encodeValue(validNote);
            assertEquals(validNote, jsonCodec.decodeValue(encodedSingle));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            jsonCodec.encodeArray(List.of(validNote), out);
            assertEquals(List.of(validNote), jsonCodec.decodeArray(out.toString(StandardCharsets.UTF_8)));

            Object badNote = noteType.getConstructors()[0].newInstance("bad-\uD800-surrogate");
            assertThrows(java.io.IOException.class, () -> jsonCodec.encodeValue(badNote));
        }
    }
}
