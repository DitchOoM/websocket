package com.ditchoom.websocket.tcp

import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.flow.Connection
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.orReturn
import com.ditchoom.socket.TlsConfig
import com.ditchoom.socket.TransportConfig
import com.ditchoom.websocket.WebSocketConnectionOptions
import com.ditchoom.websocket.WebSocketMessage
import com.ditchoom.websocket.codecs.EmptyCodec
import com.ditchoom.websocket.connectWebSocket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Opens a TCP connection and establishes a WebSocket over it using the
 * library's full RFC 6455 implementation (handshake, framing, masking,
 * permessage-deflate). A connection that could not be made is socket's failure
 * (`Unreachable`, `Untrusted`, ...); a handshake the server refused throws
 * [com.ditchoom.websocket.WebSocketException].
 *
 * This is the convenience entry point for platforms with raw socket access
 * (JVM, Android, iOS/macOS, Linux, Node.js). It combines [TcpStreams]
 * with [connectWebSocket] in a single call.
 *
 * For browser JS, use `connectBrowserWebSocket` from the core module.
 * For Apple-native WebSocket (NSURLSessionWebSocketTask), use
 * `connectAppleNativeWebSocket` from `com.ditchoom:websocket-apple`.
 */
suspend fun <B> connectTcpWebSocket(
    connectionOptions: WebSocketConnectionOptions,
    binaryCodec: Codec<B>,
    parentScope: CoroutineScope? = null,
): Outcome<Connection<WebSocketMessage<B>>> {
    val transport =
        TcpStreams
            .connect(
                hostname = connectionOptions.name,
                port = connectionOptions.port,
                config =
                    TransportConfig.Default
                        .withBufferFactory(connectionOptions.bufferFactory)
                        .withConnectTimeout(connectionOptions.connectionTimeout)
                        .withReadPolicy(ReadPolicy.Bounded(connectionOptions.readTimeout))
                        .withWritePolicy(WritePolicy.Bounded(connectionOptions.writeTimeout))
                        // Nagle off for low-latency framing; TLS uses default certificate validation.
                        .withNoDelay()
                        .let { if (connectionOptions.tls) it.withTls(TlsConfig.Default) else it },
            ).orReturn { return Outcome.failed(it) }
    return try {
        Outcome.ok(
            connectWebSocket(
                transport = transport,
                connectionOptions = connectionOptions,
                binaryCodec = binaryCodec,
                parentScope = parentScope,
            ),
        )
    } catch (t: Throwable) {
        // The handshake failed, so no connection took ownership of the transport.
        withContext(NonCancellable) {
            try {
                transport.close()
            } catch (_: Exception) {
            }
        }
        throw t
    }
}

/** No-binary overload — binary frames surface as `Binary(Unit)`. */
suspend fun connectTcpWebSocket(
    connectionOptions: WebSocketConnectionOptions,
    parentScope: CoroutineScope? = null,
): Outcome<Connection<WebSocketMessage<Unit>>> = connectTcpWebSocket(connectionOptions, EmptyCodec, parentScope)
