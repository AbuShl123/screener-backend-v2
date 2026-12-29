package dev.abu.screener_backend.marketdata.adapter.aster;

import dev.abu.screener_backend.config.ExchangesProperties.StreamProperties;
import dev.abu.screener_backend.marketdata.Instrument;
import dev.abu.screener_backend.marketdata.core.stream.SubscriptionIndex;
import dev.abu.screener_backend.marketdata.spi.Heartbeat;
import dev.abu.screener_backend.marketdata.spi.StreamProtocol;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.List;
import java.util.Locale;

/**
 * Aster's futures depth stream protocol. The subscribe and data frames are Binance's
 * ({@code <symbol>@depth@500ms}, lower-cased). The control frames and the limits are not ({@code external-docs/aster/aster-api-contracts.md}).
 *
 * <h3>Frame shapes, as delivered</h3>
 * <pre>
 * {"e":"depthUpdate","E":…,"T":…,"s":"BTCUSDT","U":…,"u":…,"pu":…,"b":[…],"a":[…]}   data
 * {"id":1,"result":null}                                                             ack
 * {"id": 7, "error": {"code": 2, "msg": "Invalid request: …"}}                       error
 * </pre>
 * <b>A bad symbol is acked like a good one</b> and then stays silent, so only the health log's
 * synced/tracked count shows it.
 *
 * <h3>Server limits checked at construction</h3>
 * Breaking any of these closes the connection, and core's reconnect would resend the same frames
 * forever, so a config that could break one fails startup instead:
 * <ul>
 *   <li>{@value #MAX_STREAMS} streams per connection (close code 3003).</li>
 *   <li>{@value #MAX_FRAME_BYTES} bytes per client frame (3001). The check assumes no symbol is
 *       longer than {@value #MAX_SYMBOL_BYTES} UTF-8 bytes; the longest listed is 19.</li>
 *   <li>{@value #MAX_SUBSCRIBE_FRAMES} client messages per second (3002). Core
 *       sends a connection's subscribe frames at once, so their number is bounded.</li>
 * </ul>
 */
@Slf4j
public final class AsterStreamProtocol implements StreamProtocol {

    static final int MAX_STREAMS = 200;
    static final int MAX_FRAME_BYTES = 4096;
    static final int MAX_SUBSCRIBE_FRAMES = 10;
    static final int MAX_SYMBOL_BYTES = 32;

    /** Everything in a subscribe frame but its topics, with room for a ten-digit id. */
    private static final int FRAME_OVERHEAD_BYTES = "{\"method\":\"SUBSCRIBE\",\"params\":[],\"id\":}".length() + 10;

    private static final String TOPIC_SUFFIX = "@depth@500ms";
    private static final String DATA_LEAD = "{\"e\":";
    private static final String SYMBOL_FIELD = "\"s\":\"";

    private final StreamProperties props;

    /** @throws IllegalArgumentException if the stream settings could break a server limit */
    public AsterStreamProtocol(StreamProperties props) {
        this.props = props;

        int streams = props.maxStreamsPerConnection();
        int chunk = props.subscribeChunkSize();
        if (streams > MAX_STREAMS) {
            throw new IllegalArgumentException("ASTER_FUTURES: max-streams-per-connection must be <= " + MAX_STREAMS
                    + " (Aster closes the connection with 3003), got " + streams);
        }
        int worstCase = worstCaseFrameBytes(chunk);
        if (worstCase > MAX_FRAME_BYTES) {
            throw new IllegalArgumentException("ASTER_FUTURES: subscribe-chunk-size " + chunk + " could serialize "
                    + worstCase + " bytes, over Aster's " + MAX_FRAME_BYTES + "-byte frame limit (close code 3001)");
        }
        int frames = (streams + chunk - 1) / chunk;
        if (frames > MAX_SUBSCRIBE_FRAMES) {
            throw new IllegalArgumentException("ASTER_FUTURES: subscribe-chunk-size " + chunk + " sends up to " + frames
                    + " subscribe frames at once, over the " + MAX_SUBSCRIBE_FRAMES
                    + " messages/s Aster allows (close code 3002)");
        }
    }

    /** The largest subscribe frame {@code count} topics can make: two quotes and a comma per topic. */
    private static int worstCaseFrameBytes(int count) {
        return FRAME_OVERHEAD_BYTES + count * (MAX_SYMBOL_BYTES + TOPIC_SUFFIX.length() + 3);
    }

    @Override
    public String subscribeFrame(List<Instrument> chunk, int requestId) {
        StringBuilder sb = new StringBuilder(48 + chunk.size() * 32);
        sb.append("{\"method\":\"SUBSCRIBE\",\"params\":[");
        for (int i = 0; i < chunk.size(); i++) {
            if (i > 0) sb.append(',');
            // An upper-case topic is acked and then stays silent.
            String symbol = chunk.get(i).nativeSymbol().toLowerCase(Locale.ROOT);
            sb.append('"').append(symbol).append(TOPIC_SUFFIX).append('"');
        }
        return sb.append("],\"id\":").append(requestId).append('}').toString();
    }

    @Override
    public String routingKey(Instrument instrument) {
        return instrument.nativeSymbol();
    }

    @Override
    public int route(String frame, SubscriptionIndex index) {
        if (!frame.startsWith(DATA_LEAD)) {
            if (frame.contains("\"error\"")) {
                // Without this the only symptom would be books that never sync.
                log.warn("[ASTER_FUTURES] Stream error frame: {}", frame);
            }
            return IGNORED;
        }
        int sPos = frame.indexOf(SYMBOL_FIELD);
        if (sPos == -1) return IGNORED;
        int start = sPos + SYMBOL_FIELD.length();
        int end = frame.indexOf('"', start);
        if (end == -1) return IGNORED;
        return index.resolve(frame, start, end);
    }

    @Override
    public Heartbeat heartbeat() {
        return new Heartbeat.ProtocolPing(Duration.ofSeconds(props.heartbeatIntervalSeconds()));
    }
}
