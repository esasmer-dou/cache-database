package com.reactor.cachedb.core.projection;

import com.reactor.cachedb.core.model.EntityCodec;

import java.util.Map;

public final class ProjectionEntityCodec<P, ID> implements EntityCodec<P> {

    private final EntityProjection<?, P, ID> projection;

    public ProjectionEntityCodec(EntityProjection<?, P, ID> projection) {
        this.projection = projection;
    }

    @Override
    public boolean binaryWireCodec() {
        return projection.codec().binaryWireCodec();
    }

    @Override
    public String toBinaryRedisValue(P entity) {
        return projection.codec().toBinaryRedisValue(entity);
    }

    @Override
    public P fromBinaryRedisValue(String encoded) {
        return projection.codec().fromBinaryRedisValue(encoded);
    }

    @Override
    public byte[] toWireBytes(P entity) {
        return projection.codec().toWireBytes(entity);
    }

    @Override
    public P fromWireBytes(byte[] wire) {
        return projection.codec().fromWireBytes(wire);
    }

    @Override
    public P fromWireBytes(byte[] wire, int offset, int length) {
        return projection.codec().fromWireBytes(wire, offset, length);
    }

    @Override
    public String toRedisValue(P entity) {
        return projection.codec().binaryWireCodec()
                ? projection.codec().toBinaryRedisValue(entity)
                : projection.codec().toRedisValue(entity);
    }

    @Override
    public P fromRedisValue(String encoded) {
        return projection.codec().fromRedisValue(encoded);
    }

    @Override
    public boolean directColumnAccess() {
        return true;
    }

    @Override
    public Object entityColumnValue(P entity, String columnName) {
        return projection.columnValue(entity, columnName);
    }

    @Override
    public Map<String, Object> toColumns(P entity) {
        return projection.columnExtractor().apply(entity);
    }
}
