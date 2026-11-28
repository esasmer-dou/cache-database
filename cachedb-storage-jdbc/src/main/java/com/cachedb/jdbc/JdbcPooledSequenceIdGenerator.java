package com.reactor.cachedb.jdbc;

import java.sql.*;
import java.util.Objects;

import javax.sql.DataSource;

/**
 * Buffers actual sequence values, so other applications may use the same increment-one sequence.
 */
public final class JdbcPooledSequenceIdGenerator {
    private static final SequenceBlock EMPTY_BLOCK = new SequenceBlock(new long[0]);

    private static final class SequenceBlock {
        final long[] ids;
        final java.util.concurrent.atomic.AtomicInteger cursor = new java.util.concurrent.atomic.AtomicInteger();

        SequenceBlock(long[] ids) {
            this.ids = ids;
        }
    }

    private final DataSource source;
    private final String sequence;
    private final int allocationSize;
    private final int queryTimeoutSeconds;
    private volatile SequenceBlock currentBlock = EMPTY_BLOCK;
    private final java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();

    public JdbcPooledSequenceIdGenerator(DataSource source, String sequence, int allocationSize) {
        this(source, sequence, allocationSize, 5);
    }

    public JdbcPooledSequenceIdGenerator(
            DataSource source, String sequence, int allocationSize, int timeoutSeconds) {
        this.source = Objects.requireNonNull(source, "source");
        if (sequence == null
                || !sequence.matches("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)*"))
            throw new IllegalArgumentException("Unsafe sequence identifier");
        if (allocationSize < 1
                || allocationSize > 1000
                || timeoutSeconds < 1
                || timeoutSeconds > 300)
            throw new IllegalArgumentException("Invalid sequence allocation size/timeout");
        this.sequence = sequence;
        this.allocationSize = allocationSize;
        this.queryTimeoutSeconds = timeoutSeconds;
    }

    public long nextId() {
        while (true) {
            SequenceBlock block = currentBlock;
            int idx = block.cursor.getAndIncrement();
            if (idx < block.ids.length) {
                return block.ids[idx];
            }
            lock.lock();
            try {
                if (currentBlock == block) {
                    currentBlock = allocateBlock();
                }
            } finally {
                lock.unlock();
            }
        }
    }

    public int remaining() {
        SequenceBlock block = currentBlock;
        return Math.max(0, block.ids.length - block.cursor.get());
    }

    private SequenceBlock allocateBlock() {
        try (var connection = source.getConnection()) {
            String product = connection.getMetaData().getDatabaseProductName();
            String sql = allocationSql(product, sequence, allocationSize);
            long[] next = new long[allocationSize];
            try (var statement = connection.prepareStatement(sql)) {
                statement.setQueryTimeout(queryTimeoutSeconds);
                statement.setFetchSize(allocationSize);
                try (var result = statement.executeQuery()) {
                    int count = 0;
                    while (result.next()) {
                        if (count >= allocationSize)
                            throw new IllegalStateException("Sequence returned too many IDs");
                        next[count++] = result.getLong(1);
                    }
                    if (count != allocationSize)
                        throw new IllegalStateException("Incomplete sequence allocation");
                }
            }
            return new SequenceBlock(next);
        } catch (SQLException failure) {
            throw new IllegalStateException(
                    "Sequence allocation failed (SQLState=" + failure.getSQLState() + ")", failure);
        }
    }

    static String allocationSql(String product, String sequence, int size) {
        return switch (product) {
            case "PostgreSQL" ->
                    "SELECT nextval('" + sequence + "') FROM generate_series(1," + size + ")";
            case "Microsoft SQL Server" ->
                    "SELECT NEXT VALUE FOR "
                            + sequence
                            + " FROM (VALUES "
                            + String.join(",", java.util.Collections.nCopies(size, "(0)"))
                            + ") AS ids(n)";
            case "Oracle" ->
                    "SELECT "
                            + sequence
                            + ".NEXTVAL FROM (SELECT LEVEL FROM dual CONNECT BY LEVEL <= "
                            + size
                            + ")";
            case "H2" -> "SELECT NEXT VALUE FOR " + sequence + " FROM SYSTEM_RANGE(1," + size + ")";
            default ->
                    throw new IllegalArgumentException("Unsupported sequence provider: " + product);
        };
    }
}
