if redis.call('GET',KEYS[1])~=ARGV[1] or redis.call('PTTL',KEYS[1])<=0 then return redis.error_reply('RETENTION_LEASE_LOST') end
local n=tonumber(ARGV[2]); local nf=tonumber(ARGV[3]); local guarded=ARGV[4]=='1'; local bytes=0
if n<1 or n>128 or nf<1 or nf>160 or #KEYS~=1+6*n or #ARGV~=4+nf+n then return redis.error_reply('RETENTION_INPUT_LIMIT') end
local fieldNames={}
for j=1,nf do fieldNames[j]=ARGV[4+j] end
local metaHlens={}
local ownerKeys={}
for i=1,n do
  local k=2+(i-1)*6
  local hlen=redis.call('HLEN',KEYS[k+4])
  if hlen>nf then return redis.error_reply('RETENTION_LAYOUT') end
  metaHlens[i]=hlen
  ownerKeys[i]=KEYS[k+2]
  for j=0,3 do
    local len=redis.call('STRLEN',KEYS[k+j])
    if (j==0 and len>262144) or (j==1 and len>20) or (j==2 and len>1024) or (j==3 and len>8192) then return redis.error_reply('RETENTION_INPUT_LIMIT') end
    bytes=bytes+len
  end
  if hlen > 0 then
    if hlen * 2 < nf then
      local present=redis.call('HKEYS',KEYS[k+4])
      for j=1,#present do
        local len=redis.call('HSTRLEN',KEYS[k+4],present[j])
        if len>4096 then return redis.error_reply('RETENTION_INPUT_LIMIT') end
        bytes=bytes+len
      end
    else
      for j=1,nf do
        local len=redis.call('HSTRLEN',KEYS[k+4],fieldNames[j])
        if len>4096 then return redis.error_reply('RETENTION_INPUT_LIMIT') end
        bytes=bytes+len
      end
    end
  end
  if guarded and (redis.call('HSTRLEN',KEYS[k+5],'generation')>19 or redis.call('HSTRLEN',KEYS[k+5],'state')>16) then
    return redis.error_reply('RETENTION_INPUT_LIMIT')
  end
  if bytes>4194304 then return redis.error_reply('RETENTION_INPUT_LIMIT') end
end
local ownerVals=redis.call('MGET',unpack(ownerKeys))
local genCache={}
local eligIdx={}
local eligGen={}
local batchKeys={}
local bk=0
local result={}
for i=1,n do
  local k=2+(i-1)*6
  local generation=''
  local owner=ownerVals[i] or ''
  local eligible=owner==ARGV[4+nf+i]
  if eligible and guarded then
    local gKey=KEYS[k+5]
    local gEntry=genCache[gKey]
    if gEntry == nil then
      local gv=redis.call('HMGET',gKey,'generation','state')
      local g=gv[1] or ''
      local ok=gv[2]=='OPEN'
        and string.match(g,'^[1-9][0-9]*$')~=nil and #g<=19
        and (#g<19 or g<='9223372036854775807')
      gEntry={ok=ok,gen=g}
      genCache[gKey]=gEntry
    end
    generation=gEntry.gen
    eligible=gEntry.ok
  end
  if not eligible then result[i]=false
  else
    eligIdx[#eligIdx+1]=i
    eligGen[#eligGen+1]=generation
    bk=bk+1; batchKeys[bk]=KEYS[k]
    bk=bk+1; batchKeys[bk]=KEYS[k+1]
    bk=bk+1; batchKeys[bk]=KEYS[k+3]
  end
end
local batchVals=(bk>0) and redis.call('MGET',unpack(batchKeys)) or nil
local emptyValues=nil
for idx=1,#eligIdx do
  local i=eligIdx[idx]
  local k=2+(i-1)*6
  local off=(idx-1)*3
  local row={batchVals[off+1] or false,batchVals[off+2] or false,ownerVals[i] or false,batchVals[off+3] or false}
  local values
  if metaHlens[i]==0 then
    if not emptyValues then
      emptyValues={}
      for j=1,nf do emptyValues[j]=false end
    end
    values=emptyValues
  else
    local hvals=redis.call('HMGET',KEYS[k+4],unpack(fieldNames))
    values={}
    local known=0
    for j=1,nf do local v=hvals[j]; values[j]=v or false; if v then known=known+1 end end
    if known~=metaHlens[i] then return redis.error_reply('RETENTION_LAYOUT') end
  end
  row[5]=values; row[6]=eligGen[idx]
  result[i]=row
end
return result
