package com.reactor.cachedb.core.crypto;

import com.reactor.cachedb.core.model.OperationType;
import com.reactor.cachedb.core.queue.QueuedWriteOperation;
import com.reactor.cachedb.core.registry.EntityRegistry;
import java.sql.SQLException;
import java.util.*;

/** Creates transient SQL copies; never mutates a queue/retry/DLQ envelope. */
public final class EncryptedQueuedWrites {
    private EncryptedQueuedWrites() {}

    public static boolean protectedOperation(QueuedWriteOperation operation) {
        if (operation == null) return false;
        if (operation.columns() != null && operation.columns().containsKey(EncryptedCodecSupport.QUEUE_FORMAT)) return true;
        for (var member : operation.batchOperations())
            if (member.columns() != null && member.columns().containsKey(EncryptedCodecSupport.QUEUE_FORMAT)) return true;
        return false;
    }

    public static boolean protectedBatch(EntityRegistry registry, List<QueuedWriteOperation> operations) {
        if (operations == null || operations.size() > 10000) throw EncryptedCodecSupport.invalidValue();
        boolean checkRegistry = registry != null && registry.hasEncryptedEntities();
        for (int i = 0, n = operations.size(); i < n; i++) {
            var operation = operations.get(i);
            if (protectedOperation(operation)) return true;
            if (operation.atomicBatch()) {
                var members = operation.batchOperations();
                if (members.size() > 1000) throw EncryptedCodecSupport.invalidValue();
                for (int j = 0, m = members.size(); j < m; j++) {
                    var member = members.get(j);
                    if (member.atomicBatch()) throw EncryptedCodecSupport.invalidValue();
                    if (checkRegistry) {
                        var binding = registry.find(member.entityName()).orElse(null);
                        if (binding != null && EncryptedStorageChecks.protectedEntity(binding.metadata())) return true;
                    }
                }
            }
            if (checkRegistry) {
                var binding = registry.find(operation.entityName()).orElse(null);
                if (binding != null && EncryptedStorageChecks.protectedEntity(binding.metadata())) return true;
            }
        }
        return false;
    }

    public static List<QueuedWriteOperation> sourceColumns(EntityRegistry registry, List<QueuedWriteOperation> operations) {
        return sourceColumns(registry, operations, new long[1], 0);
    }

    private static List<QueuedWriteOperation> sourceColumns(EntityRegistry registry, List<QueuedWriteOperation> operations,
            long[] budget, int depth) {
        if (operations == null || operations.size() > 10000) throw EncryptedCodecSupport.invalidValue();
        int opCount = operations.size();
        if (opCount == 0) return operations;
        boolean checkRegistry = registry != null && registry.hasEncryptedEntities();
        // Fast single-pass scan until the first protected operation/entity is seen;
        // avoids scanning twice and eliminates redundant LinkedHashMap copies.
        ArrayList<QueuedWriteOperation> result = null;
        for (int i = 0; i < opCount; i++) {
            var operation = operations.get(i);
            if (operation.atomicBatch()) {
                if (depth != 0 || operation.batchOperations().size() > 1000) throw EncryptedCodecSupport.invalidValue();
                var originalMembers = operation.batchOperations();
                var members = sourceColumns(registry, originalMembers, budget, depth + 1);
                boolean memberProtected = members != originalMembers || protectedOperation(operation);
                if (!memberProtected) {
                    if (result != null) {
                        result.add(new QueuedWriteOperation(operation.type(), operation.entityName(), operation.tableName(),
                                operation.redisNamespace(), operation.observationTag(), operation.idColumn(), operation.versionColumn(),
                                operation.deletedColumn(), operation.id(), Collections.unmodifiableMap(new LinkedHashMap<>(operation.columns())),
                                operation.version(), operation.createdAt(), operation.dependencyNamespace(), operation.dependencyId(),
                                operation.dependencyVersion(), operation.transactionGroupId(), members, operation.traceMetadata()));
                    }
                    continue;
                }
                if (result == null) {
                    result = materializeUnprotectedPrefix(operations, i, budget);
                }
                result.add(new QueuedWriteOperation(operation.type(), operation.entityName(), operation.tableName(),
                        operation.redisNamespace(), operation.observationTag(), operation.idColumn(), operation.versionColumn(),
                        operation.deletedColumn(), operation.id(), Collections.unmodifiableMap(new LinkedHashMap<>(operation.columns())),
                        operation.version(), operation.createdAt(), operation.dependencyNamespace(), operation.dependencyId(),
                        operation.dependencyVersion(), operation.transactionGroupId(), members, operation.traceMetadata()));
                continue;
            }
            var binding = checkRegistry ? registry.find(operation.entityName()).orElse(null) : null;
            boolean encrypted = binding != null && EncryptedStorageChecks.protectedEntity(binding.metadata());
            if (!encrypted) {
                if (protectedOperation(operation)) throw EncryptedCodecSupport.unbound();
                if (result != null) {
                    budget[0] = EncryptedStorageChecks.preparedBytes(budget[0], null, operation.columns());
                    result.add(sqlCopy(operation, operation.columns()));
                }
                continue;
            }
            if (result == null) {
                result = materializeUnprotectedPrefix(operations, i, budget);
            }
            var metadata = binding.metadata();
            EncryptedStorageChecks.requireBound(metadata, binding.codec());
            if (!Objects.equals(metadata.tableName(), operation.tableName())
                    || !Objects.equals(metadata.redisNamespace(), operation.redisNamespace())
                    || !Objects.equals(metadata.idColumn(), operation.idColumn())
                    || !Objects.equals(metadata.versionColumn(), operation.versionColumn())
                    || !Objects.equals(metadata.deletedColumn(), operation.deletedColumn()))
                throw EncryptedCodecSupport.invalidValue();
            if (operation.type() == OperationType.DELETE) { result.add(sqlCopy(operation, operation.columns())); continue; }
            String queuedVersion = operation.columns().get(metadata.versionColumn());
            if (queuedVersion != null && !Long.toString(operation.version()).equals(queuedVersion))
                throw EncryptedCodecSupport.invalidValue();
            var columns = binding.codec().sourceColumnsFromQueued(operation.id(), operation.columns());
            budget[0] = EncryptedStorageChecks.preparedBytes(budget[0], null, columns);
            Map<String, String> immutable = Collections.unmodifiableMap(columns);
            result.add(new QueuedWriteOperation(operation.type(), operation.entityName(), operation.tableName(),
                    operation.redisNamespace(), operation.observationTag(), operation.idColumn(), operation.versionColumn(),
                    operation.deletedColumn(), operation.id(), immutable, operation.version(), operation.createdAt(),
                    operation.dependencyNamespace(), operation.dependencyId(), operation.dependencyVersion(),
                    operation.transactionGroupId(), List.of(), operation.traceMetadata()));
        }
        return result == null ? operations : List.copyOf(result);
    }

    private static ArrayList<QueuedWriteOperation> materializeUnprotectedPrefix(
            List<QueuedWriteOperation> operations, int protectedStart, long[] budget) {
        ArrayList<QueuedWriteOperation> result = new ArrayList<>(operations.size());
        for (int k = 0; k < protectedStart; k++) {
            var prior = operations.get(k);
            if (prior.atomicBatch()) {
                var memberCopies = new ArrayList<QueuedWriteOperation>(prior.batchOperations().size());
                for (var member : prior.batchOperations()) {
                    budget[0] = EncryptedStorageChecks.preparedBytes(budget[0], null, member.columns());
                    memberCopies.add(sqlCopy(member, member.columns()));
                }
                result.add(new QueuedWriteOperation(prior.type(), prior.entityName(), prior.tableName(),
                        prior.redisNamespace(), prior.observationTag(), prior.idColumn(), prior.versionColumn(),
                        prior.deletedColumn(), prior.id(), Collections.unmodifiableMap(new LinkedHashMap<>(prior.columns())),
                        prior.version(), prior.createdAt(), prior.dependencyNamespace(), prior.dependencyId(),
                        prior.dependencyVersion(), prior.transactionGroupId(), List.copyOf(memberCopies), prior.traceMetadata()));
            } else {
                budget[0] = EncryptedStorageChecks.preparedBytes(budget[0], null, prior.columns());
                result.add(sqlCopy(prior, prior.columns()));
            }
        }
        return result;
    }

    private static QueuedWriteOperation sqlCopy(QueuedWriteOperation operation, Map<String, String> columns) {
        return new QueuedWriteOperation(operation.type(), operation.entityName(), operation.tableName(),
                operation.redisNamespace(), operation.observationTag(), operation.idColumn(), operation.versionColumn(),
                operation.deletedColumn(), operation.id(), Collections.unmodifiableMap(new LinkedHashMap<>(columns)),
                operation.version(), operation.createdAt(), operation.dependencyNamespace(), operation.dependencyId(),
                operation.dependencyVersion(), operation.transactionGroupId(), List.of(), operation.traceMetadata());
    }

    public static Exception safeFailure(boolean protectedOperation, Exception failure) {
        if (!protectedOperation) return failure;
        if (failure instanceof SQLException sql) return CacheFieldRedactor.redactSqlFailure(sql);
        if (failure instanceof CacheEncryptionException safe) return new CacheEncryptionException(safe.code());
        return EncryptedCodecSupport.invalidValue();
    }
}
