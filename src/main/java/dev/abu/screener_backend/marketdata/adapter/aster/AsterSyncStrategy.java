package dev.abu.screener_backend.marketdata.adapter.aster;

import ch.randelshofer.fastdoubleparser.JavaDoubleParser;
import dev.abu.screener_backend.marketdata.core.book.OrderBook;
import dev.abu.screener_backend.marketdata.core.book.OrderBookState;
import dev.abu.screener_backend.marketdata.core.health.PipelineMetrics;
import dev.abu.screener_backend.marketdata.core.ingress.EventSource;
import dev.abu.screener_backend.marketdata.core.ingress.MarketEvent;
import dev.abu.screener_backend.marketdata.core.slot.InstrumentSlot;
import dev.abu.screener_backend.marketdata.spi.BookSyncContext;
import dev.abu.screener_backend.marketdata.spi.DepthSyncStrategy;
import dev.abu.screener_backend.marketdata.spi.RecoverySink;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.json.JsonFactory;

/**
 * Aster's depth sync. Dispatch, buffering and recovery follow the shared strategy contract ({@code .claude/docs/multi-exchange-progress.md} §7).
 *
 * <h3>Sequence rule: the same as Binance futures</h3>
 * <pre>
 * hunting (no diff stitched yet):  u &lt; lastUpdateId  → IGNORE
 *                                  U &lt;= lastUpdateId → OK, the sync point
 *                                  otherwise         → DE_SYNCED
 * locked:                          pu == lastUpdateId → OK
 *                                  otherwise          → DE_SYNCED
 * </pre>
 * {@code U} is not {@code previous u + 1}: ids are shared by all symbols, so consecutive diffs of one
 * symbol leave holes, and only {@code pu} shows a gap.
 *
 * <p>Constructed by {@link AsterAdapterConfig}; deliberately not a {@code @Component}.
 */
@Slf4j
public class AsterSyncStrategy implements DepthSyncStrategy {

    private static final JsonFactory JSON_FACTORY = JsonFactory.builder().build();

    private enum CheckResult { OK, IGNORE, DE_SYNCED }

    private final RecoverySink recoverySink;
    private final PipelineMetrics metrics;

    public AsterSyncStrategy(RecoverySink recoverySink, PipelineMetrics metrics) {
        this.recoverySink = recoverySink;
        this.metrics = metrics;
    }

    @Override
    public BookSyncContext newContext() {
        return new AsterSyncContext();
    }

    /** The only caller of {@link #recover}, so one event makes at most one recovery request. */
    @Override
    public void onEvent(InstrumentSlot slot, MarketEvent event) {
        AsterSyncContext ctx = (AsterSyncContext) slot.syncCtx();
        OrderBook book = slot.book();
        OrderBookState state = book.getState();

        if (event.source == EventSource.REST_MSG) {
            if (state != OrderBookState.RECOVERING) return;   // late or duplicate
            if (handleSnapshot(slot, ctx, event.rawJson)) {
                book.markSynced();
            } else {
                recover(slot, ctx);
            }
            return;
        }

        if (event.source == EventSource.REST_FAILED) {
            // Not recover(): that would re-request at once and count as a resync. The book asks again
            // on its next diff. Its levels are already empty.
            if (state == OrderBookState.RECOVERING) {
                ctx.reset();
                book.markPending();
                log.debug("[{}] snapshot request failed - back to PENDING", slot.instrument().logName());
            }
            return;
        }

        switch (state) {
            case SYNCED -> {
                if (!handleDiff(slot, ctx, event.rawJson)) recover(slot, ctx);
            }
            case RECOVERING -> {
                if (!ctx.bufferDiff(event.rawJson, slot.instrument().logName())) recover(slot, ctx);
            }
            case PENDING -> {
                if (recoverySink.requestRecovery(slot)) {
                    book.markRecovering();
                    ctx.bufferDiff(event.rawJson, slot.instrument().logName());
                }
            }
        }
    }

    /** @return {@code false} if the book de-synced: a sequence gap or an unreadable frame */
    private boolean handleDiff(InstrumentSlot slot, AsterSyncContext ctx, String rawJson) {
        try (JsonParser p = JSON_FACTORY.createParser(ObjectReadContext.empty(), rawJson)) {
            p.nextToken();
            CheckResult result = check(p, ctx, slot.instrument().logName());
            if (result == CheckResult.DE_SYNCED) return false;
            if (result == CheckResult.OK) {
                applyDiff(p, slot.book());
                slot.book().computeDistance();
            }
            return true;
        } catch (Exception e) {
            log.warn("[{}] Failed to parse diff: {}", slot.instrument().logName(), e.getMessage());
            return false;
        }
    }

    /**
     * Validates one diff against the cursor, which an {@code OK} advances.
     *
     * <p><b>Parser hand-off.</b> Enters on the diff's {@code START_OBJECT} and must return before
     * {@code b} / {@code a}, without consuming {@code END_OBJECT}: {@link #applyDiff} resumes from
     * there. That works because {@code U}, {@code u} and {@code pu} precede the levels. A check that
     * consumed more would leave the book frozen while it still reports {@code SYNCED}.
     */
    private static CheckResult check(JsonParser p, AsterSyncContext ctx, String logName) {
        long firstId = -1, lastId = -1, prevId = -1;
        while ((firstId == -1 || lastId == -1 || prevId == -1) && p.nextToken() != JsonToken.END_OBJECT) {
            String field = p.currentName();
            p.nextToken();
            switch (field) {
                case "U" -> firstId = p.getLongValue();
                case "u" -> lastId = p.getLongValue();
                case "pu" -> prevId = p.getLongValue();
                default -> p.skipChildren();
            }
        }
        if (firstId == -1 || lastId == -1 || prevId == -1) {
            throw new IllegalStateException("U/u/pu not found - Aster frame format changed?");
        }

        if (ctx.syncPointFound) {
            if (prevId != ctx.lastUpdateId) {
                log.debug("[{}] pu gap: expected pu={}, got pu={} (u={})", logName, ctx.lastUpdateId, prevId, lastId);
                return CheckResult.DE_SYNCED;
            }
        } else {
            // Strict: the snapshot id often equals a buffered diff's u, and that diff is the sync point.
            if (lastId < ctx.lastUpdateId) return CheckResult.IGNORE;
            if (firstId > ctx.lastUpdateId) {
                log.debug("[{}] sync point missed: snapshotId={} not in [U={}, u={}]",
                        logName, ctx.lastUpdateId, firstId, lastId);
                return CheckResult.DE_SYNCED;
            }
            ctx.syncPointFound = true;
        }
        ctx.lastUpdateId = lastId;
        return CheckResult.OK;
    }

    /** Loads the snapshot into the (empty) book, then replays the buffered diffs onto it. */
    private boolean handleSnapshot(InstrumentSlot slot, AsterSyncContext ctx, String rawJson) {
        long snapshotId = applySnapshot(slot, rawJson);
        if (snapshotId == -1) return false;
        slot.book().computeDistance();
        ctx.lastUpdateId = snapshotId;

        String diff;
        while ((diff = ctx.diffBuffer.pollFirst()) != null) {
            if (!handleDiff(slot, ctx, diff)) return false;
        }
        // An empty or all-stale buffer is success: the next live diff is the sync point.
        return true;
    }

    /** @return the snapshot's {@code lastUpdateId}, or {@code -1} if the body has none or is unreadable */
    long applySnapshot(InstrumentSlot slot, String rawJson) {
        long millis = System.currentTimeMillis();
        long lastUpdateId = -1;
        try (JsonParser p = JSON_FACTORY.createParser(ObjectReadContext.empty(), rawJson)) {
            p.nextToken();
            while (p.nextToken() != JsonToken.END_OBJECT) {
                String field = p.currentName();
                p.nextToken();
                switch (field) {
                    case "lastUpdateId" -> lastUpdateId = p.getLongValue();
                    case "bids" -> applyLevels(true, millis, p, slot.book());
                    case "asks" -> applyLevels(false, millis, p, slot.book());
                    default -> p.skipChildren();
                }
            }
            return lastUpdateId;
        } catch (Exception e) {
            log.warn("[{}] Failed to parse snapshot: {}", slot.instrument().logName(), e.getMessage());
            return -1;
        }
    }

    private static void applyDiff(JsonParser p, OrderBook book) {
        long millis = System.currentTimeMillis();
        while (p.nextToken() != JsonToken.END_OBJECT) {
            String field = p.currentName();
            p.nextToken();
            switch (field) {
                case "b" -> applyLevels(true, millis, p, book);
                case "a" -> applyLevels(false, millis, p, book);
                default -> p.skipChildren();
            }
        }
    }

    /** Streams one {@code [["price","qty"],…]} array into the book. */
    private static void applyLevels(boolean isBid, long millis, JsonParser p, OrderBook book) {
        while (p.nextToken() != JsonToken.END_ARRAY) {
            p.nextToken();
            double price = parseDouble(p);
            p.nextToken();
            double quantity = parseDouble(p);
            book.applyLevel(isBid, price, quantity, millis);
            p.nextToken(); // END_ARRAY of [price, qty]
        }
    }

    private static double parseDouble(JsonParser p) {
        return JavaDoubleParser.parseDouble(p.getStringCharacters(), p.getStringOffset(), p.getStringLength());
    }

    private void recover(InstrumentSlot slot, AsterSyncContext ctx) {
        metrics.recordResync(slot.instrument().venue());
        ctx.reset();
        slot.book().clearLevels();
        slot.book().markPending();
        boolean queued = recoverySink.requestRecovery(slot);
        if (queued) slot.book().markRecovering();
        log.debug("[{}] recovering - snapshot {}", slot.instrument().logName(),
                queued ? "requested" : "refused, will retry on next diff");
    }
}
