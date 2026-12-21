package com.reactor.cachedb.redis;

import static org.junit.jupiter.api.Assertions.*;

import com.reactor.cachedb.core.cache.CachePolicy;
import com.reactor.cachedb.core.model.EntityMetadata;
import com.reactor.cachedb.core.model.OperationType;
import com.reactor.cachedb.core.model.RelationDefinition;
import com.reactor.cachedb.core.model.WriteDependency;
import com.reactor.cachedb.core.model.WriteOperation;
import com.reactor.cachedb.core.projection.EntityProjection;
import com.reactor.cachedb.core.projection.EntityProjectionBinding;
import com.reactor.cachedb.core.queue.QueuedWriteOperation;
import com.reactor.cachedb.core.registry.EntityBinding;
import com.reactor.cachedb.core.registry.EntityRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

class Faz6Proposal3CompactStreamTest {

    @Test
    void encodeBytesForFcallMatchesStringEncodeAndDecodesCleanly() {
        EntityMetadata<String, Long> metadata = new EntityMetadata<>() {
            @Override public String entityName() { return "Item"; }
            @Override public String tableName() { return "items"; }
            @Override public String redisNamespace() { return "items"; }
            @Override public String idColumn() { return "id"; }
            @Override public String versionColumn() { return "version"; }
            @Override public Class<String> entityType() { return String.class; }
            @Override public Function<String, Long> idAccessor() { return s -> 1L; }
            @Override public List<String> columns() { return List.of("id", "name", "amount", "version"); }
            @Override public Map<String, String> columnTypes() {
                return Map.of(
                        "id", "java.lang.Long",
                        "name", "java.lang.String",
                        "amount", "java.lang.Integer",
                        "version", "java.lang.Long");
            }
            @Override public List<RelationDefinition> relations() { return List.of(); }
        };
        EntityBinding<String, Long> binding = new EntityBinding<>(
                metadata, null, CachePolicy.defaults(), null, null);
        EntityRegistry registry = new EntityRegistry() {
            @Override
            public <T, ID, P> EntityProjectionBinding<T, P, ID> registerProjection(
                    EntityMetadata<T, ID> m, EntityProjection<T, P, ID> p) {
                throw new UnsupportedOperationException();
            }
            @Override public Optional<EntityBinding<?, ?>> find(String entityName) {
                return "Item".equals(entityName) ? Optional.of(binding) : Optional.empty();
            }
            @Override public Collection<EntityBinding<?, ?>> all() { return List.of(binding); }
            @Override public Optional<EntityProjectionBinding<?, ?, ?>> findProjection(String entityName, String projectionName) {
                return Optional.empty();
            }
            @Override public Collection<EntityProjectionBinding<?, ?, ?>> projections(String entityName) {
                return List.of();
            }
        };

        Map<String, Object> cols = new LinkedHashMap<>();
        cols.put("id", 99L);
        cols.put("name", "İstanbul-🚀");
        cols.put("amount", 42);
        cols.put("version", 5L);
        WriteOperation<String, Long> op = new WriteOperation<>(
                OperationType.UPSERT,
                metadata,
                99L,
                cols,
                "payload",
                5L,
                Instant.ofEpochMilli(1_700_000_000_000L),
                new WriteDependency("orders", "77", 3L));

        // 1. Ordinal mode (~SC2:)
        String encodedTrace = com.reactor.cachedb.core.trace.TraceMetadataCodec.encode(
                Map.of("traceparent", "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"));
        String fcallTextOrd = RedisCompactStreamCodec.encodeForFcall(op, encodedTrace, true);
        byte[] fcallBytesOrd = RedisCompactStreamCodec.encodeBytesForFcall(op, encodedTrace, true);
        assertEquals(fcallTextOrd, new String(fcallBytesOrd, StandardCharsets.UTF_8));
        assertTrue(fcallTextOrd.startsWith("~SC3:~B2:") || fcallTextOrd.startsWith("~SC2:~B2:"));

        String fullTextOrd = RedisCompactStreamCodec.encode(op, encodedTrace, true);
        QueuedWriteOperation decodedOrd = RedisCompactStreamCodec.decode(
                fullTextOrd, Map.of("_b", fullTextOrd), registry, List.of());
        assertEquals("99", decodedOrd.id());
        assertEquals(5L, decodedOrd.version());
        assertEquals("İstanbul-🚀", decodedOrd.columns().get("name"));
        assertEquals("42", decodedOrd.columns().get("amount"));
        assertEquals("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
                decodedOrd.traceMetadata().get("traceparent"));
        assertTrue(decodedOrd.hasDependency());
        assertEquals("orders", decodedOrd.dependencyNamespace());
        assertEquals("77", decodedOrd.dependencyId());
        assertEquals(3L, decodedOrd.dependencyVersion());

        // 2. Named mode (~SC1:)
        String fcallTextNamed = RedisCompactStreamCodec.encodeForFcall(op, null, false);
        byte[] fcallBytesNamed = RedisCompactStreamCodec.encodeBytesForFcall(op, null, false);
        assertEquals(fcallTextNamed, new String(fcallBytesNamed, StandardCharsets.UTF_8));
        assertTrue(fcallTextNamed.startsWith("~SC1:~B2:"));

        String fullTextNamed = RedisCompactStreamCodec.encode(op, null, false);
        QueuedWriteOperation decodedNamed = RedisCompactStreamCodec.decode(
                fullTextNamed, Map.of("_b", fullTextNamed), null, List.of());
        assertEquals("99", decodedNamed.id());
        assertEquals("İstanbul-🚀", decodedNamed.columns().get("name"));
        assertEquals("42", decodedNamed.columns().get("amount"));
        assertEquals("orders", decodedNamed.dependencyNamespace());
    }
}
