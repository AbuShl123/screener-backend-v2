package dev.abu.screener_backend.analysis.rule.dto;

import dev.abu.screener_backend.marketdata.Exchange;
import dev.abu.screener_backend.marketdata.Market;

import java.util.List;

/**
 * GET response shape: the caller's configured rule for one {@code (exchange, market, symbol)},
 * with its tier rows grouped together.
 */
public record RuleResponse(Exchange exchange, Market market, String symbol, List<TierDto> tiers) {}
