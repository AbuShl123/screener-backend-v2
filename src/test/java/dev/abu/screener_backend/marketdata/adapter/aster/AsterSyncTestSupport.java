package dev.abu.screener_backend.marketdata.adapter.aster;

import dev.abu.screener_backend.marketdata.Instrument;
import dev.abu.screener_backend.marketdata.StreamKind;
import dev.abu.screener_backend.marketdata.Venue;
import dev.abu.screener_backend.marketdata.core.book.OrderBook;
import dev.abu.screener_backend.marketdata.core.book.PriceLevelEntry;
import dev.abu.screener_backend.marketdata.core.health.PipelineMetrics;
import dev.abu.screener_backend.marketdata.core.ingress.EventSource;
import dev.abu.screener_backend.marketdata.core.ingress.MarketEvent;
import dev.abu.screener_backend.marketdata.core.slot.InstrumentSlot;
import dev.abu.screener_backend.marketdata.spi.FakeRecoverySink;

import java.util.Map;
import java.util.TreeMap;

/**
 * Drives a real {@link InstrumentSlot} through {@link AsterSyncStrategy}. Payloads are strings in the
 * field order Aster sends, since the check relies on {@code U}, {@code u}, {@code pu} preceding the levels.
 */
final class AsterSyncTestSupport {

    /** Matches {@code screener.orderbook.price-filter-threshold} — a fraction, not a percentage. */
    static final double FILTER = 0.1;

    static final Venue VENUE = Venue.ASTER_FUTURES;

    private AsterSyncTestSupport() {
    }

    /** One book, one strategy, one fake sink. No dispatch logic of its own. */
    static final class Harness {

        final InstrumentSlot slot;
        final FakeRecoverySink sink = new FakeRecoverySink();
        final PipelineMetrics metrics = new PipelineMetrics();
        private final MarketEvent event = new MarketEvent();

        Harness() {
            this(FILTER);
        }

        Harness(double filter) {
            AsterSyncStrategy strategy = new AsterSyncStrategy(sink, metrics);
            this.slot = new InstrumentSlot(Instrument.of(1, VENUE, "BTCUSDT", "BTC", "USDT"),
                    new OrderBook(filter), strategy, strategy.newContext());
        }

        OrderBook book() {
            return slot.book();
        }

        AsterSyncContext ctx() {
            return (AsterSyncContext) slot.syncCtx();
        }

        AsterSyncStrategy strategy() {
            return (AsterSyncStrategy) slot.syncStrategy();
        }

        int bufferSize() {
            return ctx().diffBuffer.size();
        }

        int requests() {
            return sink.requests;
        }

        long resyncs() {
            return metrics.resyncs(slot.instrument().venue());
        }

        double bid(double price) {
            return book().getBids().get(price).quantity;
        }

        void wsMsg(String rawJson) {
            fire(EventSource.WS_MSG, rawJson);
        }

        void restMsg(String rawJson) {
            fire(EventSource.REST_MSG, rawJson);
        }

        void restFailed() {
            fire(EventSource.REST_FAILED, null);
        }

        /** Reuses one event instance, exactly as the ring buffer does. */
        private void fire(EventSource type, String rawJson) {
            event.source = type;
            event.stream = StreamKind.DEPTH;
            event.instrumentId = slot.instrument().id();
            event.rawJson = rawJson;
            slot.syncStrategy().onEvent(slot, event);
            event.clear();
        }
    }

    /**
     * A book {@code SYNCED} on bid 99 and ask 101: two diffs buffered, then a snapshot at 105. The
     * cursor ends at 120, so the next live diff must carry {@code pu = 120}.
     */
    static Harness synced() {
        Harness h = new Harness();
        h.wsMsg(diff(100, 110, 95));
        h.wsMsg(diff(114, 120, 110));
        h.restMsg(snapshot(105, lvl(99, 1), lvl(101, 1)));
        return h;
    }

    static Map<Double, Double> quantities(TreeMap<Double, PriceLevelEntry> side) {
        Map<Double, Double> out = new TreeMap<>();
        side.forEach((price, entry) -> out.put(price, entry.quantity));
        return out;
    }

    static String diff(long firstId, long lastId, long prevId) {
        return diff(firstId, lastId, prevId, "", "");
    }

    static String diff(long firstId, long lastId, long prevId, String bids, String asks) {
        return "{\"e\":\"depthUpdate\",\"E\":1798546141922,\"T\":1798546141600,\"s\":\"BTCUSDT\",\"U\":" + firstId
                + ",\"u\":" + lastId + ",\"pu\":" + prevId + ",\"b\":[" + bids + "],\"a\":[" + asks + "]}";
    }

    /** A REST depth body, in the field order Aster sends. */
    static String snapshot(long lastUpdateId, String bids, String asks) {
        return "{\"lastUpdateId\":" + lastUpdateId + ",\"E\":1798545861150,\"T\":1798545861100"
                + ",\"bids\":[" + bids + "],\"asks\":[" + asks + "]}";
    }

    static String lvl(double price, double qty) {
        return "[\"" + price + "\",\"" + qty + "\"]";
    }
}
