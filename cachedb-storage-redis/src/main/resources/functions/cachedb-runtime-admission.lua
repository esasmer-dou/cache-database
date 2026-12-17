-- Standard-root namespace admission. Membership persists; expiry/death is never retirement.
local function cachedb_runtime_counts(key, runId)
    if redis.call('TYPE',key).ok~='hash' or redis.call('PTTL',key)~=-1 then error('CDB_RUNTIME_INCOMPLETE') end
    local vals=redis.call('HMGET',key,'schema','run_id','enrolled','required','pairs','state')
    if vals[1]~='2' or vals[2]~=(runId or cachedb_version_run_id()) then error('CDB_RUNTIME_INCOMPLETE') end
    local function count(s,max)
        if not s or #s>3 or not string.match(s,'^[0-9]+$') then error('CDB_RUNTIME_INCOMPLETE') end
        local n=tonumber(s)
        if tostring(n)~=s or n>max then error('CDB_RUNTIME_INCOMPLETE') end
        return n
    end
    local enrolled,required,pairs=count(vals[3],128),count(vals[4],128),count(vals[5],64)
    if enrolled<1 or redis.call('HLEN',key)~=9+enrolled+required+pairs then error('CDB_RUNTIME_INCOMPLETE') end
    local state=vals[6]
    if state~='COLLECTING' and state~='SEALED' and state~='REVIEW_REQUIRED' then error('CDB_RUNTIME_INCOMPLETE') end
    for _,field in ipairs({'approval','manifest','coverage'}) do
        local length=redis.call('HSTRLEN',key,field)
        if (required==0 and length~=0) or (required>0 and length~=64) then error('CDB_RUNTIME_INCOMPLETE') end
    end
    return enrolled,required,pairs,state
end
local function cachedb_runtime_admit(key,member,runId,batchCtx)
    local admitKey
    if batchCtx and batchCtx.runtime then
        admitKey=key..'\0'..member
        if batchCtx.runtime[admitKey] then return end
    end
    local enrolled,required,pairs,state
    if batchCtx and batchCtx.runtimeCounts and batchCtx.runtimeCounts[key] then
        local c=batchCtx.runtimeCounts[key]
        enrolled,required,pairs,state=c[1],c[2],c[3],c[4]
    else
        enrolled,required,pairs,state=cachedb_runtime_counts(key,runId)
        if batchCtx and batchCtx.runtimeCounts then
            batchCtx.runtimeCounts[key]={enrolled,required,pairs,state}
        end
    end
    local mem=redis.call('HMGET',key,'e:'..member,'m:'..member)
    if state~='SEALED' or enrolled~=required or pairs<1
        or mem[1]~='1' or mem[2]~='1' then error('CDB_RUNTIME_NOT_APPROVED') end
    if admitKey then batchCtx.runtime[admitKey]=true end
end
