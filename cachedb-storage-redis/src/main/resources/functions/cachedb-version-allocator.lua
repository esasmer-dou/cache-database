-- Shared bounded tenant allocator. No SQL and no Lua floating-point version serialization.
-- Cache run_id in a library upvalue: Redis run_id is immutable for the lifetime of the server process.
local cachedb_cached_run_id = nil
local function cachedb_version_run_id()
    if cachedb_cached_run_id then return cachedb_cached_run_id end
    local info=redis.call('INFO','SERVER')
    local id=string.match(info,'run_id:([0-9a-f]+)')
    if not id or #id~=40 then error('CDB_VERSION_RECOVERY_REQUIRED') end
    cachedb_cached_run_id=id
    return id
end
local function cachedb_decimal(value)
    return value and #value<=16 and string.match(value,'^[0-9]+$')
        and (value=='0' or string.sub(value,1,1)~='0')
        and (#value<16 or value<='9007199254740991')
end
local function cachedb_decimal_less(a,b)
    if #a~=#b then return #a<#b end
    return a<b
end
local function cachedb_version_fail(generationKey,reason)
    redis.call('HSET',generationKey,'state','CLOSED')
    error(reason)
end
local function cachedb_version_assert(generationKey,allocatorKey,counterKey,generation,runId,expectedEpoch)
    local gEpoch = expectedEpoch
    if gEpoch == nil then
        local gVals=redis.call('HMGET',generationKey,'generation','epoch')
        if gVals[1]~=generation then
            cachedb_version_fail(generationKey,'CDB_VERSION_RECOVERY_REQUIRED')
        end
        gEpoch = gVals[2]
    end
    local aVals=redis.call('HMGET',allocatorKey,'generation','control_epoch','run_id','floor','ceiling')
    if aVals[1]~=generation
        or aVals[2]~=gEpoch
        or aVals[3]~=runId
        or redis.call('HSTRLEN',allocatorKey,'inventory')~=64
        or redis.call('PTTL',allocatorKey)~=-1 or redis.call('PTTL',counterKey)~=-1 then
        cachedb_version_fail(generationKey,'CDB_VERSION_RECOVERY_REQUIRED')
    end
    local current=redis.call('GET',counterKey)
    local floor=aVals[4]
    local ceiling=aVals[5]
    if not cachedb_decimal(current) or not cachedb_decimal(floor) or not cachedb_decimal(ceiling)
        or cachedb_decimal_less(current,floor) or cachedb_decimal_less(ceiling,current) then
        cachedb_version_fail(generationKey,'CDB_VERSION_RECOVERY_REQUIRED')
    end
    return current,ceiling
end
local function cachedb_version_next(generationKey,allocatorKey,counterKey,generation,minimum,runId,batchCtx)
    local current,ceiling,memoEntry
    if batchCtx and batchCtx.alloc then
        local memoKey=generationKey..'\0'..allocatorKey..'\0'..counterKey..'\0'..generation
        memoEntry=batchCtx.alloc[memoKey]
        if memoEntry then
            current,ceiling=memoEntry.current,memoEntry.ceiling
        else
            local gVals=redis.call('HMGET',generationKey,'state','generation','epoch')
            if gVals[1]~='OPEN' or gVals[2]~=generation then error('TENANT_GENERATION_REJECTED') end
            local resolvedRun=runId or batchCtx.runId
            if not resolvedRun then
                resolvedRun=cachedb_version_run_id()
                batchCtx.runId=resolvedRun
            end
            current,ceiling=cachedb_version_assert(generationKey,allocatorKey,counterKey,generation,resolvedRun,gVals[3])
            memoEntry={current=current,ceiling=ceiling}
            batchCtx.alloc[memoKey]=memoEntry
        end
    else
        local gVals=redis.call('HMGET',generationKey,'state','generation','epoch')
        if gVals[1]~='OPEN' or gVals[2]~=generation then error('TENANT_GENERATION_REJECTED') end
        current,ceiling=cachedb_version_assert(generationKey,allocatorKey,counterKey,generation,runId or cachedb_version_run_id(),gVals[3])
    end
    if not cachedb_decimal(minimum) or cachedb_decimal_less(current,minimum) then
        cachedb_version_fail(generationKey,'CDB_VERSION_HIGHWATER_MISMATCH')
    end
    if not cachedb_decimal_less(current,ceiling) then error('CDB_VERSION_RANGE_EXHAUSTED') end
    local nextVer=redis.call('INCR',counterKey)
    local nextText=nextVer<100000000000000 and tostring(nextVer) or redis.call('GET',counterKey)
    if memoEntry then memoEntry.current=nextText end
    return nextText
end
