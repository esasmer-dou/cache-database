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
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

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
    private static final byte[] PREFIX_NAMED_BYTES = {'~', 'S', 'C', '1', ':'};
    private static final byte[] PREFIX_ORDINAL_BYTES = {'~', 'S', 'C', '2', ':'};

    private static final int HEADER_FIELDS = 13;
    private static final int MAX_CACHED_LAYOUTS = 1024;
    private static final ConcurrentHashMap<List<String>, SchemaLayout> LAYOUT_CACHE = new ConcurrentHashMap<>();

    private static final class SchemaLayout {
        final String[] names;
        final List<String> columnNamesList;
        final Set<String> keySetView;
        final HashMap<String, Integer> indexByName;

        SchemaLayout(List<String> columns) {
            int n = columns.size();
            this.names = columns.toArray(String[]::new);
            this.columnNamesList = List.copyOf(columns);
            java.util.LinkedHashSet<String> orderedKeys = java.util.LinkedHashSet.newLinkedHashSet(n);
            this.indexByName = HashMap.newHashMap(n);
            for (int i = 0; i < n; i++) {
                this.indexByName.put(names[i], i);
                orderedKeys.add(names[i]);
            }
            this.keySetView = java.util.Collections.unmodifiableSet(orderedKeys);
        }
    }

    private static SchemaLayout layoutFor(List<String> columns) {
        SchemaLayout existing = LAYOUT_CACHE.get(columns);
        if (existing != null) {
            return existing;
        }
        SchemaLayout created = new SchemaLayout(columns);
        if (LAYOUT_CACHE.size() < MAX_CACHED_LAYOUTS) {
            SchemaLayout raced = LAYOUT_CACHE.putIfAbsent(List.copyOf(columns), created);
            return raced != null ? raced : created;
        }
        return created;
    }

    /**
     * Compact array-backed column map for schema-ordinal ({@code ~SC2:}) decoded stream rows.
     * Avoids allocating a {@link LinkedHashMap} table + per-column {@code Node} wrappers per row.
     */
    static final class OrdinalColumnMap extends AbstractMap<String, String>
            implements com.reactor.cachedb.core.model.IndexedColumnMap {
        private final SchemaLayout layout;
        private final String[] values;
        private Map<String, String> extra;

        OrdinalColumnMap(SchemaLayout layout, String[] values) {
            this.layout = layout;
            this.values = values;
        }

        @Override
        public List<String> columnNames() {
            return extra == null ? layout.columnNamesList : List.copyOf(keySet());
        }

        @Override
        public Object layoutToken() {
            return extra == null ? layout : null;
        }

        @Override
        public String valueAt(int ordinal) {
            return values[ordinal];
        }

        @Override
        public boolean hasExtraColumns() {
            return extra != null;
        }

        @Override
        public Set<String> keySet() {
            return extra == null ? layout.keySetView : super.keySet();
        }

        @Override
        public int size() {
            return values.length + (extra == null ? 0 : extra.size());
        }

        @Override
        public boolean isEmpty() {
            return values.length == 0 && (extra == null || extra.isEmpty());
        }

        @Override
        public boolean containsKey(Object key) {
            if (key instanceof String s) {
                if (layout.indexByName.containsKey(s)) {
                    return true;
                }
                return extra != null && extra.containsKey(s);
            }
            return false;
        }

        @Override
        public String get(Object key) {
            if (key instanceof String s) {
                Integer idx = layout.indexByName.get(s);
                if (idx != null) {
                    return values[idx];
                }
                return extra != null ? extra.get(s) : null;
            }
            return null;
        }

        @Override
        public String put(String key, String value) {
            Integer idx = layout.indexByName.get(key);
            if (idx != null) {
                String prev = values[idx];
                values[idx] = value;
                return prev;
            }
            if (extra == null) {
                extra = new LinkedHashMap<>(4);
            }
            return extra.put(key, value);
        }

        @Override
        public Set<Entry<String, String>> entrySet() {
            return new AbstractSet<>() {
                @Override
                public int size() {
                    return OrdinalColumnMap.this.size();
                }

                @Override
                public Iterator<Entry<String, String>> iterator() {
                    return new Iterator<>() {
                        private int cursor = 0;
                        private Iterator<Entry<String, String>> extraIt;

                        @Override
                        public boolean hasNext() {
                            if (cursor < values.length) {
                                return true;
                            }
                            if (extra != null) {
                                if (extraIt == null) {
                                    extraIt = extra.entrySet().iterator();
                                }
                                return extraIt.hasNext();
                            }
                            return false;
                        }

                        @Override
                        public Entry<String, String> next() {
                            if (cursor < values.length) {
                                int idx = cursor++;
                                return new SimpleEntry<>(layout.names[idx], values[idx]) {
                                    @Override
                                    public String setValue(String value) {
                                        String prev = values[idx];
                                        values[idx] = value;
                                        super.setValue(value);
                                        return prev;
                                    }
                                };
                            }
                            if (extra != null) {
                                if (extraIt == null) {
                                    extraIt = extra.entrySet().iterator();
                                }
                                return extraIt.next();
                            }
                            throw new NoSuchElementException();
                        }
                    };
                }
            };
        }
    }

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

    /**
     * Zero-copy UTF-8 encoding for binary {@code FCALL}: writes {@code ~SC1:/~SC2: + ~B2:}
     * directly into one {@code byte[]} with zero intermediate {@code String} or prefix copy.
     */
    static <T, ID> byte[] encodeBytesForFcall(
            WriteOperation<T, ID> operation, String encodedTrace, boolean ordinalMode) {
        EntityMetadata<T, ID> meta = operation.metadata();
        Map<String, Object> cols = operation.columns();
        boolean isPatch = operation.type() == OperationType.PATCH;
        boolean useOrdinal = ordinalMode && !isPatch && meta.columns() != null && !meta.columns().isEmpty();
        BinaryPayloadCodec.StringWriter w = buildWriter(operation, encodedTrace, useOrdinal, true);
        return w.toUtf8BytesWithPrefix(useOrdinal ? PREFIX_ORDINAL_BYTES : PREFIX_NAMED_BYTES);
    }

    private static <T, ID> String encodeInternal(
            WriteOperation<T, ID> operation,
            String encodedTrace,
            boolean ordinalMode,
            boolean skipLuaInjectedColumns) {
        EntityMetadata<T, ID> meta = operation.metadata();
        boolean isPatch = operation.type() == OperationType.PATCH;
        boolean useOrdinal = ordinalMode && !isPatch && meta.columns() != null && !meta.columns().isEmpty();
        BinaryPayloadCodec.StringWriter w = buildWriter(operation, encodedTrace, useOrdinal, skipLuaInjectedColumns);
        return (useOrdinal ? PREFIX_ORDINAL : PREFIX_NAMED) + w.toString();
    }

    private static <T, ID> BinaryPayloadCodec.StringWriter buildWriter(
            WriteOperation<T, ID> operation,
            String encodedTrace,
            boolean useOrdinal,
            boolean skipLuaInjectedColumns) {
        EntityMetadata<T, ID> meta = operation.metadata();
        Map<String, Object> cols = operation.columns();
        boolean isPatch = operation.type() == OperationType.PATCH;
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
            for (int i = 0, n = schemaCols.size(); i < n; i++) {
                String colName = schemaCols.get(i);
                if (skipLuaInjectedColumns
                        && (colName.equals(versionCol) || (deletedCol != null && colName.equals(deletedCol)))) {
                    continue;
                }
                Object v = cols.get(colName);
                if (v != null) {
                    w.writeString(HEADER_FIELDS + i, v instanceof String s ? s : String.valueOf(v));
                }
            }
            return w;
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
        int ord = HEADER_FIELDS + 1;
        for (Map.Entry<String, Object> entry : cols.entrySet()) {
            String colName = entry.getKey();
            if (skipLuaInjectedColumns
                    && (colName.equals(versionCol) || (deletedCol != null && colName.equals(deletedCol)))) {
                continue;
            }
            Object val = entry.getValue();
            w.writeString(ord++, colName);
            if (isPatch) {
                w.writeString(ord++, PatchColumnValues.encode(val));
            } else if (val != null) {
                w.writeString(ord++, val instanceof String s ? s : String.valueOf(val));
            } else {
                ord++;
            }
        }
        return w;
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
                Map<String, String> knownTypes = binding.metadata().columnTypes();
                if (cols.size() <= candidate.size()
                        && allColumnsKnown(cols, candidate, knownTypes)) {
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
            if (cols instanceof OrdinalColumnMap ocm && !ocm.hasExtraColumns()
                    && ocm.layout.columnNamesList.equals(schemaCols)) {
                for (int i = 0, n = ocm.values.length; i < n; i++) {
                    String v = ocm.values[i];
                    w.writeString(HEADER_FIELDS + i, v == null ? "__NULL__" : v);
                }
            } else {
                for (int i = 0; i < schemaCols.size(); i++) {
                    String colName = schemaCols.get(i);
                    if (cols.containsKey(colName)) {
                        String v = cols.get(colName);
                        w.writeString(HEADER_FIELDS + i, v == null ? "__NULL__" : v);
                    }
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
        if (packed.startsWith(PREFIX_ORDINAL)) {
            ordinalMode = true;
        } else if (packed.startsWith(PREFIX_NAMED)) {
            ordinalMode = false;
        } else {
            throw new IllegalArgumentException("Unsupported compact write-behind stream header");
        }

        // Zero-copy offset read avoids allocating packed.substring(5) on every dequeued operation.
        BinaryPayloadCodec.StringReader r = BinaryPayloadCodec.stringReader(
                packed, PREFIX_ORDINAL.length(), BinaryPayloadCodec.MAX_FIELDS);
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
            // Packed as "depNs\0depId\0depVer\0txGroup" — zero-regex indexOf scan.
            int s1 = depAndGroup.indexOf('\0');
            int s2 = s1 >= 0 ? depAndGroup.indexOf('\0', s1 + 1) : -1;
            int s3 = s2 >= 0 ? depAndGroup.indexOf('\0', s2 + 1) : -1;
            if (s3 >= 0) {
                depNs = s1 == 0 ? null : depAndGroup.substring(0, s1);
                depId = s2 == s1 + 1 ? null : depAndGroup.substring(s1 + 1, s2);
                depVer = s3 == s2 + 1 ? 0L : Long.parseLong(depAndGroup, s2 + 1, s3, 10);
                txGroup = s3 + 1 == depAndGroup.length() ? null : depAndGroup.substring(s3 + 1);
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
            final String lookupEntity = entity;
            EntityBinding<?, ?> binding = registry.find(lookupEntity).orElseThrow(() ->
                    new IllegalStateException("Unknown entity for compact stream payload: " + lookupEntity));
            EntityMetadata<?, ?> meta = binding.metadata();
            if (entity.equals(meta.entityName())) entity = meta.entityName();
            if (table != null && table.equals(meta.tableName())) table = meta.tableName();
            if (namespace != null && namespace.equals(meta.redisNamespace())) namespace = meta.redisNamespace();
            if (idColumn != null && idColumn.equals(meta.idColumn())) idColumn = meta.idColumn();
            if (versionColumn != null && versionColumn.equals(meta.versionColumn())) versionColumn = meta.versionColumn();
            if (deletedColumn != null && deletedColumn.equals(meta.deletedColumn())) deletedColumn = meta.deletedColumn();
            List<String> schemaCols = meta.columns();
            SchemaLayout layout = layoutFor(schemaCols);
            int colCount = layout.names.length;
            String[] values = new String[colCount];
            for (int i = 0; i < colCount; i++) {
                if (r.isPresent(HEADER_FIELDS + i)) {
                    String val = r.readString(HEADER_FIELDS + i);
                    values[i] = "__NULL__".equals(val) ? null : val;
                }
            }
            columns = new OrdinalColumnMap(layout, values);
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

    private static boolean allColumnsKnown(
            Map<String, String> cols, List<String> candidate, Map<String, String> knownTypes) {
        if (knownTypes != null && knownTypes.size() == candidate.size()) {
            for (String key : cols.keySet()) {
                if (!knownTypes.containsKey(key)) return false;
            }
            return true;
        }
        return candidate.containsAll(cols.keySet());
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
