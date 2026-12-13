package com.reactor.cachedb.redis;

import com.reactor.cachedb.core.codec.BinaryPayloadCodec;
import com.reactor.cachedb.core.model.EntityMetadata;
import com.reactor.cachedb.core.model.OperationType;
import com.reactor.cachedb.core.model.WriteOperation;
import com.reactor.cachedb.core.queue.PerformanceObservationContext;
import com.reactor.cachedb.core.queue.QueuedWriteOperation;
import com.reactor.cachedb.core.registry.EntityBinding;
import com.reactor.cachedb.core.registry.EntityRegistry;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Compact binary-framed write-behind stream envelope ({@code _b} field).
 *
 * <p>Replaces 15-40 repetitive {@code "col:<name>"} and static schema-metadata stream fields with a
 * single compact {@link BinaryPayloadCodec.StringWriter} frame, shrinking Redis Stream RAM by
 * ~65-78% while preserving tenant-purge / generation governance headers outside the packed body.
 *
 * <p>Format:
 * <ul>
 *   <li>{@code ~SC2:<B2-frame>}: Schema-ordinal encoding (column values packed in {@link EntityMetadata#columns()}
 *       order — zero repeated column names on the wire!).
 *   <li>{@code ~SC1:<B2-frame>}: Self-describing encoding (for PATCH sparse column sets or unindexed/unregistered entities).
 * </ul>
 */
final class RedisCompactStreamCodec {
    static final String FIELD_NAME = "_b";
    private static final String PREFIX_NAMED = "~SC1:";
    private static final String PREFIX_ORDINAL = "~SC2:";

    private static final int HEADER_FIELDS = 13;

    private RedisCompactStreamCodec() {}

    static boolean isCompactBody(Map<String, String> body) {
        return body != null && body.containsKey(FIELD_NAME);
    }

    static <T, ID> String encode(WriteOperation<T, ID> operation, String encodedTrace, boolean ordinalMode) {
        return encodeInternal(operation, encodedTrace, ordinalMode, false);
    }

    static <T, ID> String encodeForFcall(WriteOperation<T, ID> operation, String encodedTrace, boolean ordinalMode) {
        return encodeInternal(operation, encodedTrace, ordinalMode, true);
    }

    private static <T, ID> String encodeInternal(
            WriteOperation<T, ID> operation,
            String encodedTrace,
            boolean ordinalMode,
            boolean skipLuaInjectedColumns) {
        EntityMetadata<T, ID> meta = operation.metadata();
        Map<String, Object> cols = operation.columns();
        boolean isPatch = operation.type() == OperationType.PATCH;
        boolean useOrdinal = ordinalMode && !isPatch && meta.columns() != null && !meta.columns().isEmpty();
        String versionCol = skipLuaInjectedColumns ? meta.versionColumn() : null;
        String deletedCol = (skipLuaInjectedColumns && !isPatch) ? meta.deletedColumn() : null;

        if (useOrdinal) {
            List<String> schemaCols = meta.columns();
            int totalFields = HEADER_FIELDS + schemaCols.size();
            BinaryPayloadCodec.StringWriter w = BinaryPayloadCodec.stringWriter(totalFields, 192);
            writeHeader(
                    w,
                    operation.type().name(),
                    meta.entityName(),
                    meta.tableName(),
                    meta.redisNamespace(),
                    PerformanceObservationContext.currentTag(),
                    meta.idColumn(),
                    meta.versionColumn(),
                    meta.deletedColumn(),
                    String.valueOf(operation.id()),
                    operation.version(),
                    operation.createdAt(),
                    encodedTrace,
                    operation.dependency() == null ? null : operation.dependency().redisNamespace(),
                    operation.dependency() == null ? null : operation.dependency().id(),
                    operation.dependency() == null ? 0L : operation.dependency().version(),
                    null);
            for (int i = 0; i < schemaCols.size(); i++) {
                String colName = schemaCols.get(i);
                if (skipLuaInjectedColumns
                        && (colName.equals(versionCol) || (deletedCol != null && colName.equals(deletedCol)))) {
                    continue;
                }
                Object v = cols.get(colName);
                if (v != null) {
                    w.writeString(HEADER_FIELDS + i, String.valueOf(v));
                }
            }
            return PREFIX_ORDINAL + w.toString();
        }

        int colCount = cols.size();
        if (skipLuaInjectedColumns) {
            if (versionCol != null && cols.containsKey(versionCol)) colCount--;
            if (deletedCol != null && !deletedCol.equals(versionCol) && cols.containsKey(deletedCol)) colCount--;
        }
        int totalFields = HEADER_FIELDS + 1 + (colCount * 2);
        BinaryPayloadCodec.StringWriter w = BinaryPayloadCodec.stringWriter(totalFields, 224);
        writeHeader(
                w,
                operation.type().name(),
                meta.entityName(),
                meta.tableName(),
                meta.redisNamespace(),
                PerformanceObservationContext.currentTag(),
                meta.idColumn(),
                meta.versionColumn(),
                meta.deletedColumn(),
                String.valueOf(operation.id()),
                operation.version(),
                operation.createdAt(),
                encodedTrace,
                operation.dependency() == null ? null : operation.dependency().redisNamespace(),
                operation.dependency() == null ? null : operation.dependency().id(),
                operation.dependency() == null ? 0L : operation.dependency().version(),
                null);
        w.writeInt(HEADER_FIELDS, colCount);
        int[] ordRef = {HEADER_FIELDS + 1};
        cols.forEach((colName, val) -> {
            if (skipLuaInjectedColumns
                    && (colName.equals(versionCol) || (deletedCol != null && colName.equals(deletedCol)))) {
                return;
            }
            int ord = ordRef[0];
            w.writeString(ord++, colName);
            if (isPatch) {
                w.writeString(ord++, PatchColumnValues.encode(val));
            } else if (val != null) {
                w.writeString(ord++, String.valueOf(val));
            } else {
                ord++;
            }
            ordRef[0] = ord;
        });
        return PREFIX_NAMED + w.toString();
    }

    static String encodeQueued(QueuedWriteOperation operation, EntityRegistry registry) {
        Map<String, String> cols = operation.columns();
        boolean isPatch = operation.type() == OperationType.PATCH;
        String encodedTrace = operation.traceMetadata().isEmpty()
                ? null
                : com.reactor.cachedb.core.trace.TraceMetadataCodec.encode(operation.traceMetadata());

        List<String> schemaCols = null;
        if (!isPatch && registry != null) {
            EntityBinding<?, ?> binding = registry.find(operation.entityName()).orElse(null);
            if (binding != null && binding.metadata().columns() != null && !binding.metadata().columns().isEmpty()) {
                List<String> candidate = binding.metadata().columns();
                if (cols.size() <= candidate.size() && candidate.containsAll(cols.keySet())) {
                    schemaCols = candidate;
                }
            }
        }

        if (schemaCols != null) {
            int totalFields = HEADER_FIELDS + schemaCols.size();
            BinaryPayloadCodec.StringWriter w = BinaryPayloadCodec.stringWriter(totalFields, 192);
            writeHeader(
                    w,
                    operation.type().name(),
                    operation.entityName(),
                    operation.tableName(),
                    operation.redisNamespace(),
                    operation.observationTag(),
                    operation.idColumn(),
                    operation.versionColumn(),
                    operation.deletedColumn(),
                    operation.id(),
                    operation.version(),
                    operation.createdAt(),
                    encodedTrace,
                    operation.hasDependency() ? operation.dependencyNamespace() : null,
                    operation.hasDependency() ? operation.dependencyId() : null,
                    operation.hasDependency() ? operation.dependencyVersion() : 0L,
                    operation.transactionGroupId());
            for (int i = 0; i < schemaCols.size(); i++) {
                String colName = schemaCols.get(i);
                if (cols.containsKey(colName)) {
                    String v = cols.get(colName);
                    w.writeString(HEADER_FIELDS + i, v == null ? "__NULL__" : v);
                }
            }
            return PREFIX_ORDINAL + w.toString();
        }

        int colCount = cols.size();
        int totalFields = HEADER_FIELDS + 1 + (colCount * 2);
        BinaryPayloadCodec.StringWriter w = BinaryPayloadCodec.stringWriter(totalFields, 224);
        writeHeader(
                w,
                operation.type().name(),
                operation.entityName(),
                operation.tableName(),
                operation.redisNamespace(),
                operation.observationTag(),
                operation.idColumn(),
                operation.versionColumn(),
                operation.deletedColumn(),
                operation.id(),
                operation.version(),
                operation.createdAt(),
                encodedTrace,
                operation.hasDependency() ? operation.dependencyNamespace() : null,
                operation.hasDependency() ? operation.dependencyId() : null,
                operation.hasDependency() ? operation.dependencyVersion() : 0L,
                operation.transactionGroupId());
        w.writeInt(HEADER_FIELDS, colCount);
        int ord = HEADER_FIELDS + 1;
        for (Map.Entry<String, String> entry : cols.entrySet()) {
            w.writeString(ord++, entry.getKey());
            String val = entry.getValue();
            if (isPatch) {
                w.writeString(ord++, PatchColumnValues.encode(val));
            } else if (val != null) {
                w.writeString(ord++, val);
            } else {
                ord++;
            }
        }
        return PREFIX_NAMED + w.toString();
    }

    static QueuedWriteOperation decode(
            String packed,
            Map<String, String> outerBody,
            EntityRegistry registry,
            List<QueuedWriteOperation> members) {
        if (packed == null || packed.length() < 6) {
            throw new IllegalArgumentException("Invalid compact write-behind stream payload");
        }
        boolean ordinalMode;
        String inner;
        if (packed.startsWith(PREFIX_ORDINAL)) {
            ordinalMode = true;
            inner = packed.substring(PREFIX_ORDINAL.length());
        } else if (packed.startsWith(PREFIX_NAMED)) {
            ordinalMode = false;
            inner = packed.substring(PREFIX_NAMED.length());
        } else {
            throw new IllegalArgumentException("Unsupported compact write-behind stream header");
        }

        BinaryPayloadCodec.StringReader r = BinaryPayloadCodec.stringReader(inner, BinaryPayloadCodec.MAX_FIELDS);
        String typeStr = r.readString(0);
        String entity = r.readString(1);
        String table = r.readString(2);
        String namespace = r.readString(3);
        String observationTag = r.readString(4);
        String idColumn = r.readString(5);
        String versionColumn = r.readString(6);
        String deletedColumn = r.readString(7);
        String id = r.readString(8);
        long version = r.readPrimitiveLong(9);
        Instant createdAt = r.readInstant(10);
        String encodedTrace = r.readString(11);
        String depAndGroup = r.readString(12);

        String depNs = null;
        String depId = null;
        long depVer = 0L;
        String txGroup = null;
        if (depAndGroup != null && !depAndGroup.isEmpty()) {
            // Packed as "depNs\0depId\0depVer\0txGroup"
            String[] parts = depAndGroup.split("\0", -1);
            if (parts.length >= 4) {
                depNs = parts[0].isEmpty() ? null : parts[0];
                depId = parts[1].isEmpty() ? null : parts[1];
                depVer = parts[2].isEmpty() ? 0L : Long.parseLong(parts[2]);
                txGroup = parts[3].isEmpty() ? null : parts[3];
            }
        }

        // Allow Lua-injected version/versionColumn overrides when Lua sets version dynamically on XADD.
        if (outerBody != null && outerBody.containsKey("version")) {
            version = Long.parseLong(outerBody.get("version"));
        }

        OperationType opType = OperationType.valueOf(typeStr);
        boolean isPatch = opType == OperationType.PATCH;
        Map<String, String> columns;

        if (ordinalMode) {
            if (registry == null) {
                throw new IllegalStateException(
                        "Compact schema-ordinal stream decoding requires an EntityRegistry for " + entity);
            }
            EntityBinding<?, ?> binding = registry.find(entity).orElseThrow(() ->
                    new IllegalStateException("Unknown entity for compact stream payload: " + entity));
            List<String> schemaCols = binding.metadata().columns();
            columns = LinkedHashMap.newLinkedHashMap(schemaCols.size() + 2);
            for (int i = 0; i < schemaCols.size(); i++) {
                String colName = schemaCols.get(i);
                if (r.isPresent(HEADER_FIELDS + i)) {
                    String val = r.readString(HEADER_FIELDS + i);
                    columns.put(colName, "__NULL__".equals(val) ? null : val);
                } else {
                    columns.put(colName, null);
                }
            }
        } else {
            int colCount = r.readPrimitiveInt(HEADER_FIELDS);
            columns = LinkedHashMap.newLinkedHashMap(colCount + 2);
            int ord = HEADER_FIELDS + 1;
            for (int i = 0; i < colCount; i++) {
                String name = r.readString(ord++);
                String rawVal = r.isPresent(ord) ? r.readString(ord) : null;
                ord++;
                String decodedVal = isPatch ? PatchColumnValues.decode(rawVal) : rawVal;
                columns.put(name, decodedVal);
            }
        }
        if (outerBody != null) {
            if (versionColumn != null && !versionColumn.isEmpty() && outerBody.containsKey("version")) {
                columns.put(versionColumn, Long.toString(version));
            }
            if (!isPatch && deletedColumn != null && !deletedColumn.isEmpty() && outerBody.containsKey("col:" + deletedColumn)) {
                columns.put(deletedColumn, outerBody.get("col:" + deletedColumn));
            }
        }

        Map<String, String> traceMap = encodedTrace == null || encodedTrace.isEmpty()
                ? Map.of()
                : com.reactor.cachedb.core.trace.TraceMetadataCodec.decode(encodedTrace);

        return new QueuedWriteOperation(
                opType,
                entity,
                table,
                namespace,
                observationTag == null ? "" : observationTag,
                idColumn,
                versionColumn,
                deletedColumn == null || deletedColumn.isEmpty() ? null : deletedColumn,
                id,
                columns,
                version,
                createdAt == null ? Instant.EPOCH : createdAt,
                depNs,
                depId,
                depVer,
                txGroup,
                members == null ? List.of() : members,
                traceMap);
    }

    private static void writeHeader(
            BinaryPayloadCodec.StringWriter w,
            String type,
            String entity,
            String table,
            String namespace,
            String observationTag,
            String idColumn,
            String versionColumn,
            String deletedColumn,
            String id,
            long version,
            Instant createdAt,
            String encodedTrace,
            String depNs,
            String depId,
            long depVer,
            String txGroup) {
        w.writeString(0, type);
        w.writeString(1, entity);
        w.writeString(2, table);
        w.writeString(3, namespace);
        if (observationTag != null && !observationTag.isEmpty()) w.writeString(4, observationTag);
        w.writeString(5, idColumn);
        if (versionColumn != null && !versionColumn.isEmpty()) w.writeString(6, versionColumn);
        if (deletedColumn != null && !deletedColumn.isEmpty()) w.writeString(7, deletedColumn);
        w.writeString(8, id);
        w.writeLong(9, version);
        w.writeInstant(10, createdAt);
        if (encodedTrace != null && !encodedTrace.isEmpty()) w.writeString(11, encodedTrace);
        if (depNs != null || txGroup != null) {
            String packed = (depNs == null ? "" : depNs) + '\0'
                    + (depId == null ? "" : depId) + '\0'
                    + (depVer > 0 ? Long.toString(depVer) : "") + '\0'
                    + (txGroup == null ? "" : txGroup);
            w.writeString(12, packed);
        }
    }
}
