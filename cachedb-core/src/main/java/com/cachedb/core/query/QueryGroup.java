package com.reactor.cachedb.core.query;

import java.util.ArrayList;
import java.util.List;

public record QueryGroup(
        QueryGroupOperator operator,
        List<QueryNode> nodes
) implements QueryNode {

    public static final QueryGroup EMPTY_AND = new QueryGroup(QueryGroupOperator.AND, List.of());

    public QueryGroup {
        nodes = List.copyOf(nodes);
    }

    public static QueryGroup empty() {
        return EMPTY_AND;
    }

    public static QueryGroup and(QueryNode... nodes) {
        if (nodes == null || nodes.length == 0) {
            return EMPTY_AND;
        }
        return new QueryGroup(QueryGroupOperator.AND, List.of(nodes));
    }

    public static QueryGroup or(QueryNode... nodes) {
        return new QueryGroup(QueryGroupOperator.OR, List.of(nodes));
    }

    public List<QueryFilter> flattenFilters() {
        ArrayList<QueryFilter> filters = new ArrayList<>();
        for (QueryNode node : nodes) {
            if (node instanceof QueryFilter filter) {
                filters.add(filter);
                continue;
            }
            if (node instanceof QueryGroup group) {
                filters.addAll(group.flattenFilters());
            }
        }
        return List.copyOf(filters);
    }
}
