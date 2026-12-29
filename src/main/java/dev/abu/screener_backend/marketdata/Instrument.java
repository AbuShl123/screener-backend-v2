package dev.abu.screener_backend.marketdata;

/**
 * One tradable instrument on one {@link Venue}, with a dense runtime id.
 *
 * <p><b>{@code (venue, nativeSymbol)} is the durable identity.</b> The {@code id} is a
 * process-local array index handed out by {@link InstrumentRegistry}; it is never persisted and
 * never leaves the process except through the debug {@code /api/tickers} endpoint. See
 * {@link InstrumentRegistry} for the id rules.
 *
 * <p>{@code BTCUSDT} on spot and {@code BTCUSDT} on futures are <b>two</b> instruments with two
 * ids, two slots and two order books.
 *
 * @param id           dense runtime index, assigned at registration; stable for the process lifetime
 * @param venue        the venue this instrument trades on
 * @param nativeSymbol exactly what the exchange expects, e.g. {@code "BTCUSDT"} (MEXC futures would
 *                     be {@code "BTC_USDT"})
 * @param base         base asset, e.g. {@code "BTC"}
 * @param quote        quote asset, e.g. {@code "USDT"}
 * @param quantityMultiplier wire quantity → base-asset quantity; the sync strategy multiplies every
 *                     level by it at parse time, so the {@code OrderBook} and everything downstream
 *                     see base asset. {@code 1.0} on Binance; the contract size on MEXC futures.
 *                     Fixed at registration — a value changed by a later refresh is not picked up
 *                     until restart (see {@link InstrumentRegistry#register})
 * @param symbol       precomputed {@code base + quote}, e.g. {@code "BTCUSDT"} — the normalized
 *                     spelling, the same on every exchange, used by the rule API, the high-liquidity
 *                     set and the WebSocket payload
 * @param feedKey      precomputed {@link #feedKey(Exchange, Market, String)}, e.g.
 *                     {@code "BINANCE:SPOT:BTCUSDT"} — the key user classification rules are looked up
 *                     by, and the one classification state and feed-store entries are held under
 * @param logName      precomputed {@code venue.name() + "/" + nativeSymbol}, for log lines only
 */
public record Instrument(
        int id,
        Venue venue,
        String nativeSymbol,
        String base,
        String quote,
        double quantityMultiplier,
        String symbol,
        String feedKey,
        String logName
) {

    /**
     * Builds an instrument with all derived strings precomputed, so no key is concatenated per
     * depth message.
     *
     * <p>{@code feedKey} must be unique per instrument: two instruments sharing one would share
     * classification state and overwrite each other's feed entry.
     */
    public static Instrument of(int id, Venue venue, String nativeSymbol, String base, String quote,
                                double quantityMultiplier) {
        String symbol = symbol(base, quote);
        return new Instrument(
                id,
                venue,
                nativeSymbol,
                base,
                quote,
                quantityMultiplier,
                symbol,
                feedKey(venue.exchange(), venue.market(), symbol),
                venue.name() + "/" + nativeSymbol
        );
    }

    /** An instrument whose wire quantities are already in base asset. */
    public static Instrument of(int id, Venue venue, String nativeSymbol, String base, String quote) {
        return of(id, venue, nativeSymbol, base, quote, 1.0);
    }

    /**
     * The {@code symbol} format, {@code BASEQUOTE}. The one place it is spelled, so discovery's
     * exclusion list (matched before an instrument exists) cannot drift from the symbol instruments
     * carry.
     */
    public static String symbol(String base, String quote) {
        return base + quote;
    }

    /**
     * The {@code feedKey} format, {@code EXCHANGE:MARKET:SYMBOL}. The one place it is spelled:
     * {@code ClassificationRuleService} builds the keys of a user's stored rules with it too, and if
     * those drifted from the key instruments carry, custom rules would silently stop matching.
     */
    public static String feedKey(Exchange exchange, Market market, String symbol) {
        return exchange.name() + ":" + market.name() + ":" + symbol;
    }

    public Market market() {
        return venue.market();
    }

    public Exchange exchange() {
        return venue.exchange();
    }
}
