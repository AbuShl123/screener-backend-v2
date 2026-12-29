package dev.abu.screener_backend.analysis.rule;

import dev.abu.screener_backend.analysis.UserClassificationRules;
import dev.abu.screener_backend.analysis.rule.dto.BulkDeleteRequest;
import dev.abu.screener_backend.analysis.rule.dto.BulkRuleRequest;
import dev.abu.screener_backend.analysis.rule.dto.RuleAssignmentDto;
import dev.abu.screener_backend.analysis.rule.dto.RuleDto;
import dev.abu.screener_backend.analysis.rule.dto.RuleResponse;
import dev.abu.screener_backend.analysis.rule.dto.TargetDto;
import dev.abu.screener_backend.analysis.rule.dto.TierDto;
import dev.abu.screener_backend.config.OrderbookProperties;
import dev.abu.screener_backend.error.ApiException;
import dev.abu.screener_backend.marketdata.Exchange;
import dev.abu.screener_backend.marketdata.Instrument;
import dev.abu.screener_backend.marketdata.InstrumentRegistry;
import dev.abu.screener_backend.marketdata.Market;
import dev.abu.screener_backend.marketdata.Venue;
import dev.abu.screener_backend.user.User;
import dev.abu.screener_backend.user.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link ClassificationRuleService}: target validation per {@code (exchange, market,
 * symbol)}, the keys of the runtime rules, and {@link RuleUpdatedEvent} publication (exactly once
 * after a successful upsert/delete, never on validation failure). The repositories are reflective
 * proxies (this codebase's tests avoid Mockito); the rule one keeps saved rows in {@link #saved},
 * and its queries are not under test here.
 *
 * <p>The {@code @TransactionalEventListener(AFTER_COMMIT)} deferral is a Spring container concern
 * and is not exercised by these unit tests.
 */
class ClassificationRuleServiceTest {

    /** Rows saved through the rule repository; {@code findByUserId} returns them all. */
    private final List<ClassificationRuleEntity> saved = new ArrayList<>();

    /** Minimal reflective stub: keeps saved rules, returns empty lists, defaults otherwise. */
    @SuppressWarnings("unchecked")
    private <T> T stub(Class<T> iface) {
        return (T) Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[]{iface},
                (proxy, method, args) -> {
                    if ("save".equals(method.getName())) {
                        saved.add((ClassificationRuleEntity) args[0]);
                        return args[0];
                    }
                    if ("findByUserId".equals(method.getName())) return List.copyOf(saved);
                    if ("getReferenceById".equals(method.getName())) return new User();
                    Class<?> rt = method.getReturnType();
                    if (rt == boolean.class) return false;
                    if (rt == int.class) return 0;
                    if (rt == long.class) return 0L;
                    if (List.class.isAssignableFrom(rt)) return List.of();
                    if (Optional.class.isAssignableFrom(rt)) return Optional.empty();
                    return null;
                });
    }

    private final List<Object> published = new ArrayList<>();

    private ClassificationRuleService newService() {
        InstrumentRegistry instruments = new InstrumentRegistry();
        instruments.register(Venue.BINANCE_SPOT, "BTCUSDT", "BTC", "USDT", 1.0);
        instruments.register(Venue.BINANCE_FUTURES, "BTCUSDT", "BTC", "USDT", 1.0);
        instruments.register(Venue.BYBIT_FUTURES, "BTCUSDT", "BTC", "USDT", 1.0);
        // Tracked on MEXC only, under MEXC's native spelling.
        instruments.register(Venue.MEXC_FUTURES, "PEPE_USDT", "PEPE", "USDT", 1.0);
        ApplicationEventPublisher publisher = published::add;
        return new ClassificationRuleService(
                stub(ClassificationRuleRepository.class),
                stub(UserRepository.class),
                instruments,
                publisher,
                new OrderbookProperties(0.3),
                200);
    }

    private static BulkRuleRequest validUpsert() {
        return upsertFor(new TargetDto(Exchange.BINANCE, Market.FUTURES, "BTCUSDT"));
    }

    private static BulkRuleRequest upsertFor(TargetDto... targets) {
        return new BulkRuleRequest(List.of(new RuleAssignmentDto(
                new RuleDto(List.of(
                        new TierDto(1, 100_000, 0.01),
                        new TierDto(2, 50_000, 0.02),
                        new TierDto(3, 25_000, 0.05),
                        new TierDto(4, 10_000, 0.1))),
                List.of(targets))));
    }

    private void assertRejected(ClassificationRuleService svc, String message, TargetDto... targets) {
        ApiException e = assertThrows(ApiException.class,
                () -> svc.upsertRules(UUID.randomUUID(), upsertFor(targets)));
        assertEquals(message, e.getMessage());
        assertTrue(saved.isEmpty());
        assertTrue(published.isEmpty());
    }

    @Test
    void upsertPublishesRuleUpdatedEvent() {
        ClassificationRuleService svc = newService();
        UUID user = UUID.randomUUID();

        svc.upsertRules(user, validUpsert());

        assertEquals(List.of(new RuleUpdatedEvent(user)), published);
    }

    @Test
    void deletePublishesRuleUpdatedEvent() {
        ClassificationRuleService svc = newService();
        UUID user = UUID.randomUUID();

        svc.deleteRules(user, new BulkDeleteRequest(
                List.of(new TargetDto(Exchange.BINANCE, Market.FUTURES, "BTCUSDT"))));

        assertEquals(List.of(new RuleUpdatedEvent(user)), published);
    }

    @Test
    void upsertValidationFailureDoesNotPublish() {
        ClassificationRuleService svc = newService();

        // Unknown symbol next to a valid one — the whole request is rejected before any write.
        assertRejected(svc, "NOPEUSDT is not tracked on BINANCE FUTURES",
                new TargetDto(Exchange.BINANCE, Market.FUTURES, "BTCUSDT"),
                new TargetDto(Exchange.BINANCE, Market.FUTURES, "NOPEUSDT"));
    }

    @Test
    void deleteValidationFailureDoesNotPublish() {
        ClassificationRuleService svc = newService();

        assertThrows(ApiException.class,
                () -> svc.deleteRules(UUID.randomUUID(), new BulkDeleteRequest(List.of())));
        assertTrue(published.isEmpty());
    }

    @Test
    void upsertAcceptsNormalizedSymbolOnAnyExchange() {
        ClassificationRuleService svc = newService();
        UUID user = UUID.randomUUID();

        // Normalized BASEQUOTE spelling, not MEXC's native PEPE_USDT.
        svc.upsertRules(user, upsertFor(new TargetDto(Exchange.MEXC, Market.FUTURES, "pepeusdt")));

        assertEquals(List.of(new RuleUpdatedEvent(user)), published);
    }

    @Test
    void upsertRejectsSymbolNotTrackedOnThatVenue() {
        ClassificationRuleService svc = newService();

        // PEPEUSDT is tracked on MEXC futures only; both the exchange and the market have to match.
        assertRejected(svc, "PEPEUSDT is not tracked on BINANCE FUTURES",
                new TargetDto(Exchange.BINANCE, Market.FUTURES, "PEPEUSDT"));
        assertRejected(svc, "PEPEUSDT is not tracked on MEXC SPOT",
                new TargetDto(Exchange.MEXC, Market.SPOT, "PEPEUSDT"));
        // A native spelling is not a rule symbol.
        assertRejected(svc, "PEPE_USDT is not tracked on MEXC FUTURES",
                new TargetDto(Exchange.MEXC, Market.FUTURES, "PEPE_USDT"));
        // Aster has no spot market: the same 400, not an exception from Venue.
        assertRejected(svc, "BTCUSDT is not tracked on ASTER SPOT",
                new TargetDto(Exchange.ASTER, Market.SPOT, "BTCUSDT"));
    }

    @Test
    void targetWithoutExchangeIsRejected() {
        ClassificationRuleService svc = newService();
        TargetDto noExchange = new TargetDto(null, Market.FUTURES, "BTCUSDT");

        assertRejected(svc, "each target requires an exchange, market and symbol", noExchange);
        assertThrows(ApiException.class,
                () -> svc.deleteRules(UUID.randomUUID(), new BulkDeleteRequest(List.of(noExchange))));
        assertTrue(published.isEmpty());
    }

    @Test
    void deleteAcceptsUntrackedTarget() {
        ClassificationRuleService svc = newService();
        UUID user = UUID.randomUUID();

        svc.deleteRules(user, new BulkDeleteRequest(
                List.of(new TargetDto(Exchange.BYBIT, Market.FUTURES, "DELISTEDUSDT"))));

        assertEquals(List.of(new RuleUpdatedEvent(user)), published);
    }

    @Test
    void runtimeRuleKeysEqualInstrumentFeedKeys() {
        ClassificationRuleService svc = newService();
        UUID user = UUID.randomUUID();
        svc.upsertRules(user, upsertFor(
                new TargetDto(Exchange.BINANCE, Market.FUTURES, "BTCUSDT"),
                new TargetDto(Exchange.MEXC, Market.FUTURES, "PEPEUSDT")));

        UserClassificationRules rules = svc.buildRuntimeRule(user).orElseThrow();

        // The classifier looks rules up by the instrument's own key.
        Instrument btc = Instrument.of(0, Venue.BINANCE_FUTURES, "BTCUSDT", "BTC", "USDT");
        Instrument pepe = Instrument.of(1, Venue.MEXC_FUTURES, "PEPE_USDT", "PEPE", "USDT");
        assertEquals(Set.of(btc.feedKey(), pepe.feedKey()), rules.configuredKeys());
    }

    @Test
    void getRulesReturnsOneEntryPerExchange() {
        ClassificationRuleService svc = newService();
        UUID user = UUID.randomUUID();
        svc.upsertRules(user, upsertFor(
                new TargetDto(Exchange.BINANCE, Market.FUTURES, "BTCUSDT"),
                new TargetDto(Exchange.BYBIT, Market.FUTURES, "BTCUSDT")));

        List<RuleResponse> rules = svc.getRules(user);

        assertEquals(List.of(Exchange.BINANCE, Exchange.BYBIT), rules.stream().map(RuleResponse::exchange).toList());
        for (RuleResponse rule : rules) {
            assertEquals(Market.FUTURES, rule.market());
            assertEquals("BTCUSDT", rule.symbol());
            assertEquals(4, rule.tiers().size());
        }
    }
}
