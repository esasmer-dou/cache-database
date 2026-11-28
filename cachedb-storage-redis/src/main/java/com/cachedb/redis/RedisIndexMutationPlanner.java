package com.reactor.cachedb.redis;

import com.reactor.cachedb.core.config.QueryIndexConfig;
import com.reactor.cachedb.core.model.EntityMetadata;
import java.util.*;
import redis.clients.jedis.AbstractPipeline;

/** Pure bounded diff; command execution stays on the caller's single pipeline. */
final class RedisIndexMutationPlanner {
    static void apply(AbstractPipeline pipeline, RedisKeyStrategy keys, EntityMetadata<?, ?> metadata,
            QueryIndexConfig config, String id, Map<String,Object> columns, Plan plan,
            Map<String,List<String>> partitions) {
        plan = RedisCompositeIndexes.applySortDiff(pipeline, id, plan,
                config.exactIndexEnabled() && config.rangeIndexEnabled());
        com.reactor.cachedb.core.crypto.EncryptedStorageChecks.validateIndexColumns(metadata, columns);
        com.reactor.cachedb.core.crypto.EncryptedStorageChecks.validateIndexColumns(metadata, plan.prior());
        String namespace = metadata.redisNamespace();
        for (String column : plan.changed()) {
            if (metadata.encryptedColumns().containsKey(column)) {
                if (!metadata.encryptedColumns().get(column).blindIndex()) throw com.reactor.cachedb.core.crypto.EncryptedCodecSupport.invalidValue();
                if (plan.prior().containsKey(column) && config.exactIndexEnabled())
                    pipeline.srem(keys.indexExactKey(namespace, column, RedisIndexKeySpace.encodeKeyPart(plan.prior().get(column))), id);
                if (plan.next().containsKey(column) && config.exactIndexEnabled())
                    pipeline.sadd(keys.indexExactKey(namespace, column, RedisIndexKeySpace.encodeKeyPart(plan.next().get(column))), id);
                continue;
            }
            if (column.equals(RedisQueryIndexManager.PROJECTION_TENANT_MARKER)) {
                String prior = plan.prior().get(column), next = plan.next().get(column);
                if (prior != null) pipeline.srem(keys.indexExactKey(namespace,column,RedisIndexKeySpace.encodeKeyPart(prior)),id);
                if (next != null) pipeline.sadd(keys.indexExactKey(namespace,column,RedisIndexKeySpace.encodeKeyPart(next)),id);
                continue;
            }
            if (column.startsWith(RedisCompositeIndexes.MARKER)) {
                if (config.exactIndexEnabled()) {
                    String prior = plan.prior().get(column), next = plan.next().get(column);
                    if (prior != null) pipeline.srem(prior, id);
                    if (next != null) pipeline.sadd(next, id);
                }
                continue;
            }
            if (plan.prior().containsKey(column)) {
                String old = plan.prior().get(column);
                if (config.exactIndexEnabled()) pipeline.srem(keys.indexExactKey(namespace,column,RedisIndexKeySpace.encodeKeyPart(old)),id);
                stringValue(pipeline,keys,namespace,config,id,column,RedisIndexKeySpace.decodeValue(old),false);
                if (config.rangeIndexEnabled() && RedisScoreSupport.mayHaveScoreIndex(metadata.columnTypes(), column)) {
                    pipeline.zrem(keys.indexSortKey(namespace,column),id);
                }
            }
            if (plan.next().containsKey(column)) {
                Object value = columns.get(column);
                String next = plan.next().get(column);
                if (config.exactIndexEnabled()) pipeline.sadd(keys.indexExactKey(namespace,column,RedisIndexKeySpace.encodeKeyPart(next)),id);
                if (value instanceof String text) stringValue(pipeline,keys,namespace,config,id,column,text,true);
                if (config.rangeIndexEnabled()) {
                    Double score = RedisScoreSupport.toScore(metadata.columnTypes(),column,value);
                    if (score != null) pipeline.zadd(keys.indexSortKey(namespace,column),score,id);
                }
            }
        }
        for (var partition : partitions.entrySet()) {
            for (String sort : partition.getValue()) {
                String column = partition.getKey();
                if (!plan.changed().contains(column) && !plan.changed().contains(sort)) continue;
                if (plan.prior().containsKey(column)) pipeline.zrem(keys.indexPartitionSortKey(namespace,column,
                        RedisIndexKeySpace.encodeKeyPart(plan.prior().get(column)),sort),id);
                Double score = RedisScoreSupport.toScore(metadata.columnTypes(),sort,columns.get(sort));
                if (score != null) pipeline.zadd(keys.indexPartitionSortKey(namespace,column,
                        RedisIndexKeySpace.encodeKeyPart(plan.next().get(column)),sort),score,id);
            }
        }
        pipeline.sadd(keys.indexAllKey(namespace),id);
        String meta = keys.indexMetaKey(namespace,id);
        if (plan.prior().isEmpty()) {
            if (!plan.next().isEmpty()) {
                pipeline.hset(meta, plan.next());
            }
        } else if (plan.next().isEmpty()) {
            pipeline.del(meta);
        } else {
            ArrayList<String> removedFields = null;
            LinkedHashMap<String, String> updatedFields = null;
            for (String col : plan.changed()) {
                if (plan.next().containsKey(col)) {
                    if (updatedFields == null) updatedFields = LinkedHashMap.newLinkedHashMap(plan.changed().size());
                    updatedFields.put(col, plan.next().get(col));
                } else if (plan.prior().containsKey(col)) {
                    if (removedFields == null) removedFields = new ArrayList<>();
                    removedFields.add(col);
                }
            }
            if (removedFields != null) {
                pipeline.hdel(meta, removedFields.toArray(String[]::new));
            }
            if (updatedFields != null) {
                pipeline.hset(meta, updatedFields);
            }
        }
    }

    static void stringValue(AbstractPipeline pipeline, RedisKeyStrategy keys, String namespace,
            QueryIndexConfig config, String id, String column, String value, boolean add) {
        stringKeys(keys, namespace, config, column, value, key -> {
            if (add) pipeline.sadd(key, id); else pipeline.srem(key, id);
        });
    }

    /** Shared pure key expansion for ordinary diffs and fenced purge; never parse stored key suffixes. */
    static void stringKeys(RedisKeyStrategy keys, String namespace, QueryIndexConfig config,
            String column, String value, java.util.function.Consumer<String> consumer) {
        if (value == null) return;
        String normalized = RedisIndexKeySpace.normalizeText(value);
        if (config.prefixIndexEnabled() && !normalized.isBlank()) {
            int length = Math.min(config.prefixMaxLength(),normalized.length());
            for (int i=1; i<=length; i++) {
                String key = keys.indexPrefixKey(namespace,column,RedisIndexKeySpace.encodeKeyPart(normalized.substring(0,i)));
                consumer.accept(key);
            }
        }
        if (config.textIndexEnabled()) {
            for (String token : RedisIndexKeySpace.tokenize(value,config)) {
                String key = keys.indexTokenKey(namespace,column,RedisIndexKeySpace.encodeKeyPart(token));
                consumer.accept(key);
            }
        }
    }
    record Plan(Map<String, String> prior, Map<String, String> next, Set<String> changed) {
        boolean unchanged() { return changed.isEmpty(); }
    }

    static Plan plan(Map<String, String> prior, Map<String, String> next, boolean force) {
        if (prior == null) prior = Map.of();
        if (prior.size() > com.reactor.cachedb.core.codec.LengthPrefixedPayloadCodec.MAX_FIELDS
                || next.size() > com.reactor.cachedb.core.codec.LengthPrefixedPayloadCodec.MAX_FIELDS)
            throw new IllegalArgumentException("Too many index fields; maximum is "
                    + com.reactor.cachedb.core.codec.LengthPrefixedPayloadCodec.MAX_FIELDS);
        Set<String> changed = new LinkedHashSet<>();
        for (String column : prior.keySet())
            if (force || !next.containsKey(column) || !Objects.equals(prior.get(column), next.get(column))) changed.add(column);
        for (String column : next.keySet())
            if (force || !prior.containsKey(column) || !Objects.equals(prior.get(column), next.get(column))) changed.add(column);
        return new Plan(prior, next, Collections.unmodifiableSet(changed));
    }
}
