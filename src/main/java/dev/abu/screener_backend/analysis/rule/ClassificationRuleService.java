package dev.abu.screener_backend.analysis.rule;

import dev.abu.screener_backend.analysis.ThresholdClassificationRule;
import dev.abu.screener_backend.analysis.UserClassificationRules;
import dev.abu.screener_backend.analysis.rule.dto.*;
import dev.abu.screener_backend.config.OrderbookProperties;
import dev.abu.screener_backend.error.ApiException;
import dev.abu.screener_backend.marketdata.Exchange;
import dev.abu.screener_backend.marketdata.Instrument;
import dev.abu.screener_backend.marketdata.InstrumentRegistry;
import dev.abu.screener_backend.marketdata.Market;
import dev.abu.screener_backend.user.User;
import dev.abu.screener_backend.user.UserRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * CRUD + validation for per-user classification rules (Phase A).
 *
 * <p>Runs entirely on Tomcat request threads and shares no state with the Disruptor pipeline.
 * For Phase A this is purely persistence: nothing here is read on the hot path. The Phase C
 * seam (in-memory rule cache + runtime {@code ClassificationRule} translation) is deliberately
 * not built yet — see {@code per-user-classification-phase-a.md}.
 *
 * <p>All validation runs before any DB write; the whole request is rejected atomically with a
 * {@code 400} on the first failure. No partial application.
 */
@Service
public class ClassificationRuleService {

    private final ClassificationRuleRepository ruleRepository;
    private final UserRepository userRepository;
    private final InstrumentRegistry instrumentRegistry;
    private final ApplicationEventPublisher eventPublisher;
    private final double maxDistanceUpperBound;
    private final int maxTargetsPerRequest;

    public ClassificationRuleService(ClassificationRuleRepository ruleRepository,
                                     UserRepository userRepository,
                                     InstrumentRegistry instrumentRegistry,
                                     ApplicationEventPublisher eventPublisher,
                                     OrderbookProperties orderbookProperties,
                                     @Value("${screener.classification.max-targets-per-request:200}")
                                     int maxTargetsPerRequest) {
        this.ruleRepository = ruleRepository;
        this.userRepository = userRepository;
        this.instrumentRegistry = instrumentRegistry;
        this.eventPublisher = eventPublisher;
        // maxDistance can never usefully exceed the orderbook's price filter: levels beyond it
        // are already swept, so such a rule could never match. (User picked: tie to live config.)
        this.maxDistanceUpperBound = orderbookProperties.priceFilterThreshold();
        this.maxTargetsPerRequest = maxTargetsPerRequest;
    }

    // ---------------------------------------------------------------------------------------
    // Writes
    // ---------------------------------------------------------------------------------------

    @Transactional
    public void upsertRules(UUID userId, BulkRuleRequest req) {
        validate(req);

        // getReferenceById returns a lazy proxy — no extra SELECT just to set the FK.
        User userRef = userRepository.getReferenceById(userId);

        for (RuleAssignmentDto assignment : req.assignments()) {
            for (TargetDto target : assignment.targets()) {
                Exchange exchange = target.exchange();
                Market market = target.market();
                String symbol = normalizeSymbol(target.symbol());

                // Replace, not merge: drop the existing tier set, then insert the new one.
                ruleRepository.deleteByUserIdAndExchangeAndMarketAndSymbol(userId, exchange, market, symbol);

                for (TierDto tier : assignment.rule().tiers()) {
                    ClassificationRuleEntity entity = new ClassificationRuleEntity();
                    entity.setUser(userRef);
                    entity.setExchange(exchange);
                    entity.setMarket(market);
                    entity.setSymbol(symbol);
                    entity.setTierNo(tier.tier());
                    entity.setMinNotional(tier.minNotional());
                    entity.setMaxDistance(tier.maxDistance());
                    ruleRepository.save(entity);
                }
            }
        }

        // Deferred by @TransactionalEventListener(AFTER_COMMIT) in UserFeedRegistry, so the
        // listener's buildRuntimeRule read sees the committed rows.
        eventPublisher.publishEvent(new RuleUpdatedEvent(userId));
    }

    @Transactional
    public void deleteRules(UUID userId, BulkDeleteRequest req) {
        if (req == null || req.targets() == null || req.targets().isEmpty()) {
            throw badRequest("targets must not be empty");
        }
        if (req.targets().size() > maxTargetsPerRequest) {
            throw badRequest("too many targets: " + req.targets().size()
                    + " (max " + maxTargetsPerRequest + ")");
        }
        for (TargetDto target : req.targets()) {
            requireTarget(target);
            ruleRepository.deleteByUserIdAndExchangeAndMarketAndSymbol(
                    userId, target.exchange(), target.market(), normalizeSymbol(target.symbol()));
        }

        eventPublisher.publishEvent(new RuleUpdatedEvent(userId));
    }

    // ---------------------------------------------------------------------------------------
    // Reads
    // ---------------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public List<RuleResponse> getRules(UUID userId) {
        Map<String, List<ClassificationRuleEntity>> grouped = groupByFeedKey(ruleRepository.findByUserId(userId));

        List<RuleResponse> result = new ArrayList<>(grouped.size());
        for (List<ClassificationRuleEntity> group : grouped.values()) {
            ClassificationRuleEntity first = group.getFirst();
            result.add(new RuleResponse(
                    first.getExchange(), first.getMarket(), first.getSymbol(), toTierDtos(group)));
        }
        return result;
    }

    @Transactional(readOnly = true)
    public RuleResponse getRule(UUID userId, Exchange exchange, Market market, String symbol) {
        String normalized = normalizeSymbol(symbol);
        List<ClassificationRuleEntity> rows =
                ruleRepository.findByUserIdAndExchangeAndMarketAndSymbol(userId, exchange, market, normalized);
        if (rows.isEmpty()) {
            throw ApiException.notFound("No rule for " + normalized + " on " + exchange + " " + market);
        }
        return new RuleResponse(exchange, market, normalized, toTierDtos(rows));
    }

    // ---------------------------------------------------------------------------------------
    // Hot-path seam: connect-time runtime rule translation
    // ---------------------------------------------------------------------------------------

    /**
     * Translates a user's persisted tier rows into an immutable runtime
     * {@link UserClassificationRules}, called at WebSocket connect time on the Tomcat thread
     * (off the hot path). Returns {@link Optional#empty()} when the user has no rules — those
     * users get no context and consume the global default feed directly.
     *
     * <p>Input was already range-validated at write time (Phase A), so this does not re-validate;
     * it reuses the same {@code feedKey} grouping as {@link #getRules(UUID)}. The stored
     * {@code maxDistance} values are fractions and flow into {@link ThresholdClassificationRule}
     * unchanged.
     */
    @Transactional(readOnly = true)
    public Optional<UserClassificationRules> buildRuntimeRule(UUID userId) {
        List<ClassificationRuleEntity> rows = ruleRepository.findByUserId(userId);
        if (rows.isEmpty()) {
            return Optional.empty();
        }

        Map<String, List<ClassificationRuleEntity>> grouped = groupByFeedKey(rows);

        Map<String, ThresholdClassificationRule> byKey = new HashMap<>(grouped.size() * 2);
        for (Map.Entry<String, List<ClassificationRuleEntity>> group : grouped.entrySet()) {
            List<ThresholdClassificationRule.TierThreshold> bands = new ArrayList<>(group.getValue().size());
            for (ClassificationRuleEntity row : group.getValue()) {
                bands.add(new ThresholdClassificationRule.TierThreshold(
                        row.getTierNo(), row.getMinNotional(), row.getMaxDistance()));
            }
            byKey.put(group.getKey(), ThresholdClassificationRule.of(bands));
        }
        return Optional.of(new UserClassificationRules(byKey));
    }

    // ---------------------------------------------------------------------------------------
    // Validation
    // ---------------------------------------------------------------------------------------

    private void validate(BulkRuleRequest req) {
        if (req == null || req.assignments() == null || req.assignments().isEmpty()) {
            throw badRequest("assignments must not be empty");
        }

        int totalTargets = 0;
        for (RuleAssignmentDto assignment : req.assignments()) {
            if (assignment == null) {
                throw badRequest("assignment must not be null");
            }
            validateRule(assignment.rule());

            List<TargetDto> targets = assignment.targets();
            if (targets == null || targets.isEmpty()) {
                throw badRequest("each assignment must have at least one target");
            }
            totalTargets += targets.size();
            for (TargetDto target : targets) {
                requireTarget(target);
                validateTrackedTicker(target);
            }
        }

        if (totalTargets > maxTargetsPerRequest) {
            throw badRequest("too many targets: " + totalTargets
                    + " (max " + maxTargetsPerRequest + ")");
        }
    }

    private void validateRule(RuleDto rule) {
        if (rule == null || rule.tiers() == null || rule.tiers().isEmpty()) {
            throw badRequest("tiers must not be empty");
        }
        List<TierDto> tiers = rule.tiers();

        boolean[] seen = new boolean[5]; // indices 1..4
        for (TierDto tier : tiers) {
            int t = tier.tier();
            if (t < 1 || t > 4) {
                throw badRequest("tier must be in [1, 4]: got " + t);
            }
            if (seen[t]) {
                throw badRequest("duplicate tier: " + t);
            }
            seen[t] = true;

            if (tier.minNotional() < 0) {
                throw badRequest("minNotional must be >= 0: got " + tier.minNotional());
            }
            if (tier.maxDistance() <= 0 || tier.maxDistance() > maxDistanceUpperBound) {
                throw badRequest("maxDistance must be in (0, " + maxDistanceUpperBound
                        + "]: got " + tier.maxDistance());
            }
        }

        // Full tier-list validation: the request must cover every tier 1 through 4 — partial
        // tier sets (e.g. {1,2}) are rejected.
        if (tiers.size() != 4) {
            throw badRequest("tiers must cover the full range 1-4; got " + tiers.size() + " tiers");
        }
    }

    private void requireTarget(TargetDto target) {
        if (target == null || target.symbol() == null || target.symbol().isBlank()
                || target.exchange() == null || target.market() == null) {
            throw badRequest("each target requires an exchange, market and symbol");
        }
    }

    /**
     * A rule may only target a book the screener tracks: this symbol, on this exchange and market.
     * It asks by the normalized {@code BASEQUOTE} symbol, never by an exchange's native spelling.
     * Being tracked on another exchange doesn't count, and a pair no venue serves (Aster spot) is
     * rejected the same way.
     */
    private void validateTrackedTicker(TargetDto target) {
        String symbol = normalizeSymbol(target.symbol());
        if (!instrumentRegistry.isTracked(target.exchange(), target.market(), symbol)) {
            throw badRequest(symbol + " is not tracked on " + target.exchange() + " " + target.market());
        }
    }

    // ---------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------

    /**
     * Groups tier rows into one entry per order book, preserving a stable insertion order. The key
     * must equal {@link Instrument#feedKey()}, which the classifier looks rules up by, so it is built
     * with the same static helper.
     */
    private static Map<String, List<ClassificationRuleEntity>> groupByFeedKey(List<ClassificationRuleEntity> rows) {
        Map<String, List<ClassificationRuleEntity>> grouped = new LinkedHashMap<>();
        for (ClassificationRuleEntity row : rows) {
            String key = Instrument.feedKey(row.getExchange(), row.getMarket(), row.getSymbol());
            grouped.computeIfAbsent(key, k -> new ArrayList<>()).add(row);
        }
        return grouped;
    }

    private static List<TierDto> toTierDtos(List<ClassificationRuleEntity> rows) {
        List<TierDto> tiers = new ArrayList<>(rows.size());
        for (ClassificationRuleEntity row : rows) {
            tiers.add(new TierDto(row.getTierNo(), row.getMinNotional(), row.getMaxDistance()));
        }
        return tiers;
    }

    private static String normalizeSymbol(String symbol) {
        return symbol.trim().toUpperCase();
    }

    private static ApiException badRequest(String message) {
        return ApiException.badRequest(message);
    }
}
