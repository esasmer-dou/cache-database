package com.reactor.cachedb.redis;

import com.reactor.cachedb.core.cache.CachePolicy;
import com.reactor.cachedb.core.config.RedisGuardrailConfig;
import com.reactor.cachedb.core.config.WriteBehindConfig;
import com.reactor.cachedb.core.model.WriteOperation;
import com.reactor.cachedb.core.queue.PerformanceObservationContext;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public final class RedisFunctionArgsMapper {
    private java.util.function.BooleanSupplier nearInvalidationPublisher = () -> true;
    /** Evaluated once per operation; never snapshot a connection's readiness at bootstrap. */
    public RedisFunctionArgsMapper withNearInvalidationPublisher(java.util.function.BooleanSupplier publisher) {
        nearInvalidationPublisher = java.util.Objects.requireNonNull(publisher, "publisher"); return this;
    }
    public record NearInvalidation(String channel, String message) {
        public NearInvalidation {
            if (channel == null || message == null || channel.length() > 1024 || message.length() > 16384
                    || channel.isEmpty() != message.isEmpty())
                throw new IllegalArgumentException("Invalid near-cache invalidation arguments");
        }
    }

    private static final NearInvalidation EMPTY_NEAR_INVALIDATION = new NearInvalidation("", "");

    /** Uses the same live supplier configured for ordinary producers; evaluated once per operation. */
    public NearInvalidation nearInvalidation(String namespace, Object id, CachePolicy policy) {
        java.util.Objects.requireNonNull(policy);
        boolean publish = policy.nearCachePolicy().enabled() && nearInvalidationPublisher.getAsBoolean();
        return publish ? new NearInvalidation(nearInvalidationChannel, RedisNearCacheCoordinator.message(namespace, id))
                : EMPTY_NEAR_INVALIDATION;
    }

    private boolean appendNearInvalidation(List<String> args, WriteOperation<?, ?> operation, CachePolicy policy) {
        NearInvalidation value = nearInvalidation(operation.metadata().redisNamespace(), operation.id(), policy);
        if (value.channel().isEmpty()) return false;
        args.add(value.channel()); args.add(value.message());
        return true;
    }

    private String nearInvalidationChannel = "cachedb:near-invalidation";
    private volatile byte[] nearInvalidationChannelBytes =
            RedisBinaryKeyPrefixes.encodeAsciiOrUtf8("cachedb:near-invalidation");
    private volatile boolean compactBinaryStream;
    private volatile boolean compactOrdinalMode;

    public RedisFunctionArgsMapper withCompactBinaryStream(boolean enabled) {
        return withCompactBinaryStream(enabled, false);
    }

    public RedisFunctionArgsMapper withCompactBinaryStream(boolean enabled, boolean ordinalMode) {
        this.compactBinaryStream = enabled;
        this.compactOrdinalMode = enabled && ordinalMode;
        return this;
    }

    public boolean compactBinaryStream() {
        return compactBinaryStream;
    }

    private boolean shouldUseCompact(WriteOperation<?, ?> operation) {
        return compactBinaryStream
                && !operation.metadata().tenantPurgeEnabled()
                && !com.reactor.cachedb.core.crypto.EncryptedStorageChecks.protectedEntity(operation.metadata());
    }

    public RedisFunctionArgsMapper withNearInvalidationChannel(String channel) {
        nearInvalidationChannel = java.util.Objects.requireNonNull(channel);
        nearInvalidationChannelBytes = RedisBinaryKeyPrefixes.encodeAsciiOrUtf8(channel);
        return this;
    }
    private final com.reactor.cachedb.core.trace.TraceContextPropagator trace;
    public RedisFunctionArgsMapper() { this(com.reactor.cachedb.core.trace.TraceContexts.threadLocal()); }
    public RedisFunctionArgsMapper(com.reactor.cachedb.core.trace.TraceContextPropagator trace) {
        this.trace = java.util.Objects.requireNonNull(trace);
    }

    public <T, ID> List<String> upsertArgs(
            WriteOperation<T, ID> operation,
            CachePolicy cachePolicy,
            RedisGuardrailConfig guardrailConfig,
            boolean cacheEntity
    ) {
        return upsertArgs(operation, cachePolicy, guardrailConfig, WriteBehindConfig.defaults(), cacheEntity, -1L);
    }

    public <T, ID> List<String> upsertArgs(
            WriteOperation<T, ID> operation,
            CachePolicy cachePolicy,
            RedisGuardrailConfig guardrailConfig,
            WriteBehindConfig writeBehindConfig,
            boolean cacheEntity
    ) {
        return upsertArgs(operation, cachePolicy, guardrailConfig, writeBehindConfig, cacheEntity, -1L);
    }

    public <T, ID> List<String> upsertArgs(
            WriteOperation<T, ID> operation,
            CachePolicy cachePolicy,
            RedisGuardrailConfig guardrailConfig,
            WriteBehindConfig writeBehindConfig,
            boolean cacheEntity,
            long expectedVersion
    ) {
        if (operation.type() != com.reactor.cachedb.core.model.OperationType.DELETE)
            com.reactor.cachedb.core.crypto.EncryptedStorageChecks.validateQueuedColumns(operation.metadata(), operation.columns());
        Map<String, Object> rawColumns = operation.columns();
        String versionCol = operation.metadata().versionColumn();
        String deletedCol = operation.metadata().deletedColumn();
        boolean isPatch = operation.type() == com.reactor.cachedb.core.model.OperationType.PATCH;
        boolean compact = shouldUseCompact(operation);
        if (compact) {
            String encodedTrace = com.reactor.cachedb.core.trace.TraceMetadataCodec.encode(
                    operation.traceMetadata().isEmpty() ? trace.capture() : operation.traceMetadata());
            String packed = RedisCompactStreamCodec.encodeForFcall(operation, encodedTrace, compactOrdinalMode);
            List<String> args = new ArrayList<>(30);
            args.add(operation.redisPayload());
            args.add(cacheEntity ? "1" : "0");
            args.add(String.valueOf(cachePolicy.entityTtlSeconds()));
            args.add("0");
            args.add("0");
            args.add("0");
            args.add(String.valueOf(guardrailConfig.tombstoneTtlSeconds()));
            args.add(writeBehindConfig.compactionActive() && !isPatch ? "1C" : "0C");
            args.add(normalizeObservationTag(PerformanceObservationContext.currentTag()));
            args.add(operation.type().name());
            args.add(operation.metadata().entityName());
            args.add("");
            args.add(operation.metadata().redisNamespace());
            args.add("");
            args.add("");
            args.add(deletedCol == null ? "" : deletedCol);
            args.add(operation.metadata().activeMarkerValue());
            args.add(String.valueOf(operation.id()));
            args.add("");
            args.add("1");
            args.add(RedisCompactStreamCodec.FIELD_NAME);
            args.add(packed);
            args.add(String.valueOf(expectedVersion));
            args.add("");
            args.add("");
            args.add("0");
            args.add("");
            boolean publish = appendNearInvalidation(args, operation, cachePolicy);
            addTenant(args, operation, publish);
            return args;
        }
        int columnCount = rawColumns.size();
        if (versionCol != null && rawColumns.containsKey(versionCol)) columnCount--;
        if (deletedCol != null && !deletedCol.equals(versionCol) && rawColumns.containsKey(deletedCol)) columnCount--;

        List<String> args = new ArrayList<>(28 + (columnCount * 2));
        args.add(operation.redisPayload());
        args.add(cacheEntity ? "1" : "0");
        args.add(String.valueOf(cachePolicy.entityTtlSeconds()));
        args.add("0");
        args.add("0");
        args.add("0");
        args.add(String.valueOf(guardrailConfig.tombstoneTtlSeconds()));
        args.add(writeBehindConfig.compactionActive() && !isPatch ? "1" : "0");
        args.add(normalizeObservationTag(PerformanceObservationContext.currentTag()));
        args.add(operation.type().name());
        args.add(operation.metadata().entityName());
        args.add(operation.metadata().tableName());
        args.add(operation.metadata().redisNamespace());
        args.add(operation.metadata().idColumn());
        args.add(versionCol);
        args.add(deletedCol == null ? "" : deletedCol);
        args.add(operation.metadata().activeMarkerValue());
        args.add(String.valueOf(operation.id()));
        args.add(operation.createdAt().toString());
        args.add(String.valueOf(columnCount));

        rawColumns.forEach((colName, colVal) -> {
            if (colName.equals(versionCol) || (deletedCol != null && colName.equals(deletedCol))) {
                return;
            }
            args.add(colName);
            args.add(isPatch
                    ? PatchColumnValues.encode(colVal)
                    : colVal == null ? "__NULL__" : String.valueOf(colVal));
        });
        args.add(String.valueOf(expectedVersion));
        if (operation.dependency() == null) {
            args.add("");
            args.add("");
            args.add("0");
        } else {
            args.add(operation.dependency().redisNamespace());
            args.add(operation.dependency().id());
            args.add(String.valueOf(operation.dependency().version()));
        }
        args.add(com.reactor.cachedb.core.trace.TraceMetadataCodec.encode(
                operation.traceMetadata().isEmpty() ? trace.capture() : operation.traceMetadata()));
        boolean publish = appendNearInvalidation(args, operation, cachePolicy);
        addTenant(args, operation, publish);
        return args;
    }

    private static final class PreEncodedEntityMeta {
        final byte[] entityName;
        final byte[] tableName;
        final byte[] redisNamespace;
        final byte[] idColumn;
        final byte[] versionColumn;
        final byte[] deletedColumn;
        final byte[] activeMarker;
        final String[] writableColumnNames;
        final byte[][] writableColumnNameBytes;

        PreEncodedEntityMeta(com.reactor.cachedb.core.model.EntityMetadata<?, ?> meta) {
            this.entityName = RedisBinaryKeyPrefixes.encodeAsciiOrUtf8(meta.entityName());
            this.tableName = RedisBinaryKeyPrefixes.encodeAsciiOrUtf8(meta.tableName());
            this.redisNamespace = RedisBinaryKeyPrefixes.encodeAsciiOrUtf8(meta.redisNamespace());
            this.idColumn = RedisBinaryKeyPrefixes.encodeAsciiOrUtf8(meta.idColumn());
            String verCol = meta.versionColumn();
            String delCol = meta.deletedColumn();
            this.versionColumn = RedisBinaryKeyPrefixes.encodeAsciiOrUtf8(verCol);
            this.deletedColumn = delCol == null
                    ? RedisBinaryKeyPrefixes.EMPTY_BYTES : RedisBinaryKeyPrefixes.encodeAsciiOrUtf8(delCol);
            this.activeMarker = RedisBinaryKeyPrefixes.encodeAsciiOrUtf8(meta.activeMarkerValue());
            List<String> cols = meta.columns();
            ArrayList<String> names = new ArrayList<>(cols.size());
            ArrayList<byte[]> nameBytes = new ArrayList<>(cols.size());
            for (int i = 0; i < cols.size(); i++) {
                String c = cols.get(i);
                if (c.equals(verCol) || (delCol != null && c.equals(delCol))) continue;
                names.add(c);
                nameBytes.add(RedisBinaryKeyPrefixes.encodeAsciiOrUtf8(c));
            }
            this.writableColumnNames = names.toArray(String[]::new);
            this.writableColumnNameBytes = nameBytes.toArray(byte[][]::new);
        }
    }

    private static final byte[] OP_UPSERT_BYTES = RedisBinaryKeyPrefixes.encodeAsciiOrUtf8("UPSERT");
    private static final byte[] OP_PATCH_BYTES = RedisBinaryKeyPrefixes.encodeAsciiOrUtf8("PATCH");
    private static final byte[] OP_DELETE_BYTES = RedisBinaryKeyPrefixes.encodeAsciiOrUtf8("DELETE");
    private static final byte[] COMPACT_ONE_BYTES = RedisBinaryKeyPrefixes.encodeAsciiOrUtf8("1C");
    private static final byte[] COMPACT_ZERO_BYTES = RedisBinaryKeyPrefixes.encodeAsciiOrUtf8("0C");
    private static final byte[] COMPACT_FIELD_BYTES = RedisBinaryKeyPrefixes.encodeAsciiOrUtf8(RedisCompactStreamCodec.FIELD_NAME);
    private final java.util.concurrent.ConcurrentHashMap<com.reactor.cachedb.core.model.EntityMetadata<?, ?>, PreEncodedEntityMeta>
            binaryMetaCache = new java.util.concurrent.ConcurrentHashMap<>();

    private PreEncodedEntityMeta binaryMeta(com.reactor.cachedb.core.model.EntityMetadata<?, ?> meta) {
        return binaryMetaCache.computeIfAbsent(meta, PreEncodedEntityMeta::new);
    }

    private static byte[] opTypeBytes(com.reactor.cachedb.core.model.OperationType type) {
        return switch (type) {
            case UPSERT -> OP_UPSERT_BYTES;
            case PATCH -> OP_PATCH_BYTES;
            case DELETE -> OP_DELETE_BYTES;
        };
    }

    /**
     * Raw binary {@code FCALL} argument list passing {@code rawPayload} directly as {@code ARGV[1]}
     * without {@code ~B2:} 6-bit ASCII expansion or UTF-16 {@code String} materialization.
     */
    public <T, ID> List<byte[]> upsertBinaryArgs(
            byte[] rawPayload,
            WriteOperation<T, ID> operation,
            CachePolicy cachePolicy,
            RedisGuardrailConfig guardrailConfig,
            WriteBehindConfig writeBehindConfig,
            boolean cacheEntity,
            long expectedVersion
    ) {
        if (operation.type() != com.reactor.cachedb.core.model.OperationType.DELETE) {
            com.reactor.cachedb.core.crypto.EncryptedStorageChecks.validateQueuedColumns(
                    operation.metadata(), operation.columns());
        }
        PreEncodedEntityMeta metaBytes = binaryMeta(operation.metadata());
        Map<String, Object> rawColumns = operation.columns();
        boolean isPatch = operation.type() == com.reactor.cachedb.core.model.OperationType.PATCH;
        if (shouldUseCompact(operation)) {
            Map<String, String> traceMeta = operation.traceMetadata().isEmpty() ? trace.capture() : operation.traceMetadata();
            String encodedTrace = traceMeta.isEmpty()
                    ? ""
                    : com.reactor.cachedb.core.trace.TraceMetadataCodec.encode(traceMeta);
            byte[] packedBytes = RedisCompactStreamCodec.encodeBytesForFcall(operation, encodedTrace, compactOrdinalMode);
            List<byte[]> args = new ArrayList<>(30);
            args.add(rawPayload == null ? RedisBinaryKeyPrefixes.EMPTY_BYTES : rawPayload);
            args.add(cacheEntity ? RedisBinaryKeyPrefixes.ONE_BYTES : RedisBinaryKeyPrefixes.ZERO_BYTES);
            args.add(RedisBinaryKeyPrefixes.encodeLongAscii(cachePolicy.entityTtlSeconds()));
            args.add(RedisBinaryKeyPrefixes.ZERO_BYTES);
            args.add(RedisBinaryKeyPrefixes.ZERO_BYTES);
            args.add(RedisBinaryKeyPrefixes.ZERO_BYTES);
            args.add(RedisBinaryKeyPrefixes.encodeLongAscii(guardrailConfig.tombstoneTtlSeconds()));
            args.add(writeBehindConfig.compactionActive() && !isPatch ? COMPACT_ONE_BYTES : COMPACT_ZERO_BYTES);
            String obsTag = normalizeObservationTag(PerformanceObservationContext.currentTag());
            args.add(obsTag.isEmpty() ? RedisBinaryKeyPrefixes.EMPTY_BYTES : RedisBinaryKeyPrefixes.encodeAsciiOrUtf8(obsTag));
            args.add(opTypeBytes(operation.type()));
            args.add(metaBytes.entityName);
            args.add(RedisBinaryKeyPrefixes.EMPTY_BYTES);
            args.add(metaBytes.redisNamespace);
            args.add(RedisBinaryKeyPrefixes.EMPTY_BYTES);
            args.add(RedisBinaryKeyPrefixes.EMPTY_BYTES);
            args.add(metaBytes.deletedColumn);
            args.add(metaBytes.activeMarker);
            args.add(RedisBinaryKeyPrefixes.encodeObjectValue(operation.id()));
            args.add(RedisBinaryKeyPrefixes.EMPTY_BYTES);
            args.add(RedisBinaryKeyPrefixes.ONE_BYTES);
            args.add(COMPACT_FIELD_BYTES);
            args.add(packedBytes);
            args.add(RedisBinaryKeyPrefixes.encodeLongAscii(expectedVersion));
            args.add(RedisBinaryKeyPrefixes.EMPTY_BYTES);
            args.add(RedisBinaryKeyPrefixes.EMPTY_BYTES);
            args.add(RedisBinaryKeyPrefixes.ZERO_BYTES);
            args.add(RedisBinaryKeyPrefixes.EMPTY_BYTES);
            NearInvalidation inv = nearInvalidation(operation.metadata().redisNamespace(), operation.id(), cachePolicy);
            boolean publish = !inv.channel().isEmpty();
            if (publish) {
                args.add(nearInvalidationChannelBytes);
                args.add(RedisBinaryKeyPrefixes.encodeAsciiOrUtf8(inv.message()));
            }
            String tenant = RedisTenantWriteGuard.tenant(operation);
            if (tenant != null) {
                if (!publish) {
                    args.add(RedisBinaryKeyPrefixes.EMPTY_BYTES);
                    args.add(RedisBinaryKeyPrefixes.EMPTY_BYTES);
                }
                args.add(RedisBinaryKeyPrefixes.TENANT_TAG_BYTES);
                args.add(RedisBinaryKeyPrefixes.encodeAsciiOrUtf8(tenant));
            }
            return args;
        }
        boolean directView = !isPatch && rawColumns instanceof com.reactor.cachedb.core.model.DirectEntityColumnMap<?>;

        int columnCount;
        if (directView) {
            columnCount = metaBytes.writableColumnNames.length;
        } else {
            String versionCol = operation.metadata().versionColumn();
            String deletedCol = operation.metadata().deletedColumn();
            columnCount = rawColumns.size();
            if (versionCol != null && rawColumns.containsKey(versionCol)) columnCount--;
            if (deletedCol != null && !deletedCol.equals(versionCol) && rawColumns.containsKey(deletedCol)) columnCount--;
        }

        List<byte[]> args = new ArrayList<>(28 + (columnCount * 2));
        args.add(rawPayload == null ? RedisBinaryKeyPrefixes.EMPTY_BYTES : rawPayload);
        args.add(cacheEntity ? RedisBinaryKeyPrefixes.ONE_BYTES : RedisBinaryKeyPrefixes.ZERO_BYTES);
        args.add(RedisBinaryKeyPrefixes.encodeLongAscii(cachePolicy.entityTtlSeconds()));
        args.add(RedisBinaryKeyPrefixes.ZERO_BYTES);
        args.add(RedisBinaryKeyPrefixes.ZERO_BYTES);
        args.add(RedisBinaryKeyPrefixes.ZERO_BYTES);
        args.add(RedisBinaryKeyPrefixes.encodeLongAscii(guardrailConfig.tombstoneTtlSeconds()));
        args.add(writeBehindConfig.compactionActive() && !isPatch
                ? RedisBinaryKeyPrefixes.ONE_BYTES : RedisBinaryKeyPrefixes.ZERO_BYTES);
        String obsTag = normalizeObservationTag(PerformanceObservationContext.currentTag());
        args.add(obsTag.isEmpty() ? RedisBinaryKeyPrefixes.EMPTY_BYTES : RedisBinaryKeyPrefixes.encodeAsciiOrUtf8(obsTag));
        args.add(opTypeBytes(operation.type()));
        args.add(metaBytes.entityName);
        args.add(metaBytes.tableName);
        args.add(metaBytes.redisNamespace);
        args.add(metaBytes.idColumn);
        args.add(metaBytes.versionColumn);
        args.add(metaBytes.deletedColumn);
        args.add(metaBytes.activeMarker);
        args.add(RedisBinaryKeyPrefixes.encodeObjectValue(operation.id()));
        args.add(RedisBinaryKeyPrefixes.encodeAsciiOrUtf8(operation.createdAt().toString()));
        args.add(RedisBinaryKeyPrefixes.encodeLongAscii(columnCount));

        if (directView) {
            String[] colNames = metaBytes.writableColumnNames;
            byte[][] colNameBytes = metaBytes.writableColumnNameBytes;
            for (int i = 0; i < colNames.length; i++) {
                args.add(colNameBytes[i]);
                args.add(RedisBinaryKeyPrefixes.encodeObjectValue(rawColumns.get(colNames[i])));
            }
        } else {
            String versionCol = operation.metadata().versionColumn();
            String deletedCol = operation.metadata().deletedColumn();
            rawColumns.forEach((colName, colVal) -> {
                if (colName.equals(versionCol) || (deletedCol != null && colName.equals(deletedCol))) {
                    return;
                }
                args.add(RedisBinaryKeyPrefixes.encodeAsciiOrUtf8(colName));
                args.add(isPatch
                        ? RedisBinaryKeyPrefixes.encodeAsciiOrUtf8(PatchColumnValues.encode(colVal))
                        : RedisBinaryKeyPrefixes.encodeObjectValue(colVal));
            });
        }
        args.add(RedisBinaryKeyPrefixes.encodeLongAscii(expectedVersion));
        if (operation.dependency() == null) {
            args.add(RedisBinaryKeyPrefixes.EMPTY_BYTES);
            args.add(RedisBinaryKeyPrefixes.EMPTY_BYTES);
            args.add(RedisBinaryKeyPrefixes.ZERO_BYTES);
        } else {
            args.add(RedisBinaryKeyPrefixes.encodeAsciiOrUtf8(operation.dependency().redisNamespace()));
            args.add(RedisBinaryKeyPrefixes.encodeAsciiOrUtf8(operation.dependency().id()));
            args.add(RedisBinaryKeyPrefixes.encodeLongAscii(operation.dependency().version()));
        }
        Map<String, String> traceMeta = operation.traceMetadata().isEmpty() ? trace.capture() : operation.traceMetadata();
        args.add(traceMeta.isEmpty()
                ? RedisBinaryKeyPrefixes.EMPTY_BYTES
                : RedisBinaryKeyPrefixes.encodeAsciiOrUtf8(com.reactor.cachedb.core.trace.TraceMetadataCodec.encode(traceMeta)));
        NearInvalidation inv = nearInvalidation(operation.metadata().redisNamespace(), operation.id(), cachePolicy);
        boolean publish = !inv.channel().isEmpty();
        if (publish) {
            args.add(nearInvalidationChannelBytes);
            args.add(RedisBinaryKeyPrefixes.encodeAsciiOrUtf8(inv.message()));
        }
        String tenant = RedisTenantWriteGuard.tenant(operation);
        if (tenant != null) {
            if (!publish) {
                args.add(RedisBinaryKeyPrefixes.EMPTY_BYTES);
                args.add(RedisBinaryKeyPrefixes.EMPTY_BYTES);
            }
            args.add(RedisBinaryKeyPrefixes.TENANT_TAG_BYTES);
            args.add(RedisBinaryKeyPrefixes.encodeAsciiOrUtf8(tenant));
        }
        return args;
    }

    public <T, ID> List<String> deleteArgs(WriteOperation<T, ID> operation,
            RedisGuardrailConfig guardrails, WriteBehindConfig writeBehind, CachePolicy policy) {
        var args = new ArrayList<>(deleteArgs(operation, guardrails, writeBehind));
        boolean publish = appendNearInvalidation(args, operation, policy);
        addTenant(args, operation, publish);
        return args;
    }

    private void addTenant(List<String> args, WriteOperation<?, ?> operation, boolean hasInvalidation) {
        String tenant = RedisTenantWriteGuard.tenant(operation);
        if (tenant == null) return;
        if (!hasInvalidation) { args.add(""); args.add(""); }
        args.add("cachedb:tenant:v1"); args.add(tenant);
    }

    public <T, ID> List<String> deleteArgs(
            WriteOperation<T, ID> operation,
            RedisGuardrailConfig guardrailConfig,
            WriteBehindConfig writeBehindConfig
    ) {
        return List.of(
                "0",
                "0",
                "0",
                String.valueOf(guardrailConfig.tombstoneTtlSeconds()),
                writeBehindConfig.compactionActive() ? "1" : "0",
                normalizeObservationTag(PerformanceObservationContext.currentTag()),
                operation.metadata().entityName(),
                operation.metadata().tableName(),
                operation.metadata().redisNamespace(),
                operation.metadata().idColumn(),
                operation.metadata().versionColumn(),
                operation.metadata().deletedColumn() == null ? "" : operation.metadata().deletedColumn(),
                operation.metadata().deletedMarkerValue(),
                String.valueOf(operation.id()),
                operation.createdAt().toString(),
                com.reactor.cachedb.core.trace.TraceMetadataCodec.encode(
                        operation.traceMetadata().isEmpty() ? trace.capture() : operation.traceMetadata())
        );
    }

    public <T, ID> List<String> deleteArgs(
            WriteOperation<T, ID> operation,
            RedisGuardrailConfig guardrailConfig
    ) {
        return deleteArgs(operation, guardrailConfig, WriteBehindConfig.defaults());
    }

    private <T, ID> Map<String, Object> filteredColumns(WriteOperation<T, ID> operation) {
        if (operation.type() != com.reactor.cachedb.core.model.OperationType.DELETE)
            com.reactor.cachedb.core.crypto.EncryptedStorageChecks.validateQueuedColumns(operation.metadata(), operation.columns());
        Map<String, Object> filtered = new java.util.LinkedHashMap<>(operation.columns());
        filtered.remove(operation.metadata().versionColumn());
        if (operation.metadata().deletedColumn() != null) {
            filtered.remove(operation.metadata().deletedColumn());
        }
        return filtered;
    }

    private String normalizeObservationTag(String observationTag) {
        return observationTag == null ? "" : observationTag;
    }
}
