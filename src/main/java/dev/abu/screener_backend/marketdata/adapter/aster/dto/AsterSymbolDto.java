package dev.abu.screener_backend.marketdata.adapter.aster.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Getter;

import java.util.List;

/**
 * One symbol of Aster's futures {@code exchangeInfo}.
 */
@Getter
@JsonIgnoreProperties(ignoreUnknown = true)
public class AsterSymbolDto {

    private String symbol;
    private String baseAsset;
    private String quoteAsset;

    /** {@code TRADING}, {@code SETTLING}, {@code PENDING_TRADING}, … */
    private String status;

    /** {@code PERPETUAL} on every listed future, stocks included. */
    private String contractType;

    /** {@code 0} for crypto, {@code 1} for TradFi (stocks, ETFs, commodities). */
    private Integer symbolType;

    /** Sector tags: {@code Meme}, {@code AI}, {@code STOCK}, {@code ETF}, … Often empty. */
    private List<String> underlyingSubType;
}
