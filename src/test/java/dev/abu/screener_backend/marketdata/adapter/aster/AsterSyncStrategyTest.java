package dev.abu.screener_backend.marketdata.adapter.aster;

import dev.abu.screener_backend.marketdata.adapter.aster.AsterSyncTestSupport.Harness;
import dev.abu.screener_backend.marketdata.core.book.OrderBookState;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static dev.abu.screener_backend.marketdata.adapter.aster.AsterSyncTestSupport.diff;
import static dev.abu.screener_backend.marketdata.adapter.aster.AsterSyncTestSupport.lvl;
import static dev.abu.screener_backend.marketdata.adapter.aster.AsterSyncTestSupport.quantities;
import static dev.abu.screener_backend.marketdata.adapter.aster.AsterSyncTestSupport.snapshot;
import static dev.abu.screener_backend.marketdata.adapter.aster.AsterSyncTestSupport.synced;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Aster's sync algorithm. The contract is {@code .claude/docs/multi-exchange-progress.md} §7. */
class AsterSyncStrategyTest {

    private static final String BID = lvl(99, 1);
    private static final String ASK = lvl(101, 1);

    @Nested
    @DisplayName("reaching SYNCED")
    class HappyPath {

        @Test
        @DisplayName("snapshot plus buffered diffs syncs the book and applies every level")
        void snapshotAndDiffsReachSynced() {
            Harness h = new Harness();
            h.wsMsg(diff(100, 110, 95, lvl(99, 2), ""));
            h.wsMsg(diff(114, 120, 110, lvl(98, 0), lvl(104, 1.5)));
            h.restMsg(snapshot(105, lvl(99, 1) + "," + lvl(98, 1) + "," + lvl(97, 1), ASK));

            assertEquals(OrderBookState.SYNCED, h.book().getState());
            assertEquals(1, h.requests());
            assertEquals(2.0, h.bid(99));
            assertFalse(h.book().getBids().containsKey(98.0), "zero quantity removes the level");
            assertEquals(1.5, h.book().getAsks().get(104.0).quantity);
            assertEquals(0, h.bufferSize(), "the buffer is fully drained");

            h.wsMsg(diff(125, 130, 120, lvl(97, 3), lvl(101, 8)));
            assertEquals(3.0, h.bid(97));
            assertEquals(8.0, h.book().getAsks().get(101.0).quantity, "check() left the parser before both sides");
        }

        @Test
        @DisplayName("a diff whose u equals the snapshot id is the sync point, not stale")
        void diffEndingOnSnapshotIdIsKept() {
            Harness h = new Harness();
            h.wsMsg(diff(110, 110, 95));
            h.wsMsg(diff(120, 120, 110));
            h.restMsg(snapshot(110, BID, ASK));

            // Common on quiet books. Discarding u == id would leave the next diff with U > id.
            assertEquals(OrderBookState.SYNCED, h.book().getState());
            assertTrue(h.ctx().syncPointFound);
            assertEquals(120, h.ctx().lastUpdateId);
            assertEquals(1, h.requests());
        }

        @Test
        @DisplayName("a stale buffer is success: its levels are dropped and the next live diff is the sync point")
        void allStaleBufferStillSyncs() {
            Harness h = new Harness();
            h.wsMsg(diff(100, 110, 95, lvl(99, 4), ""));
            h.restMsg(snapshot(200, BID, ASK));

            assertEquals(OrderBookState.SYNCED, h.book().getState());
            assertEquals(1.0, h.bid(99), "the stale diff must not overwrite the snapshot");
            assertFalse(h.ctx().syncPointFound);

            h.wsMsg(diff(195, 210, 110, lvl(99, 5), ""));
            assertEquals(OrderBookState.SYNCED, h.book().getState());
            assertTrue(h.ctx().syncPointFound);
            assertEquals(5.0, h.bid(99));
            assertEquals(1, h.requests());
        }

        @Test
        @DisplayName("the snapshot path sweeps far levels and sets distances")
        void snapshotPathSweeps() {
            Harness h = new Harness();
            h.wsMsg(diff(100, 110, 95));
            h.restMsg(snapshot(105, BID + "," + lvl(50, 1), ASK));

            assertFalse(h.book().getBids().containsKey(50.0));
            assertEquals(0.01, h.book().getBids().get(99.0).distance, 1e-9);
        }
    }

    @Nested
    @DisplayName("sequence validation")
    class SequenceValidation {

        @Test
        @DisplayName("a hole between u and the next U is normal: only pu decides")
        void idHolesAreNotGaps() {
            Harness h = synced();

            h.wsMsg(diff(500, 510, 120, lvl(99, 7), ""));
            h.wsMsg(diff(900, 900, 510, lvl(99, 8), ""));

            assertEquals(OrderBookState.SYNCED, h.book().getState());
            assertEquals(8.0, h.bid(99));
            assertEquals(900, h.ctx().lastUpdateId);
            assertEquals(0, h.resyncs());
        }

        @Test
        @DisplayName("a pu gap empties the book and requests recovery exactly once, even when U is contiguous")
        void puGapResyncs() {
            Harness h = synced();

            h.wsMsg(diff(121, 130, 119, lvl(99, 5), ""));

            assertEquals(OrderBookState.RECOVERING, h.book().getState());
            assertEquals(2, h.requests());
            assertEquals(1, h.resyncs());
            assertTrue(h.book().getBids().isEmpty());
            assertTrue(h.book().getAsks().isEmpty());
            assertEquals(0, h.bufferSize(), "the gap diff is not buffered");
            assertEquals(-1, h.ctx().lastUpdateId);
            assertFalse(h.ctx().syncPointFound, "back to hunting");
        }

        @Test
        @DisplayName("a frame without pu resyncs instead of drifting")
        void missingPuResyncs() {
            Harness h = synced();

            h.wsMsg("{\"e\":\"depthUpdate\",\"s\":\"BTCUSDT\",\"U\":121,\"u\":130,\"b\":[],\"a\":[]}");

            assertEquals(OrderBookState.RECOVERING, h.book().getState());
            assertEquals(2, h.requests());
        }

        @Test
        @DisplayName("a truncated frame is one resync, not an exception on the shard thread")
        void malformedDiffResyncsOnce() {
            Harness h = synced();

            h.wsMsg("{\"e\":\"depthUpdate\",\"U\":121,\"u\":130,\"pu\":120,\"b\":[[\"99.0\",");

            assertEquals(OrderBookState.RECOVERING, h.book().getState());
            assertEquals(2, h.requests());
            assertTrue(h.book().getBids().isEmpty());
        }
    }

    @Nested
    @DisplayName("snapshot handling")
    class SnapshotHandling {

        @Test
        @DisplayName("a snapshot arriving while SYNCED is dropped")
        void snapshotWhileSyncedIsDropped() {
            Harness h = synced();

            h.restMsg(snapshot(500, lvl(90, 7), lvl(110, 7)));

            assertEquals(OrderBookState.SYNCED, h.book().getState());
            assertEquals(120, h.ctx().lastUpdateId);
            assertFalse(h.book().getBids().containsKey(90.0));
        }

        @Test
        @DisplayName("a snapshot older than every buffered diff resyncs once")
        void snapshotBelowBufferResyncs() {
            Harness h = new Harness();
            h.wsMsg(diff(100, 110, 95));
            h.restMsg(snapshot(50, BID, ASK));

            assertEquals(OrderBookState.RECOVERING, h.book().getState());
            assertEquals(2, h.requests());
            assertEquals(0, h.bufferSize());
        }

        @Test
        @DisplayName("a gap part-way through the buffer resyncs with one request and an empty buffer")
        void gapDuringDrainResyncsOnce() {
            Harness h = new Harness();
            h.wsMsg(diff(100, 110, 95));
            h.wsMsg(diff(200, 210, 199));
            h.wsMsg(diff(211, 220, 210));
            h.restMsg(snapshot(105, BID, ASK));

            assertEquals(OrderBookState.RECOVERING, h.book().getState());
            assertEquals(2, h.requests());
            assertEquals(0, h.bufferSize());
        }

        @Test
        @DisplayName("a truncated snapshot, or one without an id, resyncs and leaves no levels behind")
        void badSnapshotResyncs() {
            for (String body : List.of("{\"lastUpdateId\":105,\"bids\":[[\"99.0\",",
                    "{\"bids\":[" + BID + "],\"asks\":[" + ASK + "]}")) {
                Harness h = new Harness();
                h.wsMsg(diff(100, 110, 95));
                h.restMsg(body);

                assertEquals(OrderBookState.RECOVERING, h.book().getState());
                assertEquals(2, h.requests());
                assertTrue(h.book().getBids().isEmpty());
                assertTrue(h.book().getAsks().isEmpty());
            }
        }

        @Test
        @DisplayName("the snapshot after a gap fully replaces the old levels")
        void snapshotReplacesOldLevels() {
            Harness h = synced();
            h.wsMsg(diff(500, 510, 499));
            h.wsMsg(diff(600, 610, 510));
            h.restMsg(snapshot(605, lvl(90, 1), lvl(110, 1)));

            assertEquals(OrderBookState.SYNCED, h.book().getState());
            assertEquals(1, h.book().getBids().size());
            assertTrue(h.book().getBids().containsKey(90.0));
        }
    }

    @Nested
    @DisplayName("the recovery handshake")
    class RecoveryHandshake {

        @Test
        @DisplayName("a refused book stays PENDING, buffers nothing and re-asks on every diff")
        void refusedBookReAsks() {
            Harness h = new Harness();
            h.sink.accepts = false;
            h.wsMsg(diff(100, 110, 95));
            h.wsMsg(diff(114, 120, 110));

            assertEquals(OrderBookState.PENDING, h.book().getState());
            assertEquals(2, h.requests());
            assertEquals(0, h.bufferSize());

            h.sink.accepts = true;
            h.wsMsg(diff(125, 130, 120));

            assertEquals(OrderBookState.RECOVERING, h.book().getState());
            assertEquals(1, h.bufferSize(), "the triggering diff is buffered");
            assertEquals(0, h.resyncs(), "a cold start is not a resync");
        }

        @Test
        @DisplayName("overflowing the buffer resyncs once and drops the triggering diff")
        void bufferOverflowResyncs() {
            Harness h = new Harness();
            for (int i = 0; i < AsterSyncContext.MAX_BUFFER_SIZE; i++) h.wsMsg(diff(100 + i, 100 + i, 99 + i));
            assertEquals(AsterSyncContext.MAX_BUFFER_SIZE, h.bufferSize());
            assertEquals(1, h.requests());

            h.wsMsg(diff(900, 901, 899));

            assertEquals(OrderBookState.RECOVERING, h.book().getState());
            assertEquals(2, h.requests());
            assertEquals(0, h.bufferSize());
        }

        @Test
        @DisplayName("REST_FAILED returns the book to PENDING without a request or a resync; the next diff asks")
        void failedSnapshotReturnsToPending() {
            Harness h = new Harness();
            h.wsMsg(diff(100, 110, 95));
            h.restFailed();

            assertEquals(OrderBookState.PENDING, h.book().getState());
            assertEquals(0, h.bufferSize());
            assertEquals(1, h.requests());
            assertEquals(0, h.resyncs());

            h.wsMsg(diff(114, 120, 110));
            assertEquals(OrderBookState.RECOVERING, h.book().getState());
            assertEquals(2, h.requests());
        }

        @Test
        @DisplayName("a late REST_FAILED is ignored on a SYNCED or PENDING book")
        void lateFailureIgnored() {
            Harness h = synced();
            h.restFailed();
            assertEquals(OrderBookState.SYNCED, h.book().getState());
            assertEquals(120, h.ctx().lastUpdateId);

            Harness pending = new Harness();
            pending.restFailed();
            assertEquals(OrderBookState.PENDING, pending.book().getState());
            assertEquals(0, pending.requests());
        }
    }

    @Nested
    @DisplayName("captured stream")
    class Capture {

        private static final double NO_FILTER = 1e9;

        /**
         * The capture has two REST snapshots of one book and every diff between them, starting a few
         * diffs before the first and ending ten after the second. The second one's id is a diff's {@code u}.
         */
        @Test
        @DisplayName("first snapshot + diffs equals the later snapshot")
        void replayEqualsLaterSnapshot() {
            List<String> frames = AsterFixtures.lines("ws-futures-TUTUSDT.jsonl");
            String first = AsterFixtures.read("rest-futures-TUTUSDT-first.json");
            String later = AsterFixtures.read("rest-futures-TUTUSDT-later.json");
            Harness expected = new Harness(NO_FILTER);
            long laterId = expected.strategy().applySnapshot(expected.slot, later);

            Harness h = new Harness(NO_FILTER);
            int stitchAt = 10;   // the snapshot lands after ten diffs, some of them older than it
            int holes = 0;
            long previous = -1;
            for (int i = 0; i < frames.size(); i++) {
                JsonNode frame = JsonMapper.shared().readTree(frames.get(i));
                if (frame.get("u").asLong() > laterId) break;
                if (previous != -1 && frame.get("U").asLong() != previous + 1) holes++;
                previous = frame.get("u").asLong();
                h.wsMsg(frames.get(i));
                if (i == stitchAt) h.restMsg(first);
            }

            assertEquals(OrderBookState.SYNCED, h.book().getState());
            assertEquals(1, h.requests(), "stitched at the first attempt, no gap across the capture");
            assertEquals(laterId, h.ctx().lastUpdateId);
            assertTrue(holes > 40, "the capture must have id holes, found: " + holes);
            assertEquals(quantities(expected.book().getBids()), quantities(h.book().getBids()));
            assertEquals(quantities(expected.book().getAsks()), quantities(h.book().getAsks()));
        }

        @Test
        @DisplayName("one lost diff is detected, and the later snapshot recovers the exact book")
        void lostDiffRecovers() {
            List<String> frames = AsterFixtures.lines("ws-futures-TUTUSDT.jsonl");
            Harness reference = new Harness(NO_FILTER);
            Harness h = new Harness(NO_FILTER);
            for (int i = 0; i < frames.size(); i++) {
                reference.wsMsg(frames.get(i));
                if (i != 30) h.wsMsg(frames.get(i));
                if (i == 10) {
                    String first = AsterFixtures.read("rest-futures-TUTUSDT-first.json");
                    reference.restMsg(first);
                    h.restMsg(first);
                }
                if (i == 31) assertEquals(OrderBookState.RECOVERING, h.book().getState(), "the next pu exposes the loss");
            }
            h.restMsg(AsterFixtures.read("rest-futures-TUTUSDT-later.json"));

            assertEquals(OrderBookState.SYNCED, h.book().getState());
            assertEquals(1, h.resyncs());
            assertEquals(quantities(reference.book().getBids()), quantities(h.book().getBids()));
            assertEquals(quantities(reference.book().getAsks()), quantities(h.book().getAsks()));
        }
    }
}
