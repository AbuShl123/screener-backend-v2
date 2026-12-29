package dev.abu.screener_backend.marketdata.core.stream;

import dev.abu.screener_backend.config.ExchangesProperties.StreamProperties;
import dev.abu.screener_backend.config.WebSocketProperties;
import dev.abu.screener_backend.marketdata.Instrument;
import dev.abu.screener_backend.marketdata.StreamKey;
import dev.abu.screener_backend.marketdata.StreamKind;
import dev.abu.screener_backend.marketdata.core.health.PipelineMetrics;
import dev.abu.screener_backend.marketdata.core.ingress.MarketEventPublisher;
import dev.abu.screener_backend.marketdata.spi.Heartbeat;
import dev.abu.screener_backend.marketdata.spi.StreamProtocol;
import lombok.extern.slf4j.Slf4j;
import org.java_websocket.client.WebSocketClient;
import org.java_websocket.drafts.Draft_6455;
import org.java_websocket.handshake.ServerHandshake;

import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One WebSocket connection serving a fixed subset of one venue's instruments on one stream kind.
 * Every routed frame is published with that kind: it is a property of the connection, never parsed
 * from the frame.
 *
 * <p>Owns lifecycle, reconnect backoff, subscribe chunking and heartbeat scheduling. Everything
 * about the venue's bytes — subscribe frames, frame routing, heartbeat kind — comes from its
 * {@link StreamProtocol}.
 */
@Slf4j
public class StreamConnection extends WebSocketClient {

    private static final long ANOMALY_LOG_INTERVAL_MS = 60_000;
    private static final int UNKNOWN_FRAME_LOG_CHARS = 120;

    private final StreamKey stream;
    private final StreamKind kind;
    private final String logName;
    private final List<Instrument> instruments;
    private final StreamProtocol protocol;
    private final MarketEventPublisher publisher;
    private final PipelineMetrics metrics;
    private final ScheduledExecutorService reconnectScheduler;
    private final StreamProperties streamProps;
    private final WebSocketProperties wsProps;

    /**
     * Built once in the constructor from this connection's own subscription list. Becomes a
     * {@code volatile} copy-on-write reference when dynamic subscribe/unsubscribe lands.
     */
    private final SubscriptionIndex index;

    private volatile boolean shuttingDown = false;
    private final AtomicInteger reconnectAttempt = new AtomicInteger(0);
    private volatile ScheduledFuture<?> heartbeatTask;

    /** Should be permanently zero, text and binary alike — see {@link #onMessage(String)}. */
    private final AtomicLong unknownFrames = new AtomicLong();
    private final AtomicLong unknownFramesLoggedAt = new AtomicLong();

    /** Should be permanently zero — see {@link #onMessage(ByteBuffer)}. */
    private final AtomicLong ignoredBinaryFrames = new AtomicLong();
    private final AtomicLong ignoredBinaryFramesLoggedAt = new AtomicLong();

    public StreamConnection(
            URI serverUri,
            StreamKey stream,
            List<Instrument> instruments,
            StreamProtocol protocol,
            MarketEventPublisher publisher,
            PipelineMetrics metrics,
            ScheduledExecutorService reconnectScheduler,
            StreamProperties streamProps,
            WebSocketProperties wsProps
    ) {
        super(serverUri, wsProps.compression() ? new Draft_6455(new InflateExtension()) : new Draft_6455());
        setConnectionLostTimeout(0);
        this.stream = stream;
        this.kind = stream.kind();
        this.logName = stream.logName();
        this.instruments = List.copyOf(instruments);
        this.protocol = protocol;
        this.publisher = publisher;
        this.metrics = metrics;
        this.reconnectScheduler = reconnectScheduler;
        this.streamProps = streamProps;
        this.wsProps = wsProps;
        this.index = new SubscriptionIndex(this.instruments, protocol::routingKey);
    }

    @Override
    public void onOpen(ServerHandshake handshake) {
        reconnectAttempt.set(0);
        startHeartbeat();

        List<String> frames = subscribeFrames(protocol, instruments, streamProps.subscribeChunkSize());
        for (String frame : frames) {
            send(frame);
        }

        log.info("[{}] WebSocket opened — subscribing {} streams across {} frames",
                logName, instruments.size(), frames.size());
    }

    /** One frame per chunk of {@code chunkSize} instruments; the request id is the chunk's index. */
    static List<String> subscribeFrames(StreamProtocol protocol, List<Instrument> instruments, int chunkSize) {
        int totalChunks = (instruments.size() + chunkSize - 1) / chunkSize;
        List<String> frames = new ArrayList<>(totalChunks);
        for (int i = 0; i < totalChunks; i++) {
            int from = i * chunkSize;
            int to = Math.min(from + chunkSize, instruments.size());
            frames.add(protocol.subscribeFrame(instruments.subList(from, to), i));
        }
        return frames;
    }

    @Override
    public void onMessage(String message) {
        int instrumentId = protocol.route(message, index);
        if (instrumentId >= 0) {
            publisher.publishFrame(kind, instrumentId, message);
            metrics.recordFrame(stream);
        } else if (instrumentId == StreamProtocol.UNKNOWN) {
            // Venues only push what was subscribed, so this should never fire; a partial
            // resubscribe after a reconnect is the one plausible source. Routing an unresolved
            // key onward would be exactly the mis-identification this design exists to prevent.
            noteUnknownFrame(message);
        }
    }

    /**
     * Same dispatch as {@link #onMessage(String)}. The buffer is published without a copy:
     * Java-WebSocket allocates a fresh payload buffer per frame ({@code
     * JavaWebSocketBufferOwnershipTest} pins that), so once routed it belongs to the ring alone.
     *
     * <p>Venues send control frames (acks, pongs) as text, never binary. So an {@code IGNORED}
     * binary frame means a text venue switched encoding (a gzip-compressed push, or Protobuf), or a
     * binary venue's protocol could not read a push. Without the warning either would be silent,
     * and the only symptom would be books that never sync. Rate-limited, since a venue that
     * switches does so for every frame.
     */
    @Override
    public void onMessage(ByteBuffer bytes) {
        int instrumentId = protocol.route(bytes, index);
        if (instrumentId >= 0) {
            publisher.publishFrame(kind, instrumentId, bytes);
            metrics.recordFrame(stream);
        } else if (instrumentId == StreamProtocol.UNKNOWN) {
            noteUnknownFrame(bytes);
        } else {
            long total = ignoredBinaryFrames.incrementAndGet();
            if (dueForLog(ignoredBinaryFramesLoggedAt)) {
                log.warn("[{}] Binary frame of {} bytes — dropped, the venue's protocol does not route it ({} total)",
                        logName, bytes.remaining(), total);
            }
        }
    }

    @Override
    public void onClose(int code, String reason, boolean remote) {
        cancelHeartbeat();
        if (shuttingDown) return;

        long delay = Math.min(
                wsProps.reconnectInitialDelayMs() * (1L << Math.min(reconnectAttempt.getAndIncrement(), 8)),
                wsProps.reconnectMaxDelayMs()
        );

        log.warn("[{}] Connection closed (code={}, reason='{}', remote={}). Reconnecting in {}ms",
                logName, code, reason, remote, delay);

        reconnectScheduler.schedule(this::reconnect, delay, TimeUnit.MILLISECONDS);
    }

    @Override
    public void onError(Exception ex) {
        log.warn("[{}] WebSocket error: {} — {}", logName, ex.getClass().getSimpleName(), ex.getMessage());
    }

    public void shutdown() {
        shuttingDown = true;
        cancelHeartbeat();
        close();
    }

    private void startHeartbeat() {
        cancelHeartbeat();
        Heartbeat heartbeat = protocol.heartbeat();
        long intervalMs = heartbeat.interval().toMillis();
        heartbeatTask = reconnectScheduler.scheduleAtFixedRate(
                () -> sendHeartbeat(heartbeat), intervalMs, intervalMs, TimeUnit.MILLISECONDS
        );
    }

    private void cancelHeartbeat() {
        ScheduledFuture<?> task = heartbeatTask;
        if (task != null) {
            task.cancel(false);
            heartbeatTask = null;
        }
    }

    private void sendHeartbeat(Heartbeat heartbeat) {
        if (isOpen()) {
            try {
                switch (heartbeat) {
                    case Heartbeat.ProtocolPing p -> sendPing();
                    case Heartbeat.TextPing t -> send(t.payload());
                }
            } catch (Exception e) {
                log.debug("[{}] Heartbeat failed: {}", logName, e.getMessage());
            }
        }
    }

    private void noteUnknownFrame(String message) {
        long total = unknownFrames.incrementAndGet();
        if (dueForLog(unknownFramesLoggedAt)) {
            log.warn("[{}] Data frame for an unsubscribed routing key — dropped ({} total): {}",
                    logName, total, message.substring(0, Math.min(message.length(), UNKNOWN_FRAME_LOG_CHARS)));
        }
    }

    /**
     * The preview is the frame's leading bytes read as UTF-8, control characters shown as {@code .}:
     * lossy, but on a Protobuf push it shows the channel name, which carries the routing key.
     */
    private void noteUnknownFrame(ByteBuffer frame) {
        long total = unknownFrames.incrementAndGet();
        if (dueForLog(unknownFramesLoggedAt)) {
            ByteBuffer head = frame.duplicate();
            head.limit(head.position() + Math.min(head.remaining(), UNKNOWN_FRAME_LOG_CHARS));
            String preview = StandardCharsets.UTF_8.decode(head).toString().replaceAll("\\p{Cntrl}", ".");
            log.warn("[{}] Binary data frame of {} bytes for an unsubscribed routing key — dropped ({} total): {}",
                    logName, frame.remaining(), total, preview);
        }
    }

    /** True at most once per {@value #ANOMALY_LOG_INTERVAL_MS} ms per {@code loggedAt}, across threads. */
    private static boolean dueForLog(AtomicLong loggedAt) {
        long now = System.currentTimeMillis();
        long last = loggedAt.get();
        return now - last >= ANOMALY_LOG_INTERVAL_MS && loggedAt.compareAndSet(last, now);
    }
}
