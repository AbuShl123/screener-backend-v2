package dev.abu.screener_backend.marketdata.adapter.aster;

import dev.abu.screener_backend.marketdata.spi.BookSyncContext;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayDeque;

/** One Aster book's sync state: its sequence cursor and the diffs buffered while it recovers. */
@Slf4j
public class AsterSyncContext implements BookSyncContext {

    static final int MAX_BUFFER_SIZE = 500;

    final ArrayDeque<String> diffBuffer = new ArrayDeque<>();

    /** The snapshot's id, then the last applied diff's {@code u}; {@code -1} = none. */
    long lastUpdateId = -1;

    /** Whether a diff has been stitched onto the snapshot, after which {@code pu} alone decides. */
    boolean syncPointFound = false;

    /**
     * Buffers a diff while the book is {@code RECOVERING}.
     *
     * @return {@code false} when the buffer is full; the caller must treat that as a de-sync
     */
    boolean bufferDiff(String diff, String logName) {
        if (diffBuffer.size() >= MAX_BUFFER_SIZE) {
            log.warn("[{}] diff buffer overflow - {} diffs buffered without a snapshot", logName, MAX_BUFFER_SIZE);
            return false;
        }
        return diffBuffer.add(diff);
    }

    void reset() {
        lastUpdateId = -1;
        diffBuffer.clear();
        syncPointFound = false;
    }
}
