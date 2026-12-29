package dev.abu.screener_backend.marketdata.adapter.aster;

import dev.abu.screener_backend.config.ExchangesProperties;
import dev.abu.screener_backend.marketdata.Exchange;
import dev.abu.screener_backend.marketdata.StreamKey;
import dev.abu.screener_backend.marketdata.StreamKind;
import dev.abu.screener_backend.marketdata.Venue;
import dev.abu.screener_backend.marketdata.core.health.PipelineMetrics;
import dev.abu.screener_backend.marketdata.core.ingress.MarketEventPublisher;
import dev.abu.screener_backend.marketdata.core.recovery.SnapshotQueueFactory;
import dev.abu.screener_backend.marketdata.core.recovery.SnapshotRequestQueue;
import dev.abu.screener_backend.marketdata.core.rest.ExchangeWebClientFactory;
import dev.abu.screener_backend.marketdata.spi.InstrumentSource;
import dev.abu.screener_backend.marketdata.spi.StreamProtocolRegistry;
import dev.abu.screener_backend.marketdata.spi.SyncStrategyRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.PropertySourcesPlaceholdersResolver;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The Aster adapter as Spring wires it, on the shipped {@code application.yml}. */
class AsterAdapterConfigTest {

    private static final MarketEventPublisher NO_OP_PUBLISHER = new MarketEventPublisher() {
        @Override public void publishFrame(StreamKind stream, int instrumentId, String payload) { }
        @Override public void publishFrame(StreamKind stream, int instrumentId, ByteBuffer payload) { }
        @Override public void publishSnapshot(int instrumentId, String payload) { }
        @Override public void publishSnapshotFailure(int instrumentId) { }
    };

    /** {@code application.yml}, with {@code env} standing in for environment variables. */
    private static MutablePropertySources shippedYaml(Map<String, Object> env) throws IOException {
        MutablePropertySources sources = new MutablePropertySources();
        sources.addFirst(new MapPropertySource("env", env));
        new YamlPropertySourceLoader().load("application.yml", new ClassPathResource("application.yml"))
                .forEach(sources::addLast);
        return sources;
    }

    private static ExchangesProperties exchanges(MutablePropertySources sources) {
        return new Binder(ConfigurationPropertySources.from(sources), new PropertySourcesPlaceholdersResolver(sources))
                .bind("screener", ExchangesProperties.class).get();
    }

    @Test
    @DisplayName("ships dark: off by default, turned on by ASTER_ENABLED")
    void switches() throws IOException {
        ExchangesProperties shipped = exchanges(shippedYaml(Map.of()));
        assertFalse(shipped.isEnabled(Venue.ASTER_FUTURES));

        ExchangesProperties enabled = exchanges(shippedYaml(Map.of("ASTER_ENABLED", "true")));
        assertTrue(enabled.isEnabled(Venue.ASTER_FUTURES));
    }

    @Test
    @DisplayName("with Aster enabled, every bean resolves and is bound to ASTER_FUTURES")
    void springContextBindsFutures() throws IOException {
        MutablePropertySources yaml = shippedYaml(Map.of("ASTER_ENABLED", "true"));
        ExchangesProperties all = exchanges(yaml);
        // Only Aster: the registries reject an enabled exchange whose adapter is absent.
        ExchangesProperties exchanges = new ExchangesProperties(Map.of(Exchange.ASTER, all.exchanges().get(Exchange.ASTER)));

        new ApplicationContextRunner()
                .withInitializer(context -> {
                    for (PropertySource<?> source : yaml) context.getEnvironment().getPropertySources().addLast(source);
                })
                .withBean(ExchangesProperties.class, () -> exchanges)
                .withBean(PipelineMetrics.class)
                .withBean(ExchangeWebClientFactory.class)
                .withBean(SnapshotQueueFactory.class,
                        () -> new SnapshotQueueFactory(NO_OP_PUBLISHER, new PipelineMetrics(), exchanges))
                .withBean(SyncStrategyRegistry.class)
                .withBean(StreamProtocolRegistry.class)
                .withUserConfiguration(AsterAdapterConfig.class)
                .run(context -> {
                    assertNull(context.getStartupFailure(), "the context must start");
                    SyncStrategyRegistry strategies = context.getBean(SyncStrategyRegistry.class);
                    StreamProtocolRegistry streams = context.getBean(StreamProtocolRegistry.class);
                    StreamKey depth = new StreamKey(Venue.ASTER_FUTURES, StreamKind.DEPTH);
                    assertInstanceOf(AsterSyncStrategy.class, strategies.forVenue(Venue.ASTER_FUTURES));
                    assertInstanceOf(AsterStreamProtocol.class, streams.forStream(depth));
                    assertEquals(Venue.ASTER_FUTURES, context.getBean(SnapshotRequestQueue.class).venue());
                    assertEquals(Set.of(Venue.ASTER_FUTURES), context.getBean(InstrumentSource.class).venues());
                });
    }
}
