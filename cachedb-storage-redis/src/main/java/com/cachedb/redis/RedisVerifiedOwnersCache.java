package com.reactor.cachedb.redis;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Bounded in-memory cache of verified entity-to-tenant ownership mappings.
 *
 * <p>Uses symmetric {@value #ENTRY_OVERHEAD_BYTES}-byte per-entry accounting on insert, overwrite,
 * and partial 25% eviction so {@link #approxBytes()} stays drift-free across arbitrary churn and
 * prevents cold-cache thundering herds on {@code :tenant} GETs.
 */
final class RedisVerifiedOwnersCache {

    static final long ENTRY_OVERHEAD_BYTES = 128L;
    static final int MAX_ENTRIES = 16_384;
    static final long MAX_BYTES = 4L * 1024 * 1024;
    static final int MAX_KEY_LENGTH = 4096;

    private final ConcurrentHashMap<String, String> owners = new ConcurrentHashMap<>(256);
    private final AtomicLong approxBytes = new AtomicLong();
    private final AtomicBoolean evicting = new AtomicBoolean();

    String get(Object id) {
        return owners.get(String.valueOf(id));
    }

    int size() {
        return owners.size();
    }

    long approxBytes() {
        return approxBytes.get();
    }

    long exactBytesForVerification() {
        long total = 0L;
        for (var entry : owners.entrySet()) {
            total += entryBytes(entry.getKey(), entry.getValue());
        }
        return total;
    }

    void put(Object id, String owner) {
        String key = String.valueOf(id);
        if (key.length() > MAX_KEY_LENGTH) {
            return;
        }
        if ((owners.size() >= MAX_ENTRIES || approxBytes.get() >= MAX_BYTES)
                && !owners.containsKey(key)
                && evicting.compareAndSet(false, true)) {
            try {
                // Partial 25% eviction prevents a cold-cache thundering herd on :tenant GETs.
                int toRemove = Math.max(1, owners.size() >>> 2);
                var it = owners.entrySet().iterator();
                long freedBytes = 0L;
                while (toRemove-- > 0 && it.hasNext()) {
                    var entry = it.next();
                    String evictKey = entry.getKey();
                    String evictVal = entry.getValue();
                    if (owners.remove(evictKey, evictVal)) {
                        freedBytes += entryBytes(evictKey, evictVal);
                    }
                }
                if (freedBytes > 0L) {
                    long remaining = approxBytes.addAndGet(-freedBytes);
                    if (remaining < 0L || owners.isEmpty()) {
                        approxBytes.set(0L);
                    }
                }
            } finally {
                evicting.set(false);
            }
        }
        String previous = owners.put(key, owner);
        long delta = entryBytes(key, owner);
        if (previous != null) {
            delta -= entryBytes(key, previous);
        }
        if (delta != 0L) {
            approxBytes.addAndGet(delta);
        }
    }

    private static long entryBytes(String key, String value) {
        return ENTRY_OVERHEAD_BYTES + 2L * (key.length() + value.length());
    }
}
