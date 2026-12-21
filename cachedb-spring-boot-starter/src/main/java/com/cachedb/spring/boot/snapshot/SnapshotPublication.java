package com.reactor.cachedb.spring.boot.snapshot;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** Lease-checked staging, with immutable payload sharing between generations. */
final class SnapshotPublication {
    static final String STAGE =
            """
            if redis.call('GET',KEYS[1]) ~= ARGV[1] then return 0 end
            local checkKeys={}
            local checkSeen={}
            for i=5,#ARGV,6 do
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
            local ttl=ARGV[2]
            local dataHset={}
            local dataN=0
            local digestSadd={}
            local digestN=0
            local metaHset={}
            local metaN=0
            local idxKeys={}
            local idxSeen={}
            local zaddByIdx={}
            local zaddCountByIdx={}
            for i=5,#ARGV,6 do
              local id=ARGV[i]
              local content=tonumber(ARGV[i+4])
              if content > 0 then
                if ARGV[i+1] ~= '' then
                  if not redis.call('SET',KEYS[content],ARGV[i+1],'NX','PX',ttl) then
                    redis.call('PEXPIRE',KEYS[content],ttl)
                  end
                else
                  redis.call('PEXPIRE',KEYS[content],ttl)
                end
                dataN=dataN+2; dataHset[dataN-1]=id; dataHset[dataN]=ARGV[i+5]
                digestN=digestN+1; digestSadd[digestN]=ARGV[i+5]
              else
                dataN=dataN+2; dataHset[dataN-1]=id; dataHset[dataN]=ARGV[i+1]
              end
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
                metaN=metaN+2; metaHset[metaN-1]=id; metaHset[metaN]=idxKey
              end
            end
            local function flushPairs(cmd,key,arr,n)
              local step=1000
              for s=1,n,step do
                local e=math.min(n,s+step-1)
                redis.call(cmd,key,unpack(arr,s,e))
              end
            end
            local function flushSingles(cmd,key,arr,n)
              local step=500
              for s=1,n,step do
                local e=math.min(n,s+step-1)
                redis.call(cmd,key,unpack(arr,s,e))
              end
            end
            if dataN > 0 then flushPairs('HSET',KEYS[2],dataHset,dataN) end
            if digestN > 0 then flushSingles('SADD',KEYS[6],digestSadd,digestN) end
            if metaN > 0 then flushPairs('HSET',KEYS[3],metaHset,metaN) end
            if #idxKeys > 0 then
              flushSingles('SADD',KEYS[4],idxKeys,#idxKeys)
              for index,zb in pairs(zaddByIdx) do
                flushPairs('ZADD',KEYS[index],zb,zaddCountByIdx[index])
                redis.call('PEXPIRE',KEYS[index],ttl)
              end
            end
            for i=2,6 do redis.call('PEXPIRE',KEYS[i],ttl) end
            redis.call('SET',KEYS[5],ARGV[3],'PX',ttl)
            redis.call('SET',KEYS[7],ARGV[4],'PX',ttl)
            return (#ARGV-4)/6
            """;

    record Batch(List<String> keys, List<String> arguments) {}

    static Batch batch(
            String prefix,
            String generation,
            String lock,
            String owner,
            long retention,
            boolean reuse,
            List<SnapshotSpool.Entry> entries,
            java.util.function.Function<SnapshotSpool.Entry, String> payload) {
        return batch(prefix, generation, lock, owner, retention, reuse, entries, payload, Set.of());
    }

    static Batch batch(String prefix, String generation, String lock, String owner, long retention,
            boolean reuse, List<SnapshotSpool.Entry> entries,
            java.util.function.Function<SnapshotSpool.Entry, String> payload, Set<String> availableDigests) {
        List<String> keys =
                new ArrayList<>(
                        List.of(
                                lock,
                                prefix + ":data:" + generation,
                                prefix + ":meta:" + generation,
                                prefix + ":keys:" + generation,
                                prefix + ":format:" + generation,
                                prefix + ":digests:" + generation,
                                prefix + ":staging"));
        List<String> args =
                new ArrayList<>(
                        List.of(
                                owner,
                                Long.toString(retention),
                                reuse ? "content" : "json",
                                generation));
        Map<String, Integer> slots = new HashMap<>();
        for (var entry : entries) {
            String json = reuse && entry.contentDigest() != null && availableDigests.contains(entry.contentDigest())
                    ? "" : payload.apply(entry);
            String digest = reuse ? entry.contentDigest() != null ? entry.contentDigest() : digest(entry.id() + "\u0000" + json) : "";
            int index =
                    entry.partition() == null
                            ? 0
                            : slot(
                                    keys,
                                    slots,
                                    prefix + ":idx:" + generation + ":" + entry.partition());
            int content = reuse ? slot(keys, slots, prefix + ":content:" + digest) : 0;
            args.add(entry.id());
            args.add(json);
            args.add(Double.toString(entry.score()));
            args.add(Integer.toString(index));
            args.add(Integer.toString(content));
            args.add(digest);
        }
        return new Batch(keys, args);
    }

    static int slot(List<String> keys, Map<String, Integer> slots, String key) {
        Integer prior = slots.get(key);
        if (prior != null) return prior;
        keys.add(key);
        slots.put(key, keys.size());
        return keys.size();
    }

    static String digest(String text) {
        return HexFormat.of().formatHex(sha256().digest(text.getBytes(StandardCharsets.UTF_8)));
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 unavailable", failure);
        }
    }
}
