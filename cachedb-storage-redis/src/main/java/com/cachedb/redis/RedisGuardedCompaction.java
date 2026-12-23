package com.reactor.cachedb.redis;

import com.reactor.cachedb.core.config.WriteBehindConfig;
import com.reactor.cachedb.core.protection.*;
import com.reactor.cachedb.core.protection.TenantPurgeProtocol.Generation;
import com.reactor.cachedb.core.queue.QueuedWriteOperation;
import java.util.*;

/** Post-commit completion/requeue is fenced in the same command, never a GET-then-mutate sequence. */
final class RedisGuardedCompaction {
    private static final String BODY="""
        local gVals=redis.call('HMGET',KEYS[1],'state','generation')
        if gVals[1]~='OPEN' or gVals[2]~=ARGV[1] then return 0 end
        local runId=cachedb_version_run_id()
        local allocated=cachedb_version_assert(KEYS[1],KEYS[2],KEYS[3],ARGV[1],runId)
        local pending=redis.call('GET',KEYS[4])
        if not pending and redis.call('EXISTS',KEYS[5])==0 then return 0 end
        local pVals=redis.call('HMGET',KEYS[5],'version','tenantGeneration','tenantToken','generationScope','namespace','id','entity')
        if not cachedb_decimal(pending) or not cachedb_decimal(ARGV[6])
            or pVals[1]~=pending
            or pVals[2]~=ARGV[1]
            or pVals[3]~=ARGV[2]
            or pVals[4]~=ARGV[3]
            or pVals[5]~=ARGV[4]
            or pVals[6]~=ARGV[5]
            then return redis.error_reply('PURGE_COMPACTION_MIGRATION_REQUIRED') end
        if cachedb_decimal_less(allocated,pending) then return redis.error_reply('PURGE_COMPACTION_VERSION_INVALID') end
        if cachedb_decimal_less(ARGV[6],pending) then
            local mVals=redis.call('HMGET',KEYS[8],'state','generation','run_id')
            if mVals[1]~='OPEN' or mVals[2]~=ARGV[1] or mVals[3]~=runId
                then return redis.error_reply('TENANT_QUEUE_GENERATION_REJECTED') end
            local kind=redis.call('TYPE',KEYS[6]).ok
            if kind~='none' and kind~='stream' then return redis.error_reply('PURGE_COMPACTION_LAYOUT_INVALID') end
            local entity=pVals[7]
            if not entity or #entity>128 then return redis.error_reply('PURGE_COMPACTION_MIGRATION_REQUIRED') end
            if redis.acl_check_cmd and not redis.acl_check_cmd('XADD',KEYS[6],'*','namespace',ARGV[4],'id',ARGV[5],
                'version',pending,'entity',entity,'tenantGeneration',ARGV[1],'tenantToken',ARGV[2],'generationScope',ARGV[3])
                then return redis.error_reply('PURGE_COMPACTION_ACL') end
            redis.call('XADD',KEYS[6],'*','namespace',ARGV[4],'id',ARGV[5],'version',pending,'entity',entity,
                'tenantGeneration',ARGV[1],'tenantToken',ARGV[2],'generationScope',ARGV[3])
            return 2
        end
        local sVals=redis.call('HMGET',KEYS[7],'payloadCount','pendingCount')
        local payloadCount=sVals[1]
        local pendingCount=sVals[2]
        if not cachedb_decimal(payloadCount) or payloadCount=='0'
            or not cachedb_decimal(pendingCount) or pendingCount=='0'
            then return redis.error_reply('PURGE_COMPACTION_COUNTER_INVALID') end
        if redis.acl_check_cmd and (not redis.acl_check_cmd('DEL',KEYS[4],KEYS[5])
            or not redis.acl_check_cmd('HINCRBY',KEYS[7],'payloadCount','-1')
            or not redis.acl_check_cmd('HINCRBY',KEYS[7],'pendingCount','-1'))
            then return redis.error_reply('PURGE_COMPACTION_ACL') end
        redis.call('HINCRBY',KEYS[7],'payloadCount',-1)
        redis.call('HINCRBY',KEYS[7],'pendingCount',-1)
        redis.call('DEL',KEYS[4],KEYS[5])
        return 1
        """;
    private static final String BATCH_BODY="""
        local n=tonumber(ARGV[5])
        if not n or n<1 or n>128 or #KEYS~=6+n*2 or #ARGV~=5+n*2 then
            return redis.error_reply('PURGE_COMPACTION_MIGRATION_REQUIRED') end
        local gVals=redis.call('HMGET',KEYS[1],'state','generation')
        if gVals[1]~='OPEN' or gVals[2]~=ARGV[1] then return 0 end
        local runId=cachedb_version_run_id()
        local allocated=cachedb_version_assert(KEYS[1],KEYS[2],KEYS[3],ARGV[1],runId)
        local pendingKeys={}
        for i=1,n do pendingKeys[i]=KEYS[6+(i-1)*2+1] end
        local pendings=redis.call('MGET',unpack(pendingKeys))
        local clearKeys={}
        local clearPairs=0
        local requeues={}
        local mirrorChecked=false
        local streamChecked=false
        for i=1,n do
            local pKey=KEYS[6+(i-1)*2+1]
            local payKey=KEYS[6+(i-1)*2+2]
            local id=ARGV[5+(i-1)*2+1]
            local flushedVer=ARGV[5+(i-1)*2+2]
            local pending=pendings[i]
            if not pending and redis.call('EXISTS',payKey)==0 then
                -- already cleared
            else
                local pVals=redis.call('HMGET',payKey,'version','tenantGeneration','tenantToken','generationScope','namespace','id','entity')
                if not cachedb_decimal(pending) or not cachedb_decimal(flushedVer)
                    or pVals[1]~=pending or pVals[2]~=ARGV[1] or pVals[3]~=ARGV[2]
                    or pVals[4]~=ARGV[3] or pVals[5]~=ARGV[4] or pVals[6]~=id
                    then return redis.error_reply('PURGE_COMPACTION_MIGRATION_REQUIRED') end
                if cachedb_decimal_less(allocated,pending) then return redis.error_reply('PURGE_COMPACTION_VERSION_INVALID') end
                if cachedb_decimal_less(flushedVer,pending) then
                    if not mirrorChecked then
                        local mVals=redis.call('HMGET',KEYS[6],'state','generation','run_id')
                        if mVals[1]~='OPEN' or mVals[2]~=ARGV[1] or mVals[3]~=runId
                            then return redis.error_reply('TENANT_QUEUE_GENERATION_REJECTED') end
                        mirrorChecked=true
                    end
                    if not streamChecked then
                        local kind=redis.call('TYPE',KEYS[4]).ok
                        if kind~='none' and kind~='stream' then return redis.error_reply('PURGE_COMPACTION_LAYOUT_INVALID') end
                        streamChecked=true
                    end
                    local entity=pVals[7]
                    if not entity or #entity>128 then return redis.error_reply('PURGE_COMPACTION_MIGRATION_REQUIRED') end
                    if redis.acl_check_cmd and not redis.acl_check_cmd('XADD',KEYS[4],'*','namespace',ARGV[4],'id',id,
                        'version',pending,'entity',entity,'tenantGeneration',ARGV[1],'tenantToken',ARGV[2],'generationScope',ARGV[3])
                        then return redis.error_reply('PURGE_COMPACTION_ACL') end
                    requeues[#requeues+1]={id,pending,entity}
                else
                    clearKeys[#clearKeys+1]=pKey
                    clearKeys[#clearKeys+1]=payKey
                    clearPairs=clearPairs+1
                end
            end
        end
        if clearPairs>0 then
            local sVals=redis.call('HMGET',KEYS[5],'payloadCount','pendingCount')
            local payloadCount=sVals[1]
            local pendingCount=sVals[2]
            if not cachedb_decimal(payloadCount) or tonumber(payloadCount)<clearPairs
                or not cachedb_decimal(pendingCount) or tonumber(pendingCount)<clearPairs
                then return redis.error_reply('PURGE_COMPACTION_COUNTER_INVALID') end
            if redis.acl_check_cmd and (not redis.acl_check_cmd('DEL',unpack(clearKeys))
                or not redis.acl_check_cmd('HINCRBY',KEYS[5],'payloadCount',tostring(-clearPairs))
                or not redis.acl_check_cmd('HINCRBY',KEYS[5],'pendingCount',tostring(-clearPairs)))
                then return redis.error_reply('PURGE_COMPACTION_ACL') end
        end
        for i=1,#requeues do
            local r=requeues[i]
            redis.call('XADD',KEYS[4],'*','namespace',ARGV[4],'id',r[1],'version',r[2],'entity',r[3],
                'tenantGeneration',ARGV[1],'tenantToken',ARGV[2],'generationScope',ARGV[3])
        end
        if clearPairs>0 then
            redis.call('HINCRBY',KEYS[5],'payloadCount',-clearPairs)
            redis.call('HINCRBY',KEYS[5],'pendingCount',-clearPairs)
            redis.call('DEL',unpack(clearKeys))
        end
        return clearPairs+#requeues
        """;
    private static final String SCRIPT = RedisTenantVersionAllocator.library() + BODY;
    private static final String BATCH_SCRIPT = RedisTenantVersionAllocator.library() + BATCH_BODY;

    record GuardedItem(QueuedWriteOperation operation, Generation stamp) {}
    private record GroupKey(String namespace, Generation stamp, String stream) {}

    static long complete(RedisClientOperations redis,RedisKeyStrategy keys,WriteBehindConfig config,
            QueuedWriteOperation operation,Generation stamp) {
        if(operation.atomicBatch() || operation.version()<1 || operation.version()>TenantVersionRange.MAX_VERSION
                || !ProtectionKey.hash(operation.redisNamespace()).equals(stamp.key().scopeToken()))
            throw new ProtectionException(ProtectionException.Code.MIGRATION_REQUIRED);
        String namespace=operation.redisNamespace();
        var barrier=new RedisGenerationBarrier(redis,keys,namespace);
        var allocator=new RedisTenantVersionAllocator(redis,keys,barrier,namespace);
        String stream=keys.compactionStreamKey(config.compactionStreamKey(),namespace,operation.id(),config.compactionShardCount());
        var mirror=new RedisQueueGenerationFence(redis,stream);
        var k=List.of(barrier.generationKey(stamp.key()),allocator.allocatorKey(stamp.key()),allocator.counterKey(stamp.key()),
                keys.compactionPendingKey(namespace,operation.id()),keys.compactionPayloadKey(namespace,operation.id()),stream,
                keys.compactionStatsKey(namespace),mirror.guardKey(stamp.key()));
        var a=List.of(Long.toString(stamp.value()),stamp.key().tenantToken(),stamp.key().scopeToken(),
                namespace,operation.id(),Long.toString(operation.version()));
        RedisProtectionArguments.validate(SCRIPT,k,a);redis.requireSameSlot(k);
        return ((Number)redis.eval(SCRIPT,k,a)).longValue();
    }

    static void completeBatch(RedisClientOperations redis, RedisKeyStrategy keys, WriteBehindConfig config,
            List<GuardedItem> items) {
        if (items == null || items.isEmpty()) return;
        if (items.size() == 1) {
            GuardedItem only = items.get(0);
            complete(redis, keys, config, only.operation(), only.stamp());
            return;
        }
        LinkedHashMap<GroupKey, ArrayList<GuardedItem>> groups = new LinkedHashMap<>();
        for (GuardedItem item : items) {
            QueuedWriteOperation op = item.operation();
            Generation stamp = item.stamp();
            if (op.atomicBatch() || op.version() < 1 || op.version() > TenantVersionRange.MAX_VERSION
                    || !ProtectionKey.hash(op.redisNamespace()).equals(stamp.key().scopeToken())) {
                throw new ProtectionException(ProtectionException.Code.MIGRATION_REQUIRED);
            }
            String ns = op.redisNamespace();
            String stream = keys.compactionStreamKey(config.compactionStreamKey(), ns, op.id(), config.compactionShardCount());
            groups.computeIfAbsent(new GroupKey(ns, stamp, stream), ignored -> new ArrayList<>()).add(item);
        }
        // Pipeline all (namespace, stamp, stream) shard batches in 1 pipelined RTT instead of S sequential EVAL RTTs.
        ArrayList<List<String>> allKeys = new ArrayList<>(groups.size());
        ArrayList<List<String>> allArgs = new ArrayList<>(groups.size());
        ArrayList<Boolean> singleMode = new ArrayList<>(groups.size());
        for (Map.Entry<GroupKey, ArrayList<GuardedItem>> entry : groups.entrySet()) {
            GroupKey gk = entry.getKey();
            ArrayList<GuardedItem> groupItems = entry.getValue();
            var barrier = new RedisGenerationBarrier(redis, keys, gk.namespace());
            var allocator = new RedisTenantVersionAllocator(redis, keys, barrier, gk.namespace());
            var mirror = new RedisQueueGenerationFence(redis, gk.stream());
            String genKey = barrier.generationKey(gk.stamp().key());
            String allocKey = allocator.allocatorKey(gk.stamp().key());
            String counterKey = allocator.counterKey(gk.stamp().key());
            String statsKey = keys.compactionStatsKey(gk.namespace());
            String guardKey = mirror.guardKey(gk.stamp().key());
            if (groupItems.size() == 1) {
                QueuedWriteOperation op = groupItems.get(0).operation();
                var k = List.of(genKey, allocKey, counterKey,
                        keys.compactionPendingKey(gk.namespace(), op.id()),
                        keys.compactionPayloadKey(gk.namespace(), op.id()),
                        gk.stream(), statsKey, guardKey);
                var a = List.of(Long.toString(gk.stamp().value()), gk.stamp().key().tenantToken(),
                        gk.stamp().key().scopeToken(), gk.namespace(), op.id(), Long.toString(op.version()));
                RedisProtectionArguments.validate(SCRIPT, k, a);
                redis.requireSameSlot(k);
                allKeys.add(k);
                allArgs.add(a);
                singleMode.add(Boolean.TRUE);
                continue;
            }
            for (int start = 0; start < groupItems.size(); start += 128) {
                int end = Math.min(groupItems.size(), start + 128);
                List<GuardedItem> chunk = groupItems.subList(start, end);
                ArrayList<String> k = new ArrayList<>(6 + chunk.size() * 2);
                k.add(genKey); k.add(allocKey); k.add(counterKey);
                k.add(gk.stream()); k.add(statsKey); k.add(guardKey);
                ArrayList<String> a = new ArrayList<>(5 + chunk.size() * 2);
                a.add(Long.toString(gk.stamp().value()));
                a.add(gk.stamp().key().tenantToken());
                a.add(gk.stamp().key().scopeToken());
                a.add(gk.namespace());
                a.add(Integer.toString(chunk.size()));
                for (GuardedItem item : chunk) {
                    QueuedWriteOperation op = item.operation();
                    k.add(keys.compactionPendingKey(gk.namespace(), op.id()));
                    k.add(keys.compactionPayloadKey(gk.namespace(), op.id()));
                    a.add(op.id());
                    a.add(Long.toString(op.version()));
                }
                RedisProtectionArguments.validate(BATCH_SCRIPT, k, a);
                redis.requireSameSlot(k);
                allKeys.add(k);
                allArgs.add(a);
                singleMode.add(Boolean.FALSE);
            }
        }
        int totalChunks = allKeys.size();
        if (totalChunks == 1) {
            redis.eval(singleMode.get(0) ? SCRIPT : BATCH_SCRIPT, allKeys.get(0), allArgs.get(0));
            return;
        }
        redis.clients.jedis.AbstractPipeline pipe = null;
        try {
            pipe = redis.pipeline();
        } catch (RuntimeException unsupported) {
            pipe = null;
        }
        if (pipe == null) {
            for (int i = 0; i < totalChunks; i++) {
                redis.eval(singleMode.get(i) ? SCRIPT : BATCH_SCRIPT, allKeys.get(i), allArgs.get(i));
            }
            return;
        }
        boolean useSha = RedisScriptCache.supportsEvalsha(redis.commands());
        String singleSha = useSha ? RedisScriptCache.sha1Hex(SCRIPT) : null;
        String batchSha = useSha ? RedisScriptCache.sha1Hex(BATCH_SCRIPT) : null;
        ArrayList<redis.clients.jedis.Response<Object>> responses = new ArrayList<>(totalChunks);
        try (var activePipe = pipe) {
            for (int i = 0; i < totalChunks; i++) {
                boolean single = singleMode.get(i);
                responses.add(useSha
                        ? activePipe.evalsha(single ? singleSha : batchSha, allKeys.get(i), allArgs.get(i))
                        : activePipe.eval(single ? SCRIPT : BATCH_SCRIPT, allKeys.get(i), allArgs.get(i)));
            }
            activePipe.sync();
        }
        ArrayList<Integer> retryIndices = null;
        for (int i = 0; i < totalChunks; i++) {
            try {
                responses.get(i).get();
            } catch (redis.clients.jedis.exceptions.JedisNoScriptException missing) {
                if (retryIndices == null) retryIndices = new ArrayList<>();
                retryIndices.add(i);
            } catch (redis.clients.jedis.exceptions.JedisAccessControlException denied) {
                String msg = denied.getMessage();
                if (msg != null && msg.toLowerCase(java.util.Locale.ROOT).contains("evalsha")) {
                    if (retryIndices == null) retryIndices = new ArrayList<>();
                    retryIndices.add(i);
                } else {
                    throw denied;
                }
            }
        }
        if (retryIndices != null) {
            ArrayList<redis.clients.jedis.Response<Object>> retryResps = new ArrayList<>(retryIndices.size());
            try (var retryPipe = redis.pipeline()) {
                for (int idx : retryIndices) {
                    retryResps.add(retryPipe.eval(
                            singleMode.get(idx) ? SCRIPT : BATCH_SCRIPT, allKeys.get(idx), allArgs.get(idx)));
                }
                retryPipe.sync();
            }
            for (int j = 0; j < retryResps.size(); j++) {
                retryResps.get(j).get();
            }
        }
    }
    private RedisGuardedCompaction(){}
}
