package com.reactor.cachedb.redis;

/**
 * Centralized catalog of read-only Lua scripts executed by {@link RedisQueryIndexManager}.
 *
 * <p>Keeping all script constants as immutable static string references ensures {@link RedisScriptCache}
 * achieves 100% identity-cache SHA-1 hits with zero runtime string recomposition.
 */
final class RedisQueryScriptCatalog {

    private RedisQueryScriptCatalog() {}

    static final String BOUNDED_SMEMBERS_SCRIPT =
            "local n=redis.call('SCARD',KEYS[1]); "
                    + "if n>tonumber(ARGV[1]) then return {-1,n} end; "
                    + "return {1,redis.call('SMEMBERS',KEYS[1])}";

    static final String BOUNDED_ZRANGE_BY_SCORE_SCRIPT =
            "local n=redis.call('ZCOUNT',KEYS[1],ARGV[1],ARGV[2]); "
                    + "if n>tonumber(ARGV[3]) then return {-1,n} end; "
                    + "return {1,redis.call('ZRANGEBYSCORE',KEYS[1],ARGV[1],ARGV[2])}";

    static final String HISTOGRAM_SCRIPT =
            "local card=redis.call('ZCARD',KEYS[1]); "
                    + "if card==0 then return {} end; "
                    + "local bc=tonumber(ARGV[1]); if bc>card then bc=card end; if bc<1 then bc=1 end; "
                    + "local bounds={}; "
                    + "for i=0,bc do "
                    + "  local r=math.floor(i*(card-1)/bc+0.5); if r>=card then r=card-1 end; "
                    + "  local res=redis.call('ZRANGE',KEYS[1],r,r,'WITHSCORES'); "
                    + "  if #res>=2 then bounds[#bounds+1]=res[2] end; "
                    + "end; "
                    + "if #bounds<2 then return {} end; "
                    + "local out={}; "
                    + "for i=1,#bounds-1 do "
                    + "  local lo=bounds[i]; local hi=bounds[i+1]; "
                    + "  local maxArg=(i==#bounds-1) and hi or ('('..hi); "
                    + "  local cnt=redis.call('ZCOUNT',KEYS[1],lo,maxArg); "
                    + "  out[#out+1]=lo; out[#out+1]=hi; out[#out+1]=tostring(cnt); "
                    + "end; "
                    + "return out";

    static final String COMPOSITE_SIGNATURE_INIT_SCRIPT = """
            if redis.call('SCARD',KEYS[2]) == 0 and redis.call('ZCARD',KEYS[3]) == 0 then
              redis.call('SET',KEYS[1],ARGV[1]); return ARGV[1]
            end
            return redis.call('GET',KEYS[1])
            """;

    /**
     * Single-slot, read-only continuation. Fence/coverage checks and the ZSET window share one Lua call.
     * Binary search uses Redis byte-lexical member comparisons and never requires the cursor member
     * still to exist. Each command examines at most 64 boundary probes plus 2500 candidate IDs.
     */
    static final String COMPOSITE_RANGE = """
            if redis.call('EXISTS',KEYS[3])~=0 or redis.call('HLEN',KEYS[4])~=0
              or redis.call('EXISTS',KEYS[5])~=0 or redis.call('GET',KEYS[6])~=ARGV[9] then
              return {-1,{}} end
            if #KEYS==7 then
              if redis.call('TYPE',KEYS[7]).ok~='string' or redis.call('GET',KEYS[7])~=ARGV[10] then return {-1,{}} end
            end
            local total=redis.call('ZCARD',KEYS[1])
            if redis.call('SCARD',KEYS[2])~=total then return {-1,{}} end
            local first=0
            if ARGV[1]~='-inf' then first=redis.call('ZCOUNT',KEYS[1],'-inf','('..ARGV[1]) end
            local last=total-1
            if ARGV[2]~='+inf' then last=redis.call('ZCOUNT',KEYS[1],'-inf',ARGV[2])-1 end
            local reverse=ARGV[6]=='1'
            if ARGV[3]=='1' then
              local score=tonumber(ARGV[4])
              local member=ARGV[5]
              local lo=first
              local hi=last+1
              local probes=0
              while lo<hi do
                probes=probes+1
                if probes>64 then return redis.error_reply('Composite seek probe budget exceeded') end
                local mid=math.floor(lo+(hi-lo)/2)
                local tuple=redis.call('ZRANGE',KEYS[1],mid,mid,'WITHSCORES')
                local value=tonumber(tuple[2])
                local before=value<score or (value==score and
                    (tuple[1]<member or (not reverse and tuple[1]==member)))
                if before then lo=mid+1 else hi=mid end
              end
              if reverse then last=lo-1 else first=lo end
            end
            if first>last then return {0,{}} end
            local count=tonumber(ARGV[7])
            local available=last-first+1
            local values
            if reverse then
              local start=total-1-last
              values=redis.call('ZREVRANGE',KEYS[1],start,start+math.min(count,available)-1,'WITHSCORES')
            else
              values=redis.call('ZRANGE',KEYS[1],first,first+math.min(count,available)-1,'WITHSCORES')
            end
            local bytes=0
            for i=1,#values do bytes=bytes+#values[i] end
            if bytes>tonumber(ARGV[8]) then return redis.error_reply('Composite ID reply byte budget exceeded') end
            return {available>count and 1 or 0,values}
            """;

    /**
     * 1-RTT fused composite seek + payload/tombstone/(optional tenant) MGET when all namespace keys
     * share the same hash-slot (or standalone). Preserves exact fence, signature, long53, probe, and byte budgets.
     *
     * <p>KEYS: [1..6] same as COMPOSITE_RANGE, optional [7]=long53Key, then last 2 (or 3) keys =
     * entityPrefix, tombstonePrefix [, versionPrefix].
     * <p>ARGV: [1..9] same as COMPOSITE_RANGE, [10]=long53Expected (or ''), [11]=tenant (or ''), [12]=hasLong53 ('1'|'0').
     */
    static final String COMPOSITE_RANGE_PAYLOADS = """
            if redis.call('EXISTS',KEYS[3])~=0 or redis.call('HLEN',KEYS[4])~=0
              or redis.call('EXISTS',KEYS[5])~=0 or redis.call('GET',KEYS[6])~=ARGV[9] then
              return {-1,{},{},{},{}} end
            local hasLong53=ARGV[12]=='1'
            local pOff=hasLong53 and 7 or 6
            if hasLong53 then
              if redis.call('TYPE',KEYS[7]).ok~='string' or redis.call('GET',KEYS[7])~=ARGV[10] then return {-1,{},{},{},{}} end
            end
            local entPrefix=KEYS[pOff+1]
            local tombPrefix=KEYS[pOff+2]
            local tenant=ARGV[11]
            local hasTenant=tenant~=''
            local verPrefix=hasTenant and KEYS[pOff+3] or ''
            local total=redis.call('ZCARD',KEYS[1])
            if redis.call('SCARD',KEYS[2])~=total then return {-1,{},{},{},{}} end
            local first=0
            if ARGV[1]~='-inf' then first=redis.call('ZCOUNT',KEYS[1],'-inf','('..ARGV[1]) end
            local last=total-1
            if ARGV[2]~='+inf' then last=redis.call('ZCOUNT',KEYS[1],'-inf',ARGV[2])-1 end
            local reverse=ARGV[6]=='1'
            if ARGV[3]=='1' then
              local score=tonumber(ARGV[4])
              local member=ARGV[5]
              local lo=first
              local hi=last+1
              local probes=0
              while lo<hi do
                probes=probes+1
                if probes>64 then return redis.error_reply('Composite seek probe budget exceeded') end
                local mid=math.floor(lo+(hi-lo)/2)
                local tuple=redis.call('ZRANGE',KEYS[1],mid,mid,'WITHSCORES')
                local value=tonumber(tuple[2])
                local before=value<score or (value==score and
                    (tuple[1]<member or (not reverse and tuple[1]==member)))
                if before then lo=mid+1 else hi=mid end
              end
              if reverse then last=lo-1 else first=lo end
            end
            if first>last then return {0,{},{},{},{}} end
            local count=tonumber(ARGV[7])
            local available=last-first+1
            local values
            if reverse then
              local start=total-1-last
              values=redis.call('ZREVRANGE',KEYS[1],start,start+math.min(count,available)-1,'WITHSCORES')
            else
              values=redis.call('ZRANGE',KEYS[1],first,first+math.min(count,available)-1,'WITHSCORES')
            end
            local maxBytes=tonumber(ARGV[8])
            local bytes=0
            local n=math.floor(#values/2)
            for i=1,#values do bytes=bytes+#values[i] end
            if bytes>maxBytes then return redis.error_reply('Composite ID reply byte budget exceeded') end
            local payloads={}; local tombstones={}; local owners={}
            if n>0 then
              local stride=hasTenant and 3 or 2
              for base=1,n,128 do
                local finish=math.min(n,base+127)
                local mkeys={}
                local idx=0
                for i=base,finish do
                  local id=values[i*2-1]
                  idx=idx+1; mkeys[idx]=entPrefix..id
                  idx=idx+1; mkeys[idx]=tombPrefix..id
                  if hasTenant then idx=idx+1; mkeys[idx]=verPrefix..id..':tenant' end
                end
                local vals=redis.call('MGET',unpack(mkeys))
                local k=0
                for i=base,finish do
                  local p=vals[k+1]; local t=vals[k+2]; local o=hasTenant and vals[k+3] or false
                  k=k+stride
                  if p then bytes=bytes+#p end
                  if t then bytes=bytes+#t end
                  if o then bytes=bytes+#o end
                  if bytes>maxBytes then return {-1,{},{},{},{}} end
                  payloads[i]=p; tombstones[i]=t; if hasTenant then owners[i]=o end
                end
              end
            end
            return {available>count and 1 or 0,values,payloads,tombstones,owners}
            """;
}
