package dev.abu.screener_backend.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Exchange-WebSocket reconnect timing and compression.
 *
 * <p>Everything venue-shaped that used to live here — stream URLs, connection counts, subscribe
 * chunk size, and the heartbeat interval — moved to
 * {@code screener.exchanges.<exchange>.venues.<market>.streams.<KIND>.*} (see
 * {@link ExchangesProperties}); the heartbeat's <em>kind</em> (protocol ping vs. text frame) is the
 * stream's {@code StreamProtocol}'s call. Only reconnect backoff and the compression switch stay uniform across venues.
 *
 * @param reconnectInitialDelayMs base delay for the exponential reconnect backoff
 * @param reconnectMaxDelayMs     backoff ceiling
 * @param compression             offer {@code permessage-deflate} on every stream; a venue that does
 *                                not support it keeps sending plain frames
 */
@ConfigurationProperties(prefix = "screener.websocket")
public record WebSocketProperties(
        long reconnectInitialDelayMs,
        long reconnectMaxDelayMs,
        @DefaultValue("true") boolean compression
) {}
