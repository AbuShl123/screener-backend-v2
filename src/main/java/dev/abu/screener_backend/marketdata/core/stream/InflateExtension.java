package dev.abu.screener_backend.marketdata.core.stream;

import org.java_websocket.enums.Opcode;
import org.java_websocket.exceptions.InvalidDataException;
import org.java_websocket.exceptions.InvalidFrameException;
import org.java_websocket.extensions.DefaultExtension;
import org.java_websocket.extensions.IExtension;
import org.java_websocket.framing.CloseFrame;
import org.java_websocket.framing.DataFrame;
import org.java_websocket.framing.Framedata;
import org.java_websocket.framing.FramedataImpl1;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Locale;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * {@code permessage-deflate} (RFC 7692) for incoming frames only: asks the venue to compress what
 * it sends, so the depth streams need a fraction of the server's inbound bandwidth. Our own frames
 * (subscribes, pings) are tiny and go out uncompressed, which the RFC allows. A venue that does
 * not support it simply does not confirm it, and the connection carries plain frames.
 *
 * <p>Replaces the library's {@code PerMessageDeflateExtension}, which allocates several buffers per
 * frame and can swap its {@link Inflater} without releasing the native memory. Here one inflater
 * and one work buffer live as long as the connection; the only allocation per frame is the exact
 * payload array, which must be fresh because the ring takes ownership of it.
 *
 * <p>Not thread-safe: the library decodes a connection's frames on its one reader thread.
 */
final class InflateExtension extends DefaultExtension {

    private static final String NAME = "permessage-deflate";
    private static final String SERVER_NO_CONTEXT_TAKEOVER = "server_no_context_takeover";

    /** The end-of-block marker the sender strips from every message (RFC 7692 §7.2.1). */
    private static final byte[] TAIL = {0x00, 0x00, (byte) 0xFF, (byte) 0xFF};
    private static final int INITIAL_BUFFER = 16 * 1024;

    private Inflater inflater;
    private byte[] buffer;
    /** The server compresses each message on its own, so the window is dropped after each one. */
    private boolean resetPerMessage;

    @Override
    public String getProvidedExtensionAsClient() {
        return NAME;
    }

    @Override
    public boolean acceptProvidedExtensionAsClient(String inputExtension) {
        String accepted = inputExtension.toLowerCase(Locale.ROOT);
        if (!accepted.contains(NAME)) return false;
        resetPerMessage = accepted.contains(SERVER_NO_CONTEXT_TAKEOVER);
        inflater = new Inflater(true);
        buffer = new byte[INITIAL_BUFFER];
        return true;
    }

    /** Client side only. */
    @Override
    public boolean acceptProvidedExtensionAsServer(String inputExtension) {
        return false;
    }

    /** RSV1 marks a compressed message, on its first frame only. */
    @Override
    public void isFrameValid(Framedata frame) throws InvalidDataException {
        boolean mayBeCompressed = frame instanceof DataFrame && frame.getOpcode() != Opcode.CONTINUOUS;
        if (frame.isRSV2() || frame.isRSV3() || (frame.isRSV1() && !mayBeCompressed)) {
            throw new InvalidFrameException("bad rsv RSV1: " + frame.isRSV1() + " RSV2: " + frame.isRSV2()
                    + " RSV3: " + frame.isRSV3());
        }
    }

    /** The draft calls this for compressed messages only: their RSV1 frame and its continuations. */
    @Override
    public void decodeFrame(Framedata frame) throws InvalidDataException {
        if (!(frame instanceof DataFrame)) return;
        try {
            ByteBuffer payload = frame.getPayloadData();
            int length = inflate(payload.array(), payload.arrayOffset() + payload.position(), payload.remaining(), 0);
            if (frame.isFin()) {
                length = inflate(TAIL, 0, TAIL.length, length);
                if (resetPerMessage || inflater.finished()) inflater.reset();
            }
            ((FramedataImpl1) frame).setPayload(ByteBuffer.wrap(Arrays.copyOf(buffer, length)));
        } catch (DataFormatException e) {
            throw new InvalidDataException(CloseFrame.PROTOCOL_ERROR, e);
        }
    }

    /** Appends the inflated input to {@link #buffer} from {@code length}; returns the new length. */
    private int inflate(byte[] input, int offset, int count, int length) throws DataFormatException {
        inflater.setInput(input, offset, count);
        while (true) {
            if (length == buffer.length) buffer = Arrays.copyOf(buffer, buffer.length * 2);
            int n = inflater.inflate(buffer, length, buffer.length - length);
            if (n == 0) return length; // input used up (or the stream ended): the buffer has room
            length += n;
        }
    }

    /** Each connection attempt decodes with its own copy. */
    @Override
    public IExtension copyInstance() {
        return new InflateExtension();
    }

    /** The connection is over: release the native window now instead of waiting for the GC. */
    @Override
    public void reset() {
        if (inflater != null) {
            inflater.end();
            inflater = null;
        }
    }
}
