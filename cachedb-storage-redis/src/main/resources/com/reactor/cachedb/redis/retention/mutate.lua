-- cachedb_delete comes from the explicit shared canonical resource.
local owner=ARGV[1]
if redis.call('GET',KEYS[1])~=owner or redis.call('PTTL',KEYS[1])<=0 then return redis.error_reply('RETENTION_LEASE_LOST') end
local mode=ARGV[2]; local cutoff=tonumber(ARGV[3]); local n=tonumber(ARGV[4]); local p=5
if (mode~='DELETE' and mode~='EVICT_CACHE') or n<1 or n>128 then return redis.error_reply('RETENTION_INPUT_LIMIT') end
local function str(i) return redis.call('GET',KEYS[i]) or '' end
local typeCache={}
local function typ(i,want)
  if i==0 then return true end
  local t=typeCache[i]
  if not t then t=redis.call('TYPE',KEYS[i]).ok; typeCache[i]=t end
  return t=='none' or t==want
end
local function payloadMatches(cur, expected)
  if string.sub(expected, 1, 5) == 'sha1:' then
    return cur ~= '' and redis.sha1hex(cur) == string.sub(expected, 6)
  end
  return cur == expected
end
local rows={}; local allocatorRunId=nil; local genChecked={}
local rowIds={}; local rowStrKeys={}; local rs=0
for r=1,n do
  local x={}; x.id=ARGV[p]; x.score=ARGV[p+1]; x.version=ARGV[p+2]; x.owner=ARGV[p+3]; x.hot=ARGV[p+4]; x.payload=ARGV[p+5]; p=p+6
  x.gkey=tonumber(ARGV[p]); x.akey=tonumber(ARGV[p+1]); x.counter=tonumber(ARGV[p+2]); x.gen=ARGV[p+3]; x.token=ARGV[p+4]; x.scope=ARGV[p+5]; p=p+6
  x.channel=ARGV[p]; x.message=ARGV[p+1]; p=p+2
  x.k={}
  for j=1,9 do x.k[j]=tonumber(ARGV[p]); p=p+1 end
  x.meta=tonumber(ARGV[p]); x.hotkey=tonumber(ARGV[p+1]); x.admission=tonumber(ARGV[p+2]); x.byteskey=tonumber(ARGV[p+3]); x.bytes=tonumber(ARGV[p+4]); p=p+5
  x.fields={}; local nf=tonumber(ARGV[p]); p=p+1
  for j=1,nf do x.fields[j]={ARGV[p],ARGV[p+1]}; p=p+2 end
  x.sets={}; local ns=tonumber(ARGV[p]); p=p+1
  for j=1,ns do x.sets[j]=tonumber(ARGV[p]); p=p+1 end
  x.sorted={}; local nz=tonumber(ARGV[p]); p=p+1
  for j=1,nz do x.sorted[j]=tonumber(ARGV[p]); p=p+1 end
  x.args={}; local na=tonumber(ARGV[p]); p=p+1
  for j=1,na do x.args[j]=ARGV[p]; p=p+1 end
  if not typ(x.k[1],'string') or not typ(x.k[2],'string') or not typ(x.k[3],'string')
     or not typ(x.k[4],'stream') or not typ(x.k[5],'hash') or not typ(x.k[6],'string')
     or not typ(x.k[7],'stream') or not typ(x.k[8],'hash') or not typ(x.k[9],'string')
     or not typ(x.meta,'hash') or not typ(x.hotkey,'string') or not typ(x.gkey,'hash')
     or not typ(x.byteskey,'string') or not typ(x.akey,'hash') or not typ(x.counter,'string') then return redis.error_reply('RETENTION_LAYOUT') end
  for _,k in ipairs(x.sets) do if not typ(k,'set') then return redis.error_reply('RETENTION_LAYOUT') end end
  for _,k in ipairs(x.sorted) do if not typ(k,'zset') then return redis.error_reply('RETENTION_LAYOUT') end end
  if mode=='DELETE' then
    if (na~=21 and na~=29) or x.args[14]~=x.id or x.args[21]~=x.version
        or x.args[17]~=x.channel or x.args[18]~=x.message
        or (x.owner~='' and (x.args[19]~='cachedb:tenant:v1' or x.args[20]~=x.owner))
        or (x.gkey~=0 and (na~=29 or x.args[22]~='cachedb:generation:v1'
            or x.args[23]~='9' or x.args[24]~=x.gen or x.args[25]~=x.token or x.args[26]~=x.scope
            or x.args[27]~='cachedb:version-range:v1' or x.args[28]~='10' or x.args[29]~='11' or x.akey==0 or x.counter==0))
        or (x.gkey==0 and na~=21) then return redis.error_reply('RETENTION_LAYOUT') end
  elseif na~=0 then return redis.error_reply('RETENTION_LAYOUT') end
  rowIds[r]=x.id
  rs=rs+1; rowStrKeys[rs]=KEYS[x.k[1]]
  rs=rs+1; rowStrKeys[rs]=KEYS[x.k[2]]
  rs=rs+1; rowStrKeys[rs]=KEYS[x.k[9]]
  rs=rs+1; rowStrKeys[rs]=KEYS[x.hotkey]
  rows[r]=x
end
if p~=#ARGV+1 then return redis.error_reply('RETENTION_INPUT_LIMIT') end
local rowScores=redis.call('ZMSCORE',KEYS[2],unpack(rowIds))
local rowStrVals=redis.call('MGET',unpack(rowStrKeys))
for r=1,n do
  local x=rows[r]
  local current=rowScores[r]
  local off=(r-1)*4
  local curPayload=rowStrVals[off+1] or ''
  local curVersion=rowStrVals[off+2] or ''
  local curOwner=rowStrVals[off+3] or ''
  local curHot=rowStrVals[off+4] or ''
  x.existed=(rowStrVals[off+1] ~= false) and 1 or 0
  x.ok=current and tonumber(current)==tonumber(x.score) and tonumber(current)<=cutoff
    and #curPayload<=262144 and payloadMatches(curPayload,x.payload)
    and curVersion==x.version and curOwner==x.owner and curHot==x.hot
    and (x.admission==0 or redis.call('EXISTS',KEYS[x.admission])==0)
    and redis.call('HLEN',KEYS[x.meta])==#x.fields
  if x.ok and #x.fields>0 then
    if #x.fields==1 then
      if redis.call('HGET',KEYS[x.meta],x.fields[1][1])~=x.fields[1][2] then x.ok=false end
    else
      local fnames={}
      for fi=1,#x.fields do fnames[fi]=x.fields[fi][1] end
      local fvals=redis.call('HMGET',KEYS[x.meta],unpack(fnames))
      for fi=1,#x.fields do if fvals[fi]~=x.fields[fi][2] then x.ok=false; break end end
    end
  end
  if x.gkey~=0 then
    local gkeyId=x.gkey..':'..x.gen
    local gok=genChecked[gkeyId]
    if gok==nil then
      local gv=redis.call('HMGET',KEYS[x.gkey],'state','generation')
      gok=(gv[1]=='OPEN' and gv[2]==x.gen)
      genChecked[gkeyId]=gok
    end
    if not gok then x.ok=false end
  end
end
-- Check the entire batch before the first mutation. Redis script errors are not a rollback.
local allocations={}; local verifiedAlloc={}; local aclMemo={}
local function aclKey(cmd,key,...)
  local mk=cmd..'\0'..key
  if aclMemo[mk] then return end
  if not redis.acl_check_cmd(cmd,key,...) then error('RETENTION_ACL') end
  aclMemo[mk]=true
end
for _,x in ipairs(rows) do
  if x.ok then
    if x.channel~='' then aclKey('PUBLISH',x.channel,x.message) end
    aclKey('DEL',KEYS[x.k[1]]); aclKey('DEL',KEYS[x.meta]); aclKey('DEL',KEYS[x.hotkey])
    for _,k in ipairs(x.sets) do aclKey('SREM',KEYS[k],x.id) end
    for _,k in ipairs(x.sorted) do aclKey('ZREM',KEYS[k],x.id) end
    if x.byteskey~=0 then
      if redis.call('EXISTS',KEYS[x.byteskey])==1 and not tonumber(str(x.byteskey)) then return redis.error_reply('RETENTION_LAYOUT') end
      aclKey('DECRBY',KEYS[x.byteskey],tostring(x.bytes)); aclKey('DEL',KEYS[x.byteskey])
    end
    if mode=='DELETE' then
      if x.gkey~=0 then
        if not allocatorRunId then allocatorRunId=cachedb_version_run_id() end
        local aKey=x.gkey..':'..x.akey..':'..x.counter..':'..x.gen
        local cachedA=verifiedAlloc[aKey]
        local current,ceiling
        if cachedA then
          current,ceiling=cachedA[1],cachedA[2]
        else
          current,ceiling=cachedb_version_assert(KEYS[x.gkey],KEYS[x.akey],KEYS[x.counter],x.gen,allocatorRunId)
          verifiedAlloc[aKey]={current,ceiling}
        end
        if not cachedb_decimal(x.version) or cachedb_decimal_less(current,x.version) then
          cachedb_version_fail(KEYS[x.gkey],'CDB_VERSION_HIGHWATER_MISMATCH')
        end
        local needed=(allocations[x.counter] or 0)+1;allocations[x.counter]=needed
        if tonumber(current)+needed>tonumber(ceiling) then return redis.error_reply('CDB_VERSION_RANGE_EXHAUSTED') end
        aclKey('INCR',KEYS[x.counter]); aclKey('SET',KEYS[x.k[2]],'1')
      else aclKey('INCR',KEYS[x.k[2]]) end
      aclKey('SET',KEYS[x.k[3]],'1'); aclKey('SETEX',KEYS[x.k[3]],'1','1')
      if x.args[5]=='1' then
        aclKey('HSET',KEYS[x.k[5]],'id',x.id); aclKey('HDEL',KEYS[x.k[5]],'traceMetadata','tenantGeneration','tenantToken','generationScope')
        aclKey('HINCRBY',KEYS[x.k[8]],'payloadCount','1'); aclKey('SETNX',KEYS[x.k[6]],'1')
        aclKey('SET',KEYS[x.k[6]],'1'); aclKey('XADD',KEYS[x.k[7]],'*','id',x.id)
      else aclKey('XADD',KEYS[x.k[4]],'*','id',x.id) end
    end
  end
end
local result={}
local batchCtx={gen={},pubAcl={},alloc={},runId=allocatorRunId,payloadDelta={},pendingDelta={}}
local sremByKey={}; local zremByKey={}; local delKeys={}; local bytesDecrByKey={}
for _,x in ipairs(rows) do
  if not x.ok then result[#result+1]={0,0}
  else
    local existed=x.existed
    if mode=='DELETE' then
      local dk={}; for j=1,8 do dk[j]=KEYS[x.k[j]] end
      if x.gkey~=0 then dk[#dk+1]=KEYS[x.gkey];dk[#dk+1]=KEYS[x.akey];dk[#dk+1]=KEYS[x.counter] end
      dk[#dk+1]=KEYS[x.k[9]]
      local version=cachedb_delete(dk,x.args,allocatorRunId,batchCtx)
      if type(version)~='number' or version<=0 then return redis.error_reply('RETENTION_CONFLICT') end
    else
      delKeys[#delKeys+1]=KEYS[x.k[1]]
      if x.channel~='' then redis.call('PUBLISH',x.channel,x.message) end
    end
    for _,k in ipairs(x.sets) do
      local arr=sremByKey[k]; if not arr then arr={}; sremByKey[k]=arr end
      arr[#arr+1]=x.id
    end
    for _,k in ipairs(x.sorted) do
      local arr=zremByKey[k]; if not arr then arr={}; zremByKey[k]=arr end
      arr[#arr+1]=x.id
    end
    delKeys[#delKeys+1]=KEYS[x.meta]
    delKeys[#delKeys+1]=KEYS[x.hotkey]
    if x.byteskey~=0 then
      bytesDecrByKey[x.byteskey]=(bytesDecrByKey[x.byteskey] or 0)+x.bytes
    end
    result[#result+1]={1,existed}
  end
end
for k,arr in pairs(sremByKey) do
  for s=1,#arr,500 do redis.call('SREM',KEYS[k],unpack(arr,s,math.min(#arr,s+499))) end
end
for k,arr in pairs(zremByKey) do
  for s=1,#arr,500 do redis.call('ZREM',KEYS[k],unpack(arr,s,math.min(#arr,s+499))) end
end
for s=1,#delKeys,500 do
  redis.call('DEL',unpack(delKeys,s,math.min(#delKeys,s+499)))
end
for bk,total in pairs(bytesDecrByKey) do
  if redis.call('EXISTS',KEYS[bk])==1 then
    local remain=redis.call('DECRBY',KEYS[bk],total)
    if remain<=0 then redis.call('DEL',KEYS[bk]) end
  end
end
for statsKey,delta in pairs(batchCtx.payloadDelta) do
  if delta>0 then redis.call('HINCRBY',statsKey,'payloadCount',delta) end
end
for statsKey,delta in pairs(batchCtx.pendingDelta) do
  if delta>0 then redis.call('HINCRBY',statsKey,'pendingCount',delta) end
end
return result
