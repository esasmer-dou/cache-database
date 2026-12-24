package com.reactor.cachedb.core.query;

import com.reactor.cachedb.core.repository.HotWindow;
import com.reactor.cachedb.core.repository.SourceWindow;
import com.reactor.cachedb.core.repository.WindowCursor;
import com.reactor.cachedb.core.repository.WindowRequest;
import com.reactor.cachedb.core.route.RouteCoverage;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Function;

/** Stable lexicographic keyset pagination shared by generated hot and source routes. */
public final class KeysetPagination {
    private static final QuerySpec DEFAULT_BASE = QuerySpec.empty();

    private KeysetPagination() {
    }

    /** Precomputes the cursor contract fingerprint for a route with static scope (hoistable into a static constant). */
    public static String cursorContractFingerprint(String routeName, String scope, List<QuerySort> stableSorts) {
        requireStableSorts(stableSorts);
        return WindowCursor.contractFingerprint(cursorContract(routeName, scope, stableSorts));
    }

    public static QuerySpec apply(QuerySpec base, WindowRequest request, List<QuerySort> stableSorts) {
        return apply(base, request, stableSorts, null, null);
    }

    public static QuerySpec apply(
            QuerySpec base,
            WindowRequest request,
            List<QuerySort> stableSorts,
            String routeName,
            String scope
    ) {
        QuerySpec normalized = base == null ? DEFAULT_BASE : base;
        WindowRequest window = request == null ? WindowRequest.first(Math.min(100, normalized.limit())) : request;
        requireStableSorts(stableSorts);
        if (window.after() == null) {
            return normalized.withKeysetContinuation(stableSorts, window.queryLimit(), null, null);
        }
        Map<String, Object> cursor = routeName == null
                ? WindowCursor.decode(window.after())
                : WindowCursor.decode(window.after(), cursorContract(routeName, scope, stableSorts));
        return applyDecoded(normalized, window.limit(), stableSorts, cursor);
    }

    /** Applies keyset pagination using a precomputed contract fingerprint without rebuilding the contract string. */
    public static QuerySpec applyWithFingerprint(
            QuerySpec base,
            WindowRequest request,
            List<QuerySort> stableSorts,
            String contractFingerprint
    ) {
        QuerySpec normalized = base == null ? DEFAULT_BASE : base;
        WindowRequest window = request == null ? WindowRequest.first(Math.min(100, normalized.limit())) : request;
        requireStableSorts(stableSorts);
        if (window.after() == null) {
            return normalized.withKeysetContinuation(stableSorts, window.queryLimit(), null, null);
        }
        Object[] orderedValues = WindowCursor.decodeOrderedWithFingerprint(window.after(), contractFingerprint, stableSorts);
        return applyOrderedValues(normalized, window.limit(), stableSorts, orderedValues);
    }

    /** Applies already-decoded keyset cursor values without re-encoding and re-decoding the token. */
    public static QuerySpec applyDecoded(
            QuerySpec base,
            int limit,
            List<QuerySort> stableSorts,
            Map<String, Object> decodedCursor
    ) {
        QuerySpec normalized = base == null ? DEFAULT_BASE : base;
        if (limit <= 0 || limit > WindowRequest.MAX_LIMIT) {
            throw new IllegalArgumentException("limit must be between 1 and " + WindowRequest.MAX_LIMIT);
        }
        requireStableSorts(stableSorts);
        if (decodedCursor == null) {
            return normalized.withKeysetContinuation(stableSorts, limit + 1, null, null);
        }
        int sortCount = stableSorts.size();
        Object[] orderedValues = new Object[sortCount];
        for (int i = 0; i < sortCount; i++) {
            orderedValues[i] = requiredCursorValue(decodedCursor, stableSorts.get(i).column());
        }
        return applyOrderedValues(normalized, limit, stableSorts, orderedValues);
    }

    private static QuerySpec applyOrderedValues(
            QuerySpec normalized,
            int limit,
            List<QuerySort> stableSorts,
            Object[] orderedValues
    ) {
        int queryLimit = limit + 1;
        int sortCount = stableSorts.size();
        QueryGroup syntheticOr;
        if (sortCount == 1) {
            QuerySort s0 = stableSorts.get(0);
            QueryFilter f0 = s0.direction() == QuerySortDirection.DESC
                    ? QueryFilter.lt(s0.column(), orderedValues[0])
                    : QueryFilter.gt(s0.column(), orderedValues[0]);
            syntheticOr = new QueryGroup(QueryGroupOperator.OR, List.of(new QueryGroup(QueryGroupOperator.AND, List.of(f0))));
        } else if (sortCount == 2) {
            QuerySort s0 = stableSorts.get(0);
            QuerySort s1 = stableSorts.get(1);
            QueryFilter alt0 = s0.direction() == QuerySortDirection.DESC
                    ? QueryFilter.lt(s0.column(), orderedValues[0])
                    : QueryFilter.gt(s0.column(), orderedValues[0]);
            QueryFilter alt1a = QueryFilter.eq(s0.column(), orderedValues[0]);
            QueryFilter alt1b = s1.direction() == QuerySortDirection.DESC
                    ? QueryFilter.lt(s1.column(), orderedValues[1])
                    : QueryFilter.gt(s1.column(), orderedValues[1]);
            syntheticOr = new QueryGroup(QueryGroupOperator.OR, List.of(
                    new QueryGroup(QueryGroupOperator.AND, List.of(alt0)),
                    new QueryGroup(QueryGroupOperator.AND, List.of(alt1a, alt1b))));
        } else {
            ArrayList<QueryNode> alternatives = new ArrayList<>(sortCount);
            for (int current = 0; current < sortCount; current++) {
                ArrayList<QueryNode> conjunction = new ArrayList<>(current + 1);
                for (int prior = 0; prior < current; prior++) {
                    QuerySort sort = stableSorts.get(prior);
                    conjunction.add(QueryFilter.eq(sort.column(), orderedValues[prior]));
                }
                QuerySort sort = stableSorts.get(current);
                Object value = orderedValues[current];
                conjunction.add(sort.direction() == QuerySortDirection.DESC
                        ? QueryFilter.lt(sort.column(), value)
                        : QueryFilter.gt(sort.column(), value));
                alternatives.add(new QueryGroup(QueryGroupOperator.AND, List.copyOf(conjunction)));
            }
            syntheticOr = new QueryGroup(QueryGroupOperator.OR, List.copyOf(alternatives));
        }
        return normalized.withKeysetContinuation(
                stableSorts,
                queryLimit,
                syntheticOr,
                new QuerySpec.KeysetSeek(stableSorts, List.of(orderedValues), syntheticOr));
    }

    public static <T> HotWindow<T> hotWindow(
            List<T> rawItems,
            WindowRequest request,
            List<QuerySort> stableSorts,
            Function<T, Map<String, Object>> columns,
            RouteCoverage coverage
    ) {
        Slice<T> slice = slice(rawItems, request, stableSorts, columns, null, null);
        return new HotWindow<>(slice.items(), slice.nextCursor(), coverage);
    }

    public static <T> HotWindow<T> hotWindow(
            List<T> rawItems,
            WindowRequest request,
            List<QuerySort> stableSorts,
            Function<T, Map<String, Object>> columns,
            RouteCoverage coverage,
            String routeName,
            String scope
    ) {
        requireRouteName(routeName);
        Slice<T> slice = slice(rawItems, request, stableSorts, columns, routeName, scope);
        return new HotWindow<>(slice.items(), slice.nextCursor(), coverage);
    }

    public static <T> HotWindow<T> hotWindow(
            List<T> rawItems,
            WindowRequest request,
            List<QuerySort> stableSorts,
            BiFunction<T, String, Object> columnAccessor,
            RouteCoverage coverage,
            String routeName,
            String scope
    ) {
        if (routeName != null) requireRouteName(routeName);
        Slice<T> slice = sliceDirect(rawItems, request, stableSorts, columnAccessor, routeName, scope);
        return new HotWindow<>(slice.items(), slice.nextCursor(), coverage);
    }

    public static <T> HotWindow<T> hotWindowDirect(
            List<T> rawItems,
            WindowRequest request,
            List<QuerySort> stableSorts,
            BiFunction<T, String, Object> columnAccessor,
            RouteCoverage coverage,
            String routeName,
            String scope
    ) {
        return hotWindow(rawItems, request, stableSorts, columnAccessor, coverage, routeName, scope);
    }

    public static <T> HotWindow<T> hotWindowWithFingerprint(
            List<T> rawItems,
            WindowRequest request,
            List<QuerySort> stableSorts,
            BiFunction<T, String, Object> columnAccessor,
            RouteCoverage coverage,
            String contractFingerprint
    ) {
        Slice<T> slice = sliceDirectFingerprint(rawItems, request, stableSorts, columnAccessor, contractFingerprint);
        return new HotWindow<>(slice.items(), slice.nextCursor(), coverage);
    }

    public static <T> SourceWindow<T> sourceWindow(
            List<T> rawItems,
            WindowRequest request,
            List<QuerySort> stableSorts,
            Function<T, Map<String, Object>> columns
    ) {
        Slice<T> slice = slice(rawItems, request, stableSorts, columns, null, null);
        return new SourceWindow<>(slice.items(), slice.nextCursor());
    }

    public static <T> SourceWindow<T> sourceWindow(
            List<T> rawItems,
            WindowRequest request,
            List<QuerySort> stableSorts,
            Function<T, Map<String, Object>> columns,
            String routeName,
            String scope
    ) {
        requireRouteName(routeName);
        Slice<T> slice = slice(rawItems, request, stableSorts, columns, routeName, scope);
        return new SourceWindow<>(slice.items(), nextCursorOf(slice));
    }

    public static <T> SourceWindow<T> sourceWindow(
            List<T> rawItems,
            WindowRequest request,
            List<QuerySort> stableSorts,
            BiFunction<T, String, Object> columnAccessor,
            String routeName,
            String scope
    ) {
        if (routeName != null) requireRouteName(routeName);
        Slice<T> slice = sliceDirect(rawItems, request, stableSorts, columnAccessor, routeName, scope);
        return new SourceWindow<>(slice.items(), slice.nextCursor());
    }

    public static <T> SourceWindow<T> sourceWindowDirect(
            List<T> rawItems,
            WindowRequest request,
            List<QuerySort> stableSorts,
            BiFunction<T, String, Object> columnAccessor,
            String routeName,
            String scope
    ) {
        return sourceWindow(rawItems, request, stableSorts, columnAccessor, routeName, scope);
    }

    public static <T> SourceWindow<T> sourceWindowWithFingerprint(
            List<T> rawItems,
            WindowRequest request,
            List<QuerySort> stableSorts,
            BiFunction<T, String, Object> columnAccessor,
            String contractFingerprint
    ) {
        Slice<T> slice = sliceDirectFingerprint(rawItems, request, stableSorts, columnAccessor, contractFingerprint);
        return new SourceWindow<>(slice.items(), slice.nextCursor());
    }

    private static <T> String nextCursorOf(Slice<T> slice) {
        return slice.nextCursor();
    }

    private static <T> Slice<T> slice(
            List<T> rawItems,
            WindowRequest request,
            List<QuerySort> stableSorts,
            Function<T, Map<String, Object>> columns,
            String routeName,
            String scope
    ) {
        WindowRequest window = request == null ? WindowRequest.first(100) : request;
        requireStableSorts(stableSorts);
        List<T> safe = rawItems == null ? List.of() : rawItems;
        boolean hasMore = safe.size() > window.limit();
        List<T> items = hasMore ? List.copyOf(safe.subList(0, window.limit())) : List.copyOf(safe);
        if (!hasMore || items.isEmpty()) {
            return new Slice<>(items, null);
        }
        Map<String, Object> values = columns.apply(items.get(items.size() - 1));
        LinkedHashMap<String, Object> cursorValues = LinkedHashMap.newLinkedHashMap(stableSorts.size());
        for (QuerySort sort : stableSorts) {
            if (!values.containsKey(sort.column())) {
                throw new IllegalStateException("Cursor extractor did not provide sort column " + sort.column());
            }
            cursorValues.put(sort.column(), values.get(sort.column()));
        }
        String nextCursor = routeName == null
                ? WindowCursor.encode(cursorValues)
                : WindowCursor.encode(cursorValues, cursorContract(routeName, scope, stableSorts));
        return new Slice<>(items, nextCursor);
    }

    private static <T> Slice<T> sliceDirect(
            List<T> rawItems,
            WindowRequest request,
            List<QuerySort> stableSorts,
            BiFunction<T, String, Object> columnAccessor,
            String routeName,
            String scope
    ) {
        WindowRequest window = request == null ? WindowRequest.first(100) : request;
        requireStableSorts(stableSorts);
        List<T> safe = rawItems == null ? List.of() : rawItems;
        boolean hasMore = safe.size() > window.limit();
        List<T> items = hasMore ? List.copyOf(safe.subList(0, window.limit())) : List.copyOf(safe);
        if (!hasMore || items.isEmpty()) {
            return new Slice<>(items, null);
        }
        T tail = items.get(items.size() - 1);
        int sortCount = stableSorts.size();
        Object[] orderedValues = new Object[sortCount];
        for (int i = 0; i < sortCount; i++) {
            QuerySort sort = stableSorts.get(i);
            Object extracted = columnAccessor.apply(tail, sort.column());
            if (extracted == null) {
                throw new IllegalStateException("Cursor extractor did not provide sort column " + sort.column());
            }
            orderedValues[i] = extracted;
        }
        String nextCursor;
        if (routeName == null) {
            LinkedHashMap<String, Object> cursorValues = LinkedHashMap.newLinkedHashMap(sortCount);
            for (int i = 0; i < sortCount; i++) cursorValues.put(stableSorts.get(i).column(), orderedValues[i]);
            nextCursor = WindowCursor.encode(cursorValues);
        } else {
            nextCursor = WindowCursor.encodeOrderedWithFingerprint(
                    stableSorts, orderedValues, cursorContractFingerprint(routeName, scope, stableSorts));
        }
        return new Slice<>(items, nextCursor);
    }

    private static <T> Slice<T> sliceDirectFingerprint(
            List<T> rawItems,
            WindowRequest request,
            List<QuerySort> stableSorts,
            BiFunction<T, String, Object> columnAccessor,
            String contractFingerprint
    ) {
        WindowRequest window = request == null ? WindowRequest.first(100) : request;
        requireStableSorts(stableSorts);
        List<T> safe = rawItems == null ? List.of() : rawItems;
        boolean hasMore = safe.size() > window.limit();
        List<T> items = hasMore ? List.copyOf(safe.subList(0, window.limit())) : List.copyOf(safe);
        if (!hasMore || items.isEmpty()) {
            return new Slice<>(items, null);
        }
        T tail = items.get(items.size() - 1);
        int sortCount = stableSorts.size();
        Object[] orderedValues = new Object[sortCount];
        for (int i = 0; i < sortCount; i++) {
            QuerySort sort = stableSorts.get(i);
            Object extracted = columnAccessor.apply(tail, sort.column());
            if (extracted == null) {
                throw new IllegalStateException("Cursor extractor did not provide sort column " + sort.column());
            }
            orderedValues[i] = extracted;
        }
        return new Slice<>(items, WindowCursor.encodeOrderedWithFingerprint(stableSorts, orderedValues, contractFingerprint));
    }

    private static Object requiredCursorValue(Map<String, Object> values, String column) {
        if (!values.containsKey(column)) {
            throw new IllegalArgumentException("Cursor does not contain stable sort column " + column);
        }
        Object value = values.get(column);
        if (value == null) {
            throw new IllegalArgumentException("Null keyset values are not supported for sort column " + column);
        }
        return value;
    }

    private static void requireStableSorts(List<QuerySort> stableSorts) {
        if (stableSorts == null || stableSorts.isEmpty()) {
            throw new IllegalArgumentException("Keyset pagination requires at least one stable sort");
        }
    }

    private static void requireRouteName(String routeName) {
        if (routeName == null || routeName.isBlank()) {
            throw new IllegalArgumentException("routeName must not be blank for a contract-aware cursor");
        }
    }

    private static String cursorContract(String routeName, String scope, List<QuerySort> stableSorts) {
        requireRouteName(routeName);
        String normalizedScope = scope == null || scope.isBlank() ? "global" : scope;
        StringBuilder contract = new StringBuilder(routeName.length() + normalizedScope.length() + 64);
        appendPart(contract, routeName);
        appendPart(contract, normalizedScope);
        for (QuerySort sort : stableSorts) {
            appendPart(contract, sort.column());
            appendPart(contract, sort.direction().name());
        }
        return contract.toString();
    }

    private static void appendPart(StringBuilder target, String value) {
        target.append(value.length()).append(':').append(value);
    }

    private record Slice<T>(List<T> items, String nextCursor) {
    }
}
