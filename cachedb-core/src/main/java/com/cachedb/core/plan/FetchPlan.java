package com.reactor.cachedb.core.plan;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

public final class FetchPlan {

    private static final FetchPlan EMPTY = new FetchPlan(Set.of(), Map.of(), true);

    private final Set<String> includes;
    private final Map<String, Integer> relationLimits;

    private FetchPlan(Set<String> includes, Map<String, Integer> relationLimits) {
        this.includes = Collections.unmodifiableSet(includes);
        this.relationLimits = Collections.unmodifiableMap(relationLimits);
    }

    private FetchPlan(Set<String> immutableIncludes, Map<String, Integer> immutableLimits, boolean preImmutable) {
        this.includes = immutableIncludes;
        this.relationLimits = immutableLimits;
    }

    public static FetchPlan empty() {
        return EMPTY;
    }

    public static FetchPlan of(String... relations) {
        if (relations == null || relations.length == 0) {
            return EMPTY;
        }
        LinkedHashSet<String> includes = null;
        for (String relation : relations) {
            if (relation == null) {
                continue;
            }
            String normalized = relation.trim();
            if (!normalized.isEmpty()) {
                if (includes == null) {
                    includes = LinkedHashSet.newLinkedHashSet(relations.length);
                }
                includes.add(normalized);
            }
        }
        return includes == null ? EMPTY : new FetchPlan(includes, Map.of());
    }

    public Set<String> includes() {
        return includes;
    }

    public Map<String, Integer> relationLimits() {
        return relationLimits;
    }

    public boolean includes(String relationName) {
        if (relationName == null || includes.isEmpty()) {
            return false;
        }
        if (includes.contains(relationName)) {
            return true;
        }
        int len = relationName.length();
        for (String candidate : includes) {
            if (candidate != null
                    && candidate.length() > len
                    && candidate.charAt(len) == '.'
                    && candidate.startsWith(relationName)) {
                return true;
            }
        }
        return false;
    }

    public boolean hasRelationLimit(String relationName) {
        return !relationLimits.isEmpty() && relationLimits.containsKey(relationName);
    }

    public int relationLimit(String relationName) {
        return relationLimits.isEmpty() ? Integer.MAX_VALUE : relationLimits.getOrDefault(relationName, Integer.MAX_VALUE);
    }

    public FetchPlan withRelationLimit(String relationName, int limit) {
        if (relationName == null || relationName.isBlank()) {
            return this;
        }
        String normalized = relationName.trim();
        if (normalized.isEmpty()) {
            return this;
        }
        LinkedHashSet<String> updatedIncludes = new LinkedHashSet<>(includes);
        updatedIncludes.add(normalized);
        LinkedHashMap<String, Integer> updatedLimits = new LinkedHashMap<>(relationLimits);
        updatedLimits.put(normalized, Math.max(1, limit));
        return new FetchPlan(updatedIncludes, updatedLimits);
    }

    public FetchPlan nestedUnder(String relationName) {
        if (includes.isEmpty() && relationLimits.isEmpty()) {
            return EMPTY;
        }
        int prefixLen = relationName.length();
        LinkedHashSet<String> nested = null;
        for (String candidate : includes) {
            if (candidate != null
                    && candidate.length() > prefixLen + 1
                    && candidate.charAt(prefixLen) == '.'
                    && candidate.startsWith(relationName)) {
                String tail = candidate.substring(prefixLen + 1);
                if (!tail.isBlank()) {
                    if (nested == null) nested = new LinkedHashSet<>();
                    nested.add(tail);
                }
            }
        }
        LinkedHashMap<String, Integer> nestedLimits = null;
        if (!relationLimits.isEmpty()) {
            for (Map.Entry<String, Integer> entry : relationLimits.entrySet()) {
                String k = entry.getKey();
                if (k != null
                        && k.length() > prefixLen + 1
                        && k.charAt(prefixLen) == '.'
                        && k.startsWith(relationName)) {
                    if (nestedLimits == null) nestedLimits = new LinkedHashMap<>();
                    nestedLimits.put(k.substring(prefixLen + 1), entry.getValue());
                }
            }
        }
        if (nested == null && nestedLimits == null) {
            return EMPTY;
        }
        return new FetchPlan(
                nested == null ? Set.of() : nested,
                nestedLimits == null ? Map.of() : nestedLimits);
    }

    public int maxDepth() {
        if (includes.isEmpty()) {
            return 0;
        }
        int max = 0;
        for (String candidate : includes) {
            if (candidate != null) {
                int depth = relationDepth(candidate);
                if (depth > max) {
                    max = depth;
                }
            }
        }
        return max;
    }

    public boolean exceedsDepth(int maxDepth) {
        return maxDepth > 0 && maxDepth() > maxDepth;
    }

    public static int relationDepth(String relationPath) {
        if (relationPath == null || relationPath.isEmpty()) {
            return 0;
        }
        int len = relationPath.length();
        int count = 0;
        int start = 0;
        while (start < len) {
            int dot = relationPath.indexOf('.', start);
            int end = dot < 0 ? len : dot;
            for (int i = start; i < end; i++) {
                if (!Character.isWhitespace(relationPath.charAt(i))) {
                    count++;
                    break;
                }
            }
            if (dot < 0) {
                break;
            }
            start = dot + 1;
        }
        return count;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof FetchPlan that)) return false;
        return includes.equals(that.includes) && relationLimits.equals(that.relationLimits);
    }

    @Override
    public int hashCode() {
        return 31 * includes.hashCode() + relationLimits.hashCode();
    }
}
