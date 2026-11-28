package com.reactor.cachedb.core;

import static org.junit.jupiter.api.Assertions.*;

import com.reactor.cachedb.core.cache.CachePolicy;
import com.reactor.cachedb.core.codec.BinaryPayloadCodec;
import com.reactor.cachedb.core.codec.CachePayloadUpcaster;
import com.reactor.cachedb.core.codec.PayloadCompressionCodec;
import com.reactor.cachedb.core.codec.PayloadEntityCodec;
import com.reactor.cachedb.core.config.ResourceLimits;
import com.reactor.cachedb.core.model.EntityCodec;
import com.reactor.cachedb.core.model.EntityMetadata;
import com.reactor.cachedb.core.model.RelationDefinition;
import com.reactor.cachedb.core.page.NoOpEntityPageLoader;
import com.reactor.cachedb.core.projection.ProjectionSchema;
import com.reactor.cachedb.core.registry.DefaultEntityRegistry;
import com.reactor.cachedb.core.registry.EntityBinding;
import com.reactor.cachedb.core.relation.NoOpRelationBatchLoader;
import com.reactor.cachedb.core.tenant.CacheTenantContext;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

class Faz3CoreOptimizationsTest {

    enum Status { OPEN, PENDING, CLOSED }

    record SampleRow(Long id, String name, Status status, BigDecimal amount, OffsetDateTime updatedAt, String note) {}

    record SummaryProjection(Long id, String title, BigDecimal total, Instant createdAt) {}

    @Test
    void projectionSchemaBinaryV2RoundTripsNullFieldsWithoutIllegalArgumentException() {
        ProjectionSchema<SummaryProjection> schema = ProjectionSchema.<SummaryProjection>builder()
                .longColumn("id", SummaryProjection::id)
                .stringColumn("title", SummaryProjection::title)
                .decimalColumn("total", SummaryProjection::total)
                .instantColumn("created_at", SummaryProjection::createdAt)
                .decodeWith(row -> new SummaryProjection(
                        row.longValue("id"),
                        row.string("title"),
                        row.decimal("total"),
                        row.instant("created_at")))
                .build();

        SummaryProjection withNulls = new SummaryProjection(42L, null, null, null);
        byte[] wire = schema.toWireBytes(withNulls);
        assertEquals(withNulls, schema.fromWireBytes(wire));

        String binStr = schema.toBinaryRedisValue(withNulls);
        assertEquals(withNulls, schema.fromBinaryRedisValue(binStr));

        SummaryProjection populated = new SummaryProjection(
                7L, "İstanbul-🚀", new BigDecimal("199.95"), Instant.parse("2026-05-01T10:15:30Z"));
        assertEquals(populated, schema.fromWireBytes(schema.toWireBytes(populated)));
        assertEquals(populated, schema.fromBinaryRedisValue(schema.toBinaryRedisValue(populated)));
    }

    @Test
    void defaultEntityRegistryCopyOnWriteSnapshotSupportsLockFreeFindByTypeUnderConcurrency() throws Exception {
        DefaultEntityRegistry registry = new DefaultEntityRegistry(ResourceLimits.defaults());
        EntityMetadata<SampleRow, Long> metadata = sampleMetadata(1);
        EntityCodec<SampleRow> codec = binarySampleCodec();
        EntityBinding<SampleRow, Long> binding = registry.register(
                metadata, codec, CachePolicy.defaults(), new NoOpRelationBatchLoader<>(), new NoOpEntityPageLoader<>());

        assertSame(binding, registry.find("SampleRow").orElseThrow());
        assertSame(binding, registry.findByType(SampleRow.class).orElseThrow());
        assertTrue(registry.findByType(String.class).isEmpty());
        // Copy-on-write snapshot returns stable unmodifiable list without per-call copying.
        assertSame(registry.all(), registry.all());
        assertSame(registry.projections("SampleRow"), registry.projections("SampleRow"));

        try (ExecutorService pool = Executors.newFixedThreadPool(4)) {
            List<Future<Integer>> futures = new ArrayList<>();
            for (int t = 0; t < 4; t++) {
                futures.add(pool.submit(() -> {
                    int hits = 0;
                    for (int i = 0; i < 5_000; i++) {
                        if (registry.findByType(SampleRow.class).isPresent()
                                && registry.find("SampleRow").isPresent()
                                && registry.all().size() == 1) {
                            hits++;
                        }
                    }
                    return hits;
                }));
            }
            for (Future<Integer> future : futures) {
                assertEquals(5_000, future.get(10, TimeUnit.SECONDS));
            }
        }
    }

    @Test
    void binaryPayloadCodecPooledBuffersEnumConstantsAndWidePresenceMaskWorkAcrossFormats() {
        Status[] constants = Status.values();
        OffsetDateTime odt = OffsetDateTime.of(2026, 6, 15, 14, 30, 45, 123_456_789, ZoneOffset.ofHours(3));
        UUID uuid = UUID.fromString("123e4567-e89b-12d3-a456-426614174000");

        // Standard <= 64 fields with pooled buffers, double-call safety, ASCII & non-ASCII strings, enums, ODT.
        BinaryPayloadCodec.Writer writer = BinaryPayloadCodec.writer(8, 128);
        writer.writeLong(0, 999L);
        writer.writeString(1, "pure-ascii-fast-path");
        writer.writeString(2, "Türkçe-UTF8-🚀");
        writer.writeEnum(3, Status.PENDING);
        writer.writeOffsetDateTime(4, odt);
        writer.writeUuid(5, uuid);
        writer.writeBigDecimal(6, new BigDecimal("12345.6789"));
        // field 7 intentionally omitted (null)
        byte[] bytes1 = writer.toByteArray();
        byte[] bytes2 = writer.toByteArray();
        assertArrayEquals(bytes1, bytes2);

        BinaryPayloadCodec.Reader reader = BinaryPayloadCodec.reader(bytes1, 8);
        assertEquals(999L, reader.readPrimitiveLong(0));
        assertEquals("pure-ascii-fast-path", reader.readString(1));
        assertEquals("Türkçe-UTF8-🚀", reader.readString(2));
        assertEquals(Status.PENDING, reader.readEnum(3, constants));
        assertEquals(odt, reader.readOffsetDateTime(4));
        assertEquals(uuid, reader.readUuid(5));
        assertEquals(new BigDecimal("12345.6789"), reader.readBigDecimal(6));
        assertNull(reader.readString(7));
        reader.finish();

        // StringWriter / StringReader parity including double toString() safety.
        BinaryPayloadCodec.StringWriter sw = BinaryPayloadCodec.stringWriter(5, 64);
        sw.writeString(0, "ascii-ok");
        sw.writeEnum(1, Status.CLOSED);
        sw.writeOffsetDateTime(2, odt);
        sw.writeLocalDate(3, LocalDate.of(2026, 11, 28));
        sw.writeLocalTime(4, LocalTime.of(20, 30, 15));
        String encoded1 = sw.toString();
        String encoded2 = sw.toString();
        assertEquals(encoded1, encoded2);
        BinaryPayloadCodec.StringReader sr = BinaryPayloadCodec.stringReader(encoded1, 5);
        assertEquals("ascii-ok", sr.readString(0));
        assertEquals(Status.CLOSED, sr.readEnum(1, constants));
        assertEquals(odt, sr.readOffsetDateTime(2));
        assertEquals(LocalDate.of(2026, 11, 28), sr.readLocalDate(3));
        assertEquals(LocalTime.of(20, 30, 15), sr.readLocalTime(4));
        sr.finish();

        // Wide > 64 fields verifying both lowPresenceMask (0..63) and bitset overflow (>= 64).
        int wideCount = 72;
        BinaryPayloadCodec.Writer wideWriter = BinaryPayloadCodec.writer(wideCount, 512);
        for (int i = 0; i < wideCount; i++) {
            if (i % 2 == 0) {
                wideWriter.writeInt(i, i * 10);
            }
        }
        BinaryPayloadCodec.Reader wideReader = BinaryPayloadCodec.reader(wideWriter.toByteArray(), wideCount);
        for (int i = 0; i < wideCount; i++) {
            if (i % 2 == 0) {
                assertTrue(wideReader.isPresent(i));
                assertEquals(i * 10, wideReader.readPrimitiveInt(i));
            } else {
                assertFalse(wideReader.isPresent(i));
                assertNull(wideReader.readBoxedInt(i));
            }
        }
        wideReader.finish();
    }

    @Test
    void payloadEntityCodecUsesVersion3BinaryEnvelopeForSchemaVersionGreaterThanOne() {
        EntityCodec<SampleRow> codec = PayloadEntityCodec.wrap(binarySampleCodec(), sampleMetadata(3), 0);
        SampleRow row = new SampleRow(10L, "alpha", Status.OPEN, new BigDecimal("42.50"),
                OffsetDateTime.of(LocalDateTime.of(2026, 1, 2, 3, 4), ZoneOffset.UTC), null);

        byte[] wire = codec.toWireBytes(row);
        assertEquals(BinaryPayloadCodec.MAGIC_0, wire[0]);
        assertEquals(BinaryPayloadCodec.VERSION_3_ENVELOPE, wire[1]);
        assertEquals(row, codec.fromWireBytes(wire));
    }

    @Test
    void binaryCompressionCodecRoundTripsRawBytesAndSkipsIncompressibleInputs() {
        byte[] repetitive = ("cachedb-snapshot-entry-payload-".repeat(64)).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] compressed = PayloadCompressionCodec.compressBytesIfBeneficial(repetitive, 64);
        assertTrue(PayloadCompressionCodec.isBinaryCompressed(compressed));
        assertTrue(compressed.length < repetitive.length / 4);
        assertArrayEquals(repetitive, PayloadCompressionCodec.decompressBytesIfNeeded(compressed, 1024 * 1024));

        byte[] tiny = "short".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertSame(tiny, PayloadCompressionCodec.compressBytesIfBeneficial(tiny, 64));
    }

    @Test
    void tenantContextWrapPreservesEmptyAndAdminContextWithoutLeaks() {
        List<Boolean> observedAdmin = new ArrayList<>();
        Runnable emptyWrapped = CacheTenantContext.wrap(() -> observedAdmin.add(CacheTenantContext.isAdministrative()));
        try (var ignored = CacheTenantContext.administrative()) {
            emptyWrapped.run();
        }
        assertEquals(List.of(false), observedAdmin);

        observedAdmin.clear();
        Runnable adminWrapped;
        try (var ignored = CacheTenantContext.administrative()) {
            adminWrapped = CacheTenantContext.wrap(() -> observedAdmin.add(CacheTenantContext.isAdministrative()));
        }
        adminWrapped.run();
        assertEquals(List.of(true), observedAdmin);
        assertFalse(CacheTenantContext.isAdministrative());
    }

    private static EntityMetadata<SampleRow, Long> sampleMetadata(int schemaVersion) {
        return new EntityMetadata<>() {
            @Override public String entityName() { return "SampleRow"; }
            @Override public String tableName() { return "sample_rows"; }
            @Override public String redisNamespace() { return "sample_rows"; }
            @Override public String idColumn() { return "id"; }
            @Override public Class<SampleRow> entityType() { return SampleRow.class; }
            @Override public Function<SampleRow, Long> idAccessor() { return SampleRow::id; }
            @Override public List<String> columns() { return List.of("id", "name", "status", "amount", "updated_at", "note"); }
            @Override public List<RelationDefinition> relations() { return List.of(); }
            @Override public int schemaVersion() { return schemaVersion; }
            @Override public CachePayloadUpcaster payloadUpcaster() {
                return new CachePayloadUpcaster() {
                    @Override public int targetVersion() { return schemaVersion; }
                    @Override public String upcast(String raw, int from, int to) { return raw; }
                };
            }
        };
    }

    private static EntityCodec<SampleRow> binarySampleCodec() {
        Status[] statuses = Status.values();
        return new EntityCodec<>() {
            @Override public boolean binaryWireCodec() { return true; }
            @Override public byte[] toWireBytes(SampleRow entity) {
                var w = BinaryPayloadCodec.writer(6, 96);
                w.writeBoxedLong(0, entity.id());
                w.writeString(1, entity.name());
                w.writeEnum(2, entity.status());
                w.writeBigDecimal(3, entity.amount());
                w.writeOffsetDateTime(4, entity.updatedAt());
                w.writeString(5, entity.note());
                return w.toByteArray();
            }
            @Override public SampleRow fromWireBytes(byte[] wire) {
                var r = BinaryPayloadCodec.reader(wire, 6);
                SampleRow row = new SampleRow(
                        r.readBoxedLong(0), r.readString(1), r.readEnum(2, statuses),
                        r.readBigDecimal(3), r.readOffsetDateTime(4), r.readString(5));
                r.finish();
                return row;
            }
            @Override public String toRedisValue(SampleRow entity) { return toBinaryRedisValue(entity); }
            @Override public SampleRow fromRedisValue(String encoded) { return fromBinaryRedisValue(encoded); }
            @Override public String toBinaryRedisValue(SampleRow entity) {
                var w = BinaryPayloadCodec.stringWriter(6, 96);
                w.writeBoxedLong(0, entity.id());
                w.writeString(1, entity.name());
                w.writeEnum(2, entity.status());
                w.writeBigDecimal(3, entity.amount());
                w.writeOffsetDateTime(4, entity.updatedAt());
                w.writeString(5, entity.note());
                return w.toString();
            }
            @Override public SampleRow fromBinaryRedisValue(String encoded) {
                var r = BinaryPayloadCodec.stringReader(encoded, 6);
                SampleRow row = new SampleRow(
                        r.readBoxedLong(0), r.readString(1), r.readEnum(2, statuses),
                        r.readBigDecimal(3), r.readOffsetDateTime(4), r.readString(5));
                r.finish();
                return row;
            }
            @Override public Map<String, Object> toColumns(SampleRow entity) {
                LinkedHashMap<String, Object> map = new LinkedHashMap<>();
                map.put("id", entity.id());
                map.put("name", entity.name());
                map.put("status", entity.status() == null ? null : entity.status().name());
                map.put("amount", entity.amount());
                map.put("updated_at", entity.updatedAt());
                map.put("note", entity.note());
                return map;
            }
        };
    }
}
