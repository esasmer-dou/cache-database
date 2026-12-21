package com.reactor.cachedb.spring.data;

import com.reactor.cachedb.core.api.*;
import com.reactor.cachedb.core.model.*;
import com.reactor.cachedb.core.query.*;
import com.reactor.cachedb.core.repository.*;
import com.reactor.cachedb.core.tenant.TenantAccess;
import java.util.*;
import org.springframework.data.domain.*;

/** Shared bounded execution; generated subclasses contain only statically resolved query assembly. */
public abstract class AbstractCacheDbSpringDataRepository<T, ID> implements CacheDbSpringDataRepository<T, ID> {
    public static final int MAX_OFFSET = 10_000;
    public static final int MAX_DELETE = 10_000;
    public static final int MAX_SAVE_BATCH = 1_000;
    private static final String CURSOR = "$cachedb:cursor";
    private final CacheSession session;
    private final EntityRepository<T, ID> delegate;
    private final EntityMetadata<T, ID> metadata;
    private final EntityCodec<T> codec;
    private final Map<String, String> properties;
    private final List<QuerySort> defaultIdSort;
    private final boolean protectedEntity;
    private final List<String> protectedMetadataHeader;

    protected AbstractCacheDbSpringDataRepository(CacheSession session, EntityMetadata<T, ID> metadata,
            EntityCodec<T> codec, Map<String, String> properties) {
        this.session = Objects.requireNonNull(session, "session");
        this.metadata = Objects.requireNonNull(metadata, "metadata");
        this.codec = runtimeCodec(session, metadata, codec);
        if (properties.size() > 256) throw new IllegalArgumentException("At most 256 Spring Data properties");
        this.properties = Map.copyOf(properties);
        this.defaultIdSort = List.of(QuerySort.asc(metadata.idColumn()));
        this.protectedEntity = com.reactor.cachedb.core.crypto.EncryptedStorageChecks.protectedEntity(metadata);
        this.protectedMetadataHeader = this.protectedEntity
                ? SpringDataQueryFingerprint.buildProtectedMetadataHeader(metadata) : null;
        this.delegate = session.repository(metadata, this.codec);
    }

    private static <T, ID> EntityCodec<T> runtimeCodec(CacheSession session, EntityMetadata<T, ID> metadata, EntityCodec<T> requested) {
        try {
            var bound = Objects.requireNonNull(session.runtimeCodec(metadata, Objects.requireNonNull(requested, "codec")), "runtime codec");
            com.reactor.cachedb.core.crypto.EncryptedStorageChecks.requireBound(metadata, bound);
            return bound;
        } catch (com.reactor.cachedb.core.crypto.CacheEncryptionException safe) {
            throw new com.reactor.cachedb.core.crypto.CacheEncryptionException(safe.code());
        } catch (RuntimeException unsafe) {
            if (com.reactor.cachedb.core.crypto.EncryptedStorageChecks.protectedEntity(metadata))
                throw com.reactor.cachedb.core.crypto.EncryptedCodecSupport.unbound();
            throw unsafe;
        }
    }

    protected final CacheSession session() { return session; }
    protected static CacheSession requirePrefixIndexes(CacheSession session, boolean enabled) {
        if (!enabled) throw new IllegalArgumentException("StartingWith requires enabled Redis prefix indexes");
        return Objects.requireNonNull(session, "session");
    }
    protected T prepareSave(T entity) { return entity; }
    private void scope() { TenantAccess.active(metadata); }
    private void verifyEntity(T entity) {
        Objects.requireNonNull(entity, "entity");
        if (entity.getClass() != metadata.entityType())
            throw new IllegalArgumentException("Use the exact generated entity type, not an entity subclass/proxy");
        TenantAccess.verify(metadata, entity);
    }
    private ID id(T entity) {
        verifyEntity(entity);
        return Objects.requireNonNull(metadata.idAccessor().apply(entity), "entity id");
    }

    @Override @SuppressWarnings("unchecked")
    public final <S extends T> S save(S entity) {
        scope(); verifyEntity(entity);
        T prepared = prepareSave(entity); id(prepared);
        return (S) delegate.save(prepared);
    }

    @Override @SuppressWarnings("unchecked")
    public final <S extends T> List<S> saveAll(Iterable<S> entities) {
        scope();
        var input = copy(entities, MAX_SAVE_BATCH);
        for (S entity : input) verifyEntity(entity);
        var prepared = new ArrayList<T>(input.size());
        for (S entity : input) { T row = prepareSave(entity); id(row); prepared.add(row); }
        if (prepared.isEmpty()) return List.of();
        var receipts = delegate.saveAll(prepared);
        if (receipts.size() != prepared.size()) throw new IllegalStateException("Bulk save receipt count mismatch");
        var saved = new ArrayList<S>(receipts.size());
        for (var receipt : receipts) saved.add((S) Objects.requireNonNull(receipt.entity(), "saved entity"));
        return List.copyOf(saved);
    }

    @Override public final Optional<T> findById(ID id) { scope(); return delegate.findById(Objects.requireNonNull(id, "id")); }
    @Override public final boolean existsById(ID id) { scope(); return delegate.existsById(Objects.requireNonNull(id, "id")); }

    @Override public final List<T> findAllById(Iterable<ID> ids) {
        scope(); var input = copy(ids, MAX_DELETE); var rows = new ArrayList<T>();
        for (int start = 0; start < input.size(); start += 512)
            rows.addAll(delegate.findAll(input.subList(start, Math.min(input.size(), start + 512))));
        return List.copyOf(rows);
    }

    @Override public final List<T> findAll() { return list(QuerySpec.allOf(), null, null, null, 0); }
    @Override public final List<T> findAll(Sort sort) { return list(QuerySpec.allOf(), null, Objects.requireNonNull(sort), null, 0); }
    @Override public final Page<T> findAll(Pageable pageable) { return page(QuerySpec.allOf(), Objects.requireNonNull(pageable), null, null, 0); }
    @Override public final long count() { return countMatching(QuerySpec.allOf()); }

    @Override public final void deleteById(ID id) { scope(); delegate.deleteById(Objects.requireNonNull(id, "id")); }
    @Override public final void delete(T entity) { delegate.deleteById(id(entity)); }

    @Override public final void deleteAllById(Iterable<? extends ID> ids) {
        scope(); List<ID> input = copy(ids, MAX_DELETE);
        deleteIds(input);
    }

    @Override public final void deleteAll(Iterable<? extends T> entities) {
        scope(); var input = copy(entities, MAX_DELETE); var ids = new ArrayList<ID>(input.size());
        for (T entity : input) ids.add(id(entity));
        deleteIds(ids);
    }

    private void deleteIds(List<ID> input) {
        var unique = new LinkedHashSet<ID>(input);
        if (unique.isEmpty()) return;
        if (delegate.capabilities().supports(RepositoryCapability.BULK_DELETE)) {
            delegate.bulkDelete(List.copyOf(unique));
            return;
        }
        // Explicit compatibility for one legacy point delete, never a hidden serial multi-delete.
        if (unique.size() == 1) { delegate.deleteById(unique.iterator().next()); return; }
        throw new RepositoryCapabilityUnavailableException(RepositoryCapability.BULK_DELETE, delegate.getClass());
    }

    @Override public final void deleteAll() { deleteMatchingCount(QuerySpec.allOf()); }

    protected final long countMatching(QuerySpec query) { scope(); return delegate.count(checked(query)); }
    protected final boolean existsMatching(QuerySpec query) {
        scope(); return !read(checked(query.limitTo(1))).isEmpty();
    }

    protected final List<T> deleteMatching(QuerySpec query) {
        scope();
        int limit = completeSelectionLimit(MAX_DELETE + 1, "Derived delete");
        var rows = List.copyOf(read(checked(ordered(query, Sort.unsorted()).limitTo(limit))));
        if (rows.size() >= limit)
            throw new IllegalStateException("Derived delete reached its complete-selection capacity (" + limit
                    + "); the whole match set is unproven. No deletes were attempted; use explicit known IDs or a bounded administrative job");
        var ids = new ArrayList<ID>(rows.size());
        for (T row : rows) ids.add(id(row));
        deleteIds(ids);
        return rows;
    }

    protected final long deleteMatchingCount(QuerySpec query) {
        scope();
        int limit = completeSelectionLimit(MAX_DELETE + 1, "Derived delete");
        // No ORDER BY required purely to count and delete all matching rows under the complete-selection ceiling.
        var rows = read(checked(query.limitTo(limit)));
        if (rows.size() >= limit)
            throw new IllegalStateException("Derived delete reached its complete-selection capacity (" + limit
                    + "); the whole match set is unproven. No deletes were attempted; use explicit known IDs or a bounded administrative job");
        int count = rows.size();
        if (count == 0) return 0L;
        var ids = new ArrayList<ID>(count);
        for (int i = 0; i < count; i++) ids.add(id(rows.get(i)));
        deleteIds(ids);
        return count;
    }

    protected final T single(QuerySpec query, Sort sort, boolean first) {
        scope();
        var rows = read(checked(ordered(query, sort).limitTo(first ? 1 : 2)));
        if (!first && rows.size() > 1) throw new IllegalStateException("Expected at most one Spring Data result");
        return rows.isEmpty() ? null : rows.get(0);
    }

    protected final List<T> list(QuerySpec query, Pageable pageable, Sort sort, Limit limit, int top) {
        scope(); var selection = select(query, pageable, sort, limit, top, false);
        var rows = fetch(selection);
        requireComplete(selection, rows);
        return List.copyOf(rows);
    }

    protected final Page<T> page(QuerySpec query, Pageable pageable, Sort sort, Limit limit, int top) {
        scope(); Objects.requireNonNull(pageable, "Page requires Pageable");
        var selection = select(query, pageable, sort, limit, top, false);
        var rows = fetch(selection);
        requireComplete(selection, rows);
        long total;
        if (pageable.isUnpaged() && (limit == null || limit.isUnlimited()) && top == 0) {
            // requireComplete already verified the full matching result set was fetched.
            total = rows.size();
        } else if (pageable.isPaged()
                && (limit == null || limit.isUnlimited())
                && rows.size() < selection.size()
                && (pageable.getOffset() == 0 || !rows.isEmpty())) {
            total = pageable.getOffset() + rows.size();
        } else {
            total = countMatching(query);
        }
        if (top > 0) total = Math.min(total, top);
        return new PageImpl<>(rows, pageable, total);
    }

    protected final Slice<T> slice(QuerySpec query, Pageable pageable, Sort sort, Limit limit, int top) {
        scope(); Objects.requireNonNull(pageable, "Slice requires Pageable");
        var selection = select(query, pageable, sort, limit, top, true);
        var rows = fetch(selection);
        boolean more = rows.size() > selection.size();
        return new SliceImpl<>(List.copyOf(rows.subList(0, Math.min(rows.size(), selection.size()))), pageable, more);
    }

    protected final Window<T> window(QuerySpec query, ScrollPosition position, Sort sort, Limit limit, int top, String route) {
        scope(); Objects.requireNonNull(position, "position");
        if (!(position instanceof KeysetScrollPosition keyset)) throw new IllegalArgumentException("Use keyset ScrollPosition, not offsets");
        int size = limit == null || limit.isUnlimited() ? (top == 0 ? 100 : top) : positiveLimit(limit.max());
        if (top > 0) size = Math.min(size, top);
        if (size < 1 || size > WindowRequest.MAX_LIMIT) throw new IllegalArgumentException("Window supports 1..1000 rows");
        var ordered = checked(ordered(query, sort));
        var stable = ordered.sorts();
        if (stable.size() > 16) throw new IllegalArgumentException("Window supports at most 16 sort fields");
        String tenant = TenantAccess.active(metadata);
        String scope = tenant == null ? (com.reactor.cachedb.core.tenant.CacheTenantContext.isAdministrative() ? "administrative" : "global") : "tenant:" + tenant;
        boolean eagerFingerprint = !keyset.isInitial() || protectedEntity || codec.encryptedMapping();
        String eagerFp = null;
        if (eagerFingerprint) {
            eagerFp = SpringDataQueryFingerprint.windowFingerprintChecked(
                    query, route, scope, stable, metadata, codec, protectedMetadataHeader);
        }
        Map<String, Object> decodedCursor = null;
        if (!keyset.isInitial()) {
            Object token = keyset.getKeys().get(CURSOR);
            if (!(token instanceof String text) || keyset.getKeys().size() != 1)
                throw new IllegalArgumentException("Use the keyset position returned by this CacheDB Window");
            var values = WindowCursor.decodeWithFingerprint(text, eagerFp);
            if (values.size() != stable.size()) {
                throw new IllegalArgumentException("Cursor sort fields differ");
            }
            for (int i = 0; i < stable.size(); i++) {
                if (!values.containsKey(stable.get(i).column())) {
                    throw new IllegalArgumentException("Cursor sort fields differ");
                }
            }
            decodedCursor = values;
        }
        List<QuerySort> scanSorts;
        if (keyset.scrollsBackward()) {
            var reversed = new ArrayList<QuerySort>(stable.size());
            for (int i = 0; i < stable.size(); i++) {
                QuerySort order = stable.get(i);
                reversed.add(new QuerySort(order.column(),
                        order.direction() == QuerySortDirection.ASC ? QuerySortDirection.DESC : QuerySortDirection.ASC));
            }
            scanSorts = reversed;
        } else {
            scanSorts = stable;
        }
        // KeysetPagination adds the cursor's lexicographic filter. Do not duplicate existing ORDER BY.
        var base = QuerySpec.where(query.rootGroup()).withQueryTimeoutSeconds(30);
        var keysetQuery = KeysetPagination.applyDecoded(base, size, scanSorts, decodedCursor);
        // query was already validated by checked(...) above; only validate cursor sort roles when encrypted.
        if (decodedCursor != null && protectedEntity) {
            for (int i = 0; i < stable.size(); i++) {
                com.reactor.cachedb.core.crypto.EncryptedStorageChecks.rejectProtectedRole(metadata, stable.get(i).column());
            }
        }
        var raw = read(keysetQuery);
        boolean more = raw.size() > size;
        int take = Math.min(size, raw.size());
        List<T> immutableContent;
        if (take == 0) {
            immutableContent = List.of();
        } else if (keyset.scrollsBackward()) {
            @SuppressWarnings("unchecked")
            T[] reversedArr = (T[]) new Object[take];
            for (int i = 0; i < take; i++) {
                reversedArr[i] = raw.get(take - 1 - i);
            }
            immutableContent = List.of(reversedArr);
        } else {
            immutableContent = List.copyOf(take == raw.size() ? raw : raw.subList(0, take));
        }
        long estimatedBytes = 0;
        for (int i = 0; i < take; i++) {
            T row = immutableContent.get(i);
            long rowBytes = 64L;
            for (int s = 0; s < stable.size(); s++) {
                var order = stable.get(s);
                Object value = codec.entityColumnValue(row, order.column());
                if (value == null) throw new IllegalStateException("Null keyset value: " + order.column());
                if (!(value instanceof String || value instanceof Integer || value instanceof Long
                        || value instanceof Short || value instanceof Byte || value instanceof Double
                        || value instanceof Float || value instanceof java.math.BigDecimal || value instanceof Boolean
                        || value instanceof java.time.Instant || value instanceof java.time.LocalDate
                        || value instanceof java.time.LocalDateTime || value instanceof java.time.OffsetDateTime
                        || value instanceof java.util.UUID))
                    throw new IllegalArgumentException("Sort value is not reversibly supported by WindowCursor: " + order.column());
                rowBytes += order.column().length() + (value instanceof String str ? str.length() * 2L : 32L);
            }
            estimatedBytes += 2L * ((rowBytes * 4L + 2L) / 3L);
            if (estimatedBytes > 16L * 1024 * 1024) throw new IllegalStateException("Window position budget exceeds 16 MiB");
        }
        ScrollPosition[] lazyPositions = new ScrollPosition[take];
        String[] fpHolder = { eagerFp };
        ScrollPosition.Direction direction = keyset.getDirection();
        return Window.from(immutableContent, index -> {
            ScrollPosition cached = lazyPositions[index];
            if (cached != null) {
                return cached;
            }
            String fp = fpHolder[0];
            if (fp == null) {
                fp = SpringDataQueryFingerprint.windowFingerprintChecked(
                        query, route, scope, stable, metadata, codec, protectedMetadataHeader);
                fpHolder[0] = fp;
            }
            T row = immutableContent.get(index);
            var values = LinkedHashMap.<String, Object>newLinkedHashMap(stable.size());
            for (int s = 0; s < stable.size(); s++) {
                var order = stable.get(s);
                values.put(order.column(), codec.entityColumnValue(row, order.column()));
            }
            String token = WindowCursor.encodeWithFingerprint(values, fp);
            ScrollPosition built = ScrollPosition.of(Map.of(CURSOR, token), direction);
            lazyPositions[index] = built;
            return built;
        }, more);
    }

    private record Selection(QuerySpec query, int size, boolean unbounded) {}
    private Selection select(QuerySpec query, Pageable pageable, Sort sort, Limit limit, int top, boolean lookahead) {
        boolean paged = pageable != null && pageable.isPaged();
        long offset = paged ? pageable.getOffset() : 0;
        if (offset < 0 || offset > MAX_OFFSET) throw new IllegalArgumentException("Offset exceeds 10000; use Window keyset scrolling");
        if (top < 0 || top > QuerySpec.MAX_LIMIT) throw new IllegalArgumentException("Top/First exceeds QuerySpec.MAX_LIMIT");
        int size = paged ? positiveLimit(pageable.getPageSize())
                : limit != null && limit.isLimited() ? positiveLimit(limit.max()) : top > 0 ? top : lookahead ? 100 : QuerySpec.MAX_LIMIT;
        if (top > 0) size = Math.min(size, Math.max(0, top - (int) offset));
        boolean unbounded = !paged && (limit == null || limit.isUnlimited()) && top == 0;
        if (unbounded && !lookahead) size = completeSelectionLimit(QuerySpec.MAX_LIMIT, "Unpaged result");
        if (lookahead && size == QuerySpec.MAX_LIMIT) throw new IllegalArgumentException("Slice requires room for one lookahead row");
        Sort dynamic = pageable == null ? sort : pageable.getSort();
        var result = ordered(query, dynamic).offsetBy((int) offset).limitTo(Math.max(1, size + (lookahead && size > 0 ? 1 : 0)));
        if (lookahead && top > 0 && offset + size >= top) result = result.limitTo(Math.max(1, size));
        return new Selection(checked(result), size, unbounded);
    }

    private List<T> fetch(Selection selection) {
        return selection.size() == 0 ? List.of() : read(selection.query());
    }

    private int completeSelectionLimit(int maximum, String shape) {
        var capacity = Objects.requireNonNull(delegate.entityQueryCapacity(), "entity query capacity");
        return switch (capacity.kind()) {
            case UNKNOWN -> throw new IllegalStateException(shape
                    + " requires a known entity query capacity; the backend reports UNKNOWN. Use Pageable/Limit for reads or explicit known IDs for deletes");
            case UNRESTRICTED -> maximum;
            case FINITE -> {
                if (capacity.maxRows() == 0)
                    throw new IllegalStateException(shape
                            + " has zero effective entity query capacity; no query or delete was attempted. Use explicit known IDs for deletion or an authorized bounded administrative job");
                yield Math.min(maximum, capacity.maxRows());
            }
        };
    }

    private void requireComplete(Selection selection, List<T> rows) {
        if (selection.unbounded() && rows.size() >= selection.query().limit())
            throw new IllegalStateException("Unpaged result reached its complete-selection capacity ("
                    + selection.query().limit() + "); completeness is unproven. Use Pageable or Limit; results are not silently truncated");
    }

    private List<T> read(QuerySpec query) {
        var capacity = Objects.requireNonNull(delegate.entityQueryCapacity(), "entity query capacity");
        if (capacity.kind() == EntityQueryCapacity.Kind.FINITE && query.limit() > capacity.maxRows())
            throw new IllegalArgumentException("Entity query requested " + query.limit()
                    + " rows but the effective entity query capacity is " + capacity.maxRows()
                    + ". Use a smaller Pageable/Limit, including any Slice/Window lookahead row");
        var rows = delegate.query(query);
        if (rows.size() > query.limit()) throw new IllegalStateException("Repository exceeded the requested entity query limit");
        return rows;
    }

    private int positiveLimit(int size) {
        if (size < 1 || size > QuerySpec.MAX_LIMIT) throw new IllegalArgumentException("Result size must be 1..100000");
        return size;
    }

    private QuerySpec ordered(QuerySpec query, Sort dynamic) {
        boolean hasDynamic = dynamic != null && dynamic.isSorted();
        List<QuerySort> existing = query.sorts();
        String idCol = metadata.idColumn();
        if (!hasDynamic) {
            if (existing.isEmpty()) {
                return query.orderBy(defaultIdSort).withQueryTimeoutSeconds(30);
            }
            int size = existing.size();
            if (size <= 16 && isValidUniqueOrderWithId(existing, idCol)) {
                return query.queryTimeoutSeconds() == 30 ? query : query.withQueryTimeoutSeconds(30);
            }
        }
        var orders = LinkedHashMap.<String, QuerySortDirection>newLinkedHashMap(Math.max(4, existing.size() + 2));
        for (int i = 0; i < existing.size(); i++) {
            var order = existing.get(i);
            addSort(orders, order.column(), order.direction());
        }
        if (hasDynamic) for (var order : dynamic) {
            if (order.isIgnoreCase() || order.getNullHandling() != Sort.NullHandling.NATIVE)
                throw new IllegalArgumentException("IgnoreCase and explicit null ordering are not supported");
            String column = properties.get(order.getProperty());
            if (column == null) throw new IllegalArgumentException("Unknown Spring Data sort property");
            addSort(orders, column, order.isAscending() ? QuerySortDirection.ASC : QuerySortDirection.DESC);
        }
        if (!orders.containsKey(idCol)) addSort(orders, idCol, QuerySortDirection.ASC);
        var builder = QuerySpec.builder().node(query.rootGroup()).queryTimeoutSeconds(30);
        orders.forEach((column, direction) -> builder.sort(new QuerySort(column, direction)));
        return builder.build();
    }

    private static boolean isValidUniqueOrderWithId(List<QuerySort> sorts, String idCol) {
        int n = sorts.size();
        boolean hasId = false;
        for (int i = 0; i < n; i++) {
            String col = sorts.get(i).column();
            if (idCol.equals(col)) hasId = true;
            for (int j = i + 1; j < n; j++) {
                if (col.equals(sorts.get(j).column())) return false;
            }
        }
        return hasId;
    }

    private void addSort(Map<String, QuerySortDirection> orders, String column, QuerySortDirection direction) {
        var old = orders.putIfAbsent(column, direction);
        if (old != null && old != direction) throw new IllegalArgumentException("Conflicting sort direction: " + column);
        if (orders.size() > 16) throw new IllegalArgumentException("At most 16 sort fields");
    }

    private QuerySpec checked(QuerySpec query) {
        com.reactor.cachedb.core.crypto.EncryptedStorageChecks.validateQuery(metadata, query);
        QuerySpec bounded = SpringDataQueries.bounded(query);
        return bounded.queryTimeoutSeconds() == 30 ? bounded : bounded.withQueryTimeoutSeconds(30);
    }

    private static <V> List<V> copy(Iterable<? extends V> input, int max) {
        Objects.requireNonNull(input, "input"); var copy = new ArrayList<V>();
        for (V value : input) {
            if (copy.size() == max) throw new IllegalArgumentException("Bulk input exceeds " + max);
            copy.add(Objects.requireNonNull(value, "bulk item"));
        }
        return copy;
    }
}
