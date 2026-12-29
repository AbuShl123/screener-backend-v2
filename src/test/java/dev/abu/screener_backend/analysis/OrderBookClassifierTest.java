package dev.abu.screener_backend.analysis;

import dev.abu.screener_backend.marketdata.Instrument;
import dev.abu.screener_backend.marketdata.Venue;
import dev.abu.screener_backend.marketdata.core.book.OrderBook;
import dev.abu.screener_backend.feed.depth.ClassifiedLevel;
import dev.abu.screener_backend.feed.depth.FeedEventType;
import dev.abu.screener_backend.feed.depth.OrderBookFeedStore;
import dev.abu.screener_backend.feed.depth.OrderBookUpdate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Venue-awareness of {@link OrderBookClassifier} (user rules, state and feed entries are all keyed
 * by {@code feedKey}) and the tier-0 exclusion.
 */
class OrderBookClassifierTest {

    private static final long T0 = 1_700_000_000_000L;

    private static final Instrument BINANCE_BTC = Instrument.of(0, Venue.BINANCE_SPOT, "BTCUSDT", "BTC", "USDT");
    private static final Instrument BYBIT_BTC = Instrument.of(1, Venue.BYBIT_SPOT, "BTCUSDT", "BTC", "USDT");
    private static final Instrument BINANCE_XYZ = Instrument.of(2, Venue.BINANCE_FUTURES, "XYZUSDT", "XYZ", "USDT");
    private static final Instrument MEXC_XYZ = Instrument.of(3, Venue.MEXC_FUTURES, "XYZ_USDT", "XYZ", "USDT");

    /** A synced book around 100,000 with a ~$10M bid at the spread — visible under every rule here. */
    private static OrderBook syncedBook() {
        OrderBook ob = new OrderBook(0.1);
        ob.applyLevel(true, 99_990.0, 100.0, T0);
        ob.applyLevel(false, 100_010.0, 0.01, T0);
        ob.computeDistance();
        ob.markSynced();
        return ob;
    }

    /** A rule whose only band puts everything from $100K within 1% on {@code tier}. */
    private static ThresholdClassificationRule leaf(int tier) {
        return ThresholdClassificationRule.of(List.of(
                new ThresholdClassificationRule.TierThreshold(tier, 100_000, 0.01)));
    }

    private static UserClassificationContext contextWithRule(String feedKey) {
        return contextWithRules(Map.of(feedKey, leaf(1)));
    }

    private static UserClassificationContext contextWithRules(Map<String, ThresholdClassificationRule> byKey) {
        return new UserClassificationContext(UUID.randomUUID(),
                new UserClassificationRules(byKey),
                new OrderBookFeedStore(),
                new ConcurrentHashMap<>());
    }

    @Test
    @DisplayName("same symbol on two exchanges gets two global feed entries")
    void defaultPassKeepsExchangesApart() {
        OrderBookFeedStore global = new OrderBookFeedStore();
        OrderBookClassifier classifier = new OrderBookClassifier(global, new DefaultClassificationRule(), Map.of());

        classifier.process(BINANCE_BTC, syncedBook());
        classifier.process(BYBIT_BTC, syncedBook());

        Map<String, OrderBookUpdate> snapshot = global.getSnapshot();
        assertEquals(2, snapshot.size());
        assertSame(BINANCE_BTC, snapshot.get(BINANCE_BTC.feedKey()).instrument());
        assertSame(BYBIT_BTC, snapshot.get(BYBIT_BTC.feedKey()).instrument());
        assertEquals(FeedEventType.ADD, snapshot.get(BYBIT_BTC.feedKey()).type());
    }

    @Test
    @DisplayName("a user rule classifies only the exchange it names")
    void userRuleAppliesToItsExchangeOnly() {
        OrderBookClassifier classifier = new OrderBookClassifier(new OrderBookFeedStore(), new DefaultClassificationRule(), Map.of());
        UserClassificationContext ctx = contextWithRule("BINANCE:SPOT:BTCUSDT");
        classifier.setActiveUserContexts(new UserClassificationContext[]{ctx});

        classifier.process(BINANCE_BTC, syncedBook());
        classifier.process(BYBIT_BTC, syncedBook());

        assertEquals(Set.of(BINANCE_BTC.feedKey()), ctx.states().keySet());
        assertEquals(Set.of(BINANCE_BTC.feedKey()), ctx.feedStore().getSnapshot().keySet());
    }

    @Test
    @DisplayName("different rules for the same symbol on two exchanges give different tiers")
    void rulesOfTwoExchangesAreIndependent() {
        OrderBookClassifier classifier = new OrderBookClassifier(new OrderBookFeedStore(), new DefaultClassificationRule(), Map.of());
        UserClassificationContext ctx = contextWithRules(Map.of(
                "BINANCE:SPOT:BTCUSDT", leaf(1),
                "BYBIT:SPOT:BTCUSDT", leaf(3)));
        classifier.setActiveUserContexts(new UserClassificationContext[]{ctx});

        classifier.process(BINANCE_BTC, syncedBook());
        classifier.process(BYBIT_BTC, syncedBook());

        Map<String, OrderBookUpdate> personal = ctx.feedStore().getSnapshot();
        assertEquals(1, personal.get(BINANCE_BTC.feedKey()).bids()[0].tier());
        assertEquals(3, personal.get(BYBIT_BTC.feedKey()).bids()[0].tier());
    }

    @Test
    @DisplayName("a rule for another market does not run the user pass")
    void unconfiguredMarketIsSkipped() {
        OrderBookClassifier classifier = new OrderBookClassifier(new OrderBookFeedStore(), new DefaultClassificationRule(), Map.of());
        UserClassificationContext ctx = contextWithRule("BINANCE:FUTURES:BTCUSDT");
        classifier.setActiveUserContexts(new UserClassificationContext[]{ctx});

        classifier.process(BINANCE_BTC, syncedBook());

        assertTrue(ctx.states().isEmpty());
        assertTrue(ctx.feedStore().getSnapshot().isEmpty());
    }

    @Test
    @DisplayName("tier-0 levels are never emitted, and a side with none ships empty")
    void tierZeroLevelsAreNeverEmitted() {
        OrderBookClassifier classifier = new OrderBookClassifier(new OrderBookFeedStore(), new DefaultClassificationRule(), Map.of());
        UserClassificationContext ctx = contextWithRule("BINANCE:SPOT:BTCUSDT");
        classifier.setActiveUserContexts(new UserClassificationContext[]{ctx});

        // One ~$10M tier-1 bid; every other level is ~$1K and tier 0 under the 100K/1% rule.
        OrderBook ob = syncedBook();
        ob.applyLevel(true, 99_980.0, 0.01, T0);
        ob.applyLevel(true, 99_970.0, 0.01, T0);
        ob.applyLevel(false, 100_020.0, 0.01, T0);
        ob.computeDistance();

        classifier.process(BINANCE_BTC, ob);

        OrderBookUpdate update = ctx.feedStore().getSnapshot().get(BINANCE_BTC.feedKey());
        assertEquals(FeedEventType.ADD, update.type());
        assertEquals(99_990.0, update.bids()[0].price());
        assertEquals(1, update.bids()[0].tier());
        for (int i = 1; i < OrderBookClassifier.TOP_LEVELS; i++) assertNull(update.bids()[i]);
        for (ClassifiedLevel ask : update.asks()) assertNull(ask);
    }

    @Test
    @DisplayName("a side losing its last tier-1+ level is cleared by an UPDATE")
    void sideLosingLastQualifyingLevelIsCleared() {
        OrderBookClassifier classifier = new OrderBookClassifier(new OrderBookFeedStore(), new DefaultClassificationRule(), Map.of());
        UserClassificationContext ctx = contextWithRule("BINANCE:SPOT:BTCUSDT");
        classifier.setActiveUserContexts(new UserClassificationContext[]{ctx});

        OrderBook ob = syncedBook();
        ob.applyLevel(false, 100_010.0, 100.0, T0); // ask becomes ~$10M, tier 1
        ob.computeDistance();
        classifier.process(BINANCE_BTC, ob);
        assertEquals(1, ctx.feedStore().getSnapshot().get(BINANCE_BTC.feedKey()).asks()[0].tier());

        ob.applyLevel(false, 100_010.0, 0.01, T0);  // back to ~$1K, tier 0
        ob.computeDistance();
        classifier.process(BINANCE_BTC, ob);

        OrderBookUpdate update = ctx.feedStore().getSnapshot().get(BINANCE_BTC.feedKey());
        assertEquals(FeedEventType.UPDATE, update.type());
        assertEquals(1, update.bids()[0].tier());
        for (ClassifiedLevel ask : update.asks()) assertNull(ask);
    }

    /**
     * A synced book around 100,000 with dust at the spread and one ~$30.9M ask at 3% — tier 4 under
     * the default (normal) rule, and nothing else qualifies.
     */
    private static OrderBook bookWithFarWall() {
        OrderBook ob = new OrderBook(0.1);
        ob.applyLevel(true, 99_990.0, 0.01, T0);
        ob.applyLevel(false, 100_010.0, 0.01, T0);
        ob.applyLevel(false, 103_000.0, 300.0, T0);
        ob.computeDistance();
        ob.markSynced();
        return ob;
    }

    @Test
    @DisplayName("a venue's max-visible-distance hides far levels from the default and user passes on that venue only")
    void visibilityCapIsPerVenue() {
        OrderBookFeedStore global = new OrderBookFeedStore();
        OrderBookClassifier classifier = new OrderBookClassifier(global, new DefaultClassificationRule(),
                Map.of(Venue.MEXC_FUTURES, 0.01));
        ThresholdClassificationRule wideRule = ThresholdClassificationRule.of(List.of(
                new ThresholdClassificationRule.TierThreshold(1, 100_000, 0.05)));
        UserClassificationContext ctx = new UserClassificationContext(UUID.randomUUID(),
                new UserClassificationRules(Map.of(
                        BINANCE_XYZ.feedKey(), wideRule,
                        MEXC_XYZ.feedKey(), wideRule)),
                new OrderBookFeedStore(),
                new ConcurrentHashMap<>());
        classifier.setActiveUserContexts(new UserClassificationContext[]{ctx});

        classifier.process(BINANCE_XYZ, bookWithFarWall());
        classifier.process(MEXC_XYZ, bookWithFarWall());

        OrderBookUpdate binance = global.getSnapshot().get(BINANCE_XYZ.feedKey());
        assertEquals(103_000.0, binance.asks()[0].price());
        assertEquals(4, binance.asks()[0].tier());
        assertNull(global.getSnapshot().get(MEXC_XYZ.feedKey()));

        Map<String, OrderBookUpdate> personal = ctx.feedStore().getSnapshot();
        assertEquals(103_000.0, personal.get(BINANCE_XYZ.feedKey()).asks()[0].price());
        assertNull(personal.get(MEXC_XYZ.feedKey()));
    }

    @Test
    @DisplayName("levels inside a venue's max-visible-distance classify as usual")
    void levelsInsideVisibilityCapClassify() {
        OrderBookFeedStore global = new OrderBookFeedStore();
        OrderBookClassifier classifier = new OrderBookClassifier(global, new DefaultClassificationRule(),
                Map.of(Venue.MEXC_FUTURES, 0.01));

        OrderBook ob = bookWithFarWall();
        ob.applyLevel(false, 100_500.0, 20.0, T0); // ~$2M at 0.5%: tier 3
        ob.computeDistance();
        classifier.process(MEXC_XYZ, ob);

        OrderBookUpdate update = global.getSnapshot().get(MEXC_XYZ.feedKey());
        assertEquals(FeedEventType.ADD, update.type());
        assertEquals(100_500.0, update.asks()[0].price());
        assertEquals(3, update.asks()[0].tier());
        assertNull(update.asks()[1]); // the 3% wall stays hidden
    }
}
