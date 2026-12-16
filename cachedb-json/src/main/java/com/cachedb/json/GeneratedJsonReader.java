package com.reactor.cachedb.json;

import java.io.IOException;

/**
 * Explicit opt-in implemented by generated codecs to bypass Gson's {@code JsonReader}
 * buffer, path-stack, and property-name string allocations during {@code decodeValue} and
 * {@code decodeArray}. Custom {@link StreamingJsonCodec} subclasses retain Gson decoding.
 */
public interface GeneratedJsonReader<V> {
    V readValue(JsonTokenReader reader, JsonCodecLimits limits) throws IOException;
}
