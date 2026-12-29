package dev.abu.screener_backend.marketdata.adapter.aster.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Getter;

import java.util.List;

/** The part of Aster's {@code exchangeInfo} response that discovery reads. */
@Getter
@JsonIgnoreProperties(ignoreUnknown = true)
public class AsterExchangeInfo {

    private List<AsterSymbolDto> symbols;
}
