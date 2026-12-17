package com.reactor.cachedb.core.query;

import java.util.List;

public record QueryFilter(
        String column,
        QueryOperator operator,
        Object value,
        List<Object> values
) implements QueryNode {
    public static QueryFilter eq(String column, Object value) {
        return new QueryFilter(column, QueryOperator.EQ, value, List.of());
    }

    public static QueryFilter ne(String column, Object value) {
        return new QueryFilter(column, QueryOperator.NE, value, List.of());
    }

    public static QueryFilter gt(String column, Object value) {
        return new QueryFilter(column, QueryOperator.GT, value, List.of());
    }

    public static QueryFilter gte(String column, Object value) {
        return new QueryFilter(column, QueryOperator.GTE, value, List.of());
    }

    public static QueryFilter lt(String column, Object value) {
        return new QueryFilter(column, QueryOperator.LT, value, List.of());
    }

    public static QueryFilter lte(String column, Object value) {
        return new QueryFilter(column, QueryOperator.LTE, value, List.of());
    }

    /** @deprecated Use the collection overload; retained for binary compatibility. */
    @Deprecated(forRemoval = false)
    public static QueryFilter in(String column, List<Object> values) {
        return in(column, (java.util.Collection<?>) values);
    }

    public static QueryFilter in(String column, java.util.Collection<?> values) {
        if (values == null || values.isEmpty()) {
            return new QueryFilter(column, QueryOperator.IN, null, List.of());
        }
        int size = values.size();
        if (size <= 8) {
            return new QueryFilter(column, QueryOperator.IN, null, List.copyOf(values));
        }
        Object[] elements = new Object[size];
        int i = 0;
        for (Object item : values) {
            elements[i++] = java.util.Objects.requireNonNull(item, "IN filter element must not be null");
        }
        if (i < size) {
            elements = java.util.Arrays.copyOf(elements, i);
        }
        return new QueryFilter(column, QueryOperator.IN, null, new IndexedInList(elements));
    }

    /**
     * Immutable {@link List} carrying a lazily-materialized {@link java.util.HashSet} so
     * {@link QueryEvaluator} evaluates large {@code IN} filters in O(1) without shared-cache
     * false sharing, thrashing, or strong-reference retention.
     */
    static final class IndexedInList extends java.util.AbstractList<Object> implements java.util.RandomAccess {
        private final Object[] elements;
        private volatile java.util.HashSet<Object> lookup;

        IndexedInList(Object[] elements) {
            this.elements = elements;
        }

        @Override
        public Object get(int index) {
            return elements[index];
        }

        @Override
        public int size() {
            return elements.length;
        }

        boolean containsValue(Object target) {
            if (target == null) return false;
            java.util.HashSet<Object> set = lookup;
            if (set == null) {
                set = java.util.HashSet.newHashSet(elements.length);
                for (Object element : elements) {
                    set.add(element);
                }
                lookup = set;
            }
            return set.contains(target);
        }
    }

    public static QueryFilter contains(String column, Object value) {
        return new QueryFilter(column, QueryOperator.CONTAINS, value, List.of());
    }

    public static QueryFilter startsWith(String column, Object value) {
        return new QueryFilter(column, QueryOperator.STARTS_WITH, value, List.of());
    }
}
