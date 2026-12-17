package com.reactor.cachedb.redis;

import com.reactor.cachedb.core.protection.*;
import com.reactor.cachedb.core.protection.TenantPurgeProtocol.Generation;
import com.reactor.cachedb.core.queue.QueuedWriteOperation;
import java.util.*;

/** Post-commit markers cannot recreate erased state from a closed/previous generation. */
final class RedisGuardedDurability {
    private static final String SCRIPT = RedisTenantVersionAllocator.library() + """
            local gVals=redis.call('HMGET',KEYS[1],'state','generation')
            if gVals[1]~='OPEN' or gVals[2]~=ARGV[1] then return 0 end
            cachedb_version_assert(KEYS[1],KEYS[2],KEYS[3],ARGV[1],cachedb_version_run_id())
            local dCount=#KEYS-3
            if dCount<=0 then return 1 end
            local durKeys={}
            for i=1,dCount do durKeys[i]=KEYS[3+i] end
            local curVals=redis.call('MGET',unpack(durKeys))
            local toSet={}
            local sLen=0
            for i=1,dCount do
                local current=curVals[i] or '0'
                if not cachedb_decimal(current) then return redis.error_reply('CDB_VERSION_LIMIT') end
                local candidate=ARGV[1+i]
                if cachedb_decimal_less(current,candidate) then
                    sLen=sLen+1; toSet[sLen]=durKeys[i]
                    sLen=sLen+1; toSet[sLen]=candidate
                end
            end
            if sLen>0 then redis.call('MSET',unpack(toSet)) end
            return 1
            """;
    static Set<QueuedGenerationEnvelope.Identity> advance(RedisClientOperations redis,RedisKeyStrategy keys,
            Collection<QueuedGenerationEnvelope> envelopes) {
        var groups=new LinkedHashMap<Generation,List<QueuedWriteOperation>>();int count=0;
        for(var envelope:envelopes){
            var members=envelope.operation().atomicBatch()?envelope.operation().batchOperations():List.of(envelope.operation());
            for(var member:members){
                var stamp=envelope.generation(member);if(stamp==null)continue;
                if(++count>128)throw new ProtectionException(ProtectionException.Code.INVALID_REQUEST);
                groups.computeIfAbsent(stamp,x->new ArrayList<>()).add(member);
            }
        }
        var advanced=new HashSet<QueuedGenerationEnvelope.Identity>();
        for(var group:groups.entrySet()){
            Generation stamp=group.getKey();var members=group.getValue();String ns=members.get(0).redisNamespace();
            var barrier=new RedisGenerationBarrier(redis,keys,ns);
            var allocator=new RedisTenantVersionAllocator(redis,keys,barrier,ns);
            var k=new ArrayList<>(List.of(barrier.generationKey(stamp.key()),allocator.allocatorKey(stamp.key()),allocator.counterKey(stamp.key())));
            var a=new ArrayList<>(List.of(Long.toString(stamp.value())));
            for(var member:members){
                if(member.version()<1 || member.version()>TenantVersionRange.MAX_VERSION)throw new ProtectionException(ProtectionException.Code.VERSION_LIMIT);
                k.add(keys.durabilityKey(ns,member.id()));a.add(Long.toString(member.version()));
            }
            RedisProtectionArguments.validate(SCRIPT,k,a);redis.requireSameSlot(k);
            if(((Number)redis.eval(SCRIPT,k,a)).longValue()==1)for(var member:members)advanced.add(QueuedGenerationEnvelope.identity(member));
        }
        return Set.copyOf(advanced);
    }
    static long advanceOne(RedisClientOperations redis,RedisKeyStrategy keys,QueuedWriteOperation op,Generation stamp) {
        return advance(redis,keys,List.of(new QueuedGenerationEnvelope(op,Map.of(QueuedGenerationEnvelope.identity(op),stamp)))).isEmpty()?0:op.version();
    }
    private RedisGuardedDurability(){}
}
