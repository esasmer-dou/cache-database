package com.reactor.cachedb.core.projection;

import java.nio.charset.StandardCharsets;

public interface ProjectionCodec<P> {
    String toRedisValue(P projection);
    P fromRedisValue(String encoded);

    default boolean binaryWireCodec() {
        return false;
    }

    default String toBinaryRedisValue(P projection) {
        return toRedisValue(projection);
    }

    default P fromBinaryRedisValue(String encoded) {
        return fromRedisValue(encoded);
    }

    default byte[] toWireBytes(P projection) {
        String text = toRedisValue(projection);
        return text == null ? null : text.getBytes(StandardCharsets.UTF_8);
    }

    default P fromWireBytes(byte[] wire) {
        return fromRedisValue(wire == null ? null : new String(wire, StandardCharsets.UTF_8));
    }

    default P fromWireBytes(byte[] wire, int offset, int length) {
        if (wire == null) {
            return fromWireBytes((byte[]) null);
        }
        if (offset == 0 && length == wire.length) {
            return fromWireBytes(wire);
        }
        byte[] slice = new byte[length];
        System.arraycopy(wire, offset, slice, 0, length);
        return fromWireBytes(slice);
    }
}
