package dev.abu.screener_backend.marketdata.adapter.aster;

import dev.abu.screener_backend.marketdata.Venue;
import dev.abu.screener_backend.marketdata.adapter.aster.dto.AsterExchangeInfo;
import dev.abu.screener_backend.marketdata.core.rest.ExchangeApiException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.util.Arrays;
import java.util.Objects;

/**
 * Typed REST client for Aster futures, built by {@link AsterAdapterConfig}.
 *
 * <p>All methods return cold {@link Mono} publishers — callers decide whether to
 * {@link Mono#block() block} (acceptable in scheduled/MVC contexts) or subscribe reactively.
 *
 * <p>Non-2xx responses are wrapped in {@link ExchangeApiException} and propagated through the Mono
 * error channel. All errors are logged at {@code WARN} level before propagation.
 */
@Slf4j
public class AsterRestClient {

    private static final Venue VENUE = Venue.ASTER_FUTURES;
    private static final String EXCHANGE_INFO_PATH = "/fapi/v1/exchangeInfo";
    private static final String DEPTH_PATH = "/fapi/v1/depth";

    private final WebClient webClient;

    public AsterRestClient(WebClient webClient) {
        this.webClient = webClient;
    }

    /** Issues a GET to the {@code exchangeInfo} endpoint. */
    public Mono<AsterExchangeInfo> exchangeInfo() {
        return logErrors(retrieve(EXCHANGE_INFO_PATH).bodyToMono(AsterExchangeInfo.class), EXCHANGE_INFO_PATH);
    }

    /**
     * Issues a GET to the depth endpoint. Returns the raw body — the sync strategy parses
     * it — together with the response headers, which carry Aster's weight counter.
     *
     * <p>The symbol is passed as a URI variable, never pre-encoded into the template: WebClient
     * encodes the template itself, so a pre-encoded string would be encoded twice, and Aster
     * lists non-ASCII symbols (e.g. {@code 币安人生USDT}).
     */
    public Mono<ResponseEntity<String>> depth(String symbol, int limit) {
        String uriTemplate = DEPTH_PATH + "?symbol={symbol}&limit={limit}";
        return logErrors(retrieve(uriTemplate, symbol, limit).toEntity(String.class), uriTemplate, symbol, limit);
    }

    private WebClient.ResponseSpec retrieve(String uriTemplate, Object... uriVariables) {
        return webClient.get()
                .uri(uriTemplate, uriVariables)
                .retrieve()
                .onStatus(HttpStatusCode::isError, response -> ExchangeApiException.from(VENUE, response));
    }

    private <T> Mono<T> logErrors(Mono<T> call, String uriTemplate, Object... uriVariables) {
        return call.doOnError(ex -> log.warn("[{}] REST call failed [{} {}]: {}",
                VENUE, uriTemplate, Arrays.toString(uriVariables),
                Objects.toString(ex.getMessage(), ex.getClass().getSimpleName())));
    }
}
