package dev.abu.screener_backend.marketdata.adapter.aster;

import dev.abu.screener_backend.marketdata.Market;
import dev.abu.screener_backend.marketdata.adapter.aster.AsterSnapshotProperties.MarketSnapshot;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AsterSnapshotPropertiesTest {

    private static final Duration BAN = Duration.ofMinutes(2);

    @Test
    @DisplayName("binds from the venue block next to core's keys; a market without a block fails loudly")
    void binds() {
        AsterSnapshotProperties props = new Binder(new MapConfigurationPropertySource(Map.of(
                "screener.exchanges.aster.enabled", "true",
                "screener.exchanges.aster.venues.FUTURES.rest.base-url", "https://x",
                "screener.exchanges.aster.venues.FUTURES.snapshot.depth-limit", "1000",
                "screener.exchanges.aster.venues.FUTURES.snapshot.weight-limit-per-minute", "2400",
                "screener.exchanges.aster.venues.FUTURES.snapshot.weight-reserve", "200",
                "screener.exchanges.aster.venues.FUTURES.snapshot.ban-fallback", "PT2M")))
                .bind("screener.exchanges.aster", AsterSnapshotProperties.class).get();

        assertEquals(new MarketSnapshot(1000, 2400, 200, BAN), props.forMarket(Market.FUTURES));
        assertEquals(2200, props.forMarket(Market.FUTURES).weightBudget());
        assertThrows(IllegalStateException.class, () -> props.forMarket(Market.SPOT));
    }

    @ParameterizedTest
    @CsvSource({"100, 5", "500, 10", "1000, 20"})
    @DisplayName("a request costs the measured weight")
    void weights(int depthLimit, int weight) {
        assertEquals(weight, new MarketSnapshot(depthLimit, 2400, 200, BAN).weightPerRequest());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 5, 800, 1001, 5000})
    @DisplayName("any other depth-limit fails startup")
    void otherDepthLimitsFail(int depthLimit) {
        assertThrows(IllegalArgumentException.class, () -> new MarketSnapshot(depthLimit, 6000, 200, BAN));
    }

    @Test
    @DisplayName("the reserve stays inside the limit, and the budget affords one request")
    void budgetBounds() {
        assertThrows(IllegalArgumentException.class, () -> new MarketSnapshot(1000, 6000, -1, BAN));
        assertThrows(IllegalArgumentException.class, () -> new MarketSnapshot(1000, 6000, 6000, BAN));
        assertThrows(IllegalArgumentException.class, () -> new MarketSnapshot(1000, 100, 81, BAN));
        assertEquals(20, new MarketSnapshot(1000, 100, 80, BAN).weightBudget());
    }

    @Test
    @DisplayName("ban-fallback must be positive")
    void banFallbackPositive() {
        assertThrows(IllegalArgumentException.class, () -> new MarketSnapshot(1000, 6000, 200, Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> new MarketSnapshot(1000, 6000, 200, null));
    }
}
