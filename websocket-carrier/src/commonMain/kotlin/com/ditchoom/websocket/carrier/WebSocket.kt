package com.ditchoom.websocket.carrier

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.sansio.Carrier
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.End
import com.ditchoom.sansio.EndDetail
import com.ditchoom.sansio.FailureKind
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.call.ReceiveStream
import com.ditchoom.sansio.call.Received
import com.ditchoom.sansio.call.Sent
import com.ditchoom.sansio.call.StreamState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlin.random.Random

/**
 * A WebSocket client connection (RFC 6455): messages in as a [ReceiveStream], messages out through [send]. One message
 * at a time is received ([receiveEach] / [receive]); any number of senders may [send] at once.
 *
 * ```
 * WebSocket.connect(ClientSocket.transport(443, "echo.example.com", TransportConfig.tlsDefault()), WsRequest("echo.example.com", "/")) { ws ->
 *     ws.send("hello")
 *     when (val r = ws.receive { it.text() }) {
 *         is Received.Value -> println(r.value)
 *         is Received.Ended -> println("ended: ${r.end}")
 *     }
 * }
 * ```
 *
 * The carrier underneath is the same one any protocol stacks on ([over]): MQTT over WebSocket runs the MQTT machine on
 * `WebSocket.over(socket, request)`, with no client of its own.
 */
public class WebSocket<C> internal constructor(
    private val client: WsClient<C>,
) : ReceiveStream<WsMessage, C> {
    override suspend fun receiveEach(each: suspend (WsMessage) -> Unit): End<C> = client.inbox.receiveEach(each)

    override suspend fun <R> receive(block: suspend (WsMessage) -> R): Received<R, C> = client.inbox.receive(block)

    override val state: StateFlow<StreamState<C>> get() = client.inbox.state

    /** Sends [text] as one text message. [Sent.Taken] once the carrier holds it (not once it is on the wire). */
    public suspend fun send(text: String): Sent<C> = client.send(text)

    /** Sends [bytes] (position to limit) as one message of [kind]; the bytes are copied before this returns. */
    public suspend fun send(
        bytes: ReadBuffer,
        kind: WsKind,
    ): Sent<C> = client.send(bytes, kind)

    /**
     * Closes in order with [code] and [reason] (UTF-8, cut to 123 bytes) and waits for the end: `End.ByUs.Finished` for
     * 1000 once the server answered, otherwise how the link ended.
     *
     * @throws UnsendableCloseCode when [code] may not travel in a close frame.
     */
    public suspend fun close(
        code: C,
        reason: String,
    ): End<C> = client.close(code, reason)

    override fun toString(): String = "WebSocket(${client.inbox.state.value})"

    public companion object {
        /** The carrier for [request]: standard close codes, [Limits.Default]. */
        public fun carrier(request: WsRequest): Carrier = carrier(request, WsCodes.Standard, Limits.Default)

        /** The carrier for [request]: ends in [codes]; message and send bounds from [limits]. */
        public fun <C> carrier(
            request: WsRequest,
            codes: WsCodes<C>,
            limits: Limits,
        ): Carrier =
            Carrier { above ->
                WsCarrier(
                    above,
                    request,
                    codes,
                    limits.maxMessageBytes,
                    limits.maxQueuedSendBytes,
                    BufferFactory.Default,
                    Random.Default,
                )
            }

        /** [below] with a WebSocket carrier stacked on it: a [Transport] with no I/O of its own. Standard codes. */
        public fun over(
            below: Transport,
            request: WsRequest,
        ): Transport = over(below, carrier(request))

        /** [below] with [carrier] stacked on it. */
        public fun over(
            below: Transport,
            carrier: Carrier,
        ): Transport = Stacked(below, carrier)

        /**
         * Connects over [below], runs [block] with the connection, then closes it in order (1000) if it is still open and
         * waits for its end. Standard close codes, [Limits.Default].
         */
        public suspend fun <R> connect(
            below: Transport,
            request: WsRequest,
            block: suspend CoroutineScope.(WebSocket<WsCloseCode>) -> R,
        ): R = connect(below, request, WsCodes.Standard, Limits.Default, block)

        /** As the other [connect], with the application's close codes [codes] and its [limits]. */
        public suspend fun <C, R> connect(
            below: Transport,
            request: WsRequest,
            codes: WsCodes<C>,
            limits: Limits,
            block: suspend CoroutineScope.(WebSocket<C>) -> R,
        ): R = WsClient(below, request, codes, limits).use(block)
    }
}

/** One inbound message, valid only inside the block it is handed to. */
public interface WsMessage {
    public val kind: WsKind

    /** The payload, position to limit. */
    public val bytes: ReadBuffer

    /** The payload decoded as UTF-8; each call decodes again. */
    public fun text(): String
}

/** A [Transport] that stacks [carrier] on [below]: no I/O, one pump, [below]'s clock. */
private class Stacked(
    private val below: Transport,
    private val carrier: Carrier,
) : Transport {
    override suspend fun run(session: Driven): End<*> = below.run(session.under(carrier))

    override val clock: Clock get() = below.clock

    override fun toString(): String = "WebSocket.over($below)"
}

/** WebSocket's own failure kinds (prefix `WS`). */
public object WsFailureKinds {
    /** The connection's machinery threw: a bug, ended typed instead of hanging (B2). */
    public val Crashed: FailureKind = FailureKind(0x5753_0001)
}

/** What was thrown: the detail of an end [WsFailureKinds.Crashed]. */
public class Thrown(
    public val cause: Throwable,
) : EndDetail {
    override fun toString(): String = "Thrown($cause)"
}
