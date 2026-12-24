package com.reactor.cachedb.core.registry;

import com.reactor.cachedb.core.cache.CachePolicy;
import com.reactor.cachedb.core.config.ResourceLimits;
import com.reactor.cachedb.core.model.EntityCodec;
import com.reactor.cachedb.core.model.EntityMetadata;
import com.reactor.cachedb.core.page.EntityByIdLoader;
import com.reactor.cachedb.core.page.EntityPageLoader;
import com.reactor.cachedb.core.page.EntityQueryLoader;
import com.reactor.cachedb.core.page.NoOpEntityByIdLoader;
import com.reactor.cachedb.core.page.NoOpEntityPageLoader;
import com.reactor.cachedb.core.page.NoOpEntityQueryLoader;
import com.reactor.cachedb.core.projection.EntityProjection;
import com.reactor.cachedb.core.projection.EntityProjectionBinding;
import com.reactor.cachedb.core.relation.NoOpRelationBatchLoader;
import com.reactor.cachedb.core.relation.RelationBatchLoader;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

public final class DefaultEntityRegistry implements EntityRegistry {
    private final java.util.concurrent.locks.ReentrantLock registryLock = new java.util.concurrent.locks.ReentrantLock();

    private final ResourceLimits resourceLimits;
    private final com.reactor.cachedb.core.crypto.CacheKeyProvider keyProvider;
    private final Map<String, EntityBinding<?, ?>> bindings = new LinkedHashMap<>();
    private final Map<String,EntityBinding<?,?>> protectedBindings=new LinkedHashMap<>();
    private final Map<String, Map<String, EntityProjectionBinding<?, ?, ?>>> projectionBindings = new LinkedHashMap<>();
    private volatile RegistrySnapshot snapshot = RegistrySnapshot.EMPTY;
    private volatile int snapshotVersion;

    public int snapshotVersion() {
        return snapshotVersion;
    }

    private static final class RegistrySnapshot {
        static final RegistrySnapshot EMPTY = new RegistrySnapshot(
                Map.of(), Map.of(), java.util.List.of(), java.util.List.of(), false, Map.of(), Map.of());

        final Map<String, EntityBinding<?, ?>> byName;
        final Map<Class<?>, EntityBinding<?, ?>> byType;
        final java.util.List<EntityBinding<?, ?>> all;
        final java.util.List<EntityBinding<?, ?>> tenantProtected;
        final boolean hasEncryptedEntities;
        final Map<String, Map<String, EntityProjectionBinding<?, ?, ?>>> projectionsByEntity;
        final Map<String, java.util.List<EntityProjectionBinding<?, ?, ?>>> projectionListsByEntity;

        private RegistrySnapshot(
                Map<String, EntityBinding<?, ?>> byName,
                Map<Class<?>, EntityBinding<?, ?>> byType,
                java.util.List<EntityBinding<?, ?>> all,
                java.util.List<EntityBinding<?, ?>> tenantProtected,
                boolean hasEncryptedEntities,
                Map<String, Map<String, EntityProjectionBinding<?, ?, ?>>> projectionsByEntity,
                Map<String, java.util.List<EntityProjectionBinding<?, ?, ?>>> projectionListsByEntity) {
            this.byName = byName;
            this.byType = byType;
            this.all = all;
            this.tenantProtected = tenantProtected;
            this.hasEncryptedEntities = hasEncryptedEntities;
            this.projectionsByEntity = projectionsByEntity;
            this.projectionListsByEntity = projectionListsByEntity;
        }
    }

    private void publishSnapshotLocked() {
        Map<String, EntityBinding<?, ?>> byNameCopy = bindings.isEmpty()
                ? Map.of()
                : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(bindings));
        java.util.List<EntityBinding<?, ?>> allCopy = bindings.isEmpty()
                ? java.util.List.of()
                : java.util.List.copyOf(bindings.values());
        Map<Class<?>, EntityBinding<?, ?>> byTypeCopy;
        boolean hasEncrypted = false;
        if (allCopy.isEmpty()) {
            byTypeCopy = Map.of();
        } else {
            java.util.HashMap<Class<?>, EntityBinding<?, ?>> typeMap = java.util.HashMap.newHashMap(allCopy.size());
            for (EntityBinding<?, ?> binding : allCopy) {
                typeMap.putIfAbsent(binding.metadata().entityType(), binding);
                if (!hasEncrypted
                        && com.reactor.cachedb.core.crypto.EncryptedStorageChecks.protectedEntity(binding.metadata())) {
                    hasEncrypted = true;
                }
            }
            byTypeCopy = Map.copyOf(typeMap);
        }
        java.util.List<EntityBinding<?, ?>> protectedCopy = protectedBindings.isEmpty()
                ? java.util.List.of()
                : java.util.List.copyOf(protectedBindings.values());
        Map<String, Map<String, EntityProjectionBinding<?, ?, ?>>> projByEntity;
        Map<String, java.util.List<EntityProjectionBinding<?, ?, ?>>> projLists;
        if (projectionBindings.isEmpty()) {
            projByEntity = Map.of();
            projLists = Map.of();
        } else {
            java.util.HashMap<String, Map<String, EntityProjectionBinding<?, ?, ?>>> mapCopy =
                    java.util.HashMap.newHashMap(projectionBindings.size());
            java.util.HashMap<String, java.util.List<EntityProjectionBinding<?, ?, ?>>> listCopy =
                    java.util.HashMap.newHashMap(projectionBindings.size());
            for (Map.Entry<String, Map<String, EntityProjectionBinding<?, ?, ?>>> entry : projectionBindings.entrySet()) {
                Map<String, EntityProjectionBinding<?, ?, ?>> inner = entry.getValue();
                if (inner == null || inner.isEmpty()) {
                    mapCopy.put(entry.getKey(), Map.of());
                    listCopy.put(entry.getKey(), java.util.List.of());
                } else {
                    mapCopy.put(entry.getKey(), java.util.Collections.unmodifiableMap(new LinkedHashMap<>(inner)));
                    listCopy.put(entry.getKey(), java.util.List.copyOf(inner.values()));
                }
            }
            projByEntity = Map.copyOf(mapCopy);
            projLists = Map.copyOf(listCopy);
        }
        snapshot = new RegistrySnapshot(
                byNameCopy, byTypeCopy, allCopy, protectedCopy, hasEncrypted, projByEntity, projLists);
        snapshotVersion++;
    }

    @Override
    public boolean hasEncryptedEntities() {
        return snapshot.hasEncryptedEntities;
    }

    @Override public Collection<EntityBinding<?,?>> tenantProtectedBindings(){
        return snapshot.tenantProtected;
    }
    private void protectionBinding(EntityBinding<?,?> binding){
        if(binding.metadata().tenantPurgeEnabled()){
            if(!protectedBindings.containsKey(binding.metadata().entityName())&&protectedBindings.size()>=10000)
                throw new IllegalStateException("Protection registry exceeds bounded validation");
            protectedBindings.put(binding.metadata().entityName(),binding);
        }else protectedBindings.remove(binding.metadata().entityName());
    }

    public DefaultEntityRegistry(ResourceLimits resourceLimits) {
        this(resourceLimits, null);
    }

    public DefaultEntityRegistry(ResourceLimits resourceLimits, com.reactor.cachedb.core.crypto.CacheKeyProvider keyProvider) {
        this.resourceLimits = java.util.Objects.requireNonNull(resourceLimits);
        this.keyProvider = keyProvider;
    }

    @Override
    public <T, ID> EntityBinding<T, ID> register(
            EntityMetadata<T, ID> metadata,
            EntityCodec<T> codec,
            CachePolicy cachePolicy,
            RelationBatchLoader<T> relationBatchLoader,
            EntityPageLoader<T> pageLoader
    ) {
        return EntityRegistry.super.register(metadata, codec, cachePolicy, relationBatchLoader, pageLoader);
    }

    @Override
    public <T, ID> EntityBinding<T, ID> register(
            EntityMetadata<T, ID> metadata,
            EntityCodec<T> codec,
            CachePolicy cachePolicy,
            RelationBatchLoader<T> relationBatchLoader,
            EntityPageLoader<T> pageLoader,
            EntityByIdLoader<T, ID> byIdLoader,
            EntityQueryLoader<T> queryLoader
    ) {
        codec = com.reactor.cachedb.core.crypto.EncryptedStorageChecks.bind(metadata, codec, keyProvider);
        registryLock.lock();
        try {
            EntityBinding<?, ?> existing = bindings.get(metadata.entityName());
            int threshold = cachePolicy == null ? metadata.compressionThresholdBytes()
                    : Math.max(metadata.compressionThresholdBytes(), cachePolicy.compressionThresholdBytes());
            if (codec != null) codec = com.reactor.cachedb.core.codec.PayloadEntityCodec.wrap(codec, metadata, threshold);
            RelationBatchLoader<T> safeLoader = relationBatchLoader == null ? new NoOpRelationBatchLoader<>() : relationBatchLoader;
            EntityPageLoader<T> safePageLoader = pageLoader == null ? new NoOpEntityPageLoader<>() : pageLoader;
            EntityByIdLoader<T, ID> safeByIdLoader = byIdLoader == null ? new NoOpEntityByIdLoader<>() : byIdLoader;
            EntityQueryLoader<T> safeQueryLoader = queryLoader == null ? new NoOpEntityQueryLoader<>() : queryLoader;
            if (existing != null) {
                @SuppressWarnings("unchecked")
                EntityBinding<T, ID> casted = (EntityBinding<T, ID>) existing;
                if (com.reactor.cachedb.core.crypto.EncryptedStorageChecks.protectedEntity(metadata)
                        || com.reactor.cachedb.core.crypto.EncryptedStorageChecks.protectedEntity(casted.metadata()))
                    com.reactor.cachedb.core.crypto.EncryptedStorageChecks.sameMapping(metadata, casted.metadata());
                CachePolicy resolvedPolicy = cachePolicy != null ? cachePolicy : casted.cachePolicy();
                RelationBatchLoader<T> resolvedLoader = selectRelationBatchLoader(casted.relationBatchLoader(), safeLoader);
                EntityPageLoader<T> resolvedPageLoader = selectPageLoader(casted.pageLoader(), safePageLoader);
                EntityByIdLoader<T, ID> resolvedByIdLoader = selectByIdLoader(casted.byIdLoader(), safeByIdLoader);
                EntityQueryLoader<T> resolvedQueryLoader = selectQueryLoader(casted.queryLoader(), safeQueryLoader);
                EntityBinding<T, ID> updated = new EntityBinding<>(
                        metadata,
                        codec,
                        resolvedPolicy,
                        resolvedLoader,
                        resolvedPageLoader,
                        resolvedByIdLoader,
                        resolvedQueryLoader
                );
                protectionBinding(updated);
                bindings.put(metadata.entityName(), updated);
                publishSnapshotLocked();
                return updated;
            }
            if (bindings.size() >= resourceLimits.maxRegisteredEntities()) {
                throw new IllegalStateException("Maximum registered entity limit exceeded: " + resourceLimits.maxRegisteredEntities());
            }
            EntityBinding<T, ID> binding = new EntityBinding<>(
                    metadata,
                    codec,
                    cachePolicy,
                    safeLoader,
                    safePageLoader,
                    safeByIdLoader,
                    safeQueryLoader
            );
            protectionBinding(binding);
            bindings.put(metadata.entityName(), binding);
            publishSnapshotLocked();
            return binding;
        } finally {
            registryLock.unlock();
        }
    }

    @Override
    public <T, ID, P> EntityProjectionBinding<T, P, ID> registerProjection(
            EntityMetadata<T, ID> metadata,
            EntityProjection<T, P, ID> projection
    ) {
        registryLock.lock();
        try {
            var registered = bindings.get(metadata.entityName());
            if (com.reactor.cachedb.core.crypto.EncryptedStorageChecks.protectedEntity(metadata)
                    || registered != null && com.reactor.cachedb.core.crypto.EncryptedStorageChecks.protectedEntity(registered.metadata()))
                throw com.reactor.cachedb.core.crypto.EncryptedCodecSupport.unbound();
            Map<String, EntityProjectionBinding<?, ?, ?>> entityProjections = projectionBindings.computeIfAbsent(
                    metadata.entityName(),
                    key -> new LinkedHashMap<>()
            );
            EntityProjectionBinding<T, P, ID> binding = new EntityProjectionBinding<>(metadata.entityName(), projection);
            entityProjections.put(projection.name(), binding);
            publishSnapshotLocked();
            return binding;
        } finally {
            registryLock.unlock();
        }
    }

    private <T> RelationBatchLoader<T> selectRelationBatchLoader(
            RelationBatchLoader<T> existingLoader,
            RelationBatchLoader<T> candidateLoader
    ) {
        if (!(candidateLoader instanceof NoOpRelationBatchLoader)) {
            return candidateLoader;
        }
        return existingLoader == null ? candidateLoader : existingLoader;
    }

    private <T> EntityPageLoader<T> selectPageLoader(
            EntityPageLoader<T> existingLoader,
            EntityPageLoader<T> candidateLoader
    ) {
        if (!(candidateLoader instanceof NoOpEntityPageLoader)) {
            return candidateLoader;
        }
        return existingLoader == null ? candidateLoader : existingLoader;
    }

    private <T, ID> EntityByIdLoader<T, ID> selectByIdLoader(
            EntityByIdLoader<T, ID> existingLoader,
            EntityByIdLoader<T, ID> candidateLoader
    ) {
        if (!(candidateLoader instanceof NoOpEntityByIdLoader)) {
            return candidateLoader;
        }
        return existingLoader == null ? candidateLoader : existingLoader;
    }

    private <T> EntityQueryLoader<T> selectQueryLoader(
            EntityQueryLoader<T> existingLoader,
            EntityQueryLoader<T> candidateLoader
    ) {
        if (!(candidateLoader instanceof NoOpEntityQueryLoader)) {
            return candidateLoader;
        }
        return existingLoader == null ? candidateLoader : existingLoader;
    }

    @Override
    public Optional<EntityBinding<?, ?>> find(String entityName) {
        return Optional.ofNullable(snapshot.byName.get(entityName));
    }

    @Override
    public Optional<EntityBinding<?, ?>> findByType(Class<?> entityType) {
        if (entityType == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(snapshot.byType.get(entityType));
    }

    @Override
    public Optional<EntityProjectionBinding<?, ?, ?>> findProjection(String entityName, String projectionName) {
        Map<String, EntityProjectionBinding<?, ?, ?>> entityProjections =
                snapshot.projectionsByEntity.get(entityName);
        if (entityProjections == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(entityProjections.get(projectionName));
    }

    @Override
    public Collection<EntityProjectionBinding<?, ?, ?>> projections(String entityName) {
        java.util.List<EntityProjectionBinding<?, ?, ?>> list =
                snapshot.projectionListsByEntity.get(entityName);
        return list == null ? java.util.List.of() : list;
    }

    @Override
    public Collection<EntityBinding<?, ?>> all() {
        return snapshot.all;
    }
}
