package dev.abu.screener_backend.marketdata.adapter.aster;

import dev.abu.screener_backend.marketdata.Venue;
import dev.abu.screener_backend.marketdata.adapter.aster.dto.AsterExchangeInfo;
import dev.abu.screener_backend.marketdata.core.rest.ExchangeApiException;
import dev.abu.screener_backend.marketdata.spi.InstrumentCandidate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Aster's inclusion policy, on the full captured {@code exchangeInfo}. */
class AsterInstrumentSourceTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String FUTURES = AsterFixtures.read("exchange-info-futures.json");

    private static final List<InstrumentCandidate> CAPTURED = fetch(FUTURES);

    @Test
    @DisplayName("claims futures only")
    void venues() {
        assertEquals(Set.of(Venue.ASTER_FUTURES), source(Mono.empty()).venues());
    }

    @Test
    @DisplayName("the captured universe: 425 futures, before core's exclusion list")
    void capturedCounts() {
        assertEquals(425, CAPTURED.size());
        // USD1USDT is dropped later, by screener.discovery.excluded-symbols.
        assertTrue(symbols().contains("USD1USDT"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"BTCUSDT", "ASTERUSDT", "1000PEPEUSDT", "币安人生USDT"})
    @DisplayName("crypto perpetuals are kept, non-ASCII names included")
    void cryptoKept(String symbol) {
        assertTrue(symbols().contains(symbol));
    }

    @ParameterizedTest
    @ValueSource(strings = {"NVDAUSDT", "XAUUSDT", "BTCDOMUSDT"})
    @DisplayName("stocks, commodities and the untagged index are dropped from futures")
    void tradFiAndIndexDropped(String symbol) {
        assertTrue(FUTURES.contains("\"symbol\":\"" + symbol + "\""), "the capture must list it");
        assertFalse(symbols().contains(symbol));
    }

    @Test
    @DisplayName("either TradFi sign is enough; status, contract type and quote are required")
    void policyRowByRow() {
        String futures = """
                {"symbols": [
                  {"symbol": "OKUSDT",      "baseAsset": "OK",      "quoteAsset": "USDT", "status": "TRADING",  "contractType": "PERPETUAL", "symbolType": 0, "underlyingSubType": ["Meme"]},
                  {"symbol": "BAREUSDT",    "baseAsset": "BARE",    "quoteAsset": "USDT", "status": "TRADING",  "contractType": "PERPETUAL"},
                  {"symbol": "TYPEUSDT",    "baseAsset": "TYPE",    "quoteAsset": "USDT", "status": "TRADING",  "contractType": "PERPETUAL", "symbolType": 1, "underlyingSubType": []},
                  {"symbol": "TAGUSDT",     "baseAsset": "TAG",     "quoteAsset": "USDT", "status": "TRADING",  "contractType": "PERPETUAL", "symbolType": 0, "underlyingSubType": ["ETF"]},
                  {"symbol": "SETTLEUSDT",  "baseAsset": "SETTLE",  "quoteAsset": "USDT", "status": "SETTLING", "contractType": "PERPETUAL", "symbolType": 0},
                  {"symbol": "QUARTERUSDT", "baseAsset": "QUARTER", "quoteAsset": "USDT", "status": "TRADING",  "contractType": "CURRENT_QUARTER", "symbolType": 0},
                  {"symbol": "OKUSD1",      "baseAsset": "OK",      "quoteAsset": "USD1", "status": "TRADING",  "contractType": "PERPETUAL", "symbolType": 0}
                ]}""";
        assertEquals(List.of(new InstrumentCandidate("OKUSDT", "OK", "USDT"),
                new InstrumentCandidate("BAREUSDT", "BARE", "USDT")), fetch(futures));
    }

    @Test
    @DisplayName("a failing call, an empty body or a missing symbols array throws, never an empty universe")
    void badResponsesThrow() {
        Mono<AsterExchangeInfo> failing = Mono.error(
                new ExchangeApiException(Venue.ASTER_FUTURES, HttpStatus.SERVICE_UNAVAILABLE, "down"));

        assertThrows(RuntimeException.class, () -> source(failing).fetch());
        assertThrows(IllegalStateException.class, () -> source(Mono.empty()).fetch());
        assertThrows(IllegalStateException.class, () -> fetch("{}"));
    }

    // ---------------------------------------------------------------- fixtures

    private static Set<String> symbols() {
        return CAPTURED.stream().map(InstrumentCandidate::nativeSymbol).collect(Collectors.toSet());
    }

    private static AsterInstrumentSource source(Mono<AsterExchangeInfo> response) {
        return new AsterInstrumentSource(new StubRestClient(response));
    }

    private static List<InstrumentCandidate> fetch(String json) {
        return source(Mono.just(JSON.readValue(json, AsterExchangeInfo.class))).fetch().get(Venue.ASTER_FUTURES);
    }

    /** Serves a canned {@code exchangeInfo} response without touching a real WebClient. */
    private static final class StubRestClient extends AsterRestClient {
        private final Mono<AsterExchangeInfo> response;

        StubRestClient(Mono<AsterExchangeInfo> response) {
            super(null);
            this.response = response;
        }

        @Override
        public Mono<AsterExchangeInfo> exchangeInfo() {
            return response;
        }
    }
}
