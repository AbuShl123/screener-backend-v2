package dev.abu.screener_backend.marketdata.adapter.aster;

import dev.abu.screener_backend.config.ExchangesProperties.StreamProperties;
import dev.abu.screener_backend.config.TestVenueProps;
import dev.abu.screener_backend.marketdata.Instrument;
import dev.abu.screener_backend.marketdata.Venue;
import dev.abu.screener_backend.marketdata.core.stream.SubscriptionIndex;
import dev.abu.screener_backend.marketdata.spi.Heartbeat;
import dev.abu.screener_backend.marketdata.spi.StreamProtocol;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link AsterStreamProtocol} against captured Aster frames and its measured server limits. */
class AsterStreamProtocolTest {

    private static final Instrument TUT = Instrument.of(9, Venue.ASTER_FUTURES, "TUTUSDT", "TUT", "USDT");
    private static final Instrument CJK = Instrument.of(10, Venue.ASTER_FUTURES, "币安人生USDT", "币安人生", "USDT");

    private static final AsterStreamProtocol PROTOCOL = new AsterStreamProtocol(props(200, 80));

    private static StreamProperties props(int maxStreams, int chunk) {
        return TestVenueProps.stream().maxStreamsPerConnection(maxStreams).chunk(chunk).heartbeatSeconds(120).build();
    }

    private static SubscriptionIndex index(Instrument... instruments) {
        return new SubscriptionIndex(List.of(instruments), PROTOCOL::routingKey);
    }

    @Test
    @DisplayName("subscribe frame: lower-cased symbols on the 500ms depth topic")
    void subscribeFrame() {
        assertEquals("{\"method\":\"SUBSCRIBE\",\"params\":[\"tutusdt@depth@500ms\",\"币安人生usdt@depth@500ms\"],\"id\":0}",
                PROTOCOL.subscribeFrame(List.of(TUT, CJK), 0));
    }

    @Test
    @DisplayName("every captured data frame routes to its instrument")
    void routesCapturedFrames() {
        for (String frame : AsterFixtures.lines("ws-futures-TUTUSDT.jsonl")) {
            assertEquals(9, PROTOCOL.route(frame, index(TUT, CJK)));
        }
    }

    @Test
    @DisplayName("a data frame for a symbol this connection never subscribed is UNKNOWN")
    void unsubscribedSymbolUnknown() {
        String frame = AsterFixtures.lines("ws-futures-TUTUSDT.jsonl").getFirst();

        assertEquals(StreamProtocol.UNKNOWN, PROTOCOL.route(frame, index(CJK)));
    }

    @Test
    @DisplayName("acks and error frames, which both lead with \"id\", are ignored")
    void controlFramesIgnored() {
        for (String frame : AsterFixtures.lines("control-frames.jsonl")) {
            assertEquals(StreamProtocol.IGNORED, PROTOCOL.route(frame, index(CJK)), frame);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{}", "{\"e\":\"depthUpdate\",\"E\":1,\"U\":1}", "{\"e\":\"depthUpdate\",\"s\":\"BTC"})
    @DisplayName("malformed frames are ignored without throwing")
    void malformedIgnored(String frame) {
        assertEquals(StreamProtocol.IGNORED, PROTOCOL.route(frame, index(CJK)));
    }

    @Test
    @DisplayName("heartbeat is a protocol-level PING at the configured interval")
    void heartbeat() {
        assertEquals(new Heartbeat.ProtocolPing(Duration.ofSeconds(120)), PROTOCOL.heartbeat());
    }

    @Test
    @DisplayName("more than 200 streams per connection fails startup (the server closes with 3003)")
    void streamCap() {
        assertDoesNotThrow(() -> new AsterStreamProtocol(props(200, 80)));
        assertThrows(IllegalArgumentException.class, () -> new AsterStreamProtocol(props(201, 80)));
    }

    @Test
    @DisplayName("a chunk that could exceed the 4096-byte frame limit fails startup (3001)")
    void frameByteLimit() {
        assertThrows(IllegalArgumentException.class, () -> new AsterStreamProtocol(props(200, 100)));

        // The largest chunk accepted really fits, at the longest symbol the check assumes.
        int chunk = 1;
        while (accepts(chunk + 1)) chunk++;
        String symbol = "X".repeat(AsterStreamProtocol.MAX_SYMBOL_BYTES);
        List<Instrument> worst = new ArrayList<>();
        for (int i = 0; i < chunk; i++) worst.add(Instrument.of(i, Venue.ASTER_FUTURES, symbol, "X", "USDT"));
        int bytes = PROTOCOL.subscribeFrame(worst, Integer.MAX_VALUE).getBytes(StandardCharsets.UTF_8).length;
        assertTrue(bytes <= AsterStreamProtocol.MAX_FRAME_BYTES, "worst case is " + bytes + " bytes");
    }

    private static boolean accepts(int chunk) {
        try {
            new AsterStreamProtocol(props(chunk, chunk));
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    @Test
    @DisplayName("a chunk so small that subscribing bursts past 10 messages fails startup (3002)")
    void messageRateLimit() {
        assertDoesNotThrow(() -> new AsterStreamProtocol(props(200, 20)));
        assertThrows(IllegalArgumentException.class, () -> new AsterStreamProtocol(props(200, 19)));
    }
}
