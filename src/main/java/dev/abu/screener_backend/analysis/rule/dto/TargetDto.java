package dev.abu.screener_backend.analysis.rule.dto;

import dev.abu.screener_backend.marketdata.Exchange;
import dev.abu.screener_backend.marketdata.Market;

/**
 * The one order book a rule applies to. All three fields are required.
 *
 * @param exchange e.g. {@code BINANCE}
 * @param market   {@code SPOT} or {@code FUTURES}
 * @param symbol   normalized {@code BASEQUOTE} symbol, e.g. {@code "BTCUSDT"}, never a native spelling
 */
public record TargetDto(Exchange exchange, Market market, String symbol) {}
