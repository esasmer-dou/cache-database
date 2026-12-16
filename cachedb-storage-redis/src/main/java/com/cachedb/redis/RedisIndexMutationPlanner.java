package com.reactor.cachedb.redis;

import com.reactor.cachedb.core.config.QueryIndexConfig;
import com.reactor.cachedb.core.model.EntityMetadata;
import java.util.*;
import redis.clients.jedis.AbstractPipeline;

/** Pure bounded diff; command execution stays on the caller's single pipeline. */
final class RedisIndexMutationPlanner {
    static void applyBatch(
            AbstractPipeline pipeline,
            RedisKeyStrategy keys,
            EntityMetadata<?, ?> metadata,
            QueryIndexConfig config,
            List<String> ids,
            List<Map<String, Object>> columnsList,
            List<Plan> plans,
            Map<String, List<String>> partitions) {
        int changedCount = 0;
        int singleIdx = -1;
        for (int i = 0, n = plans.size(); i < n; i++) {
            if (!plans.get(i).unchanged()) {
                changedCount++;
                singleIdx = i;
            }
        }
        if (changedCount == 0) {
            return;
        }
        if (changedCount == 1) {
            apply(pipeline, keys, metadata, config, ids.get(singleIdx),
                    columnsList.get(singleIdx), plans.get(singleIdx), partitions);
            return;
        }

        String namespace = metadata.redisNamespace();
        boolean compositeSortEnabled = config.exactIndexEnabled() && config.rangeIndexEnabled();
        LinkedHashMap<String, ArrayList<String>> sremByKey = null;
        LinkedHashMap<String, ArrayList<String>> saddByKey = null;
        LinkedHashMap<String, ArrayList<String>> zremByKey = null;
        LinkedHashMap<String, LinkedHashMap<String, Double>> zaddByKey = null;
        ArrayList<String> allSetAdds = null;
        ArrayList<Integer> metaIndices = new ArrayList<>(changedCount);
        ArrayList<Plan> effectivePlans = new ArrayList<>(changedCount);

        for (int i = 0, n = plans.size(); i < n; i++) {
            Plan rawPlan = plans.get(i);
            if (rawPlan.unchanged()) {
                continue;
            }
            String id = ids.get(i);
            Map<String, Object> columns = columnsList.get(i);
            Plan plan = RedisCompositeIndexes.applySortDiff(pipeline, id, rawPlan, compositeSortEnabled);
            com.reactor.cachedb.core.crypto.EncryptedStorageChecks.validateIndexColumns(metadata, columns);
            com.reactor.cachedb.core.crypto.EncryptedStorageChecks.validateIndexColumns(metadata, plan.prior());
            metaIndices.add(i);
            effectivePlans.add(plan);

            for (String column : plan.changed()) {
                if (metadata.encryptedColumns().containsKey(column)) {
                    if (!metadata.encryptedColumns().get(column).blindIndex()) {
                        throw com.reactor.cachedb.core.crypto.EncryptedCodecSupport.invalidValue();
                    }
                    if (plan.prior().containsKey(column) && config.exactIndexEnabled()) {
                        String k = keys.indexExactKey(namespace, column, RedisIndexKeySpace.encodeKeyPart(plan.prior().get(column)));
                        sremByKey = addSetMember(sremByKey, k, id);
                    }
                    if (plan.next().containsKey(column) && config.exactIndexEnabled()) {
                        String k = keys.indexExactKey(namespace, column, RedisIndexKeySpace.encodeKeyPart(plan.next().get(column)));
                        saddByKey = addSetMember(saddByKey, k, id);
                    }
                    continue;
                }
                if (column.equals(RedisQueryIndexManager.PROJECTION_TENANT_MARKER)) {
                    String prior = plan.prior().get(column), next = plan.next().get(column);
                    if (prior != null) {
                        sremByKey = addSetMember(sremByKey, keys.indexExactKey(namespace, column, RedisIndexKeySpace.encodeKeyPart(prior)), id);
                    }
                    if (next != null) {
                        saddByKey = addSetMember(saddByKey, keys.indexExactKey(namespace, column, RedisIndexKeySpace.encodeKeyPart(next)), id);
                    }
                    continue;
                }
                if (column.startsWith(RedisCompositeIndexes.MARKER)) {
                    if (config.exactIndexEnabled()) {
                        String prior = plan.prior().get(column), next = plan.next().get(column);
                        if (prior != null) sremByKey = addSetMember(sremByKey, prior, id);
                        if (next != null) saddByKey = addSetMember(saddByKey, next, id);
                    }
                    continue;
                }
                boolean hasPrior = plan.prior().containsKey(column);
                boolean hasNext = plan.next().containsKey(column);
                boolean stringColumn = RedisScoreSupport.isStringColumn(metadata.columnTypes(), column);
                boolean scoreEligible = config.rangeIndexEnabled()
                        && RedisScoreSupport.mayHaveScoreIndex(metadata.columnTypes(), column);
                String oldSerialized = hasPrior ? plan.prior().get(column) : null;
                Object nextValue = hasNext ? columns.get(column) : null;
                String nextSerialized = hasNext ? plan.next().get(column) : null;

                if (hasPrior) {
                    if (config.exactIndexEnabled()) {
                        sremByKey = addSetMember(sremByKey,
                                keys.indexExactKey(namespace, column, RedisIndexKeySpace.encodeKeyPart(oldSerialized)), id);
                    }
                    if (scoreEligible) {
                        zremByKey = addSetMember(zremByKey, keys.indexSortKey(namespace, column), id);
                    }
                }
                if (hasNext) {
                    if (config.exactIndexEnabled()) {
                        saddByKey = addSetMember(saddByKey,
                                keys.indexExactKey(namespace, column, RedisIndexKeySpace.encodeKeyPart(nextSerialized)), id);
                    }
                    if (scoreEligible) {
                        Double score = RedisScoreSupport.toScore(metadata.columnTypes(), column, nextValue);
                        if (score != null) {
                            zaddByKey = addZsetMember(zaddByKey, keys.indexSortKey(namespace, column), id, score);
                        }
                    }
                }
                if (stringColumn && (config.prefixIndexEnabled() || config.textIndexEnabled())) {
                    String oldText = hasPrior ? RedisIndexKeySpace.decodeValue(oldSerialized) : null;
                    String nextText = (hasNext && nextValue instanceof String text) ? text : null;
                    if (!plan.forced() && oldText != null && nextText != null) {
                        if (sremByKey == null) sremByKey = new LinkedHashMap<>();
                        if (saddByKey == null) saddByKey = new LinkedHashMap<>();
                        collectStringKeyDiff(sremByKey, saddByKey, keys, namespace, config, id, column, oldText, nextText);
                    } else {
                        if (oldText != null) {
                            if (sremByKey == null) sremByKey = new LinkedHashMap<>();
                            LinkedHashMap<String, ArrayList<String>> target = sremByKey;
                            stringKeys(keys, namespace, config, column, oldText, k -> addSetMember(target, k, id));
                        }
                        if (nextText != null) {
                            if (saddByKey == null) saddByKey = new LinkedHashMap<>();
                            LinkedHashMap<String, ArrayList<String>> target = saddByKey;
                            stringKeys(keys, namespace, config, column, nextText, k -> addSetMember(target, k, id));
                        }
                    }
                }
            }
            for (var partition : partitions.entrySet()) {
                for (String sort : partition.getValue()) {
                    String column = partition.getKey();
                    if (!plan.changed().contains(column) && !plan.changed().contains(sort)) continue;
                    if (plan.prior().containsKey(column)) {
                        zremByKey = addSetMember(zremByKey, keys.indexPartitionSortKey(namespace, column,
                                RedisIndexKeySpace.encodeKeyPart(plan.prior().get(column)), sort), id);
                    }
                    Double score = RedisScoreSupport.toScore(metadata.columnTypes(), sort, columns.get(sort));
                    if (score != null) {
                        zaddByKey = addZsetMember(zaddByKey, keys.indexPartitionSortKey(namespace, column,
                                RedisIndexKeySpace.encodeKeyPart(plan.next().get(column)), sort), id, score);
                    }
                }
            }
            if (plan.prior().isEmpty() || plan.forced()) {
                if (allSetAdds == null) allSetAdds = new ArrayList<>(changedCount);
                allSetAdds.add(id);
            }
        }

        // Flush key-grouped set/zset mutations: 1 variadic command per unique Redis key!
        if (sremByKey != null) {
            for (var entry : sremByKey.entrySet()) {
                ArrayList<String> members = entry.getValue();
                if (!members.isEmpty()) {
                    pipeline.srem(entry.getKey(), members.toArray(String[]::new));
                }
            }
        }
        if (zremByKey != null) {
            for (var entry : zremByKey.entrySet()) {
                ArrayList<String> members = entry.getValue();
                if (!members.isEmpty()) {
                    pipeline.zrem(entry.getKey(), members.toArray(String[]::new));
                }
            }
        }
        if (saddByKey != null) {
            for (var entry : saddByKey.entrySet()) {
                ArrayList<String> members = entry.getValue();
                if (!members.isEmpty()) {
                    pipeline.sadd(entry.getKey(), members.toArray(String[]::new));
                }
            }
        }
        if (zaddByKey != null) {
            for (var entry : zaddByKey.entrySet()) {
                if (!entry.getValue().isEmpty()) {
                    pipeline.zadd(entry.getKey(), entry.getValue());
                }
            }
        }
        if (allSetAdds != null && !allSetAdds.isEmpty()) {
            pipeline.sadd(keys.indexAllKey(namespace), allSetAdds.toArray(String[]::new));
        }

        // Emit per-row index:meta:<id> hash mutations
        for (int idx = 0; idx < metaIndices.size(); idx++) {
            String id = ids.get(metaIndices.get(idx));
            Plan plan = effectivePlans.get(idx);
            appendMetaMutation(pipeline, keys.indexMetaKey(namespace, id), plan);
        }
    }

    private static LinkedHashMap<String, ArrayList<String>> addSetMember(
            LinkedHashMap<String, ArrayList<String>> map, String key, String member) {
        if (map == null) {
            map = new LinkedHashMap<>();
        }
        map.computeIfAbsent(key, ignored -> new ArrayList<>(4)).add(member);
        return map;
    }

    private static LinkedHashMap<String, LinkedHashMap<String, Double>> addZsetMember(
            LinkedHashMap<String, LinkedHashMap<String, Double>> map, String key, String member, Double score) {
        if (map == null) {
            map = new LinkedHashMap<>();
        }
        map.computeIfAbsent(key, ignored -> new LinkedHashMap<>(8)).put(member, score);
        return map;
    }

    private static void collectStringKeyDiff(
            LinkedHashMap<String, ArrayList<String>> sremByKey,
            LinkedHashMap<String, ArrayList<String>> saddByKey,
            RedisKeyStrategy keys,
            String namespace,
            QueryIndexConfig config,
            String id,
            String column,
            String oldText,
            String nextText) {
        String oldNorm = RedisIndexKeySpace.normalizeText(oldText);
        String nextNorm = RedisIndexKeySpace.normalizeText(nextText);
        if (oldNorm.equals(nextNorm)) {
            return;
        }
        if (config.prefixIndexEnabled()) {
            int maxLen = config.prefixMaxLength();
            int oldLen = oldNorm.isBlank() ? 0 : Math.min(maxLen, oldNorm.length());
            int nextLen = nextNorm.isBlank() ? 0 : Math.min(maxLen, nextNorm.length());
            int shared = 0;
            int minLen = Math.min(oldLen, nextLen);
            while (shared < minLen && oldNorm.charAt(shared) == nextNorm.charAt(shared)) {
                shared++;
            }
            for (int i = shared + 1; i <= oldLen; i++) {
                addSetMember(sremByKey, keys.indexPrefixKey(namespace, column, RedisIndexKeySpace.encodeKeyPart(oldNorm.substring(0, i))), id);
            }
            for (int i = shared + 1; i <= nextLen; i++) {
                addSetMember(saddByKey, keys.indexPrefixKey(namespace, column, RedisIndexKeySpace.encodeKeyPart(nextNorm.substring(0, i))), id);
            }
        }
        if (config.textIndexEnabled()) {
            List<String> oldTokens = RedisIndexKeySpace.tokenize(oldText, config);
            List<String> nextTokens = RedisIndexKeySpace.tokenize(nextText, config);
            if (oldTokens.equals(nextTokens)) {
                return;
            }
            Set<String> nextSet = nextTokens.size() <= 4 ? null : HashSet.newHashSet(nextTokens.size());
            if (nextSet != null) nextSet.addAll(nextTokens);
            for (int i = 0; i < oldTokens.size(); i++) {
                String tok = oldTokens.get(i);
                boolean kept = nextSet != null ? nextSet.contains(tok) : nextTokens.contains(tok);
                if (!kept) {
                    addSetMember(sremByKey, keys.indexTokenKey(namespace, column, RedisIndexKeySpace.encodeKeyPart(tok)), id);
                }
            }
            Set<String> oldSet = oldTokens.size() <= 4 ? null : HashSet.newHashSet(oldTokens.size());
            if (oldSet != null) oldSet.addAll(oldTokens);
            for (int i = 0; i < nextTokens.size(); i++) {
                String tok = nextTokens.get(i);
                boolean existed = oldSet != null ? oldSet.contains(tok) : oldTokens.contains(tok);
                if (!existed) {
                    addSetMember(saddByKey, keys.indexTokenKey(namespace, column, RedisIndexKeySpace.encodeKeyPart(tok)), id);
                }
            }
        }
    }

    private static void appendMetaMutation(AbstractPipeline pipeline, String meta, Plan plan) {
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
            boolean hasPrior = plan.prior().containsKey(column);
            boolean hasNext = plan.next().containsKey(column);
            boolean stringColumn = RedisScoreSupport.isStringColumn(metadata.columnTypes(), column);
            boolean scoreEligible = config.rangeIndexEnabled()
                    && RedisScoreSupport.mayHaveScoreIndex(metadata.columnTypes(), column);
            String oldSerialized = hasPrior ? plan.prior().get(column) : null;
            Object nextValue = hasNext ? columns.get(column) : null;
            String nextSerialized = hasNext ? plan.next().get(column) : null;

            if (hasPrior) {
                if (config.exactIndexEnabled()) {
                    pipeline.srem(keys.indexExactKey(namespace, column, RedisIndexKeySpace.encodeKeyPart(oldSerialized)), id);
                }
                if (scoreEligible) {
                    pipeline.zrem(keys.indexSortKey(namespace, column), id);
                }
            }
            if (hasNext) {
                if (config.exactIndexEnabled()) {
                    pipeline.sadd(keys.indexExactKey(namespace, column, RedisIndexKeySpace.encodeKeyPart(nextSerialized)), id);
                }
                if (scoreEligible) {
                    Double score = RedisScoreSupport.toScore(metadata.columnTypes(), column, nextValue);
                    if (score != null) pipeline.zadd(keys.indexSortKey(namespace, column), score, id);
                }
            }
            if (stringColumn && (config.prefixIndexEnabled() || config.textIndexEnabled())) {
                String oldText = hasPrior ? RedisIndexKeySpace.decodeValue(oldSerialized) : null;
                String nextText = (hasNext && nextValue instanceof String text) ? text : null;
                if (!plan.forced() && oldText != null && nextText != null) {
                    applyStringKeyDiff(pipeline, keys, namespace, config, id, column, oldText, nextText);
                } else {
                    if (oldText != null) {
                        stringValue(pipeline, keys, namespace, config, id, column, oldText, false);
                    }
                    if (nextText != null) {
                        stringValue(pipeline, keys, namespace, config, id, column, nextText, true);
                    }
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
        if (plan.prior().isEmpty() || plan.forced()) {
            pipeline.sadd(keys.indexAllKey(namespace), id);
        }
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

    private static void applyStringKeyDiff(
            AbstractPipeline pipeline,
            RedisKeyStrategy keys,
            String namespace,
            QueryIndexConfig config,
            String id,
            String column,
            String oldText,
            String nextText) {
        String oldNorm = RedisIndexKeySpace.normalizeText(oldText);
        String nextNorm = RedisIndexKeySpace.normalizeText(nextText);
        if (oldNorm.equals(nextNorm)) {
            return;
        }
        if (config.prefixIndexEnabled()) {
            int maxLen = config.prefixMaxLength();
            int oldLen = oldNorm.isBlank() ? 0 : Math.min(maxLen, oldNorm.length());
            int nextLen = nextNorm.isBlank() ? 0 : Math.min(maxLen, nextNorm.length());
            int shared = 0;
            int minLen = Math.min(oldLen, nextLen);
            while (shared < minLen && oldNorm.charAt(shared) == nextNorm.charAt(shared)) {
                shared++;
            }
            for (int i = shared + 1; i <= oldLen; i++) {
                pipeline.srem(keys.indexPrefixKey(namespace, column, RedisIndexKeySpace.encodeKeyPart(oldNorm.substring(0, i))), id);
            }
            for (int i = shared + 1; i <= nextLen; i++) {
                pipeline.sadd(keys.indexPrefixKey(namespace, column, RedisIndexKeySpace.encodeKeyPart(nextNorm.substring(0, i))), id);
            }
        }
        if (config.textIndexEnabled()) {
            List<String> oldTokens = RedisIndexKeySpace.tokenize(oldText, config);
            List<String> nextTokens = RedisIndexKeySpace.tokenize(nextText, config);
            if (oldTokens.equals(nextTokens)) {
                return;
            }
            Set<String> nextSet = nextTokens.size() <= 4 ? null : HashSet.newHashSet(nextTokens.size());
            if (nextSet != null) nextSet.addAll(nextTokens);
            for (int i = 0; i < oldTokens.size(); i++) {
                String tok = oldTokens.get(i);
                boolean kept = nextSet != null ? nextSet.contains(tok) : nextTokens.contains(tok);
                if (!kept) {
                    pipeline.srem(keys.indexTokenKey(namespace, column, RedisIndexKeySpace.encodeKeyPart(tok)), id);
                }
            }
            Set<String> oldSet = oldTokens.size() <= 4 ? null : HashSet.newHashSet(oldTokens.size());
            if (oldSet != null) oldSet.addAll(oldTokens);
            for (int i = 0; i < nextTokens.size(); i++) {
                String tok = nextTokens.get(i);
                boolean existed = oldSet != null ? oldSet.contains(tok) : oldTokens.contains(tok);
                if (!existed) {
                    pipeline.sadd(keys.indexTokenKey(namespace, column, RedisIndexKeySpace.encodeKeyPart(tok)), id);
                }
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
    record Plan(Map<String, String> prior, Map<String, String> next, Set<String> changed, boolean forced) {
        Plan(Map<String, String> prior, Map<String, String> next, Set<String> changed) {
            this(prior, next, changed, false);
        }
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
        return new Plan(prior, next, Collections.unmodifiableSet(changed), force);
    }
}
