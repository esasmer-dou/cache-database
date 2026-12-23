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
    private static final String PREFIX_TYPED_ORDINAL = "~SC3:";
    private static final byte[] PREFIX_NAMED_BYTES = {'~', 'S', 'C', '1', ':'};
    private static final byte[] PREFIX_ORDINAL_BYTES = {'~', 'S', 'C', '2', ':'};
    private static final byte[] PREFIX_TYPED_ORDINAL_BYTES = {'~', 'S', 'C', '3', ':'};

    private static final int HEADER_FIELDS = 13;
    private static final int SC3_HEADER_FIELDS = 8;
    private static final int MAX_CACHED_LAYOUTS = 1024;
    private static final ConcurrentHashMap<List<String>, SchemaLayout> LAYOUT_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, TypedSchemaLayout> TYPED_LAYOUT_CACHE = new ConcurrentHashMap<>();

    private enum ColKind {
        STRING, LONG, INT, DOUBLE, BOOLEAN, INSTANT, UUID
    }

    private static final class TypedSchemaLayout {
        final EntityMetadata<?, ?> metaRef;
        final SchemaLayout base;
        final ColKind[] kinds;
        final Map<String, String> columnTypes;

        TypedSchemaLayout(EntityMetadata<?, ?> meta, SchemaLayout base, Map<String, String> columnTypes) {
            this.metaRef = meta;
            this.base = base;
            this.columnTypes = columnTypes == null ? Map.of() : Map.copyOf(columnTypes);
            int n = base.names.length;
            this.kinds = new ColKind[n];
            for (int i = 0; i < n; i++) {
                this.kinds[i] = resolveKind(this.columnTypes.get(base.names[i]));
            }
        }

        boolean matches(EntityMetadata<?, ?> meta) {
            if (this.metaRef == meta) {
                return true;
            }
            if (!base.columnNamesList.equals(meta.columns())) {
                return false;
            }
            Map<String, String> mt = meta.columnTypes();
            if (mt == null || mt.isEmpty()) {
                return columnTypes.isEmpty();
            }
            return columnTypes.equals(mt);
        }

        private static ColKind resolveKind(String typeName) {
            if (typeName == null) return ColKind.STRING;
            return switch (typeName) {
                case "long", "java.lang.Long" -> ColKind.LONG;
                case "int", "java.lang.Integer" -> ColKind.INT;
                case "double", "java.lang.Double" -> ColKind.DOUBLE;
                case "boolean", "java.lang.Boolean" -> ColKind.BOOLEAN;
                case "java.time.Instant" -> ColKind.INSTANT;
                case "java.util.UUID" -> ColKind.UUID;
                default -> ColKind.STRING;
            };
        }
    }

    private static TypedSchemaLayout typedLayoutFor(EntityMetadata<?, ?> meta) {
        String key = meta.entityName();
        TypedSchemaLayout existing = TYPED_LAYOUT_CACHE.get(key);
        if (existing != null && existing.matches(meta)) {
            return existing;
        }
        TypedSchemaLayout created = new TypedSchemaLayout(meta, layoutFor(meta.columns()), meta.columnTypes());
        if (TYPED_LAYOUT_CACHE.size() < MAX_CACHED_LAYOUTS) {
            TYPED_LAYOUT_CACHE.put(key, created);
        }
        return created;
    }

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
     * Zero-copy UTF-8 encoding for binary {@code FCALL}: writes {@code ~SC3:/~SC2:/~SC1: + ~B2:}
     * directly into one {@code byte[]} with zero intermediate {@code String} or prefix copy.
     */
    static <T, ID> byte[] encodeBytesForFcall(
            WriteOperation<T, ID> operation, String encodedTrace, boolean ordinalMode) {
        EntityMetadata<T, ID> meta = operation.metadata();
        boolean isPatch = operation.type() == OperationType.PATCH;
        boolean useOrdinal = ordinalMode && !isPatch && meta.columns() != null && !meta.columns().isEmpty();
        if (useOrdinal) {
            BinaryPayloadCodec.StringWriter sc3 = tryBuildTypedOrdinalWriter(operation, encodedTrace, true);
            if (sc3 != null) {
                return sc3.toUtf8BytesWithPrefix(PREFIX_TYPED_ORDINAL_BYTES);
            }
        }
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
        if (useOrdinal) {
            BinaryPayloadCodec.StringWriter sc3 =
                    tryBuildTypedOrdinalWriter(operation, encodedTrace, skipLuaInjectedColumns);
            if (sc3 != null) {
                return sc3.toStringWithPrefix(PREFIX_TYPED_ORDINAL);
            }
        }
        BinaryPayloadCodec.StringWriter w = buildWriter(operation, encodedTrace, useOrdinal, skipLuaInjectedColumns);
        return w.toStringWithPrefix(useOrdinal ? PREFIX_ORDINAL : PREFIX_NAMED);
    }

    /**
     * Compact typed ordinal encoder ({@code ~SC3:}): single-pass ordinal lookup via
     * {@link com.reactor.cachedb.core.model.DirectEntityColumnMap#valueAt(int)} (eliminating double
     * name-keyed switches and double primitive boxing) and pooled writer release on type mismatch.
     */
    private static <T, ID> BinaryPayloadCodec.StringWriter tryBuildTypedOrdinalWriter(
            WriteOperation<T, ID> operation,
            String encodedTrace,
            boolean skipLuaInjectedColumns) {
        EntityMetadata<T, ID> meta = operation.metadata();
        TypedSchemaLayout layout = typedLayoutFor(meta);
        String[] names = layout.base.names;
        ColKind[] kinds = layout.kinds;
        int n = names.length;
        Map<String, Object> cols = operation.columns();
        com.reactor.cachedb.core.model.DirectEntityColumnMap<?> directCols =
                (cols instanceof com.reactor.cachedb.core.model.DirectEntityColumnMap<?> d
                        && d.hasOrdinalAccess()
                        && d.size() == n)
                        ? d : null;
        String versionCol = skipLuaInjectedColumns ? meta.versionColumn() : null;
        String deletedCol = skipLuaInjectedColumns ? meta.deletedColumn() : null;

        int totalFields = SC3_HEADER_FIELDS + n;
        BinaryPayloadCodec.StringWriter w = BinaryPayloadCodec.stringWriter(totalFields, 144);
        boolean success = false;
        try {
            w.writeInt(0, operation.type().ordinal());
            w.writeString(1, meta.entityName());
            String obsTag = PerformanceObservationContext.currentTag();
            if (obsTag != null && !obsTag.isEmpty()) w.writeString(2, obsTag);
            Object rawId = operation.id();
            w.writeString(3, rawId instanceof String s ? s : String.valueOf(rawId));
            w.writeLong(4, operation.version());
            w.writeInstant(5, operation.createdAt());
            if (encodedTrace != null && !encodedTrace.isEmpty()) w.writeString(6, encodedTrace);
            if (operation.dependency() != null) {
                String depNs = operation.dependency().redisNamespace();
                String depId = operation.dependency().id();
                long depVer = operation.dependency().version();
                String packed = (depNs == null ? "" : depNs) + '\0'
                        + (depId == null ? "" : depId) + '\0'
                        + (depVer > 0 ? Long.toString(depVer) : "") + '\0';
                w.writeString(7, packed);
            }
            for (int i = 0; i < n; i++) {
                String colName = names[i];
                if (skipLuaInjectedColumns
                        && (colName.equals(versionCol) || (deletedCol != null && colName.equals(deletedCol)))) {
                    continue;
                }
                Object v = directCols != null ? directCols.valueAt(i) : cols.get(colName);
                if (v == null) continue;
                int ord = SC3_HEADER_FIELDS + i;
                switch (kinds[i]) {
                    case LONG -> {
                        if (!(v instanceof Long l)) return null;
                        w.writeLong(ord, l.longValue());
                    }
                    case INT -> {
                        if (!(v instanceof Integer iv)) return null;
                        w.writeInt(ord, iv.intValue());
                    }
                    case DOUBLE -> {
                        if (!(v instanceof Double dv)) return null;
                        w.writeDouble(ord, dv.doubleValue());
                    }
                    case BOOLEAN -> {
                        if (!(v instanceof Boolean bv)) return null;
                        w.writeBoolean(ord, bv.booleanValue());
                    }
                    case INSTANT -> {
                        if (!(v instanceof Instant inst)) return null;
                        w.writeInstant(ord, inst);
                    }
                    case UUID -> {
                        if (!(v instanceof java.util.UUID uuid)) return null;
                        w.writeUuid(ord, uuid);
                    }
                    case STRING -> w.writeString(ord, v instanceof String s ? s : String.valueOf(v));
                }
            }
            success = true;
            return w;
        } finally {
            if (!success) {
                w.close();
            }
        }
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
        if (packed.startsWith(PREFIX_TYPED_ORDINAL)) {
            return decodeTypedOrdinal(packed, outerBody, registry, members);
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

    private static final OperationType[] OPERATION_TYPES = OperationType.values();

    private static QueuedWriteOperation decodeTypedOrdinal(
            String packed,
            Map<String, String> outerBody,
            EntityRegistry registry,
            List<QueuedWriteOperation> members) {
        BinaryPayloadCodec.StringReader r = BinaryPayloadCodec.stringReader(
                packed, PREFIX_TYPED_ORDINAL.length(), BinaryPayloadCodec.MAX_FIELDS);
        int typeOrd = r.readPrimitiveInt(0);
        if (typeOrd < 0 || typeOrd >= OPERATION_TYPES.length) {
            throw new IllegalArgumentException("Invalid operation type ordinal in ~SC3: stream payload");
        }
        OperationType opType = OPERATION_TYPES[typeOrd];
        String entity = r.readString(1);
        if (registry == null) {
            throw new IllegalStateException(
                    "Compact typed schema-ordinal (~SC3:) decoding requires an EntityRegistry for " + entity);
        }
        final String lookupEntity = entity;
        EntityBinding<?, ?> binding = registry.find(lookupEntity).orElseThrow(() ->
                new IllegalStateException("Unknown entity for compact stream payload: " + lookupEntity));
        EntityMetadata<?, ?> meta = binding.metadata();
        entity = meta.entityName();
        String table = meta.tableName();
        String namespace = meta.redisNamespace();
        String idColumn = meta.idColumn();
        String versionColumn = meta.versionColumn();
        String deletedColumn = meta.deletedColumn();

        String observationTag = r.readString(2);
        String id = r.readString(3);
        long version = r.readPrimitiveLong(4);
        Instant createdAt = r.readInstant(5);
        String encodedTrace = r.readString(6);
        String depAndGroup = r.readString(7);

        String depNs = null;
        String depId = null;
        long depVer = 0L;
        String txGroup = null;
        if (depAndGroup != null && !depAndGroup.isEmpty()) {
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
        if (outerBody != null && outerBody.containsKey("version")) {
            version = Long.parseLong(outerBody.get("version"));
        }

        TypedSchemaLayout typedLayout = typedLayoutFor(meta);
        SchemaLayout layout = typedLayout.base;
        ColKind[] kinds = typedLayout.kinds;
        int colCount = layout.names.length;
        String[] values = new String[colCount];
        for (int i = 0; i < colCount; i++) {
            int ord = SC3_HEADER_FIELDS + i;
            if (!r.isPresent(ord)) {
                continue;
            }
            values[i] = switch (kinds[i]) {
                case LONG -> Long.toString(r.readPrimitiveLong(ord));
                case INT -> Integer.toString(r.readPrimitiveInt(ord));
                case DOUBLE -> Double.toString(r.readPrimitiveDouble(ord));
                case BOOLEAN -> r.readPrimitiveBoolean(ord) ? "true" : "false";
                case INSTANT -> r.readInstant(ord).toString();
                case UUID -> r.readUuid(ord).toString();
                case STRING -> {
                    String val = r.readString(ord);
                    yield "__NULL__".equals(val) ? null : val;
                }
            };
        }
        Map<String, String> columns = new OrdinalColumnMap(layout, values);
        boolean isPatch = opType == OperationType.PATCH;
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
