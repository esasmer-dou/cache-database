package com.reactor.cachedb.redis;

import com.reactor.cachedb.core.cache.CachePolicy;
import java.util.List;
import redis.clients.jedis.JedisPooled;

public final class RedisHotSetManager {
    private static final int MAX_BATCH_IDS = 10000;
    private static final String RECORD_ACCESS_BATCH_SCRIPT = """
            local limit=tonumber(ARGV[2])
            local evict=ARGV[3]=='1'
            local incoming=#ARGV-3
            if evict and (redis.call('ZCARD',KEYS[1])+incoming-limit) > 10000 then
              local added=0
              local zmOk=true
              for i=4,#ARGV,500 do
                local last=math.min(i+499,#ARGV)
                if zmOk then
                  local scores=redis.pcall('ZMSCORE',KEYS[1],unpack(ARGV,i,last))
                  if type(scores)=='table' then
                    for j=1,#scores do if scores[j]==false then added=added+1 end end
                  else
                    zmOk=false
                    for j=i,last do if not redis.call('ZSCORE',KEYS[1],ARGV[j]) then added=added+1 end end
                  end
                else
                  for j=i,last do if not redis.call('ZSCORE',KEYS[1],ARGV[j]) then added=added+1 end end
                end
              end
              if (redis.call('ZCARD',KEYS[1])+added-limit) > 10000 then
                return redis.error_reply('Hot-set eviction batch exceeds 10000 IDs')
              end
            end
            for i=4,#ARGV,250 do
              local zargs={}
              local last=math.min(i+249,#ARGV)
              for j=i,last do zargs[#zargs+1]=ARGV[1]; zargs[#zargs+1]=ARGV[j] end
              redis.call('ZADD',KEYS[1],unpack(zargs))
            end
            if not evict then return {} end
            local overflow=redis.call('ZCARD',KEYS[1])-limit
            if overflow <= 0 then return {} end
            local evicted=redis.call('ZRANGE',KEYS[1],0,overflow-1)
            for i=1,#evicted,500 do redis.call('ZREM',KEYS[1],unpack(evicted,i,math.min(i+499,#evicted))) end
            return evicted
            """;

    private static final String RECORD_ACCESS_SCRIPT =
            """
            redis.call('ZADD', KEYS[1], ARGV[1], ARGV[2])
            if ARGV[4] ~= '1' then
                return {}
            end
            local overflow = redis.call('ZCARD', KEYS[1]) - tonumber(ARGV[3])
            if overflow <= 0 then
                return {}
            end
            local evicted = redis.call('ZRANGE', KEYS[1], 0, overflow - 1)
            if #evicted > 0 then
                redis.call('ZREM', KEYS[1], unpack(evicted))
            end
            return evicted
            """;

    private static final String RECORD_ACCESS_BATCH_SHA1 = RedisScriptCache.sha1Hex(RECORD_ACCESS_BATCH_SCRIPT);
    private static final String RECORD_ACCESS_SHA1 = RedisScriptCache.sha1Hex(RECORD_ACCESS_SCRIPT);

    static final class PipelinedAccessHandle {
        static final PipelinedAccessHandle HANDLED_NO_RESPONSE = new PipelinedAccessHandle(null, true);
        static final PipelinedAccessHandle NOT_HANDLED = new PipelinedAccessHandle(null, false);
        final redis.clients.jedis.Response<Object> response;
        final boolean executed;

        PipelinedAccessHandle(redis.clients.jedis.Response<Object> response, boolean executed) {
            this.response = response;
            this.executed = executed;
        }
    }

    private final RedisClientOperations jedis;
    private final RedisKeyStrategy keyStrategy;

    public RedisHotSetManager(JedisPooled jedis, RedisKeyStrategy keyStrategy) {
        this(JedisPooledOperations.of(jedis), keyStrategy);
    }

    public RedisHotSetManager(RedisClientOperations jedis, RedisKeyStrategy keyStrategy) {
        this.jedis = jedis;
        this.keyStrategy = keyStrategy;
    }

    public <ID> List<String> recordAccess(String namespace, ID id, CachePolicy cachePolicy) {
        if (cachePolicy.hotEntityLimit() == CachePolicy.DISABLED) {
            return List.of();
        }
        boolean evict = cachePolicy.lruEvictionEnabled() && cachePolicy.hotEntityLimit() > 0;
        if (!evict && jedis.supportsDirectHotSetZadd()) {
            jedis.commands().zadd(keyStrategy.hotSetKey(namespace), (double) System.currentTimeMillis(), String.valueOf(id));
            return List.of();
        }

        Object result =
                jedis.eval(
                        RECORD_ACCESS_SCRIPT,
                        List.of(keyStrategy.hotSetKey(namespace)),
                        List.of(
                                String.valueOf(System.currentTimeMillis()),
                                String.valueOf(id),
                                String.valueOf(cachePolicy.hotEntityLimit()),
                                evict ? "1" : "0"));
        if (!(result instanceof List<?> values) || values.isEmpty()) {
            return List.of();
        }
        return toStringList(values);
    }

    public <ID> void remove(String namespace, ID id) {
        jedis.commands().zrem(keyStrategy.hotSetKey(namespace), String.valueOf(id));
    }

    public <ID> List<String> recordAccessBatch(String namespace, java.util.Collection<ID> ids, CachePolicy policy) {
        java.util.Objects.requireNonNull(ids, "ids");
        if (ids.size() > MAX_BATCH_IDS) throw new IllegalArgumentException("At most 10000 hot-set IDs");
        if (ids.isEmpty() || policy.hotEntityLimit() == CachePolicy.DISABLED) return List.of();
        boolean evict = policy.lruEvictionEnabled() && policy.hotEntityLimit() > 0;
        long now = System.currentTimeMillis();
        if (!evict && jedis.supportsDirectHotSetZadd()) {
            java.util.Map<String, Double> scores = java.util.LinkedHashMap.newLinkedHashMap(ids.size());
            Double score = (double) now;
            for (ID id : ids) {
                String value = String.valueOf(java.util.Objects.requireNonNull(id, "id"));
                if (value.isBlank() || value.length() > 1024) throw new IllegalArgumentException("Invalid hot-set ID");
                scores.put(value, score);
            }
            jedis.commands().zadd(keyStrategy.hotSetKey(namespace), scores);
            return List.of();
        }
        java.util.Set<String> unique = java.util.LinkedHashSet.newLinkedHashSet(ids.size());
        for (ID id : ids) {
            String value = String.valueOf(java.util.Objects.requireNonNull(id, "id"));
            if (value.isBlank() || value.length() > 1024) throw new IllegalArgumentException("Invalid hot-set ID");
            unique.add(value);
        }
        var arguments = new java.util.ArrayList<String>(unique.size() + 3);
        arguments.add(Long.toString(now));
        arguments.add(Integer.toString(policy.hotEntityLimit()));
        arguments.add(evict ? "1" : "0");
        arguments.addAll(unique);
        Object result = jedis.eval(RECORD_ACCESS_BATCH_SCRIPT, List.of(keyStrategy.hotSetKey(namespace)), arguments);
        return result instanceof List<?> values && !values.isEmpty() ? toStringList(values) : List.of();
    }

    /**
     * Appends hot-set touch (direct {@code ZADD} or pipelined {@code EVALSHA}/{@code EVAL} when LRU
     * eviction is active) directly to an existing write pipeline, eliminating the 3rd write RTT even
     * under {@link CachePolicy#defaults()}.
     */
    <ID> PipelinedAccessHandle appendAccessBatchToPipelineHandle(
            redis.clients.jedis.AbstractPipeline pipeline,
            String namespace,
            java.util.Collection<ID> ids,
            CachePolicy policy) {
        if (ids == null || ids.isEmpty() || policy.hotEntityLimit() == CachePolicy.DISABLED) {
            return PipelinedAccessHandle.HANDLED_NO_RESPONSE;
        }
        if (ids.size() > MAX_BATCH_IDS) {
            throw new IllegalArgumentException("At most 10000 hot-set IDs");
        }
        boolean evict = policy.lruEvictionEnabled() && policy.hotEntityLimit() > 0;
        long now = System.currentTimeMillis();
        String hotKey = keyStrategy.hotSetKey(namespace);
        if (!evict) {
            double score = (double) now;
            if (ids.size() == 1) {
                ID id = ids.iterator().next();
                String value = String.valueOf(java.util.Objects.requireNonNull(id, "id"));
                if (value.isBlank() || value.length() > 1024) {
                    throw new IllegalArgumentException("Invalid hot-set ID");
                }
                pipeline.zadd(hotKey, score, value);
                return PipelinedAccessHandle.HANDLED_NO_RESPONSE;
            }
            java.util.Map<String, Double> scores = java.util.LinkedHashMap.newLinkedHashMap(ids.size());
            Double boxed = score;
            for (ID id : ids) {
                String value = String.valueOf(java.util.Objects.requireNonNull(id, "id"));
                if (value.isBlank() || value.length() > 1024) {
                    throw new IllegalArgumentException("Invalid hot-set ID");
                }
                scores.put(value, boxed);
            }
            pipeline.zadd(hotKey, scores);
            return PipelinedAccessHandle.HANDLED_NO_RESPONSE;
        }
        boolean useEvalsha = RedisScriptCache.supportsEvalsha(jedis.commands());
        if (ids.size() == 1) {
            ID id = ids.iterator().next();
            String value = String.valueOf(java.util.Objects.requireNonNull(id, "id"));
            if (value.isBlank() || value.length() > 1024) {
                throw new IllegalArgumentException("Invalid hot-set ID");
            }
            List<String> keys = List.of(hotKey);
            List<String> args = List.of(
                    Long.toString(now),
                    value,
                    Integer.toString(policy.hotEntityLimit()),
                    "1");
            redis.clients.jedis.Response<Object> resp = useEvalsha
                    ? pipeline.evalsha(RECORD_ACCESS_SHA1, keys, args)
                    : pipeline.eval(RECORD_ACCESS_SCRIPT, keys, args);
            return new PipelinedAccessHandle(resp, true);
        }
        java.util.Set<String> unique = java.util.LinkedHashSet.newLinkedHashSet(ids.size());
        for (ID id : ids) {
            String value = String.valueOf(java.util.Objects.requireNonNull(id, "id"));
            if (value.isBlank() || value.length() > 1024) {
                throw new IllegalArgumentException("Invalid hot-set ID");
            }
            unique.add(value);
        }
        var arguments = new java.util.ArrayList<String>(unique.size() + 3);
        arguments.add(Long.toString(now));
        arguments.add(Integer.toString(policy.hotEntityLimit()));
        arguments.add("1");
        arguments.addAll(unique);
        List<String> keys = List.of(hotKey);
        redis.clients.jedis.Response<Object> resp = useEvalsha
                ? pipeline.evalsha(RECORD_ACCESS_BATCH_SHA1, keys, arguments)
                : pipeline.eval(RECORD_ACCESS_BATCH_SCRIPT, keys, arguments);
        return new PipelinedAccessHandle(resp, true);
    }

    <ID> boolean appendAccessBatchToPipeline(
            redis.clients.jedis.AbstractPipeline pipeline,
            String namespace,
            java.util.Collection<ID> ids,
            CachePolicy policy) {
        if (ids == null || ids.isEmpty() || policy.hotEntityLimit() == CachePolicy.DISABLED) {
            return true;
        }
        if (policy.lruEvictionEnabled() && policy.hotEntityLimit() > 0) {
            return false;
        }
        return appendAccessBatchToPipelineHandle(pipeline, namespace, ids, policy).executed;
    }

    static List<String> parseEvicted(Object result) {
        if (!(result instanceof List<?> values) || values.isEmpty()) {
            return List.of();
        }
        return toStringList(values);
    }

    private static List<String> toStringList(List<?> values) {
        var result = new java.util.ArrayList<String>(values.size());
        for (Object value : values) {
            result.add(String.valueOf(value));
        }
        return java.util.Collections.unmodifiableList(result);
    }
}
