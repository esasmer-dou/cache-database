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
  for j=1,nf do
    local len=redis.call('HSTRLEN',KEYS[k+4],fieldNames[j])
    if len>4096 then return redis.error_reply('RETENTION_INPUT_LIMIT') end
    bytes=bytes+len
  end
  if guarded and (redis.call('HSTRLEN',KEYS[k+5],'generation')>19 or redis.call('HSTRLEN',KEYS[k+5],'state')>16) then
    return redis.error_reply('RETENTION_INPUT_LIMIT')
  end
  if bytes>4194304 then return redis.error_reply('RETENTION_INPUT_LIMIT') end
end
local ownerVals=redis.call('MGET',unpack(ownerKeys))
local genCache={}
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
    local rowVals=redis.call('MGET',KEYS[k],KEYS[k+1],KEYS[k+2],KEYS[k+3])
    local row={rowVals[1] or false,rowVals[2] or false,rowVals[3] or false,rowVals[4] or false}
    local hvals=redis.call('HMGET',KEYS[k+4],unpack(fieldNames))
    local values={}
    local known=0
    for j=1,nf do local v=hvals[j]; values[j]=v or false; if v then known=known+1 end end
    if known~=metaHlens[i] then return redis.error_reply('RETENTION_LAYOUT') end
    row[5]=values; row[6]=generation
    result[i]=row
  end
end
return result
