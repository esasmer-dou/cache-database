package com.reactor.cachedb.core.query;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** Bounded deterministic grouping shared by live storage and the consumer test kit. */
public final class FacetAccumulator {
    public static final int MAX_GROUPS = 256;
    private final HashMap<String, AggregateResult.Accumulator> groups = HashMap.newHashMap(32);
    private HashMap<Object, AggregateResult.Accumulator> rawKeyCache;
    private int rows;
    public void add(Object key, Object value, boolean countField) {
        if (++rows > 100_000) throw new IllegalStateException("Facet candidate limit exceeded: max 100000");
        if (key == null) return;
        var accumulator = accumulator(key);
        if (!countField || value != null) accumulator.add(countField ? null : value);
    }
    public void addCount(Object key, long count) {
        if (count < 1 || count > 100_000 - rows)
            throw new IllegalStateException("Facet count exceeds remaining candidate budget");
        rows += (int) count;
        if (key != null) accumulator(key).addCount(count);
    }
    private AggregateResult.Accumulator accumulator(Object key) {
        if (key instanceof String group) {
            var accumulator = groups.get(group);
            if (accumulator != null) {
                return accumulator;
            }
            if (group.length() > 4096) throw new IllegalArgumentException("Facet group key exceeds 4096 characters");
            if (groups.size() == MAX_GROUPS) throw new IllegalStateException("Facet group limit exceeded: max 256");
            groups.put(group, accumulator = new AggregateResult.Accumulator());
            return accumulator;
        }
        boolean cacheable = key instanceof Number || key instanceof Enum<?> || key instanceof Boolean || key instanceof UUID;
        if (cacheable && rawKeyCache != null) {
            var cached = rawKeyCache.get(key);
            if (cached != null) {
                return cached;
            }
        }
        String group = key.toString();
        if (group.length() > 4096) throw new IllegalArgumentException("Facet group key exceeds 4096 characters");
        var accumulator = groups.get(group);
        if (accumulator == null) {
            if (groups.size() == MAX_GROUPS) throw new IllegalStateException("Facet group limit exceeded: max 256");
            groups.put(group, accumulator = new AggregateResult.Accumulator());
        }
        if (cacheable) {
            if (rawKeyCache == null) {
                rawKeyCache = HashMap.newHashMap(32);
            }
            if (rawKeyCache.size() < MAX_GROUPS * 2) {
                rawKeyCache.put(key, accumulator);
            }
        }
        return accumulator;
    }
    public Map<String, AggregateResult> result() {
        if (groups.isEmpty()) {
            return Collections.emptyMap();
        }
        String[] sortedKeys = groups.keySet().toArray(String[]::new);
        Arrays.sort(sortedKeys);
        var result = LinkedHashMap.<String, AggregateResult>newLinkedHashMap(sortedKeys.length);
        for (String key : sortedKeys) {
            result.put(key, groups.get(key).result());
        }
        return Collections.unmodifiableMap(result);
    }
}
