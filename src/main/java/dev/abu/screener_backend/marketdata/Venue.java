package dev.abu.screener_backend.marketdata;

/**
 * {@code (exchange, market)} — the pipeline's adapter unit.
 *
 * <p>"Exchange" is the wrong granularity: an exchange's spot and futures sides routinely differ in
 * URL, sequence-validation rule, snapshot endpoint, weight ceiling and stream shape. Binance
 * already demonstrates this (spot validates {@code U == lastUpdateId + 1}, futures validates
 * {@code pu == lastUpdateId}). Everything transport- or sync-shaped is therefore keyed on a venue.
 *
 * <p>Persistence and the public API carry {@link Exchange} and {@link Market} as two fields; only the
 * pipeline uses {@code Venue}.
 */
public enum Venue {

    BINANCE_SPOT(Exchange.BINANCE, Market.SPOT),
    BINANCE_FUTURES(Exchange.BINANCE, Market.FUTURES),
    MEXC_SPOT(Exchange.MEXC, Market.SPOT),
    MEXC_FUTURES(Exchange.MEXC, Market.FUTURES),
    BYBIT_SPOT(Exchange.BYBIT, Market.SPOT),
    BYBIT_FUTURES(Exchange.BYBIT, Market.FUTURES),
    ASTER_FUTURES(Exchange.ASTER, Market.FUTURES);

    private final Exchange exchange;
    private final Market market;

    Venue(Exchange exchange, Market market) {
        this.exchange = exchange;
        this.market = market;
    }

    public Exchange exchange() {
        return exchange;
    }

    public Market market() {
        return market;
    }

    /**
     * Resolves the venue for an {@code (exchange, market)} pair.
     *
     * <p>Rule validation does not use it: a user may name a pair that doesn't exist, so it asks
     * {@link InstrumentRegistry#isTracked} instead, which answers {@code false} rather than throwing.
     *
     * @throws IllegalArgumentException if the exchange does not serve that market
     */
    public static Venue of(Exchange exchange, Market market) {
        for (Venue v : values()) {
            if (v.exchange == exchange && v.market == market) return v;
        }
        throw new IllegalArgumentException("No venue for " + exchange + "/" + market);
    }
}
