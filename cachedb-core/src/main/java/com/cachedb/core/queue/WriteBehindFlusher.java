package com.reactor.cachedb.core.queue;

import java.sql.SQLException;
import java.util.List;

public interface WriteBehindFlusher {
    void flush(QueuedWriteOperation operation) throws SQLException;

    default void flushAtomicBatch(List<QueuedWriteOperation> operations) throws SQLException {
        throw new UnsupportedOperationException(
                "This storage provider has no atomic batch support");
    }

    default void flushBatch(List<QueuedWriteOperation> operations) throws SQLException {
        for (QueuedWriteOperation operation : operations) {
            flush(operation);
        }
    }

    /**
     * Flushes a batch using an explicit adaptive batch target resolved by the write-behind worker.
     * Implementations with fixed per-transaction chunking override this to honor adaptive bursts
     * (e.g., 256/512 rows under backlog) while keeping direct {@link #flushBatch(List)} calls bounded
     * by {@code maxFlushBatchSize}.
     */
    default void flushBatch(List<QueuedWriteOperation> operations, int targetBatchSize) throws SQLException {
        flushBatch(operations);
    }
}
