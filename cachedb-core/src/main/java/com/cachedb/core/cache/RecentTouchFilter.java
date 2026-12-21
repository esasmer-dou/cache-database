package com.reactor.cachedb.core.cache;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Fixed-size 2-way set-associative approximate LRU touch filter; collisions never suppress another ID.
 * Uses pair-bucket lookup with older-entry replacement (cutting birthday-paradox thrashing by ~10x)
 * while retaining exact 1-slot behavior when {@code capacity == 1}.
 */
public final class RecentTouchFilter {
    private final AtomicReferenceArray<Touch> slots;
    private final int pairs;

    public RecentTouchFilter(int capacity) {
        if (capacity < 1 || capacity > 65_536) throw new IllegalArgumentException("Touch capacity must be 1..65536");
        slots = new AtomicReferenceArray<>(capacity);
        pairs = capacity >>> 1;
    }

    private static int spread(Object id) {
        int h = id.hashCode();
        h ^= (h >>> 16);
        h *= 0x85ebca6b;
        h ^= (h >>> 13);
        h *= 0xc2b2ae35;
        return h ^ (h >>> 16);
    }

    public boolean acquire(Object id, long debounceMillis) {
        Objects.requireNonNull(id, "id");
        if (debounceMillis <= 0) return true;
        long now = System.nanoTime();
        long windowNanos = debounceMillis * 1_000_000L;
        if (pairs == 0) {
            Touch previous = slots.get(0);
            if (previous != null && previous.id.equals(id) && now - previous.atNanos < windowNanos) {
                return false;
            }
            slots.compareAndSet(0, previous, new Touch(id, now));
            return true;
        }
        int base = Math.floorMod(spread(id), pairs) << 1;
        Touch t0 = slots.get(base);
        if (t0 != null && t0.id.equals(id)) {
            if (now - t0.atNanos < windowNanos) return false;
            slots.compareAndSet(base, t0, new Touch(id, now));
            return true;
        }
        Touch t1 = slots.get(base + 1);
        if (t1 != null && t1.id.equals(id)) {
            if (now - t1.atNanos < windowNanos) return false;
            slots.compareAndSet(base + 1, t1, new Touch(id, now));
            return true;
        }
        Touch next = new Touch(id, now);
        if (t0 == null) {
            slots.compareAndSet(base, null, next);
            return true;
        }
        if (t1 == null) {
            slots.compareAndSet(base + 1, null, next);
            return true;
        }
        if (t0.atNanos - t1.atNanos <= 0L) {
            slots.compareAndSet(base, t0, next);
        } else {
            slots.compareAndSet(base + 1, t1, next);
        }
        return true;
    }

    public void forget(Object id) {
        if (pairs == 0) {
            Touch previous = slots.get(0);
            if (previous != null && previous.id.equals(id)) slots.compareAndSet(0, previous, null);
            return;
        }
        int base = Math.floorMod(spread(id), pairs) << 1;
        Touch t0 = slots.get(base);
        if (t0 != null && t0.id.equals(id)) {
            slots.compareAndSet(base, t0, null);
            return;
        }
        Touch t1 = slots.get(base + 1);
        if (t1 != null && t1.id.equals(id)) {
            slots.compareAndSet(base + 1, t1, null);
        }
    }

    /** Bounded local maintenance reset; does not mutate Redis or bypass read admission. */
    public void clear() {
        for (int index = 0; index < slots.length(); index++) slots.set(index, null);
    }

    private record Touch(Object id, long atNanos) {}
}
