package com.reactor.cachedb.redis;

import com.reactor.cachedb.core.model.EntityCodec;
import com.reactor.cachedb.core.query.QueryGroup;
import com.reactor.cachedb.core.query.QuerySort;
import com.reactor.cachedb.core.route.RouteCacheContract;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Single-flight read-through coalescing value boxes and deep-immutability clone-on-share helpers.
 *
 * <p>Avoids encoding/decoding overhead for the first caller (and all callers when the entity is
 * deeply immutable), while guaranteeing mutable entities are never shared unsafely across threads.
 */
final class RedisSingleFlightBoxes {

    private RedisSingleFlightBoxes() {}

    static final class SingleFlightEntity<T> {
        final T direct;
        final AtomicBoolean directClaimed = new AtomicBoolean();
        volatile String encoded;

        SingleFlightEntity(T direct, String encoded) {
            this.direct = direct;
            this.encoded = encoded;
        }
    }

    static final class SingleFlightList<T> {
        final List<T> direct;
        final AtomicBoolean directClaimed = new AtomicBoolean();
        volatile List<String> encoded;

        SingleFlightList(List<T> direct) {
            this.direct = direct == null ? List.of() : List.copyOf(direct);
        }
    }

    record ReadFlightKey(String kind, Object selection, RouteCacheContract contract) {}

    record QueryFlightSelection(
            QueryGroup root,
            List<QuerySort> sorts,
            int offset,
            int limit,
            int timeout,
            Set<String> includes,
            Map<String, Integer> relationLimits) {}

    static <T> Optional<T> unwrapEntity(
            SingleFlightEntity<T> box, boolean deeplyImmutable, EntityCodec<T> codec) {
        if (box == null) {
            return Optional.empty();
        }
        if (deeplyImmutable || box.directClaimed.compareAndSet(false, true)) {
            return Optional.of(box.direct);
        }
        String serialized = box.encoded;
        if (serialized == null) {
            serialized = codec.toRedisValue(box.direct);
            box.encoded = serialized;
        }
        return Optional.of(codec.fromRedisValue(serialized));
    }

    static <T> List<T> unwrapList(
            SingleFlightList<T> box,
            boolean deeplyImmutable,
            EntityCodec<T> codec,
            long maxResultCharacters) {
        if (box == null || box.direct.isEmpty()) {
            return List.of();
        }
        if (deeplyImmutable || box.directClaimed.compareAndSet(false, true)) {
            return box.direct;
        }
        List<String> serialized = box.encoded;
        if (serialized == null) {
            serialized = encodeRows(box.direct, codec, maxResultCharacters);
            box.encoded = serialized;
        }
        return decodeRows(serialized, codec);
    }

    private static <T> List<String> encodeRows(
            List<T> rows, EntityCodec<T> codec, long maxResultCharacters) {
        ArrayList<String> values = new ArrayList<>(rows.size());
        long characters = 0L;
        for (T entity : rows) {
            String value = codec.toRedisValue(entity);
            characters += value.length();
            if (characters > maxResultCharacters) {
                throw new IllegalArgumentException(
                        "Read-through flight exceeds maxResultCharacters=" + maxResultCharacters);
            }
            values.add(value);
        }
        return List.copyOf(values);
    }

    private static <T> List<T> decodeRows(List<String> values, EntityCodec<T> codec) {
        ArrayList<T> rows = new ArrayList<>(values.size());
        for (String value : values) {
            rows.add(codec.fromRedisValue(value));
        }
        return rows;
    }
}
