package com.reactor.cachedb.core.model;

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;

/**
 * Zero-copy, read-only {@link Map} view over a compiled entity using {@link EntityCodec#directColumnAccess()}.
 *
 * <p>Eliminates eager {@code LinkedHashMap} table and {@code HashMap.Node} allocations on
 * {@code save()}, {@code saveAll()}, {@code hydrateWarmBatch()}, hot-policy evaluation, and indexing.
 */
public final class DirectEntityColumnMap<T> extends AbstractMap<String, Object> {
    private final T entity;
    private final List<String> columns;
    private final Map<String, String> columnTypes;
    private final EntityCodec<T> codec;
    private final boolean ordinalAccess;
    private Set<Entry<String, Object>> entrySetView;

    public DirectEntityColumnMap(T entity, EntityMetadata<T, ?> metadata, EntityCodec<T> codec) {
        this.entity = Objects.requireNonNull(entity, "entity");
        Objects.requireNonNull(metadata, "metadata");
        this.columns = metadata.columns();
        this.columnTypes = metadata.columnTypes();
        this.codec = Objects.requireNonNull(codec, "codec");
        this.ordinalAccess = codec.ordinalColumnAccess();
    }

    public static <T> Map<String, Object> viewOrColumns(
            T entity, EntityMetadata<T, ?> metadata, EntityCodec<T> codec) {
        if (codec.directColumnAccess()) {
            return new DirectEntityColumnMap<>(entity, metadata, codec);
        }
        return codec.toColumns(entity);
    }

    @Override
    public int size() {
        return columns.size();
    }

    @Override
    public boolean isEmpty() {
        return columns.isEmpty();
    }

    @Override
    public boolean containsKey(Object key) {
        if (!(key instanceof String name)) {
            return false;
        }
        if (columnTypes != null && !columnTypes.isEmpty()) {
            return columnTypes.containsKey(name);
        }
        return columns.contains(name);
    }

    public boolean hasOrdinalAccess() {
        return ordinalAccess;
    }

    public List<String> columnNames() {
        return columns;
    }

    public Object valueAt(int ordinal) {
        return ordinalAccess
                ? codec.entityColumnValueAt(entity, ordinal)
                : codec.entityColumnValue(entity, columns.get(ordinal));
    }

    @Override
    public Object get(Object key) {
        if (!(key instanceof String name)) {
            return null;
        }
        return codec.entityColumnValue(entity, name);
    }

    @Override
    public void forEach(BiConsumer<? super String, ? super Object> action) {
        Objects.requireNonNull(action, "action");
        if (ordinalAccess) {
            for (int i = 0, n = columns.size(); i < n; i++) {
                action.accept(columns.get(i), codec.entityColumnValueAt(entity, i));
            }
            return;
        }
        for (int i = 0, n = columns.size(); i < n; i++) {
            String col = columns.get(i);
            action.accept(col, codec.entityColumnValue(entity, col));
        }
    }

    @Override
    public Set<Entry<String, Object>> entrySet() {
        Set<Entry<String, Object>> view = entrySetView;
        if (view == null) {
            view = new AbstractSet<>() {
                @Override
                public Iterator<Entry<String, Object>> iterator() {
                    return new Iterator<>() {
                        private int index;

                        @Override
                        public boolean hasNext() {
                            return index < columns.size();
                        }

                        @Override
                        public Entry<String, Object> next() {
                            if (index >= columns.size()) {
                                throw new NoSuchElementException();
                            }
                            int i = index++;
                            String col = columns.get(i);
                            Object val = ordinalAccess
                                    ? codec.entityColumnValueAt(entity, i)
                                    : codec.entityColumnValue(entity, col);
                            return new SimpleImmutableEntry<>(col, val);
                        }
                    };
                }

                @Override
                public int size() {
                    return columns.size();
                }
            };
            entrySetView = view;
        }
        return view;
    }
}
