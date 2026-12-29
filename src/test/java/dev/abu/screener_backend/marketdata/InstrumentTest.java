package dev.abu.screener_backend.marketdata;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * Pins the derived strings built by {@link Instrument#of}.
 */
class InstrumentTest {

    @Test
    @DisplayName("the static feedKey helper builds the key instruments carry, on every venue")
    void feedKeyHelperMatchesInstruments() {
        // ClassificationRuleService keys stored rules with the helper; the classifier looks them up
        // by the instrument's own key.
        for (Venue venue : Venue.values()) {
            Instrument inst = Instrument.of(0, venue, "BTC_USDT", "BTC", "USDT");
            assertEquals(inst.feedKey(), Instrument.feedKey(venue.exchange(), venue.market(), "BTCUSDT"));
        }
    }

    @Test
    @DisplayName("symbol and feedKey come from base + quote, not the native spelling")
    void symbolAndFeedKeyIgnoreNativeSymbol() {
        Instrument inst = Instrument.of(0, Venue.BINANCE_FUTURES, "BTC_USDT", "BTC", "USDT");

        assertEquals("BTCUSDT", inst.symbol());
        assertEquals("BINANCE:FUTURES:BTCUSDT", inst.feedKey());
    }

    @Test
    @DisplayName("feedKey is EXCHANGE:MARKET:SYMBOL and differs between spot and futures")
    void feedKeyFormat() {
        Instrument spot = Instrument.of(0, Venue.BINANCE_SPOT, "BTCUSDT", "BTC", "USDT");
        Instrument fut = Instrument.of(1, Venue.BINANCE_FUTURES, "BTCUSDT", "BTC", "USDT");

        assertEquals("BINANCE:SPOT:BTCUSDT", spot.feedKey());
        assertEquals("BINANCE:FUTURES:BTCUSDT", fut.feedKey());
    }

    @Test
    @DisplayName("same symbol on two exchanges: same symbol, different feedKey")
    void crossExchangeKeys() {
        Instrument binance = Instrument.of(0, Venue.BINANCE_SPOT, "BTCUSDT", "BTC", "USDT");
        Instrument other = Instrument.of(1, Venue.BYBIT_SPOT, "BTCUSDT", "BTC", "USDT");

        assertNotEquals(binance.feedKey(), other.feedKey());
        assertEquals(binance.symbol(), other.symbol());
    }

    @Test
    @DisplayName("MEXC futures: normalized symbol, venue-specific feedKey and logName")
    void mexcFuturesKeys() {
        Instrument mexc = Instrument.of(0, Venue.MEXC_FUTURES, "BTC_USDT", "BTC", "USDT", 0.0001);

        assertEquals("BTCUSDT", mexc.symbol());
        assertEquals("MEXC:FUTURES:BTCUSDT", mexc.feedKey());
        assertEquals("MEXC_FUTURES/BTC_USDT", mexc.logName());
        assertEquals(Exchange.MEXC, mexc.exchange());
    }

    @Test
    @DisplayName("quantityMultiplier defaults to 1.0 and is carried as given")
    void quantityMultiplier() {
        assertEquals(1.0, Instrument.of(0, Venue.BINANCE_FUTURES, "BTCUSDT", "BTC", "USDT").quantityMultiplier());
        assertEquals(0.0001, Instrument.of(1, Venue.MEXC_FUTURES, "BTC_USDT", "BTC", "USDT", 0.0001)
                .quantityMultiplier());
    }
}
