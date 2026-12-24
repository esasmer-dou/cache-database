package com.reactor.cachedb.redis;

import com.reactor.cachedb.core.api.ProjectionRepository;
import com.reactor.cachedb.core.observe.*;
import com.reactor.cachedb.core.config.ReadShapeGuardrailConfig;
import com.reactor.cachedb.core.guardrail.ReadShapeGuardrails;
import com.reactor.cachedb.core.projection.EntityProjection;
import com.reactor.cachedb.core.query.QueryEvaluator;
import com.reactor.cachedb.core.query.QueryFilter;
import com.reactor.cachedb.core.query.QuerySort;
import com.reactor.cachedb.core.query.QuerySortDirection;
import com.reactor.cachedb.core.query.QuerySpec;
import com.reactor.cachedb.core.queue.StoragePerformanceCollector;
import com.reactor.cachedb.core.route.RouteCacheContext;
import com.reactor.cachedb.core.route.RouteCacheContract;

import redis.clients.jedis.resps.Tuple;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

public final class RedisProjectionRepository<T, ID, P> implements ProjectionRepository<P, ID> {

    private CacheObservationRecorder observationRecorder = NoOpCacheObservationRecorder.INSTANCE;
    private boolean observationEnabled;
    private Object observationOwner;
    RedisProjectionRepository<T, ID, P> withObservationRecorder(CacheObservationRecorder recorder,
            boolean enabled, Object owner) {
        observationRecorder = recorder; observationEnabled = enabled; observationOwner = owner; return this;
    }
    private void observationTier(Tier tier) {
        if (observationEnabled) try { CacheObservationContext.tier(tier); } catch (RuntimeException ignored) { }
    }
    private void observationOutcome(Outcome outcome) {
        if (observationEnabled) try { CacheObservationContext.outcome(outcome); } catch (RuntimeException ignored) { }
    }

    private static final int HOT_QUERY_CACHE_LIMIT = 512;
    private static final long HOT_QUERY_CACHE_TTL_MILLIS = 15_000L;

    private final RedisProjectionRuntime<P, ID> readRuntime;
    private final RedisProjectionRuntime<P, ID> refreshRuntime;
    private final QueryEvaluator queryEvaluator;
    private final Function<String, Optional<P>> missingByRawIdLoader;
    private final Function<Collection<String>, Map<String, P>> missingByRawIdsLoader;
    private final Function<QuerySpec, List<P>> queryWarmupLoader;
    private final StoragePerformanceCollector performanceCollector;
    private final ReadShapeGuardrailConfig readShapeGuardrailConfig;
    private final ProjectionQueryCache<P> queryCache =
            new ProjectionQueryCache<>(HOT_QUERY_CACHE_LIMIT, HOT_QUERY_CACHE_TTL_MILLIS);
    private com.reactor.cachedb.core.model.EntityMetadata<?, ?> tenantMetadata;
    private Function<Collection<String>, Map<String, String>> tenantOwners;

    RedisProjectionRepository<T, ID, P> withTenantScope(com.reactor.cachedb.core.model.EntityMetadata<?, ?> metadata,
            Function<Collection<String>, Map<String, String>> owners) {
        if (metadata.tenantFieldName() != null) { tenantMetadata = metadata; tenantOwners = owners; }
        return this;
    }

    private void requireCausalReadAllowed() {
        // A business projection can depend on several entities; a source receipt is not its applied version.
        if (com.reactor.cachedb.core.causal.CacheCausalContext.hasRequirements())
            throw new com.reactor.cachedb.core.exception.CacheCausalReadUnsupportedException();
    }

    /** Explicit maintenance export. Mixed or non-ID-preserving projections cannot be partially purged. */
    public List<RedisPurgeTarget> purgeTargets(boolean reviewedIdentityPreserving, boolean mixedOwnership) {
        var read = readRuntime.purgeTarget(reviewedIdentityPreserving, mixedOwnership);
        var refresh = refreshRuntime.purgeTarget(reviewedIdentityPreserving, mixedOwnership);
        if (read.namespace().equals(refresh.namespace())) {
            if (!read.fingerprint().equals(refresh.fingerprint())) throw RedisIdentityPurgeParticipant.incomplete();
            return List.of(new RedisPurgeTarget(read.indexes, read.pages, read.tenantColumn,
                    read.projection, read.identityPreserving, id -> {
                        read.invalidateLocal.accept(id); refresh.invalidateLocal.accept(id);
                    }));
        }
        return List.of(read, refresh);
    }

    private String activeTenant() {
        try { return tenantMetadata == null ? null : com.reactor.cachedb.core.tenant.TenantAccess.active(tenantMetadata); }
        catch (com.reactor.cachedb.core.exception.CacheTenantAccessDeniedException denied) {
            throw new IllegalStateException("Tenant projection requires an explicit scope", denied);
        }
    }

    private void verifyOwner(String id, String tenant) {
        if (tenant != null && !tenant.equals(tenantOwners.apply(List.of(id)).get(id)))
            throw new IllegalStateException("Tenant projection access denied");
    }

    public RedisProjectionRepository(
            RedisProjectionRuntime<P, ID> readRuntime,
            RedisProjectionRuntime<P, ID> refreshRuntime,
            QueryEvaluator queryEvaluator,
            Function<String, Optional<P>> missingByRawIdLoader,
            Function<Collection<String>, Map<String, P>> missingByRawIdsLoader,
            Function<QuerySpec, List<P>> queryWarmupLoader,
            StoragePerformanceCollector performanceCollector,
            ReadShapeGuardrailConfig readShapeGuardrailConfig) {
        this.readRuntime = Objects.requireNonNull(readRuntime, "readRuntime");
        this.refreshRuntime = Objects.requireNonNull(refreshRuntime, "refreshRuntime");
        this.queryEvaluator = Objects.requireNonNull(queryEvaluator, "queryEvaluator");
        this.missingByRawIdLoader =
                Objects.requireNonNull(missingByRawIdLoader, "missingByRawIdLoader");
        this.missingByRawIdsLoader =
                Objects.requireNonNull(missingByRawIdsLoader, "missingByRawIdsLoader");
        this.queryWarmupLoader = Objects.requireNonNull(queryWarmupLoader, "queryWarmupLoader");
        this.performanceCollector = performanceCollector;
        this.readShapeGuardrailConfig = readShapeGuardrailConfig;
        Runnable invalidator = queryCache::clear;
        this.readRuntime.attachQueryCacheInvalidator(invalidator);
        if (this.refreshRuntime != this.readRuntime) this.refreshRuntime.attachQueryCacheInvalidator(invalidator);
    }

    @Override
    public Optional<P> findById(ID id) {
        if (observationEnabled && !CacheObservationContext.isOwnedBy(observationOwner))
            return CacheObservations.call(observationRecorder, CacheOperation.FIND_BY_ID,
                    readRuntime.binding().projection().name(), observationOwner, () -> findById(id));
        requireCausalReadAllowed();
        verifyOwner(String.valueOf(id), activeTenant());
        long startedAt = System.nanoTime();
        try {
            String rawId = String.valueOf(id);
            observationTier(Tier.REDIS);
            if (readRuntime.useBinaryWire()) {
                List<byte[]> values = readRuntime.jedis().mgetBytes(
                        readRuntime.payloadKeyBytes(id),
                        readRuntime.tombstoneKeyBytes(id));
                if (values.get(1) != null) {
                    observationOutcome(Outcome.TOMBSTONE);
                    return Optional.empty();
                }
                byte[] encodedProjection = values.get(0);
                if (encodedProjection != null) {
                    return Optional.of(readRuntime.codec().fromWireBytes(encodedProjection));
                }
            } else {
                List<String> values =
                        readRuntime
                                .jedis()
                                .mget(readRuntime.payloadKey(id), readRuntime.tombstoneKey(id));
                if (values.get(1) != null) {
                    observationOutcome(Outcome.TOMBSTONE);
                    return Optional.empty();
                }
                String encodedProjection = values.get(0);
                if (encodedProjection != null) {
                    return Optional.of(readRuntime.codec().fromRedisValue(encodedProjection));
                }
            }
            Optional<P> missing = missingByRawIdLoader.apply(rawId);
            missing.ifPresent(this::warmProjection);
            return missing;
        } finally {
            recordRedisRead(startedAt);
        }
    }

    @Override
    public List<P> findAll(Collection<ID> ids) {
        if (observationEnabled && !CacheObservationContext.isOwnedBy(observationOwner))
            return CacheObservations.call(observationRecorder, CacheOperation.FIND_ALL,
                    readRuntime.binding().projection().name(), observationOwner, () -> findAll(ids));
        requireCausalReadAllowed();
        String tenant = activeTenant();
        if (tenant != null) {
            if (ids.size() > 10_000) throw new IllegalArgumentException("Projection bulk limit exceeded");
            var owners = tenantOwners.apply(ids.stream().map(String::valueOf).toList());
            for (ID id : ids) if (!tenant.equals(owners.get(String.valueOf(id))))
                throw new IllegalStateException("Tenant projection access denied");
        }
        long startedAt = System.nanoTime();
        try {
            if (ids.isEmpty()) {
                return List.of();
            }
            validateProjectionRouteContract("Projection bulk read", ids.size());
            List<ID> idsList = new ArrayList<>(ids);
            List<String> rawIds = idsList.stream().map(String::valueOf).toList();
            LinkedHashMap<String, P> resolved = loadProjectionMap(rawIds);
            ArrayList<P> ordered = new ArrayList<>(resolved.size());
            for (ID id : idsList) {
                P projection = resolved.get(String.valueOf(id));
                if (projection != null) {
                    ordered.add(projection);
                }
            }
            return List.copyOf(ordered);
        } finally {
            recordRedisRead(startedAt);
        }
    }

    @Override
    public List<P> query(QuerySpec querySpec) {
        if (observationEnabled && !CacheObservationContext.isOwnedBy(observationOwner))
            return CacheObservations.call(observationRecorder, CacheOperation.QUERY,
                    readRuntime.binding().projection().name(), observationOwner, () -> query(querySpec));
        requireCausalReadAllowed();
        String tenant = activeTenant();
        if (tenant != null) return tenantQuery(querySpec, tenant);
        long startedAt = System.nanoTime();
        try {
            if (querySpec != null) {
                validateProjectionRouteContract("Projection query", querySpec.limit());
            }
            ReadShapeGuardrails.validateProjectionQuery(
                    readRuntime.binding().projection().name(), querySpec, readShapeGuardrailConfig);
            String hotQueryCacheKey = hotQueryCacheKey(querySpec);
            if (hotQueryCacheKey != null) {
                List<P> cached = queryCache.get(hotQueryCacheKey);
                if (cached != null) {
                    observationTier(Tier.L1);
                    return cached;
                }
            }
            observationTier(Tier.REDIS);
            try (var indexScope = readRuntime.queryIndexManager().openQueryScope()) {
                Optional<List<P>> rankedWindowResult = queryViaRankedProjectionWindow(querySpec);
                if (rankedWindowResult.isPresent()) {
                    List<P> result = rankedWindowResult.get();
                    cacheHotQuery(hotQueryCacheKey, result);
                    return result;
                }
                if (readRuntime.queryIndexManager().needsSynchronousWarm(querySpec)) {
                    readRuntime.queryIndexManager().warm(querySpec);
                }
                boolean sortedIndexScan = readRuntime.queryIndexManager().supportsSortedIndexScan(querySpec);
                boolean primarySortedScan =
                        !sortedIndexScan
                                && readRuntime.queryIndexManager().shouldUsePrimarySortedScan(querySpec);
                List<String> candidateIds =
                        sortedIndexScan
                                ? readRuntime.queryIndexManager().resolveSortedIds(querySpec)
                                : (primarySortedScan
                                        ? readRuntime
                                                .queryIndexManager()
                                                .resolvePrimarySortedIds(querySpec)
                                        : readRuntime
                                                .queryIndexManager()
                                                .resolveCandidateIds(querySpec));
                boolean completeSortOrderResolved =
                        primarySortedScan
                                && readRuntime
                                        .queryIndexManager()
                                        .resolvesCompleteSortOrder(querySpec, candidateIds.size());
                boolean requiresResidualEvaluation =
                        !readRuntime.queryIndexManager().fullyIndexed(querySpec.rootGroup());
                boolean requiresInMemorySort =
                        !querySpec.sorts().isEmpty() && !sortedIndexScan && !completeSortOrderResolved;

                if (candidateIds.isEmpty()) {
                    List<P> warmed =
                            Optional.ofNullable(queryWarmupLoader.apply(querySpec)).orElseGet(List::of);
                    warmProjections(warmed);
                    List<P> result = List.copyOf(warmed);
                    cacheHotQuery(hotQueryCacheKey, result);
                    return result;
                }

                if (!requiresResidualEvaluation && !requiresInMemorySort) {
                    List<String> payloadIds =
                            windowResolvedCandidateIds(
                                    querySpec,
                                    candidateIds,
                                    sortedIndexScan,
                                    completeSortOrderResolved);
                    List<P> ordered;
                    if (!sortedIndexScan && !completeSortOrderResolved && payloadIds.size() > 64) {
                        int target = (int) Math.min((long) payloadIds.size(), (long) querySpec.offset() + querySpec.limit());
                        int chunk = Math.min(512, Math.max(64, target * 2));
                        ordered = new ArrayList<>(Math.min(payloadIds.size(), target));
                        for (int start = 0; start < payloadIds.size() && ordered.size() < target; start += chunk) {
                            int end = Math.min(payloadIds.size(), start + chunk);
                            ordered.addAll(loadProjectionMap(payloadIds.subList(start, end)).values());
                        }
                    } else {
                        LinkedHashMap<String, P> resolved = loadProjectionMap(payloadIds);
                        ordered = new ArrayList<>(resolved.values());
                    }
                    readRuntime.queryIndexManager().observe(querySpec, ordered.size());
                    if (sortedIndexScan || completeSortOrderResolved) {
                        List<P> result = List.copyOf(ordered);
                        cacheHotQuery(hotQueryCacheKey, result);
                        return result;
                    }
                    int fromIndex = Math.min(querySpec.offset(), ordered.size());
                    int toIndex = Math.min(fromIndex + querySpec.limit(), ordered.size());
                    List<P> result = List.copyOf(ordered.subList(fromIndex, toIndex));
                    cacheHotQuery(hotQueryCacheKey, result);
                    return result;
                }

                List<P> result = queryViaProjectionPayload(querySpec, candidateIds, sortedIndexScan);
                cacheHotQuery(hotQueryCacheKey, result);
                return result;
            } catch (RuntimeException exception) {
                throw exception;
            } catch (Exception impossible) {
                throw new IllegalStateException(impossible);
            }
        } finally {
            recordRedisRead(startedAt);
        }
    }

    private List<P> tenantQuery(QuerySpec spec, String tenant) {
        Objects.requireNonNull(spec, "querySpec");
        try { com.reactor.cachedb.core.tenant.TenantAccess.scoped(tenantMetadata,spec); }
        catch (com.reactor.cachedb.core.exception.CacheTenantAccessDeniedException denied) { throw new IllegalStateException("Tenant projection predicate denied", denied); }
        validateProjectionRouteContract("Tenant projection query", spec.limit());
        ReadShapeGuardrails.validateProjectionQuery(readRuntime.binding().projection().name(), spec, readShapeGuardrailConfig);
        // Filter ownership before applying any page window; a shared query cache is never consulted.
        var candidates = readRuntime.queryIndexManager().projectionTenantCandidates(tenant);
        if (candidates.size() > 10_000) throw new IllegalStateException("Tenant projection candidate limit exceeded; declare a tenant-indexed read model");
        if (!spec.rootGroup().nodes().isEmpty() && candidates.size() > 64) {
            Optional<List<String>> indexed = readRuntime.queryIndexManager().indexOnlyCandidates(spec);
            if (indexed.isPresent()) {
                if (indexed.get().isEmpty()) {
                    return List.of();
                }
                if (indexed.get().size() < candidates.size()) {
                    Set<String> tenantSet = java.util.HashSet.newHashSet(candidates.size());
                    tenantSet.addAll(candidates);
                    ArrayList<String> narrowed = new ArrayList<>(indexed.get().size());
                    for (String id : indexed.get()) {
                        if (tenantSet.contains(id)) narrowed.add(id);
                    }
                    candidates = narrowed;
                } else {
                    Set<String> idxSet = java.util.HashSet.newHashSet(indexed.get().size());
                    idxSet.addAll(indexed.get());
                    ArrayList<String> narrowed = new ArrayList<>(candidates.size());
                    for (String id : candidates) {
                        if (idxSet.contains(id)) narrowed.add(id);
                    }
                    candidates = narrowed;
                }
            }
        }
        if (candidates.isEmpty()) {
            return List.of();
        }
        var owners = tenantOwners.apply(candidates);
        var ids = candidates.stream().filter(id -> tenant.equals(owners.get(id))).toList();
        boolean directAccess = readRuntime.codec().directColumnAccess();
        var compiledFilter = queryEvaluator.compile(readRuntime.metadata(), readRuntime.codec(), spec.rootGroup());
        boolean hasSort = !spec.sorts().isEmpty();
        long requestedTopK = (long) spec.offset() + spec.limit();
        boolean useTopKHeap = hasSort && requestedTopK > 0 && requestedTopK < ids.size() && requestedTopK <= 8192;
        int topKLimit = useTopKHeap ? (int) requestedTopK : Integer.MAX_VALUE;
        int unsortedStop = !hasSort
                ? (int) Math.min((long) ids.size(), requestedTopK)
                : Integer.MAX_VALUE;
        java.util.Comparator<P> directComparator = null;
        java.util.Comparator<Map<String, Object>>[] mapComparators = null;
        java.util.PriorityQueue<P> directHeap = null;
        java.util.PriorityQueue<Map.Entry<P, Map<String, Object>>> mapHeap = null;
        ArrayList<P> rows = useTopKHeap ? null : new ArrayList<>();
        Map<P, Map<String, Object>> columnsByRow = (directAccess || useTopKHeap) ? null : new IdentityHashMap<>();
        if (hasSort) {
            if (directAccess) {
                java.util.Comparator<P>[] comparators = buildDirectComparators(spec.sorts());
                directComparator = (left, right) -> {
                    int compared = compareWithComparators(left, right, comparators);
                    if (compared != 0) return compared;
                    return String.valueOf(readRuntime.metadata().idAccessor().apply(left))
                            .compareTo(String.valueOf(readRuntime.metadata().idAccessor().apply(right)));
                };
                if (useTopKHeap) {
                    directHeap = new java.util.PriorityQueue<>(topKLimit + 1, directComparator.reversed());
                }
            } else {
                mapComparators = buildMapComparators(spec.sorts());
                if (useTopKHeap) {
                    final java.util.Comparator<Map<String, Object>>[] comps = mapComparators;
                    java.util.Comparator<Map.Entry<P, Map<String, Object>>> entryCmp = (left, right) -> {
                        int compared = compareWithComparators(left.getValue(), right.getValue(), comps);
                        if (compared != 0) return compared;
                        return String.valueOf(readRuntime.metadata().idAccessor().apply(left.getKey()))
                                .compareTo(String.valueOf(readRuntime.metadata().idAccessor().apply(right.getKey())));
                    };
                    mapHeap = new java.util.PriorityQueue<>(topKLimit + 1, entryCmp.reversed());
                }
            }
        }
        long bytes = 0;
        for (int start = 0; start < ids.size() && (rows == null || rows.size() < unsortedStop); start += 128) {
            var batch = ids.subList(start, Math.min(ids.size(), start + 128));
            var keys = new ArrayList<String>(batch.size() * 2);
            for (String id : batch) keys.add(readRuntime.payloadKey(id));
            for (String id : batch) keys.add(readRuntime.tombstoneKey(id));
            observationTier(Tier.REDIS);
            var payloads = readRuntime.jedis().boundedMget(keys,16L * 1024 * 1024);
            for (int i = 0; i < batch.size(); i++) {
                String raw = payloads.get(i);
                if (raw == null || payloads.get(batch.size() + i) != null) continue;
                bytes += 2L * raw.length();
                if (bytes > 16L * 1024 * 1024) throw new IllegalStateException("Tenant projection byte budget exceeded");
                P row = readRuntime.codec().fromRedisValue(raw);
                if (directAccess) {
                    if (compiledFilter.test(row)) {
                        if (useTopKHeap) {
                            if (directHeap.size() < topKLimit) {
                                directHeap.offer(row);
                            } else if (directComparator.compare(row, directHeap.peek()) < 0) {
                                directHeap.poll();
                                directHeap.offer(row);
                            }
                        } else {
                            rows.add(row);
                        }
                    }
                } else {
                    Map<String, Object> columns = readRuntime.codec().toColumns(row);
                    if (queryEvaluator.matches(columns, spec.rootGroup())) {
                        if (useTopKHeap) {
                            Map.Entry<P, Map<String, Object>> pair = Map.entry(row, columns);
                            if (mapHeap.size() < topKLimit) {
                                mapHeap.offer(pair);
                            } else if (mapHeap.comparator().compare(pair, mapHeap.peek()) > 0) {
                                mapHeap.poll();
                                mapHeap.offer(pair);
                            }
                        } else {
                            rows.add(row);
                            columnsByRow.put(row, columns);
                        }
                    }
                }
            }
        }
        if (useTopKHeap) {
            if (directAccess) {
                rows = new ArrayList<>(directHeap);
                rows.sort(directComparator);
            } else {
                var sortedEntries = new ArrayList<>(mapHeap);
                sortedEntries.sort(mapHeap.comparator().reversed());
                rows = new ArrayList<>(sortedEntries.size());
                for (var entry : sortedEntries) rows.add(entry.getKey());
            }
        } else if (hasSort) {
            if (directAccess) {
                rows.sort(directComparator);
            } else {
                final java.util.Comparator<Map<String, Object>>[] comps = mapComparators;
                rows.sort((left, right) -> {
                    int compared = compareWithComparators(columnsByRow.get(left), columnsByRow.get(right), comps);
                    if (compared != 0) return compared;
                    return String.valueOf(readRuntime.metadata().idAccessor().apply(left))
                            .compareTo(String.valueOf(readRuntime.metadata().idAccessor().apply(right)));
                });
            }
        }
        int from = Math.min(spec.offset(), rows.size()), end = (int) Math.min(rows.size(), (long) from + spec.limit());
        return List.copyOf(rows.subList(from, end));
    }

    private void cacheHotQuery(String key, List<P> result) {
        // Redis is the shared cache. Pod-local query results cannot be invalidated reliably across
        // replicas.
    }

    private void validateProjectionRouteContract(String shape, int requestedRows) {
        RouteCacheContract contract = RouteCacheContext.currentContract();
        ReadShapeGuardrails.validateRouteContract(
                contract, "projection:" + readRuntime.binding().projection().name());
        ReadShapeGuardrails.validateRouteReadSize(contract, shape, requestedRows);
    }

    private String hotQueryCacheKey(QuerySpec querySpec) {
        return null;
    }

    private Optional<List<P>> queryViaRankedProjectionWindow(QuerySpec querySpec) {
        RankedProjectionPlan plan = buildRankedProjectionPlan(querySpec);
        if (plan == null) {
            return Optional.empty();
        }

        int targetCount = querySpec.offset() + querySpec.limit();
        if (targetCount <= 0) {
            return Optional.of(List.of());
        }

        boolean desc = plan.sort().direction() == QuerySortDirection.DESC;
        ScoreRange range = plan.scoreRange();
        // 1-RTT Lua fast path for unfiltered ranked windows when a full page of live payloads exists.
        if (querySpec.rootGroup().nodes().isEmpty()
                && range == null
                && querySpec.offset() <= 10_000
                && querySpec.limit() >= 1
                && querySpec.limit() <= 1000) {
            String tombPrefix = readRuntime.tombstoneKeyPrefix();
            String entityPrefix = readRuntime.payloadKeyPrefix();
            try {
                if (readRuntime.useBinaryWire()) {
                    var fast = readRuntime.jedis().orderedBinaryPayloadWindow(
                            plan.sortKey(), tombPrefix, entityPrefix, desc, querySpec.offset(), querySpec.limit(), false);
                    if (fast.isPresent() && fast.get().size() == querySpec.limit()) {
                        ArrayList<P> decoded = new ArrayList<>(fast.get().size());
                        for (var item : fast.get()) {
                            decoded.add(readRuntime.codec().fromWireBytes(item.payload()));
                        }
                        return Optional.of(List.copyOf(decoded));
                    }
                } else {
                    var fast = readRuntime.jedis().orderedPayloadWindow(
                            plan.sortKey(), tombPrefix, entityPrefix, desc, querySpec.offset(), querySpec.limit(), false);
                    if (fast.isPresent() && fast.get().size() == querySpec.limit()) {
                        ArrayList<P> decoded = new ArrayList<>(fast.get().size());
                        for (var item : fast.get()) {
                            decoded.add(readRuntime.codec().fromRedisValue(item.payload()));
                        }
                        return Optional.of(List.copyOf(decoded));
                    }
                }
            } catch (RuntimeException ignored) {
                // Fall back to standard chunked ranked scan on script/budget/ACL decline.
            }
        }

        ArrayList<P> matched = new ArrayList<>(Math.max(querySpec.limit(), 16));
        int offset = 0;
        int chunkSize = Math.max(Math.max(querySpec.limit(), 1) * 4, 64);
        boolean stopScanning = false;
        String curMinBound = range == null ? null : range.minBound();
        String curMaxBound = range == null ? null : range.maxBound();
        double lastCursorScore = Double.NaN;
        int scoreOffset = 0;
        var compiledFilter = queryEvaluator.compile(readRuntime.metadata(), readRuntime.codec(), querySpec.rootGroup());
        boolean directAccess = readRuntime.codec().directColumnAccess();
        while (!stopScanning && matched.size() < targetCount) {
            List<Tuple> batch;
            if (range != null) {
                batch = desc
                        ? readRuntime.jedis().commands().zrevrangeByScoreWithScores(
                                plan.sortKey(), curMaxBound, curMinBound, scoreOffset, chunkSize)
                        : readRuntime.jedis().commands().zrangeByScoreWithScores(
                                plan.sortKey(), curMinBound, curMaxBound, scoreOffset, chunkSize);
            } else {
                batch = desc
                        ? readRuntime.jedis().commands().zrevrangeWithScores(
                                plan.sortKey(), offset, offset + chunkSize - 1)
                        : readRuntime.jedis().commands().zrangeWithScores(
                                plan.sortKey(), offset, offset + chunkSize - 1);
            }
            if (batch == null || batch.isEmpty()) {
                break;
            }

            ArrayList<String> rawIds = new ArrayList<>(batch.size());
            for (Tuple tuple : batch) {
                if (range != null) {
                    if (!range.matches(tuple.getScore())) {
                        if (range.canStop(tuple.getScore(), plan.sort().direction())) {
                            stopScanning = true;
                            break;
                        }
                        continue;
                    }
                }
                rawIds.add(tuple.getElement());
            }

            if (!rawIds.isEmpty()) {
                LinkedHashMap<String, P> resolved = loadProjectionMap(rawIds);
                for (String rawId : rawIds) {
                    P projection = resolved.get(rawId);
                    if (projection == null) {
                        continue;
                    }
                    boolean matches = directAccess
                            ? compiledFilter.test(projection)
                            : queryEvaluator.matches(plan.projection().columnExtractor().apply(projection), querySpec.rootGroup());
                    if (matches) {
                        matched.add(projection);
                        if (matched.size() >= targetCount) {
                            break;
                        }
                    }
                }
            }

            if (batch.size() < chunkSize) {
                break;
            }
            if (range != null) {
                // Narrow score bound on each chunk instead of O(offset) linear skiplist walks.
                double tailScore = batch.get(batch.size() - 1).getScore();
                int trailingSame = 0;
                for (int i = batch.size() - 1; i >= 0; i--) {
                    if (Double.compare(batch.get(i).getScore(), tailScore) == 0) {
                        trailingSame++;
                    } else {
                        break;
                    }
                }
                if (Double.compare(tailScore, lastCursorScore) == 0 && trailingSame == batch.size()) {
                    scoreOffset += batch.size();
                } else {
                    lastCursorScore = tailScore;
                    if (desc) curMaxBound = Double.toString(tailScore);
                    else curMinBound = Double.toString(tailScore);
                    scoreOffset = trailingSame;
                }
            } else {
                offset += chunkSize;
            }
            chunkSize = Math.min(1024, chunkSize * 2);
        }

        if (matched.isEmpty()) {
            List<P> warmed =
                    Optional.ofNullable(queryWarmupLoader.apply(querySpec)).orElseGet(List::of);
            warmProjections(warmed);
            return Optional.of(List.copyOf(warmed));
        }

        int fromIndex = Math.min(querySpec.offset(), matched.size());
        int toIndex = Math.min(fromIndex + querySpec.limit(), matched.size());
        return Optional.of(List.copyOf(matched.subList(fromIndex, toIndex)));
    }

    private RankedProjectionPlan buildRankedProjectionPlan(QuerySpec querySpec) {
        if (querySpec == null || querySpec.sorts().size() != 1) {
            return null;
        }
        EntityProjection<?, P, ID> projection = readRuntime.binding().projection();
        QuerySort sort = querySpec.sorts().get(0);
        if (!projection.supportsRankedColumn(sort.column())) {
            return null;
        }
        Set<String> availableColumns = projectionAvailableColumns(projection);
        boolean filtersSupported =
                querySpec.filters().stream()
                        .allMatch(filter -> availableColumns.contains(filter.column()));
        if (!filtersSupported) {
            return null;
        }
        boolean sortsSupported =
                querySpec.sorts().stream()
                        .allMatch(
                                candidateSort -> availableColumns.contains(candidateSort.column()));
        if (!sortsSupported) {
            return null;
        }
        return new RankedProjectionPlan(
                projection,
                sort,
                readRuntime.sortedIndexKey(sort.column()),
                scoreRangeForRankedProjection(querySpec.filters(), sort.column()));
    }

    private Set<String> projectionAvailableColumns(EntityProjection<?, P, ID> projection) {
        LinkedHashSet<String> columns = new LinkedHashSet<>(projection.columns());
        columns.add(readRuntime.metadata().idColumn());
        return columns;
    }

    private ScoreRange scoreRangeForRankedProjection(
            List<QueryFilter> filters, String rankedColumn) {
        double min = Double.NEGATIVE_INFINITY;
        boolean minInclusive = true;
        double max = Double.POSITIVE_INFINITY;
        boolean maxInclusive = true;
        boolean constrained = false;
        for (QueryFilter filter : filters) {
            if (!rankedColumn.equals(filter.column())) {
                continue;
            }
            Double score =
                    RedisScoreSupport.toScore(
                            readRuntime.metadata().columnTypes(), rankedColumn, filter.value());
            if (score == null) {
                continue;
            }
            switch (filter.operator()) {
                case GT -> {
                    if (score > min || (score == min && minInclusive)) {
                        min = score;
                        minInclusive = false;
                        constrained = true;
                    }
                }
                case GTE -> {
                    if (score > min || (score == min && !minInclusive)) {
                        min = score;
                        minInclusive = true;
                        constrained = true;
                    }
                }
                case LT -> {
                    if (score < max || (score == max && maxInclusive)) {
                        max = score;
                        maxInclusive = false;
                        constrained = true;
                    }
                }
                case LTE -> {
                    if (score < max || (score == max && !maxInclusive)) {
                        max = score;
                        maxInclusive = true;
                        constrained = true;
                    }
                }
                case EQ -> {
                    min = score;
                    minInclusive = true;
                    max = score;
                    maxInclusive = true;
                    constrained = true;
                }
                default -> {}
            }
        }
        if (!constrained) {
            return null;
        }
        return new ScoreRange(min, minInclusive, max, maxInclusive);
    }

    private List<P> queryViaProjectionPayload(
            QuerySpec querySpec, List<String> candidateIds, boolean sortedIndexScan) {
        LinkedHashMap<String, P> resolved = loadProjectionMap(candidateIds);
        ArrayList<P> projections = new ArrayList<>(resolved.size());
        Map<P, Map<String, Object>> resolvedColumns =
                new IdentityHashMap<>(Math.max(16, resolved.size()));
        boolean requiresResidualEvaluation =
                !readRuntime.queryIndexManager().fullyIndexed(querySpec.rootGroup());
        boolean directAccess = readRuntime.codec().directColumnAccess();
        for (String candidateId : candidateIds) {
            P projection = resolved.get(candidateId);
            if (projection == null) {
                continue;
            }
            boolean matches = true;
            if (requiresResidualEvaluation) {
                if (directAccess) {
                    matches = queryEvaluator.matches(projection, readRuntime.codec(), querySpec.rootGroup());
                } else {
                    Map<String, Object> columns = readRuntime.codec().toColumns(projection);
                    resolvedColumns.put(projection, columns);
                    matches = queryEvaluator.matches(columns, querySpec.rootGroup());
                }
            }
            if (matches) {
                projections.add(projection);
            }
        }

        readRuntime.queryIndexManager().observe(querySpec, projections.size());

        if (!querySpec.sorts().isEmpty() && !sortedIndexScan) {
            if (directAccess) {
                java.util.Comparator<P>[] comparators = buildDirectComparators(querySpec.sorts());
                projections.sort((left, right) -> compareWithComparators(left, right, comparators));
            } else {
                Map<P, Map<String, Object>> sortColumns =
                        new IdentityHashMap<>(Math.max(projections.size(), resolvedColumns.size()));
                sortColumns.putAll(resolvedColumns);
                for (P projection : projections) {
                    sortColumns.computeIfAbsent(projection, readRuntime.codec()::toColumns);
                }
                java.util.Comparator<Map<String, Object>>[] comparators = buildMapComparators(querySpec.sorts());
                projections.sort(
                        (left, right) ->
                                compareWithComparators(
                                        sortColumns.get(left),
                                        sortColumns.get(right),
                                        comparators));
            }
        }

        if (sortedIndexScan) {
            return List.copyOf(projections);
        }

        int fromIndex = Math.min(querySpec.offset(), projections.size());
        int toIndex = Math.min(fromIndex + querySpec.limit(), projections.size());
        return List.copyOf(projections.subList(fromIndex, toIndex));
    }

    private LinkedHashMap<String, P> loadProjectionMap(List<String> rawIds) {
        if (rawIds.isEmpty()) {
            return new LinkedHashMap<>();
        }
        int count = rawIds.size();
        LinkedHashMap<String, P> resolved = LinkedHashMap.newLinkedHashMap(count);
        ArrayList<String> missingIds = null;
        if (readRuntime.useBinaryWire()) {
            byte[][] lookupKeys = new byte[count * 2][];
            for (int index = 0; index < count; index++) {
                String rawId = rawIds.get(index);
                lookupKeys[index] = readRuntime.payloadKeyBytes(rawId);
                lookupKeys[count + index] = readRuntime.tombstoneKeyBytes(rawId);
            }
            observationTier(Tier.REDIS);
            List<byte[]> values = readRuntime.jedis().mgetBytes(lookupKeys);
            for (int index = 0; index < count; index++) {
                if (values.get(count + index) != null) {
                    continue;
                }
                byte[] encodedProjection = values.get(index);
                if (encodedProjection != null) {
                    resolved.put(
                            rawIds.get(index), readRuntime.codec().fromWireBytes(encodedProjection));
                } else {
                    if (missingIds == null) missingIds = new ArrayList<>();
                    missingIds.add(rawIds.get(index));
                }
            }
        } else {
            String[] lookupKeys = new String[count * 2];
            for (int index = 0; index < count; index++) {
                String rawId = rawIds.get(index);
                lookupKeys[index] = projectionPayloadKey(rawId);
                lookupKeys[count + index] = projectionTombstoneKey(rawId);
            }
            observationTier(Tier.REDIS);
            List<String> values = readRuntime.jedis().mget(lookupKeys);
            for (int index = 0; index < count; index++) {
                if (values.get(count + index) != null) {
                    continue;
                }
                String encodedProjection = values.get(index);
                if (encodedProjection != null) {
                    resolved.put(
                            rawIds.get(index), readRuntime.codec().fromRedisValue(encodedProjection));
                } else {
                    if (missingIds == null) missingIds = new ArrayList<>();
                    missingIds.add(rawIds.get(index));
                }
            }
        }

        if (missingIds != null && !missingIds.isEmpty()) {
            Map<String, P> warmed =
                    Optional.ofNullable(missingByRawIdsLoader.apply(missingIds)).orElseGet(Map::of);
            warmProjections(warmed.values());
            resolved.putAll(warmed);
        }

        if (missingIds == null || missingIds.isEmpty()) {
            return resolved;
        }
        LinkedHashMap<String, P> ordered = LinkedHashMap.newLinkedHashMap(resolved.size());
        for (String rawId : rawIds) {
            P projection = resolved.get(rawId);
            if (projection != null) {
                ordered.put(rawId, projection);
            }
        }
        return ordered;
    }

    private List<String> windowResolvedCandidateIds(
            QuerySpec querySpec,
            List<String> candidateIds,
            boolean sortedIndexScan,
            boolean completeSortOrderResolved) {
        if (candidateIds.isEmpty()) {
            return List.of();
        }
        if (sortedIndexScan || !completeSortOrderResolved) {
            return candidateIds;
        }
        int fromIndex = Math.min(querySpec.offset(), candidateIds.size());
        int toIndex = Math.min(fromIndex + querySpec.limit(), candidateIds.size());
        return candidateIds.subList(fromIndex, toIndex);
    }

    private String projectionPayloadKey(String rawId) {
        return readRuntime.payloadKey(rawId);
    }

    private String projectionTombstoneKey(String rawId) {
        return readRuntime.tombstoneKey(rawId);
    }

    private List<String> mgetPayloadAndTombstones(
            List<String> payloadKeys, List<String> tombstoneKeys) {
        int payloadCount = payloadKeys.size();
        String[] lookupKeys = new String[payloadCount + tombstoneKeys.size()];
        for (int index = 0; index < payloadCount; index++) {
            lookupKeys[index] = payloadKeys.get(index);
            lookupKeys[payloadCount + index] = tombstoneKeys.get(index);
        }
        observationTier(Tier.REDIS);
        return readRuntime.jedis().mget(lookupKeys);
    }

    private void warmProjection(P projection) {
        if (projection == null) {
            return;
        }
        try {
            refreshRuntime.upsert(projection);
        } catch (RuntimeException ignored) {
        }
    }

    private void warmProjections(Collection<P> projections) {
        if (projections == null || projections.isEmpty()) {
            return;
        }
        try {
            refreshRuntime.upsertBatch(projections);
        } catch (RuntimeException ignored) {
            if (!refreshRuntime.binding().projection().refreshMode().isAsync()) {
                for (P projection : projections) {
                    warmProjection(projection);
                }
            }
        }
    }

    @SuppressWarnings("unchecked")
    private java.util.Comparator<P>[] buildDirectComparators(List<QuerySort> sorts) {
        java.util.Comparator<P>[] comparators = new java.util.Comparator[sorts.size()];
        var codec = readRuntime.codec();
        for (int i = 0; i < sorts.size(); i++) {
            QuerySort sort = sorts.get(i);
            comparators[i] = (left, right) -> queryEvaluator.compareColumns(left, right, codec, sort);
        }
        return comparators;
    }

    @SuppressWarnings("unchecked")
    private java.util.Comparator<Map<String, Object>>[] buildMapComparators(List<QuerySort> sorts) {
        java.util.Comparator<Map<String, Object>>[] comparators = new java.util.Comparator[sorts.size()];
        for (int i = 0; i < sorts.size(); i++) {
            comparators[i] = queryEvaluator.comparator(sorts.get(i));
        }
        return comparators;
    }

    private static <X> int compareWithComparators(X left, X right, java.util.Comparator<X>[] comparators) {
        for (java.util.Comparator<X> comparator : comparators) {
            int result = comparator.compare(left, right);
            if (result != 0) {
                return result;
            }
        }
        return 0;
    }

    private int compareBySorts(
            Map<String, Object> leftColumns,
            Map<String, Object> rightColumns,
            List<QuerySort> sorts) {
        for (QuerySort sort : sorts) {
            int result = queryEvaluator.comparator(sort).compare(leftColumns, rightColumns);
            if (result != 0) {
                return result;
            }
        }
        return 0;
    }

    private void recordRedisRead(long startedAtNanos) {
        if (performanceCollector == null) {
            return;
        }
        performanceCollector.recordRedisRead((System.nanoTime() - startedAtNanos) / 1_000L);
    }

    private final class RankedProjectionPlan {
        private final EntityProjection<?, P, ID> projection;
        private final QuerySort sort;
        private final String sortKey;
        private final ScoreRange scoreRange;

        private RankedProjectionPlan(
                EntityProjection<?, P, ID> projection,
                QuerySort sort,
                String sortKey,
                ScoreRange scoreRange) {
            this.projection = projection;
            this.sort = sort;
            this.sortKey = sortKey;
            this.scoreRange = scoreRange;
        }

        private EntityProjection<?, P, ID> projection() {
            return projection;
        }

        private QuerySort sort() {
            return sort;
        }

        private String sortKey() {
            return sortKey;
        }

        private ScoreRange scoreRange() {
            return scoreRange;
        }
    }

    private record ScoreRange(double min, boolean minInclusive, double max, boolean maxInclusive) {
        private String minBound() {
            if (Double.isInfinite(min) && min < 0) return "-inf";
            return minInclusive ? Double.toString(min) : "(" + min;
        }

        private String maxBound() {
            if (Double.isInfinite(max) && max > 0) return "+inf";
            return maxInclusive ? Double.toString(max) : "(" + max;
        }

        private boolean matches(double score) {
            boolean lower = minInclusive ? score >= min : score > min;
            boolean upper = maxInclusive ? score <= max : score < max;
            return lower && upper;
        }

        private boolean canStop(double score, QuerySortDirection direction) {
            if (direction == QuerySortDirection.DESC) {
                return minInclusive ? score < min : score <= min;
            }
            return maxInclusive ? score > max : score >= max;
        }
    }

    private static final class ProjectionQueryCache<P> {
        private final int maxEntries;
        private final long ttlMillis;
        private final ReentrantLock lock = new ReentrantLock();
        private final LinkedHashMap<String, CachedQueryResult<P>> entries =
                new LinkedHashMap<>(32, 0.75f, true);
        private volatile boolean empty = true;

        private ProjectionQueryCache(int maxEntries, long ttlMillis) {
            this.maxEntries = Math.max(1, maxEntries);
            this.ttlMillis = Math.max(1L, ttlMillis);
        }

        private List<P> get(String key) {
            if (empty) {
                return null;
            }
            lock.lock();
            try {
                pruneExpired(System.currentTimeMillis());
                CachedQueryResult<P> cached = entries.get(key);
                empty = entries.isEmpty();
                return cached == null ? null : cached.result();
            } finally {
                lock.unlock();
            }
        }

        private void put(String key, List<P> result) {
            lock.lock();
            try {
                pruneExpired(System.currentTimeMillis());
                entries.put(
                        key,
                        new CachedQueryResult<>(
                                List.copyOf(result), System.currentTimeMillis() + ttlMillis));
                while (entries.size() > maxEntries) {
                    String eldestKey = entries.keySet().iterator().next();
                    entries.remove(eldestKey);
                }
                empty = entries.isEmpty();
            } finally {
                lock.unlock();
            }
        }

        private void clear() {
            if (empty) {
                return;
            }
            lock.lock();
            try {
                entries.clear();
                empty = true;
            } finally {
                lock.unlock();
            }
        }

        private void pruneExpired(long now) {
            entries.entrySet().removeIf(entry -> entry.getValue().expiresAtEpochMillis() < now);
        }
    }

    private record CachedQueryResult<P>(List<P> result, long expiresAtEpochMillis) {}
}
