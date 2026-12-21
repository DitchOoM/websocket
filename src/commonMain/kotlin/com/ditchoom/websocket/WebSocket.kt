package com.ditchoom.websocket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.outcome.CodeDecoder
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Carrier
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Redial
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.call.ReceiveStream
import com.ditchoom.sansio.call.StreamState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow
import kotlin.random.Random

/**
 * A WebSocket client connection (RFC 6455): messages in as a [ReceiveStream], messages out through [send]. One message
 * at a time is received ([readEach] / [read]); any number of senders may [send] at once.
 *
 * ```
 * WebSocket.connect(ClientSocket.transport("echo.example.com", 80, TransportConfig.Default), WsRequest("echo.example.com", "/")) { ws ->
 *     ws.send("hello")
 *     ws.read { it.text() }.fold({ println(it) }, { println("ended: $it") })
 * }
 * ```
 *
 * The carrier underneath is the same one any protocol stacks on ([over]): MQTT over WebSocket runs the MQTT machine on
 * `WebSocket.over(socket, request)`, with no client of its own.
 */
public class WebSocket internal constructor(
    private val client: WsClient,
) : ReceiveStream<WsMessage> {
    override suspend fun readEach(each: FlowCollector<WsMessage>): End = client.inbox.receiveEach(each)

    override suspend fun <R> read(block: suspend (WsMessage) -> R): Outcome<R> = client.inbox.receive(block)

    override val state: StateFlow<StreamState> get() = client.inbox.state

    /** Sends [text] as one text message. Ok once the carrier holds it (not once it is on the wire). */
    public suspend fun send(text: String): Outcome<Unit> = client.send(text)

    /** Sends [bytes] (position to limit) as one message of [kind]; the bytes are copied before this returns. */
    public suspend fun send(
        bytes: ReadBuffer,
        kind: WsKind,
    ): Outcome<Unit> = client.send(bytes, kind)

    /**
     * Closes in order (RFC 6455 §5.5.1, §7.1.2): sends a close frame with [code] and [reason], waits for the peer's close
     * frame in answer, then the link ends. The wait is bounded by [WsRequest.closeWithin], counted from our frame: past it the
     * link is aborted and the end says so. [WsClose.Ended] carries the end: [End.WeClosed] once the peer answered,
     * otherwise how the link ended. [WsClose.NotSendableHere] when the platform under this connection cannot send [code]
     * (a page's WebSocket sends only 1000 and 3000–4999); nothing was sent. An abort (`End.WeReset`) is a separate
     * ending that says nothing to the peer; this verb is the orderly one.
     */
    public suspend fun close(
        code: SendableCloseCode,
        reason: CloseReason,
    ): WsClose = client.close(code, reason)

    override fun toString(): String = "WebSocket(${client.inbox.state.value})"

    public companion object {
        /**
         * [Limits.Default] with a message of at most 256 KiB, the bound a WebSocket applies when the application states none; a
         * larger message ends the link with a 1009 close (RFC 6455 §7.4.1; §10.4: an implementation SHOULD limit message size).
         * The bound is a positive size, never "none": [Limits.withMaxMessageBytes] refuses less than one byte.
         */
        public val DefaultLimits: Limits = Limits.Default.withMaxMessageBytes(256.KiB)

        /** The carrier for [request]: standard close codes, [DefaultLimits]. */
        context(memory: BufferFactory)
        public fun carrier(request: WsRequest): Carrier = carrier(request, WsCloseCode.Decoder, DefaultLimits)

        /** The carrier for [request]: a peer's close code decoded by [codes]; message and send bounds from [limits]. */
        context(memory: BufferFactory)
        public fun carrier(
            request: WsRequest,
            codes: CodeDecoder,
            limits: Limits,
        ): Carrier =
            Carrier { above, wake ->
                WsCarrier(
                    above,
                    request,
                    codes,
                    limits.maxMessageBytes.inWholeBytes,
                    limits.maxQueuedSendBytes.inWholeBytes,
                    memory,
                    Random.Default,
                    wake,
                )
            }

        /** [below] with a WebSocket carrier stacked on it: a [Transport] with no I/O of its own. Standard codes. */
        public fun over(
            below: Transport,
            request: WsRequest,
        ): Transport = over(below, context(below.memory) { carrier(request) })

        /** [below] with [carrier] stacked on it. */
        public fun over(
            below: Transport,
            carrier: Carrier,
        ): Transport = Stacked(below, carrier)

        /**
         * Connects over [below], runs [block] with the connection, then closes it in order (1000) if it is still open and
         * waits for its end. Standard close codes, [DefaultLimits].
         */
        public suspend fun <R> connect(
            below: Transport,
            request: WsRequest,
            block: suspend CoroutineScope.(WebSocket) -> R,
        ): R = connect(below, request, WsCloseCode.Decoder, DefaultLimits, block)

        /** As the other [connect], with the application's close codes [codes] and its [limits]. */
        public suspend fun <R> connect(
            below: Transport,
            request: WsRequest,
            codes: CodeDecoder,
            limits: Limits,
            block: suspend CoroutineScope.(WebSocket) -> R,
        ): R = WsClient(over(below, context(below.memory) { carrier(request, codes, limits) }), request.closeWithin, limits).use(block)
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
    override suspend fun run(session: Driven): Failure = below.run(session.under(carrier))

    override val clock: Clock get() = below.clock

    /** The rung below's: a WebSocket's frames are made where the link's bytes are. */
    override val memory: BufferFactory get() = below.memory

    // The rung below knows its network and its pace: a WebSocket stacked on it redials as it does.
    override suspend fun idle(
        until: Nanos,
        redial: Redial,
    ) = below.idle(until, redial)

    override fun toString(): String = "WebSocket.over($below)"
}
