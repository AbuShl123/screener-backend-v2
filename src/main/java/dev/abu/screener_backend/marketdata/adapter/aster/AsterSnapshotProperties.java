package dev.abu.screener_backend.marketdata.adapter.aster;

import dev.abu.screener_backend.marketdata.Market;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.Map;

/**
 * How Aster snapshot requests are priced and paced:
 * {@code screener.exchanges.aster.venues.<market>.snapshot.*}. The core queue's own shape is the
 * exchange-level {@code snapshot-queue} block.
 *
 * <p>Adapter-owned (registered by {@link AsterAdapterConfig}), yet it lives inside the venue block
 * that core's {@code ExchangesProperties} binds: each takes only its own keys.
 *
 * @param venues per-market blocks; only their {@code snapshot} subtree is bound
 */
@ConfigurationProperties(prefix = "screener.exchanges.aster")
public record AsterSnapshotProperties(Map<Market, VenueBlock> venues) {

    public AsterSnapshotProperties {
        venues = venues == null ? Map.of() : Map.copyOf(venues);
    }

    /** @throws IllegalStateException if the market has no {@code snapshot} block */
    public MarketSnapshot forMarket(Market market) {
        VenueBlock block = venues.get(market);
        if (block == null || block.snapshot() == null) {
            throw new IllegalStateException("Missing configuration for screener.exchanges.aster.venues."
                    + market + ".snapshot");
        }
        return block.snapshot();
    }

    /** The slice of one venue block this adapter binds. */
    public record VenueBlock(MarketSnapshot snapshot) {}

    /**
     * @param depthLimit           {@code limit} on every depth request; one of 100, 500, 1000
     * @param weightLimitPerMinute Aster's request-weight limit for this venue
     * @param weightReserve        weight left unspent for traffic the fetcher does not see
     *                             (discovery calls)
     * @param banFallback          how long to stop on a 418 that carries no {@code Retry-After}
     */
    public record MarketSnapshot(int depthLimit, int weightLimitPerMinute, int weightReserve, Duration banFallback) {

        public MarketSnapshot {
            int perRequest = weightOf(depthLimit);   // validates
            if (weightReserve < 0 || weightReserve >= weightLimitPerMinute) {
                throw new IllegalArgumentException("weight-reserve must be in [0, weight-limit-per-minute), got "
                        + weightReserve + " against " + weightLimitPerMinute);
            }
            if (weightLimitPerMinute - weightReserve < perRequest) {
                throw new IllegalArgumentException("weight-limit-per-minute - weight-reserve ("
                        + (weightLimitPerMinute - weightReserve) + ") cannot afford a single depth request ("
                        + perRequest + ")");
            }
            if (banFallback == null || !banFallback.isPositive()) {
                throw new IllegalArgumentException("ban-fallback must be positive");
            }
        }

        /** What the fetcher may spend per minute. */
        public int weightBudget() {
            return weightLimitPerMinute - weightReserve;
        }

        /** The cost of one depth request at {@link #depthLimit}. */
        public int weightPerRequest() {
            return weightOf(depthLimit);
        }

        /** Measured 2026-12-29. */
        private static int weightOf(int depthLimit) {
            return switch (depthLimit) {
                case 100 -> 5;
                case 500 -> 10;
                case 1000 -> 20;
                default -> throw new IllegalArgumentException(
                        "depth-limit must be one of 100, 500, 1000, got: " + depthLimit);
            };
        }
    }
}
