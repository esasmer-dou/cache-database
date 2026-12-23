package com.reactor.cachedb.core.query;

import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReferenceArray;

public final class QueryEvaluator {
    private static final int IN_CACHE_SLOTS = 16;
    private static final int IN_CACHE_MASK = IN_CACHE_SLOTS - 1;
    private static final int IN_SET_THRESHOLD = 8;

    private record InLookup(List<?> source, HashSet<Object> set) {}

    private final AtomicReferenceArray<InLookup> inCache = new AtomicReferenceArray<>(IN_CACHE_SLOTS);

    public <T> boolean matches(T entity, com.reactor.cachedb.core.model.EntityCodec<T> codec, QueryNode node) {
        if (!codec.directColumnAccess()) return matches(codec.toColumns(entity), node);
        return matchesDirect(entity, codec, node);
    }

    private <T> boolean matchesDirect(T entity, com.reactor.cachedb.core.model.EntityCodec<T> codec, QueryNode node) {
        if (node instanceof QueryFilter filter) return matchesValue(codec.entityColumnValue(entity, filter.column()), filter);
        QueryGroup group = (QueryGroup) node;
        boolean and = Objects.requireNonNull(group.operator(), "operator") == QueryGroupOperator.AND;
        List<QueryNode> children = group.nodes();
        for (int i = 0, n = children.size(); i < n; i++)
            if (matchesDirect(entity, codec, children.get(i)) != and) return !and;
        return and;
    }

    /** Pre-compiled zero-hash predicate binding column names to dense codec ordinals once per query. */
    @FunctionalInterface
    public interface CompiledPredicate<T> {
        boolean test(T entity);
    }

    public <T> CompiledPredicate<T> compile(
            com.reactor.cachedb.core.model.EntityMetadata<T, ?> metadata,
            com.reactor.cachedb.core.model.EntityCodec<T> codec,
            QueryNode root) {
        if (metadata == null || codec == null || !codec.directColumnAccess()) {
            return entity -> matches(entity, codec, root);
        }
        boolean useOrdinal = codec.ordinalColumnAccess();
        List<String> cols = metadata.columns();
        return compileNode(cols, codec, useOrdinal, root);
    }

    private <T> CompiledPredicate<T> compileNode(
            List<String> cols,
            com.reactor.cachedb.core.model.EntityCodec<T> codec,
            boolean useOrdinal,
            QueryNode node) {
        if (node instanceof QueryFilter filter) {
            int ordinal = useOrdinal ? cols.indexOf(filter.column()) : -1;
            String colName = filter.column();
            QueryOperator op = filter.operator();
            if (op == QueryOperator.CONTAINS || op == QueryOperator.STARTS_WITH) {
                Object target = filter.value();
                String needle = target == null ? null : (target instanceof String s ? s : String.valueOf(target));
                boolean contains = op == QueryOperator.CONTAINS;
                if (needle == null) return entity -> false;
                if (ordinal >= 0) {
                    return entity -> {
                        Object left = codec.entityColumnValueAt(entity, ordinal);
                        return left instanceof String s && (contains ? s.contains(needle) : s.startsWith(needle));
                    };
                }
                return entity -> {
                    Object left = codec.entityColumnValue(entity, colName);
                    return left instanceof String s && (contains ? s.contains(needle) : s.startsWith(needle));
                };
            }
            if (op == QueryOperator.IN) {
                List<Object> vals = filter.values();
                if (vals == null || vals.isEmpty()) return entity -> false;
                if (vals instanceof QueryFilter.IndexedInList indexed) {
                    return ordinal >= 0
                            ? entity -> indexed.containsValue(codec.entityColumnValueAt(entity, ordinal))
                            : entity -> indexed.containsValue(codec.entityColumnValue(entity, colName));
                }
                if (vals.size() > IN_SET_THRESHOLD) {
                    HashSet<Object> set = HashSet.newHashSet(vals.size());
                    for (int i = 0, n = vals.size(); i < n; i++) set.add(vals.get(i));
                    return ordinal >= 0
                            ? entity -> set.contains(codec.entityColumnValueAt(entity, ordinal))
                            : entity -> set.contains(codec.entityColumnValue(entity, colName));
                }
                Object[] arr = vals.toArray();
                return ordinal >= 0
                        ? entity -> arrayContains(arr, codec.entityColumnValueAt(entity, ordinal))
                        : entity -> arrayContains(arr, codec.entityColumnValue(entity, colName));
            }
            if (op == QueryOperator.EQ || op == QueryOperator.NE) {
                Object expected = filter.value();
                boolean eq = op == QueryOperator.EQ;
                return ordinal >= 0
                        ? entity -> Objects.equals(codec.entityColumnValueAt(entity, ordinal), expected) == eq
                        : entity -> Objects.equals(codec.entityColumnValue(entity, colName), expected) == eq;
            }
            Comparable<?> rightComp = comparableValue(filter.value());
            return ordinal >= 0
                    ? entity -> comparePreNormalized(codec.entityColumnValueAt(entity, ordinal), rightComp, op)
                    : entity -> comparePreNormalized(codec.entityColumnValue(entity, colName), rightComp, op);
        }
        QueryGroup group = (QueryGroup) node;
        boolean and = Objects.requireNonNull(group.operator(), "operator") == QueryGroupOperator.AND;
        List<QueryNode> children = group.nodes();
        int n = children.size();
        if (n == 0) {
            return entity -> and;
        }
        if (n == 1) {
            return compileNode(cols, codec, useOrdinal, children.get(0));
        }
        @SuppressWarnings("unchecked")
        CompiledPredicate<T>[] compiled = new CompiledPredicate[n];
        for (int i = 0; i < n; i++) {
            compiled[i] = compileNode(cols, codec, useOrdinal, children.get(i));
        }
        return entity -> {
            for (int i = 0; i < compiled.length; i++) {
                if (compiled[i].test(entity) != and) {
                    return !and;
                }
            }
            return and;
        };
    }

    private static boolean arrayContains(Object[] arr, Object val) {
        for (int i = 0; i < arr.length; i++) {
            if (Objects.equals(arr[i], val)) return true;
        }
        return false;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private boolean comparePreNormalized(Object left, Comparable right, QueryOperator op) {
        Comparable a = comparableValue(left);
        if (a == null || right == null) return false;
        int cmp = a.compareTo(right);
        return switch (op) {
            case GT -> cmp > 0;
            case GTE -> cmp >= 0;
            case LT -> cmp < 0;
            case LTE -> cmp <= 0;
            default -> false;
        };
    }

    /**
     * Schwartzian O(N) pre-extracted sort for direct-access codecs, avoiding O(N log N) repeated
     * column switches and primitive boxing during in-memory query sorting.
     */
    @SuppressWarnings({"rawtypes", "unchecked"})
    public <T> void sortEntities(
            List<T> entities,
            com.reactor.cachedb.core.model.EntityMetadata<T, ?> metadata,
            com.reactor.cachedb.core.model.EntityCodec<T> codec,
            List<QuerySort> sorts) {
        int n = entities.size();
        if (n <= 1 || sorts == null || sorts.isEmpty()) {
            return;
        }
        int sortCount = sorts.size();
        boolean useOrdinal = metadata != null && codec.ordinalColumnAccess();
        int[] ordinals = new int[sortCount];
        String[] names = new String[sortCount];
        boolean[] desc = new boolean[sortCount];
        List<String> cols = metadata == null ? List.of() : metadata.columns();
        for (int s = 0; s < sortCount; s++) {
            QuerySort qs = sorts.get(s);
            names[s] = qs.column();
            ordinals[s] = useOrdinal ? cols.indexOf(qs.column()) : -1;
            desc[s] = qs.direction() == QuerySortDirection.DESC;
        }
        if (n < 16) {
            entities.sort((left, right) -> {
                for (int s = 0; s < sortCount; s++) {
                    Object lv = ordinals[s] >= 0 ? codec.entityColumnValueAt(left, ordinals[s]) : codec.entityColumnValue(left, names[s]);
                    Object rv = ordinals[s] >= 0 ? codec.entityColumnValueAt(right, ordinals[s]) : codec.entityColumnValue(right, names[s]);
                    int c = desc[s] ? compareSortValues(rv, lv) : compareSortValues(lv, rv);
                    if (c != 0) return c;
                }
                return 0;
            });
            return;
        }
        if (sortCount == 1) {
            Comparable[] keys = new Comparable[n];
            Integer[] idx = new Integer[n];
            int ord = ordinals[0];
            String name = names[0];
            for (int i = 0; i < n; i++) {
                T row = entities.get(i);
                Object v = ord >= 0 ? codec.entityColumnValueAt(row, ord) : codec.entityColumnValue(row, name);
                keys[i] = comparableValue(v);
                idx[i] = i;
            }
            boolean d = desc[0];
            java.util.Arrays.sort(idx, (a, b) -> {
                Comparable ka = d ? keys[b] : keys[a];
                Comparable kb = d ? keys[a] : keys[b];
                if (ka == null) return kb == null ? 0 : 1;
                return kb == null ? -1 : ka.compareTo(kb);
            });
            Object[] copy = entities.toArray();
            for (int i = 0; i < n; i++) {
                entities.set(i, (T) copy[idx[i]]);
            }
            return;
        }
        Comparable[][] keys = new Comparable[n][sortCount];
        Integer[] idx = new Integer[n];
        for (int i = 0; i < n; i++) {
            T row = entities.get(i);
            Comparable[] rowKeys = keys[i];
            for (int s = 0; s < sortCount; s++) {
                Object v = ordinals[s] >= 0 ? codec.entityColumnValueAt(row, ordinals[s]) : codec.entityColumnValue(row, names[s]);
                rowKeys[s] = comparableValue(v);
            }
            idx[i] = i;
        }
        java.util.Arrays.sort(idx, (a, b) -> {
            Comparable[] ka = keys[a];
            Comparable[] kb = keys[b];
            for (int s = 0; s < sortCount; s++) {
                Comparable va = desc[s] ? kb[s] : ka[s];
                Comparable vb = desc[s] ? ka[s] : kb[s];
                int c = va == null ? (vb == null ? 0 : 1) : (vb == null ? -1 : va.compareTo(vb));
                if (c != 0) return c;
            }
            return 0;
        });
        Object[] copy = entities.toArray();
        for (int i = 0; i < n; i++) {
            entities.set(i, (T) copy[idx[i]]);
        }
    }

    public <T> int compareColumns(T left, T right, com.reactor.cachedb.core.model.EntityCodec<T> codec, QuerySort sort) {
        if (sort.direction() == QuerySortDirection.DESC) { T swap = left; left = right; right = swap; }
        return compareSortValues(codec.entityColumnValue(left, sort.column()), codec.entityColumnValue(right, sort.column()));
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private int compareSortValues(Object left, Object right) {
        Comparable a = comparableValue(left);
        Comparable b = comparableValue(right);
        if (a == null) return b == null ? 0 : 1;
        return b == null ? -1 : a.compareTo(b);
    }

    public boolean matches(Map<String, Object> columns, QueryNode node) {
        if (node instanceof QueryFilter filter) {
            return matches(columns, filter);
        }
        QueryGroup group = (QueryGroup) node;
        boolean and =
                Objects.requireNonNull(group.operator(), "operator") == QueryGroupOperator.AND;
        List<QueryNode> children = group.nodes();
        for (int i = 0, n = children.size(); i < n; i++) {
            if (matches(columns, children.get(i)) != and) return !and;
        }
        return and;
    }

    public boolean matches(Map<String, Object> columns, QueryFilter filter) {
        return matchesValue(columns.get(filter.column()), filter);
    }

    private boolean matchesValue(Object left, QueryFilter filter) {
        return switch (filter.operator()) {
            case EQ -> Objects.equals(left, filter.value());
            case NE -> !Objects.equals(left, filter.value());
            case GT -> compare(left, filter.value()) > 0;
            case GTE -> compare(left, filter.value()) >= 0;
            case LT -> compare(left, filter.value()) < 0;
            case LTE -> compare(left, filter.value()) <= 0;
            case IN -> matchesIn(left, filter.values());
            case CONTAINS -> {
                if (!(left instanceof String stringValue)) yield false;
                Object target = filter.value();
                if (target == null) yield false;
                yield stringValue.contains(target instanceof String s ? s : String.valueOf(target));
            }
            case STARTS_WITH -> {
                if (!(left instanceof String stringValue)) yield false;
                Object target = filter.value();
                if (target == null) yield false;
                yield stringValue.startsWith(target instanceof String s ? s : String.valueOf(target));
            }
        };
    }

    private boolean matchesIn(Object left, List<Object> values) {
        if (values == null || values.isEmpty()) {
            return false;
        }
        if (values instanceof QueryFilter.IndexedInList indexed) {
            return indexed.containsValue(left);
        }
        int size = values.size();
        if (size <= IN_SET_THRESHOLD) {
            for (int i = 0; i < size; i++) {
                if (Objects.equals(values.get(i), left)) {
                    return true;
                }
            }
            return false;
        }
        int slot = System.identityHashCode(values) & IN_CACHE_MASK;
        InLookup cached = inCache.get(slot);
        if (cached != null && cached.source == values) {
            return cached.set.contains(left);
        }
        HashSet<Object> set = HashSet.newHashSet(size);
        for (int i = 0; i < size; i++) {
            set.add(values.get(i));
        }
        inCache.set(slot, new InLookup(values, set));
        return set.contains(left);
    }

    public int compareMaps(Map<String, Object> left, Map<String, Object> right, QuerySort sort) {
        if (sort.direction() == QuerySortDirection.DESC) {
            Map<String, Object> swap = left;
            left = right;
            right = swap;
        }
        return compareSortValues(left.get(sort.column()), right.get(sort.column()));
    }

    public Comparator<Map<String, Object>> comparator(QuerySort sort) {
        return new ColumnComparator(sort);
    }

    private final class ColumnComparator implements Comparator<Map<String, Object>> {
        private final QuerySort sort;

        private ColumnComparator(QuerySort sort) {
            this.sort = Objects.requireNonNull(sort, "sort");
        }

        @Override
        @SuppressWarnings({"rawtypes", "unchecked"})
        public int compare(Map<String, Object> left, Map<String, Object> right) {
            if (sort.direction() == QuerySortDirection.DESC) {
                Map<String, Object> swap = left;
                left = right;
                right = swap;
            }
            Comparable a = comparableValue(left.get(sort.column()));
            Comparable b = comparableValue(right.get(sort.column()));
            if (a == null) return b == null ? 0 : 1;
            return b == null ? -1 : a.compareTo(b);
        }
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private int compare(Object left, Object right) {
        Comparable comparableLeft = comparableValue(left);
        Comparable comparableRight = comparableValue(right);
        if (comparableLeft == null && comparableRight == null) {
            return 0;
        }
        if (comparableLeft == null) {
            return -1;
        }
        if (comparableRight == null) {
            return 1;
        }
        return comparableLeft.compareTo(comparableRight);
    }

    @SuppressWarnings("rawtypes")
    private Comparable comparableValue(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Comparable comparable) {
            return comparable;
        }
        if (value instanceof Collection<?> collection) {
            return collection.size();
        }
        return String.valueOf(value);
    }
}
