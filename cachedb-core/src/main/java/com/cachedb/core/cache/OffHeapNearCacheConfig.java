package com.reactor.cachedb.core.cache;

/**
 * Bounded opt-in configuration for the zero-GC native off-heap ring-slab L1 near-cache tier.
 *
 * <p>Allows L1 near-cache capacity to scale far beyond the 64 MiB / 64,000-entry on-heap ceiling
 * while adding zero per-entry Java heap objects to the G1GC live set.
 */
public record OffHeapNearCacheConfig(
        boolean enabled,
        int maxEntries,
        long maxBytes,
        int ttlSeconds,
        int softTtlSeconds) {

    public static final int MAX_OFF_HEAP_ENTRIES = 4_000_000;
    public static final long MAX_OFF_HEAP_BYTES = 2L * 1024L * 1024L * 1024L; // 2 GiB

    public OffHeapNearCacheConfig {
        if (maxEntries < 0 || maxEntries > MAX_OFF_HEAP_ENTRIES) {
            throw new IllegalArgumentException("maxEntries must be 0.." + MAX_OFF_HEAP_ENTRIES);
        }
        if (maxBytes < 0 || maxBytes > MAX_OFF_HEAP_BYTES) {
            throw new IllegalArgumentException("maxBytes must be 0.." + MAX_OFF_HEAP_BYTES);
        }
        if (ttlSeconds < 0 || ttlSeconds > 3600) {
            throw new IllegalArgumentException("ttlSeconds must be 0..3600");
        }
        if (softTtlSeconds < 0 || (softTtlSeconds > 0 && (ttlSeconds == 0 || softTtlSeconds >= ttlSeconds))) {
            throw new IllegalArgumentException("softTtlSeconds must be 0 or smaller than ttlSeconds");
        }
        if (enabled && (maxEntries < 16 || maxBytes < 65_536L || ttlSeconds <= 0)) {
            throw new IllegalArgumentException("Enabled off-heap near-cache requires >=16 entries, >=64 KiB, and ttlSeconds > 0");
        }
    }

    public static OffHeapNearCacheConfig disabled() {
        return new OffHeapNearCacheConfig(false, 0, 0L, 0, 0);
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private boolean enabled;
        private int maxEntries = 250_000;
        private long maxBytes = 128L * 1024L * 1024L;
        private int ttlSeconds = 30;
        private int softTtlSeconds;

        public Builder enabled(boolean enabled) {
            this.enabled = enabled;
            return this;
        }

        public Builder maxEntries(int maxEntries) {
            this.maxEntries = maxEntries;
            return this;
        }

        public Builder maxBytes(long maxBytes) {
            this.maxBytes = maxBytes;
            return this;
        }

        public Builder ttlSeconds(int ttlSeconds) {
            this.ttlSeconds = ttlSeconds;
            return this;
        }

        public Builder softTtlSeconds(int softTtlSeconds) {
            this.softTtlSeconds = softTtlSeconds;
            return this;
        }

        public OffHeapNearCacheConfig build() {
            return new OffHeapNearCacheConfig(enabled, maxEntries, maxBytes, ttlSeconds, softTtlSeconds);
        }
    }
}
