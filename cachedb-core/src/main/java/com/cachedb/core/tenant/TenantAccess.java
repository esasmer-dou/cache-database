package com.reactor.cachedb.core.tenant;

import com.reactor.cachedb.core.model.EntityMetadata;
import com.reactor.cachedb.core.query.*;
import com.reactor.cachedb.core.exception.CacheTenantAccessDeniedException;

/** Shared predicate/read guards; Redis additionally checks ownership during atomic mutation. */
public final class TenantAccess {
    private TenantAccess() {}
    public static String active(EntityMetadata<?, ?> metadata) {
        if (metadata.tenantFieldName() == null) return null;
        return CacheTenantContext.resolveActiveTenantOrThrow(metadata.entityName());
    }
    public static <T> void verify(EntityMetadata<T, ?> metadata, T entity) {
        String tenant = active(metadata);
        if (tenant != null && !tenant.equals(metadata.extractTenantId(entity)))
            throw new CacheTenantAccessDeniedException(metadata.entityName());
    }
    public static QuerySpec scoped(EntityMetadata<?, ?> metadata, QuerySpec query) {
        String tenant = active(metadata);
        if (tenant == null) return query;
        String tenantColumn = metadata.tenantFieldName();
        if (query == null) {
            return QuerySpec.ofRootNode(QueryFilter.eq(tenantColumn, tenant), java.util.List.of(), 100, 0);
        }
        for (QueryFilter filter : query.filters()) {
            if (filter.column().equals(tenantColumn)
                    && (filter.operator() != QueryOperator.EQ || !tenant.equals(filter.value()))) {
                throw new CacheTenantAccessDeniedException(metadata.entityName());
            }
        }
        // Idempotent fast path: if conjunctive AND root already pins tenantColumn = tenant, avoid duplicate filters & allocations.
        if (containsPinnedTenantFilter(query.rootGroup(), tenantColumn, tenant)) {
            return query;
        }
        return query.and(QueryFilter.eq(tenantColumn, tenant));
    }

    private static boolean containsPinnedTenantFilter(QueryGroup group, String tenantColumn, String tenant) {
        if (group == null || group.operator() != QueryGroupOperator.AND) {
            return false;
        }
        var nodes = group.nodes();
        for (int i = 0, len = nodes.size(); i < len; i++) {
            QueryNode node = nodes.get(i);
            if (node instanceof QueryFilter f
                    && f.operator() == QueryOperator.EQ
                    && f.column().equals(tenantColumn)
                    && tenant.equals(f.value())) {
                return true;
            }
            if (node instanceof QueryGroup child
                    && child.operator() == QueryGroupOperator.AND
                    && containsPinnedTenantFilter(child, tenantColumn, tenant)) {
                return true;
            }
        }
        return false;
    }
}
