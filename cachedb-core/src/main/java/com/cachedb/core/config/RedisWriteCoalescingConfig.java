package com.reactor.cachedb.core.config;

/**
 * Bounded opt-in configuration for adaptive concurrent write micro-batching ({@code save}/{@code saveWithReceipt}).
 *
 * <p>Disabled by default so single-writer latency and legacy behavior remain unchanged unless explicitly opted in.
 */
public record RedisWriteCoalescingConfig(
        boolean enabled,
        int maxBatchSize,
        int maxLingerMicros,
        int maxQueuedRequests,
        long timeoutMillis) {

    public RedisWriteCoalescingConfig {
        if (maxBatchSize < 1 || maxBatchSize > 128) {
            throw new IllegalArgumentException("maxBatchSize must be 1..128");
        }
        if (maxLingerMicros < 0 || maxLingerMicros > 5_000) {
            throw new IllegalArgumentException("maxLingerMicros must be 0..5000");
        }
        if (maxQueuedRequests < 1 || maxQueuedRequests > 4_096) {
            throw new IllegalArgumentException("maxQueuedRequests must be 1..4096");
        }
        if (timeoutMillis < 10L || timeoutMillis > 30_000L) {
            throw new IllegalArgumentException("timeoutMillis must be 10..30000");
        }
    }

    public static RedisWriteCoalescingConfig disabled() {
        return new RedisWriteCoalescingConfig(false, 64, 0, 512, 5_000L);
    }

    public static RedisWriteCoalescingConfig defaults() {
        return new RedisWriteCoalescingConfig(true, 64, 0, 512, 5_000L);
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private boolean enabled = false;
        private int maxBatchSize = 64;
        private int maxLingerMicros = 0;
        private int maxQueuedRequests = 512;
        private long timeoutMillis = 5_000L;

        public Builder enabled(boolean enabled) {
            this.enabled = enabled;
            return this;
        }

        public Builder maxBatchSize(int maxBatchSize) {
            this.maxBatchSize = maxBatchSize;
            return this;
        }

        public Builder maxLingerMicros(int maxLingerMicros) {
            this.maxLingerMicros = maxLingerMicros;
            return this;
        }

        public Builder maxQueuedRequests(int maxQueuedRequests) {
            this.maxQueuedRequests = maxQueuedRequests;
            return this;
        }

        public Builder timeoutMillis(long timeoutMillis) {
            this.timeoutMillis = timeoutMillis;
            return this;
        }

        public RedisWriteCoalescingConfig build() {
            return new RedisWriteCoalescingConfig(
                    enabled, maxBatchSize, maxLingerMicros, maxQueuedRequests, timeoutMillis);
        }
    }
}
