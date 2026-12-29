package dev.abu.screener_backend.analysis;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UserClassificationRulesTest {

    private static ThresholdClassificationRule leaf(int tier, double notional, double distance) {
        return ThresholdClassificationRule.of(List.of(
                new ThresholdClassificationRule.TierThreshold(tier, notional, distance)));
    }

    @Test
    void configuredKeysReflectsByKeyMap() {
        ThresholdClassificationRule btc = leaf(1, 100_000, 0.01);
        ThresholdClassificationRule eth = leaf(2, 200_000, 0.02);
        UserClassificationRules rule = new UserClassificationRules(Map.of(
                "BINANCE:FUTURES:BTCUSDT", btc,
                "BINANCE:SPOT:ETHUSDT", eth));

        assertEquals(2, rule.configuredKeys().size());
        assertTrue(rule.configuredKeys().contains("BINANCE:FUTURES:BTCUSDT"));
        assertTrue(rule.configuredKeys().contains("BINANCE:SPOT:ETHUSDT"));
        assertFalse(rule.configuredKeys().contains("BINANCE:FUTURES:SOLUSDT"));
    }

    @Test
    void ruleForReturnsLeafForConfiguredKeyAndNullOtherwise() {
        ThresholdClassificationRule btc = leaf(1, 100_000, 0.01);
        UserClassificationRules rule = new UserClassificationRules(Map.of("BINANCE:FUTURES:BTCUSDT", btc));

        assertSame(btc, rule.ruleFor("BINANCE:FUTURES:BTCUSDT"));
        assertNull(rule.ruleFor("BINANCE:FUTURES:ETHUSDT"));
    }

    @Test
    void emptyRuleHasNoConfiguredKeys() {
        UserClassificationRules rule = new UserClassificationRules(Map.of());

        assertTrue(rule.configuredKeys().isEmpty());
        assertNull(rule.ruleFor("ANYTHING"));
    }
}
