package dev.abu.screener_backend.marketdata.adapter.aster;

import dev.abu.screener_backend.marketdata.Venue;
import dev.abu.screener_backend.marketdata.adapter.aster.dto.AsterExchangeInfo;
import dev.abu.screener_backend.marketdata.adapter.aster.dto.AsterSymbolDto;
import dev.abu.screener_backend.marketdata.spi.InstrumentCandidate;
import dev.abu.screener_backend.marketdata.spi.InstrumentSource;
import lombok.extern.slf4j.Slf4j;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Aster's instrument universe, futures only.
 *
 * <h3>Inclusion policy</h3>
 * <pre>
 * status TRADING ∧ contractType PERPETUAL ∧ quote USDT ∧ not TradFi ∧ not an index
 * </pre>
 * <ul>
 *   <li><b>TradFi</b> is {@code symbolType == 1} or a TradFi sector tag. {@code contractType} and
 *       {@code underlyingType} don't reveal it: Aster labels stocks {@code PERPETUAL} / {@code COIN}
 *       too. The two signs agree on every USDT perpetual (2026-12-29); either one is enough, so a
 *       listing that carries only one of them is still dropped.</li>
 *   <li><b>Indices</b> carry no marker at all, so {@code BTCDOMUSDT} is named here.</li>
 * </ul>
 * Aster's spot market is deliberately not supported: of the pairs that would qualify, most have an
 * empty or frozen book ({@code external-docs/aster/aster-api-contracts.md} §6).
 *
 * <p>The exchange-agnostic exclusion list is applied afterwards by core, so the count logged here
 * includes excluded symbols. Constructed by {@link AsterAdapterConfig}; deliberately not a
 * {@code @Component}.
 */
@Slf4j
public class AsterInstrumentSource implements InstrumentSource {

    private static final String TRADING_STATUS = "TRADING";
    private static final String QUOTE_ASSET = "USDT";
    private static final String PERPETUAL = "PERPETUAL";
    private static final int TRADFI_SYMBOL_TYPE = 1;
    private static final Set<String> TRADFI_TAGS = Set.of("STOCK", "ETF", "Commodities", "Semiconductor", "USD1-RWA");
    private static final Set<String> INDICES = Set.of("BTCDOMUSDT");

    private final AsterRestClient client;

    public AsterInstrumentSource(AsterRestClient client) {
        this.client = client;
    }

    @Override
    public Set<Venue> venues() {
        return Set.of(Venue.ASTER_FUTURES);
    }

    /**
     * Blocks for the {@code exchangeInfo} call. No timeout of its own: core interrupts this thread
     * when its per-source timeout expires, which cancels the request.
     *
     * @throws IllegalStateException if the response is empty or has no symbol list
     */
    @Override
    public Map<Venue, List<InstrumentCandidate>> fetch() {
        AsterExchangeInfo info = client.exchangeInfo().block();
        // A missing list is a changed response shape, not "Aster lists nothing" — fail loudly.
        if (info == null || info.getSymbols() == null) {
            throw new IllegalStateException("Aster exchangeInfo response has no symbols array");
        }
        List<InstrumentCandidate> futures = info.getSymbols().stream()
                .filter(AsterInstrumentSource::isEligible)
                .map(s -> new InstrumentCandidate(s.getSymbol(), s.getBaseAsset(), s.getQuoteAsset()))
                .toList();
        log.debug("Aster eligible before exclusions: {} futures", futures.size());
        return Map.of(Venue.ASTER_FUTURES, futures);
    }

    private static boolean isEligible(AsterSymbolDto s) {
        return TRADING_STATUS.equals(s.getStatus())
                && PERPETUAL.equals(s.getContractType())
                && QUOTE_ASSET.equals(s.getQuoteAsset())
                && !isTradFi(s)
                && !INDICES.contains(s.getSymbol());
    }

    private static boolean isTradFi(AsterSymbolDto s) {
        if (s.getSymbolType() != null && s.getSymbolType() == TRADFI_SYMBOL_TYPE) return true;
        return s.getUnderlyingSubType() != null && s.getUnderlyingSubType().stream().anyMatch(TRADFI_TAGS::contains);
    }
}
