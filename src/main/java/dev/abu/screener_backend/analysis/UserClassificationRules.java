package dev.abu.screener_backend.analysis;

import java.util.Map;
import java.util.Set;

/**
 * A per-user lookup table of {@code (exchange, market, symbol)} override rules, built off the hot path from
 * a user's persisted tier rows at WebSocket connect time (Phase C).
 *
 * <p>Keys are {@link dev.abu.screener_backend.marketdata.Instrument#feedKey() feedKey}s —
 * {@code "EXCHANGE:MARKET:SYMBOL"}, e.g. {@code "BINANCE:SPOT:BTCUSDT"}. So a rule covers exactly one
 * order book, and the same symbol on another exchange keeps the default.
 *
 * <p>It intentionally does <b>not</b> implement {@link ClassificationRule}. The classifier fetches
 * the per-key leaf via {@link #ruleFor(String)} (a {@code null} means "not configured") and passes
 * that leaf to its top-K selection; the broadcaster uses {@link #configuredKeys()} to filter the
 * global feed. Keys absent from the map are never touched by the user classification pass — the
 * user receives the global/default classification for them via the broadcaster merge.
 *
 * <p>Immutable after construction; safe to publish across threads via the {@code volatile}
 * active-context array.
 */
public final class UserClassificationRules {

    private final Map<String, ThresholdClassificationRule> byKey; // key = feedKey, "EXCHANGE:MARKET:SYMBOL"
    private final Set<String> configuredKeys;                     // = byKey.keySet(), cached

    public UserClassificationRules(Map<String, ThresholdClassificationRule> byKey) {
        this.byKey = byKey;
        this.configuredKeys = byKey.keySet();
    }

    /** O(1) hot-path membership check — the set of {@code feedKey}s this user configured. */
    public Set<String> configuredKeys() {
        return configuredKeys;
    }

    /** The override leaf for a configured key, or {@code null} if the key is not configured. */
    public ThresholdClassificationRule ruleFor(String key) {
        return byKey.get(key);
    }
}
