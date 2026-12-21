package com.reactor.cachedb.spring.boot.snapshot;

import java.io.IOException;
import java.util.*;

/** An entire bounded root delta is applied with one owner/version check. */
final class SnapshotDelta {
    static final String APPLY =
            """
            local hdr=redis.call('MGET',KEYS[1],KEYS[2],KEYS[7])
            if hdr[1] ~= ARGV[1] then return 0 end
            if hdr[2] ~= ARGV[2] then return 0 end
            local ttl=redis.call('PTTL',KEYS[2])
            if ttl <= 0 then return 0 end
            if (hdr[3] or 'json') ~= ARGV[4] then return 0 end
            local checkKeys={}
            local checkSeen={}
            local batchIds={}
            local rowCount=0
            for i=5,#ARGV,6 do
              rowCount=rowCount+1
              batchIds[rowCount]=ARGV[i]
              local content=tonumber(ARGV[i+4])
              if content > 0 and ARGV[i+1] == '' and not checkSeen[content] then
                checkSeen[content]=true
                checkKeys[#checkKeys+1]=KEYS[content]
              end
            end
            for s=1,#checkKeys,500 do
              local e=math.min(#checkKeys,s+499)
              if redis.call('EXISTS',unpack(checkKeys,s,e)) ~= (e-s+1) then return -1 end
            end
            local oldDigests={}
            local oldIndexes={}
            for s=1,rowCount,500 do
              local e=math.min(rowCount,s+499)
              local dVals=redis.call('HMGET',KEYS[3],unpack(batchIds,s,e))
              local iVals=redis.call('HMGET',KEYS[4],unpack(batchIds,s,e))
              for k=1,(e-s+1) do
                oldDigests[s+k-1]=dVals[k]
                oldIndexes[s+k-1]=iVals[k]
              end
            end
            local prefix=string.match(KEYS[3],'^(.*):data:')
            local isContent=(ARGV[4] == 'content')
            local staging=nil
            local changed={}
            local delIds={}
            local dataHset={}
            local metaHset={}
            local timesHset={}
            local sremDigests={}
            local saddDigests={}
            local idxKeys={}
            local idxSeen={}
            local zaddByIdx={}
            local zaddCountByIdx={}
            local zremByIdx={}
            local staleDigests={}
            local addedSet={}
            local rowIdx=0
            for i=5,#ARGV,6 do
              rowIdx=rowIdx+1
              local id=ARGV[i]
              local oldDigest=oldDigests[rowIdx]
              if isContent and oldDigest then sremDigests[#sremDigests+1]=oldDigest end
              local oldIndex=oldIndexes[rowIdx]
              if oldIndex then
                local zr=zremByIdx[oldIndex]
                if not zr then zr={}; zremByIdx[oldIndex]=zr end
                zr[#zr+1]=id
                changed[oldIndex]=true
              end
              local content=tonumber(ARGV[i+4])
              if ARGV[i+1] == '' and content == 0 then
                delIds[#delIds+1]=id
              else
                if content > 0 then
                  if ARGV[i+1] ~= '' then
                    if not redis.call('SET',KEYS[content],ARGV[i+1],'NX','PX',ttl) then
                      redis.call('PEXPIRE',KEYS[content],ttl)
                    end
                  else
                    redis.call('PEXPIRE',KEYS[content],ttl)
                  end
                  local d=ARGV[i+5]
                  dataHset[#dataHset+1]=id; dataHset[#dataHset+1]=d
                  saddDigests[#saddDigests+1]=d
                  addedSet[d]=true
                else
                  dataHset[#dataHset+1]=id; dataHset[#dataHset+1]=ARGV[i+1]
                end
                timesHset[#timesHset+1]=id; timesHset[#timesHset+1]=ARGV[3]
                local index=tonumber(ARGV[i+3])
                if index > 0 then
                  local idxKey=KEYS[index]
                  local zb=zaddByIdx[index]
                  if not zb then
                    zb={}; zaddByIdx[index]=zb; zaddCountByIdx[index]=0
                    if not idxSeen[index] then
                      idxSeen[index]=true
                      idxKeys[#idxKeys+1]=idxKey
                    end
                  end
                  local zn=zaddCountByIdx[index]+2
                  zb[zn-1]=ARGV[i+2]; zb[zn]=id; zaddCountByIdx[index]=zn
                  metaHset[#metaHset+1]=id; metaHset[#metaHset+1]=idxKey
                  changed[idxKey]=true
                end
              end
              if isContent and oldDigest and oldDigest ~= ARGV[i+5] then
                staleDigests[#staleDigests+1]=oldDigest
              end
            end
            local function flushPairs(cmd,key,arr,n)
              local step=1000
              for s=1,n,step do
                redis.call(cmd,key,unpack(arr,s,math.min(n,s+step-1)))
              end
            end
            local function flushSingles(cmd,key,arr,n)
              local step=500
              for s=1,n,step do
                redis.call(cmd,key,unpack(arr,s,math.min(n,s+step-1)))
              end
            end
            if #sremDigests > 0 then flushSingles('SREM',KEYS[9],sremDigests,#sremDigests) end
            for idxKey,zr in pairs(zremByIdx) do flushSingles('ZREM',idxKey,zr,#zr) end
            if #delIds > 0 then
              flushSingles('HDEL',KEYS[3],delIds,#delIds)
              flushSingles('HDEL',KEYS[4],delIds,#delIds)
              flushSingles('HDEL',KEYS[5],delIds,#delIds)
            end
            if #dataHset > 0 then flushPairs('HSET',KEYS[3],dataHset,#dataHset) end
            if #saddDigests > 0 then flushSingles('SADD',KEYS[9],saddDigests,#saddDigests) end
            if #timesHset > 0 then flushPairs('HSET',KEYS[5],timesHset,#timesHset) end
            if #metaHset > 0 then flushPairs('HSET',KEYS[4],metaHset,#metaHset) end
            if #idxKeys > 0 then
              flushSingles('SADD',KEYS[8],idxKeys,#idxKeys)
              for index,zb in pairs(zaddByIdx) do
                flushPairs('ZADD',KEYS[index],zb,zaddCountByIdx[index])
                redis.call('PEXPIRE',KEYS[index],ttl)
              end
            end
            if #staleDigests > 0 then
              staging=redis.call('GET',prefix..':staging') or ''
              local candidates={}
              for k=1,#staleDigests do
                local d=staleDigests[k]
                if not addedSet[d] then candidates[#candidates+1]=d end
              end
              local toUnlink={}
              if #candidates > 0 then
                if staging == '' then
                  for k=1,#candidates do toUnlink[#toUnlink+1]=prefix..':content:'..candidates[k] end
                else
                  local stagingDigestsKey=prefix..':digests:'..staging
                  for s=1,#candidates,500 do
                    local e=math.min(#candidates,s+499)
                    local present=redis.call('SMISMEMBER',stagingDigestsKey,unpack(candidates,s,e))
                    for k=1,(e-s+1) do
                      if present[k] == 0 then toUnlink[#toUnlink+1]=prefix..':content:'..candidates[s+k-1] end
                    end
                  end
                end
              end
              for s=1,#toUnlink,500 do
                redis.call('UNLINK',unpack(toUnlink,s,math.min(#toUnlink,s+499)))
              end
            end
            for key,_ in pairs(changed) do redis.call('HINCRBY',KEYS[10],key,1) end
            redis.call('INCR',KEYS[6])
            for i=3,10 do redis.call('PEXPIRE',KEYS[i],ttl) end
            return (#ARGV-4)/6
            """;

    static SnapshotPublication.Batch batch(
            String prefix,
            String lock,
            String owner,
            String active,
            long sourceAt,
            boolean reuse,
            List<String> ids,
            SnapshotSpool spool,
            Runnable check)
            throws IOException {
        return batch(prefix, lock, owner, active, sourceAt, reuse, ids, spool, check, Set.of());
    }

    static SnapshotPublication.Batch batch(String prefix, String lock, String owner, String active,
            long sourceAt, boolean reuse, List<String> ids, SnapshotSpool spool, Runnable check,
            Set<String> availableDigests) throws IOException {
        String generation = active.substring(0, active.indexOf(':'));
        Map<String, SnapshotSpool.Entry> entries = new HashMap<>();
        Set<String> requested = new HashSet<>(ids);
        for (var entry : spool.entries()) {
            if (!requested.contains(entry.id()))
                throw new IllegalStateException(
                        "Scoped SQL returned an undeclared root: " + entry.id());
            entries.put(entry.id(), entry);
        }
        List<String> keys =
                new ArrayList<>(
                        List.of(
                                lock,
                                prefix + ":active",
                                prefix + ":data:" + generation,
                                prefix + ":meta:" + generation,
                                prefix + ":times:" + generation,
                                prefix + ":revision:" + generation,
                                prefix + ":format:" + generation,
                                prefix + ":keys:" + generation,
                                prefix + ":digests:" + generation,
                                prefix + ":partition-revisions:" + generation));
        List<String> args =
                new ArrayList<>(
                        List.of(
                                owner,
                                active,
                                Long.toString(sourceAt),
                                reuse ? "content" : "json"));
        Map<String, Integer> slots = new HashMap<>();
        for (String id : ids) {
            var entry = entries.get(id);
            if (entry == null) {
                args.addAll(List.of(id, "", "0", "0", "0", ""));
                continue;
            }
            check.run();
            String json = reuse && entry.contentDigest() != null && availableDigests.contains(entry.contentDigest())
                    ? "" : spool.read(entry, check);
            String digest = reuse ? entry.contentDigest() != null ? entry.contentDigest() : SnapshotPublication.digest(id + "\u0000" + json) : "";
            int newIndex =
                    entry.partition() == null
                            ? 0
                            : SnapshotPublication.slot(
                                    keys,
                                    slots,
                                    prefix + ":idx:" + generation + ":" + entry.partition());
            int newContent =
                    reuse
                            ? SnapshotPublication.slot(keys, slots, prefix + ":content:" + digest)
                            : 0;
            args.addAll(
                    List.of(
                            id,
                            json,
                            Double.toString(entry.score()),
                            Integer.toString(newIndex),
                            Integer.toString(newContent),
                            digest));
        }
        return new SnapshotPublication.Batch(keys, args);
    }
}
