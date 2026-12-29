package dev.abu.screener_backend.marketdata.adapter.aster;

import dev.abu.screener_backend.config.ExchangesProperties;
import dev.abu.screener_backend.marketdata.StreamKey;
import dev.abu.screener_backend.marketdata.StreamKind;
import dev.abu.screener_backend.marketdata.Venue;
import dev.abu.screener_backend.marketdata.core.health.PipelineMetrics;
import dev.abu.screener_backend.marketdata.core.recovery.SnapshotQueueFactory;
import dev.abu.screener_backend.marketdata.core.recovery.SnapshotRequestQueue;
import dev.abu.screener_backend.marketdata.core.rest.ExchangeWebClientFactory;
import dev.abu.screener_backend.marketdata.spi.InstrumentSource;
import dev.abu.screener_backend.marketdata.spi.RecoverySink;
import dev.abu.screener_backend.marketdata.spi.VenueStrategyBinding;
import dev.abu.screener_backend.marketdata.spi.VenueStreamBinding;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The Aster (Asterdex) adapter's registration point: futures only, depth stream only.
 *
 * <p>Aster's API is a Binance clone, but the adapter shares no code with Binance's: connection
 * limits, control frames and TradFi labelling differ, and either exchange can change without the
 * other.
 *
 * <p>The classes are constructed here and must not also be {@code @Component}s: a second instance
 * fails startup as a duplicate binding or a second venue claim.
 */
@Configuration
@EnableConfigurationProperties(AsterSnapshotProperties.class)
public class AsterAdapterConfig {

    private static final Venue VENUE = Venue.ASTER_FUTURES;

    @Bean
    VenueStrategyBinding asterFuturesStrategyBinding(@Qualifier("asterFuturesSnapshotQueue") RecoverySink recoverySink,
                                                     PipelineMetrics metrics) {
        return new VenueStrategyBinding(VENUE, new AsterSyncStrategy(recoverySink, metrics));
    }

    @Bean
    SnapshotRequestQueue asterFuturesSnapshotQueue(SnapshotQueueFactory queues, AsterRestClient client,
                                                   AsterSnapshotProperties snapshot) {
        return queues.create(VENUE, new AsterSnapshotFetcher(client, snapshot.forMarket(VENUE.market())));
    }

    @Bean
    VenueStreamBinding asterFuturesDepthStreamBinding(ExchangesProperties exchanges) {
        StreamKey depth = new StreamKey(VENUE, StreamKind.DEPTH);
        return new VenueStreamBinding(depth, new AsterStreamProtocol(exchanges.stream(depth)));
    }

    @Bean
    InstrumentSource asterInstrumentSource(AsterRestClient client) {
        return new AsterInstrumentSource(client);
    }

    @Bean
    AsterRestClient asterFuturesRestClient(ExchangeWebClientFactory webClientFactory, ExchangesProperties exchanges) {
        return new AsterRestClient(webClientFactory.create(exchanges.venue(VENUE).rest()));
    }
}
