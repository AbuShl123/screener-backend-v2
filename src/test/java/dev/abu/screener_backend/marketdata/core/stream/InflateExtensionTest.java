package dev.abu.screener_backend.marketdata.core.stream;

import org.java_websocket.exceptions.InvalidDataException;
import org.java_websocket.framing.ContinuousFrame;
import org.java_websocket.framing.DataFrame;
import org.java_websocket.framing.PingFrame;
import org.java_websocket.framing.TextFrame;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.Deflater;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Decoding of {@code permessage-deflate} messages as RFC 7692 defines them. */
class InflateExtensionTest {

    private static final String NO_TAKEOVER = "permessage-deflate; server_no_context_takeover";

    private static InflateExtension accepted(String response) {
        InflateExtension extension = new InflateExtension();
        assertTrue(extension.acceptProvidedExtensionAsClient(response));
        return extension;
    }

    /** One message the way a server sends it: sync-flushed, with the 4-byte tail removed. */
    private static byte[] deflate(Deflater deflater, String message) {
        deflater.setInput(message.getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] chunk = new byte[256];
        int n;
        while ((n = deflater.deflate(chunk, 0, chunk.length, Deflater.SYNC_FLUSH)) > 0) out.write(chunk, 0, n);
        return Arrays.copyOf(out.toByteArray(), out.size() - 4);
    }

    private static byte[] deflate(String message) {
        return deflate(new Deflater(Deflater.DEFAULT_COMPRESSION, true), message);
    }

    private static DataFrame frame(DataFrame frame, byte[] payload, boolean fin, boolean rsv1) {
        frame.setPayload(ByteBuffer.wrap(payload));
        frame.setFin(fin);
        frame.setRSV1(rsv1);
        return frame;
    }

    private static String decode(InflateExtension extension, byte[] payload) throws InvalidDataException {
        DataFrame frame = frame(new TextFrame(), payload, true, true);
        extension.isFrameValid(frame);
        extension.decodeFrame(frame);
        return StandardCharsets.UTF_8.decode(frame.getPayloadData()).toString();
    }

    @Test
    @DisplayName("consecutive messages each decode to their own text, including an empty one")
    void independentMessages() throws Exception {
        InflateExtension extension = accepted(NO_TAKEOVER);
        for (String message : new String[]{"{\"e\":\"depthUpdate\",\"s\":\"BTCUSDT\"}", "", "{\"s\":\"ETHUSDT\"}"}) {
            assertEquals(message, decode(extension, deflate(message)));
        }
    }

    @Test
    @DisplayName("a message larger than the work buffer decodes whole")
    void largeMessage() throws Exception {
        String message = "[\"64250.10\",\"0.004\"],".repeat(20_000);
        assertEquals(message, decode(accepted(NO_TAKEOVER), deflate(message)));
    }

    @Test
    @DisplayName("a server that keeps its window across messages is followed")
    void contextTakeover() throws Exception {
        InflateExtension extension = accepted("permessage-deflate");
        Deflater shared = new Deflater(Deflater.DEFAULT_COMPRESSION, true);
        for (int i = 0; i < 3; i++) {
            String message = "{\"e\":\"depthUpdate\",\"s\":\"BTCUSDT\",\"u\":" + i + "}";
            assertEquals(message, decode(extension, deflate(shared, message)));
        }
    }

    @Test
    @DisplayName("a compressed message split across frames decodes to its parts, and the next one is unaffected")
    void fragmented() throws Exception {
        InflateExtension extension = accepted(NO_TAKEOVER);
        String message = "{\"b\":[[\"1.0\",\"2.0\"]],\"a\":[[\"1.1\",\"3.0\"]]}";
        byte[] payload = deflate(message);
        DataFrame first = frame(new TextFrame(), Arrays.copyOf(payload, 10), false, true);
        DataFrame last = frame(new ContinuousFrame(), Arrays.copyOfRange(payload, 10, payload.length), true, false);
        extension.isFrameValid(first);
        extension.decodeFrame(first);
        extension.isFrameValid(last);
        extension.decodeFrame(last);

        assertEquals(message, StandardCharsets.UTF_8.decode(first.getPayloadData()).toString()
                + StandardCharsets.UTF_8.decode(last.getPayloadData()));
        assertEquals("next", decode(extension, deflate("next")));
    }

    @Test
    @DisplayName("each frame gets its own payload array: the ring keeps it after the next frame is decoded")
    void payloadsAreNotReused() throws Exception {
        InflateExtension extension = accepted(NO_TAKEOVER);
        DataFrame one = frame(new TextFrame(), deflate("one"), true, true);
        DataFrame two = frame(new TextFrame(), deflate("two"), true, true);
        extension.decodeFrame(one);
        extension.decodeFrame(two);
        assertNotSame(one.getPayloadData().array(), two.getPayloadData().array());
        assertEquals("one", StandardCharsets.UTF_8.decode(one.getPayloadData()).toString());
    }

    @Test
    @DisplayName("corrupt data and misplaced RSV bits are protocol errors, not silent garbage")
    void invalid() {
        InflateExtension extension = accepted(NO_TAKEOVER);
        byte[] garbage = new byte[64];
        Arrays.fill(garbage, (byte) 0xFF);
        assertThrows(InvalidDataException.class, () -> decode(extension, garbage));
        assertThrows(InvalidDataException.class,
                () -> extension.isFrameValid(frame(new ContinuousFrame(), new byte[1], true, true)));
        PingFrame ping = new PingFrame();
        ping.setRSV1(true);
        assertThrows(InvalidDataException.class, () -> extension.isFrameValid(ping));
    }

    @Test
    @DisplayName("a server that does not confirm the offer is left on plain frames")
    void notNegotiated() {
        assertFalse(new InflateExtension().acceptProvidedExtensionAsClient(""));
    }
}
