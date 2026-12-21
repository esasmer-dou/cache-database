package com.reactor.cachedb.core.query;

import com.reactor.cachedb.core.plan.FetchPlan;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

public final class QuerySpec {
    public static final int MAX_LIMIT = 100_000;
    private static final QuerySpec EMPTY =
            new QuerySpec(List.of(), List.of(), 0, 100, 0, FetchPlan.empty(), QueryGroup.empty(), null);

    /**
     * Optional lexicographic keyset continuation metadata attached by {@link KeysetPagination}.
     * Allows index-backed stores (such as Redis ZSETs) to seek directly in {@code O(log N + limit)}
     * without disabling single-column/partitioned ZSET index plans on Page 2+.
     */
    public record KeysetSeek(List<QuerySort> sorts, List<Object> cursorValues, QueryGroup syntheticGroup) {
        public KeysetSeek {
            sorts = List.copyOf(Objects.requireNonNull(sorts, "sorts"));
            cursorValues = List.copyOf(Objects.requireNonNull(cursorValues, "cursorValues"));
            Objects.requireNonNull(syntheticGroup, "syntheticGroup");
            if (sorts.isEmpty() || sorts.size() != cursorValues.size()) {
                throw new IllegalArgumentException("KeysetSeek sorts and cursorValues must match");
            }
        }
    }

    private final List<QueryFilter> filters;
    private final List<QuerySort> sorts;
    private final int offset;
    private final int limit;
    private final int queryTimeoutSeconds;
    private final FetchPlan fetchPlan;
    private final QueryGroup rootGroup;
    private final KeysetSeek keysetSeek;

    private QuerySpec(
            List<QueryFilter> filters,
            List<QuerySort> sorts,
            int offset,
            int limit,
            int queryTimeoutSeconds,
            FetchPlan fetchPlan,
            QueryGroup rootGroup,
            KeysetSeek keysetSeek
    ) {
        if (offset < 0) {
            throw new IllegalArgumentException("offset must not be negative");
        }
        if (limit <= 0 || limit > MAX_LIMIT) {
            throw new IllegalArgumentException("limit must be between 1 and " + MAX_LIMIT);
        }
        if (queryTimeoutSeconds < 0 || queryTimeoutSeconds > 300) {
            throw new IllegalArgumentException("queryTimeoutSeconds must be between 0 and 300");
        }
        this.filters = filters;
        this.sorts = sorts;
        this.offset = offset;
        this.limit = limit;
        this.queryTimeoutSeconds = queryTimeoutSeconds;
        this.fetchPlan = fetchPlan == null ? FetchPlan.empty() : fetchPlan;
        this.rootGroup = rootGroup;
        this.keysetSeek = keysetSeek;
    }

    private QuerySpec(Builder builder) {
        this(
                List.copyOf(builder.filters),
                List.copyOf(builder.sorts),
                builder.offset,
                builder.limit,
                builder.queryTimeoutSeconds,
                builder.fetchPlan,
                new QueryGroup(QueryGroupOperator.AND, builder.rootNodes),
                builder.keysetSeek
        );
    }

    public static Builder builder() {
        return new Builder();
    }

    /** Shared immutable empty {@link QuerySpec} with default limit (100) and zero offset. */
    public static QuerySpec empty() {
        return EMPTY;
    }

    /** Direct zero-builder factory for AND-combined nodes (filters and/or nested groups). */
    @SuppressWarnings("unchecked")
    public static QuerySpec ofAndNodes(
            List<? extends QueryNode> nodes,
            List<QuerySort> sorts,
            int limit,
            int queryTimeoutSeconds) {
        List<QuerySort> safeSorts = sorts == null || sorts.isEmpty() ? List.of() : List.copyOf(sorts);
        if (nodes == null || nodes.isEmpty()) {
            if (safeSorts.isEmpty() && limit == 100 && queryTimeoutSeconds == 0) {
                return EMPTY;
            }
            return new QuerySpec(
                    List.of(), safeSorts, 0, limit, queryTimeoutSeconds, FetchPlan.empty(), QueryGroup.empty(), null);
        }
        List<QueryNode> safeNodes = List.copyOf(nodes);
        boolean allFilters = true;
        for (int i = 0; i < safeNodes.size(); i++) {
            if (!(safeNodes.get(i) instanceof QueryFilter)) {
                allFilters = false;
                break;
            }
        }
        QueryGroup root = new QueryGroup(QueryGroupOperator.AND, safeNodes);
        List<QueryFilter> flatFilters = allFilters
                ? (List<QueryFilter>) (List<?>) safeNodes
                : root.flattenFilters();
        return new QuerySpec(
                flatFilters, safeSorts, 0, limit, queryTimeoutSeconds, FetchPlan.empty(), root, null);
    }

    /** Direct zero-builder factory for a single root {@link QueryNode}. */
    public static QuerySpec ofRootNode(
            QueryNode rootNode,
            List<QuerySort> sorts,
            int limit,
            int queryTimeoutSeconds) {
        if (rootNode == null) {
            return ofAndNodes(List.of(), sorts, limit, queryTimeoutSeconds);
        }
        if (rootNode instanceof QueryFilter filter) {
            List<QueryFilter> one = List.of(filter);
            @SuppressWarnings("unchecked")
            QueryGroup root = new QueryGroup(QueryGroupOperator.AND, (List<QueryNode>) (List<?>) one);
            List<QuerySort> safeSorts = sorts == null || sorts.isEmpty() ? List.of() : List.copyOf(sorts);
            return new QuerySpec(one, safeSorts, 0, limit, queryTimeoutSeconds, FetchPlan.empty(), root, null);
        }
        if (rootNode instanceof QueryGroup group) {
            List<QuerySort> safeSorts = sorts == null || sorts.isEmpty() ? List.of() : List.copyOf(sorts);
            QueryGroup root = group.operator() == QueryGroupOperator.AND
                    ? group
                    : new QueryGroup(QueryGroupOperator.AND, List.of(group));
            return new QuerySpec(
                    group.flattenFilters(), safeSorts, 0, limit, queryTimeoutSeconds, FetchPlan.empty(), root, null);
        }
        throw new IllegalArgumentException("Unsupported query node type: " + rootNode.getClass().getName());
    }

    /** Direct zero-builder factory for generated repositories and keyset pagination. */
    public static QuerySpec of(
            List<QueryFilter> filters,
            List<QuerySort> sorts,
            int offset,
            int limit,
            int queryTimeoutSeconds,
            FetchPlan fetchPlan,
            QueryGroup rootGroup,
            KeysetSeek keysetSeek) {
        return new QuerySpec(
                filters == null ? List.of() : List.copyOf(filters),
                sorts == null ? List.of() : List.copyOf(sorts),
                offset,
                limit,
                queryTimeoutSeconds,
                fetchPlan,
                rootGroup == null ? new QueryGroup(QueryGroupOperator.AND, List.of()) : rootGroup,
                keysetSeek);
    }

    /** Single-pass keyset continuation builder avoiding intermediate QuerySpec copies. */
    QuerySpec withKeysetContinuation(
            List<QuerySort> nextSorts,
            int nextLimit,
            QueryGroup syntheticOr,
            KeysetSeek seek) {
        List<QuerySort> mergedSorts;
        if (nextSorts == null || nextSorts.isEmpty()) {
            mergedSorts = this.sorts;
        } else if (this.sorts.isEmpty()) {
            mergedSorts = List.copyOf(nextSorts);
        } else {
            ArrayList<QuerySort> merged = new ArrayList<>(this.sorts.size() + nextSorts.size());
            merged.addAll(this.sorts);
            for (int i = 0; i < nextSorts.size(); i++) {
                QuerySort s = nextSorts.get(i);
                if (s != null) merged.add(s);
            }
            mergedSorts = List.copyOf(merged);
        }
        if (syntheticOr == null) {
            return new QuerySpec(filters, mergedSorts, offset, nextLimit, queryTimeoutSeconds, fetchPlan, rootGroup, null);
        }
        List<QueryFilter> groupFilters = syntheticOr.flattenFilters();
        ArrayList<QueryFilter> nextFilters = new ArrayList<>(filters.size() + groupFilters.size());
        nextFilters.addAll(filters);
        nextFilters.addAll(groupFilters);
        ArrayList<QueryNode> nextNodes = new ArrayList<>(rootGroup.nodes().size() + 1);
        nextNodes.addAll(rootGroup.nodes());
        nextNodes.add(syntheticOr);
        return new QuerySpec(
                List.copyOf(nextFilters),
                mergedSorts,
                offset,
                nextLimit,
                queryTimeoutSeconds,
                fetchPlan,
                new QueryGroup(QueryGroupOperator.AND, nextNodes),
                seek);
    }

    public static QuerySpec where(QueryNode rootNode, QueryNode... additionalNodes) {
        Builder builder = builder();
        builder.node(rootNode);
        if (additionalNodes != null) {
            for (QueryNode additionalNode : additionalNodes) {
                builder.node(additionalNode);
            }
        }
        return builder.build();
    }

    public static QuerySpec allOf(QueryNode... nodes) {
        return builder().allOf(nodes).build();
    }

    public static QuerySpec anyOf(QueryNode... nodes) {
        return builder().anyOf(nodes).build();
    }

    public List<QueryFilter> filters() {
        return filters;
    }

    public List<QuerySort> sorts() {
        return sorts;
    }

    public int offset() {
        return offset;
    }

    public int limit() {
        return limit;
    }

    /** Zero keeps the repository/provider default. Positive values override it for this query. */
    public int queryTimeoutSeconds() {
        return queryTimeoutSeconds;
    }

    public FetchPlan fetchPlan() {
        return fetchPlan;
    }

    public QueryGroup rootGroup() {
        return rootGroup;
    }

    public KeysetSeek keysetSeek() {
        return keysetSeek;
    }

    public QuerySpec withKeysetSeek(KeysetSeek seek) {
        if (seek == this.keysetSeek) {
            return this;
        }
        return new QuerySpec(filters, sorts, offset, limit, queryTimeoutSeconds, fetchPlan, rootGroup, seek);
    }

    public QuerySpec and(QueryFilter filter) {
        Objects.requireNonNull(filter, "filter");
        ArrayList<QueryFilter> nextFilters = new ArrayList<>(filters.size() + 1);
        nextFilters.addAll(filters);
        nextFilters.add(filter);
        ArrayList<QueryNode> nextNodes = new ArrayList<>(rootGroup.nodes().size() + 1);
        nextNodes.addAll(rootGroup.nodes());
        nextNodes.add(filter);
        return new QuerySpec(
                List.copyOf(nextFilters),
                sorts,
                offset,
                limit,
                queryTimeoutSeconds,
                fetchPlan,
                new QueryGroup(QueryGroupOperator.AND, nextNodes),
                keysetSeek
        );
    }

    public QuerySpec and(QueryGroup group) {
        Objects.requireNonNull(group, "group");
        List<QueryFilter> groupFilters = group.flattenFilters();
        ArrayList<QueryFilter> nextFilters = new ArrayList<>(filters.size() + groupFilters.size());
        nextFilters.addAll(filters);
        nextFilters.addAll(groupFilters);
        ArrayList<QueryNode> nextNodes = new ArrayList<>(rootGroup.nodes().size() + 1);
        nextNodes.addAll(rootGroup.nodes());
        nextNodes.add(group);
        return new QuerySpec(
                List.copyOf(nextFilters),
                sorts,
                offset,
                limit,
                queryTimeoutSeconds,
                fetchPlan,
                new QueryGroup(QueryGroupOperator.AND, nextNodes),
                keysetSeek
        );
    }

    public QuerySpec orderBy(List<QuerySort> additionalSorts) {
        if (additionalSorts == null || additionalSorts.isEmpty()) {
            return this;
        }
        if (sorts.isEmpty()) {
            return new QuerySpec(
                    filters,
                    List.copyOf(additionalSorts),
                    offset,
                    limit,
                    queryTimeoutSeconds,
                    fetchPlan,
                    rootGroup,
                    keysetSeek
            );
        }
        ArrayList<QuerySort> merged = new ArrayList<>(sorts.size() + additionalSorts.size());
        merged.addAll(sorts);
        for (QuerySort sort : additionalSorts) {
            if (sort != null) {
                merged.add(sort);
            }
        }
        return new QuerySpec(
                filters,
                List.copyOf(merged),
                offset,
                limit,
                queryTimeoutSeconds,
                fetchPlan,
                rootGroup,
                keysetSeek
        );
    }

    public QuerySpec orderBy(QuerySort... additionalSorts) {
        if (additionalSorts == null || additionalSorts.length == 0) {
            return this;
        }
        ArrayList<QuerySort> merged = new ArrayList<>(sorts.size() + additionalSorts.length);
        merged.addAll(sorts);
        for (QuerySort sort : additionalSorts) {
            if (sort != null) {
                merged.add(sort);
            }
        }
        return new QuerySpec(
                filters,
                List.copyOf(merged),
                offset,
                limit,
                queryTimeoutSeconds,
                fetchPlan,
                rootGroup,
                keysetSeek
        );
    }

    public QuerySpec limitTo(int limit) {
        if (this.limit == limit) {
            return this;
        }
        return new QuerySpec(filters, sorts, offset, limit, queryTimeoutSeconds, fetchPlan, rootGroup, keysetSeek);
    }

    public QuerySpec offsetBy(int offset) {
        if (this.offset == offset) {
            return this;
        }
        return new QuerySpec(filters, sorts, offset, limit, queryTimeoutSeconds, fetchPlan, rootGroup, keysetSeek);
    }

    public QuerySpec withQueryTimeoutSeconds(int queryTimeoutSeconds) {
        if (this.queryTimeoutSeconds == queryTimeoutSeconds) {
            return this;
        }
        return new QuerySpec(filters, sorts, offset, limit, queryTimeoutSeconds, fetchPlan, rootGroup, keysetSeek);
    }

    public QuerySpec fetching(FetchPlan fetchPlan) {
        FetchPlan resolved = fetchPlan == null ? FetchPlan.empty() : fetchPlan;
        if (Objects.equals(this.fetchPlan, resolved)) {
            return this;
        }
        return new QuerySpec(filters, sorts, offset, limit, queryTimeoutSeconds, resolved, rootGroup, keysetSeek);
    }

    public QuerySpec fetching(String... relations) {
        return fetching(FetchPlan.of(relations));
    }

    public static final class Builder {
        private final List<QueryFilter> filters = new ArrayList<>();
        private final List<QuerySort> sorts = new ArrayList<>();
        private final List<QueryNode> rootNodes = new ArrayList<>();
        private int offset;
        private int limit = 100;
        private int queryTimeoutSeconds;
        private FetchPlan fetchPlan = FetchPlan.empty();
        private KeysetSeek keysetSeek;

        public Builder filter(QueryFilter filter) {
            this.filters.add(filter);
            this.rootNodes.add(filter);
            return this;
        }

        public Builder node(QueryNode node) {
            if (node == null) {
                return this;
            }
            if (node instanceof QueryFilter filter) {
                return filter(filter);
            }
            if (node instanceof QueryGroup group) {
                return group(group);
            }
            throw new IllegalArgumentException("Unsupported query node type: " + node.getClass().getName());
        }

        public Builder group(QueryGroup group) {
            this.rootNodes.add(group);
            this.filters.addAll(group.flattenFilters());
            return this;
        }

        public Builder anyOf(QueryNode... nodes) {
            return group(QueryGroup.or(nodes));
        }

        public Builder allOf(QueryNode... nodes) {
            return group(QueryGroup.and(nodes));
        }

        public Builder sort(QuerySort sort) {
            this.sorts.add(sort);
            return this;
        }

        public Builder offset(int offset) {
            this.offset = offset;
            return this;
        }

        public Builder limit(int limit) {
            this.limit = limit;
            return this;
        }

        public Builder queryTimeoutSeconds(int queryTimeoutSeconds) {
            this.queryTimeoutSeconds = queryTimeoutSeconds;
            return this;
        }

        public Builder fetchPlan(FetchPlan fetchPlan) {
            this.fetchPlan = fetchPlan;
            return this;
        }

        public Builder keysetSeek(KeysetSeek keysetSeek) {
            this.keysetSeek = keysetSeek;
            return this;
        }

        public QuerySpec build() {
            return new QuerySpec(this);
        }
    }
}
