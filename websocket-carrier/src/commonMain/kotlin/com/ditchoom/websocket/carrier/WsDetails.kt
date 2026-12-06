package com.ditchoom.websocket.carrier

import com.ditchoom.sansio.EndDetail
import com.ditchoom.sansio.FrameKind

/** The WebSocket frame kinds an end names (`End.Failed.Protocol.Truncated.frame`, `End.Failed.Bound.Deadline.which`). */
public object WsFrames {
    /** The HTTP/1.1 upgrade: its deadline passed before the 101 arrived. */
    public val Handshake: FrameKind = FrameKind(0x5753_0001)

    /** A data frame (text, binary or continuation). */
    public val Data: FrameKind = FrameKind(0x5753_0002)

    /** A frame header. */
    public val Header: FrameKind = FrameKind(0x5753_0003)

    /** The close handshake: the peer's close frame, or the link's end after it, did not come in time. */
    public val Close: FrameKind = FrameKind(0x5753_0004)

    /** A probe's ping: its pong did not come in time. */
    public val Pong: FrameKind = FrameKind(0x5753_0005)
}

/**
 * Which rule of RFC 6455 or RFC 7692 the peer broke: the detail of `End.Failed.Protocol.Violation`, whose code is the
 * close code the carrier sent for it. Constants only; an open set.
 */
public class WsViolation private constructor(
    public val id: Int,
    private val name: String,
) : EndDetail {
    override fun toString(): String = "WsViolation.$name"

    public companion object {
        /** A frame from the server was masked (§5.1). */
        public val MaskedFrame: WsViolation = WsViolation(1, "MaskedFrame")

        /** RSV2 or RSV3 set, or RSV1 without permessage-deflate, on a control frame or on a continuation (§5.2, RFC 7692 §6). */
        public val ReservedBits: WsViolation = WsViolation(2, "ReservedBits")

        /** An opcode the spec reserves (§5.2). */
        public val ReservedOpcode: WsViolation = WsViolation(3, "ReservedOpcode")

        /** A control frame without FIN, or with more than 125 bytes (§5.5). */
        public val BadControlFrame: WsViolation = WsViolation(4, "BadControlFrame")

        /** A continuation frame with no message to continue (§5.4). */
        public val UnexpectedContinuation: WsViolation = WsViolation(5, "UnexpectedContinuation")

        /** A new text or binary frame while a fragmented message was still open (§5.4). */
        public val ExpectedContinuation: WsViolation = WsViolation(6, "ExpectedContinuation")

        /** Text that is not UTF-8, in a message or a close reason (§8.1). */
        public val InvalidUtf8: WsViolation = WsViolation(7, "InvalidUtf8")

        /** A close frame of one byte, or with a code no close frame may carry (§5.5.1, §7.4). */
        public val BadClose: WsViolation = WsViolation(8, "BadClose")

        /** A compressed message that does not inflate (RFC 7692 §7.2.2). */
        public val InflateFailed: WsViolation = WsViolation(9, "InflateFailed")

        /** A payload length with its most significant bit set (§5.2). */
        public val BadLength: WsViolation = WsViolation(10, "BadLength")

        /** A data frame after the peer's close frame (§5.5.1). */
        public val DataAfterClose: WsViolation = WsViolation(11, "DataAfterClose")
    }
}

/**
 * Why the upgrade was refused: the detail of `End.Failed.Link.Refused`. [Status] when the server answered something
 * other than 101; [Invalid] when it answered 101 in a way RFC 6455 §4.1 says the client must refuse.
 */
public sealed interface WsRefusal : EndDetail {
    /** The server answered [status] instead of 101. */
    public class Status(
        public val status: com.ditchoom.http.Status,
    ) : WsRefusal {
        override fun toString(): String = "WsRefusal.Status($status)"
    }

    /** The 101 broke the rule [fault]. */
    public class Invalid(
        public val fault: HandshakeFault,
    ) : WsRefusal {
        override fun toString(): String = "WsRefusal.Invalid($fault)"
    }
}

/** A rule of RFC 6455 §4.1 (and RFC 7692 §7.1) a 101 broke. Constants only; an open set. */
public class HandshakeFault private constructor(
    public val id: Int,
    private val name: String,
) {
    override fun toString(): String = "HandshakeFault.$name"

    public companion object {
        /** No `Upgrade: websocket`. */
        public val Upgrade: HandshakeFault = HandshakeFault(1, "Upgrade")

        /** No `Connection: upgrade`. */
        public val Connection: HandshakeFault = HandshakeFault(2, "Connection")

        /** `Sec-WebSocket-Accept` missing or not the key's digest. */
        public val Accept: HandshakeFault = HandshakeFault(3, "Accept")

        /** A subprotocol that was not offered. */
        public val Subprotocol: HandshakeFault = HandshakeFault(4, "Subprotocol")

        /** An extension that was not offered, or one offered twice. */
        public val Extension: HandshakeFault = HandshakeFault(5, "Extension")

        /** permessage-deflate parameters that were not offered or are out of range (RFC 7692 §7.1). */
        public val DeflateParameters: HandshakeFault = HandshakeFault(6, "DeflateParameters")
    }
}
