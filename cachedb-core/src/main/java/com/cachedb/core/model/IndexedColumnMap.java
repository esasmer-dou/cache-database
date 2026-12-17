package com.reactor.cachedb.core.model;

import java.util.List;

/**
 * Optional fast-access view implemented by ordinal-backed column maps (such as compact
 * write-behind stream rows) exposing precomputed schema-ordered column names, a layout identity
 * token for O(1) shape checks, and O(1) ordinal value access without hashing or entry allocations.
 */
public interface IndexedColumnMap {
    List<String> columnNames();

    Object layoutToken();

    String valueAt(int ordinal);

    boolean hasExtraColumns();
}
