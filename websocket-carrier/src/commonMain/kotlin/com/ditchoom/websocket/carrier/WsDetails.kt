package com.ditchoom.websocket.carrier

import com.ditchoom.outcome.End
import com.ditchoom.outcome.Evidence
import com.ditchoom.outcome.FrameKind
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.PeerReason
import com.ditchoom.outcome.Rejected
import com.ditchoom.outcome.SpecRef
import com.ditchoom.outcome.render

/** The WebSocket frame kinds an end names (`End.Truncated.at`, `End.Violated.at`). */
public object WsFrames {
    /** A data frame (text, binary or continuation). */
    public val Data: FrameKind = FrameKind(0x5753_0002)

    /** A frame header. */
    public val Header: FrameKind = FrameKind(0x5753_0003)

    /** A close frame. */
    public val Close: FrameKind = FrameKind(0x5753_0004)
}

/** WebSocket's own reasons a link is gone when nobody ended it (`End.Lost.why`). */
public object WsLoss {
    /** The HTTP/1.1 upgrade: its deadline passed before the 101 arrived. */
    public val HandshakeTimedOut: LossKind = LossKind(0x5753_0001)

    /** The upgrade's HTTP/1.1 exchange ended before it answered either way. */
    public val HandshakeEnded: LossKind = LossKind(0x5753_0002)

    /** The close handshake: the peer's close frame, or the link's end after it, did not come in time. */
    public val CloseTimedOut: LossKind = LossKind(0x5753_0003)

    /** The connection's machinery threw: a bug, ended typed instead of hanging; the throwable is [WebSocket.crash]. */
    public val Crashed: LossKind = LossKind(0x5753_0004)
}

/**
 * Which rule of RFC 6455 or RFC 7692 the peer broke: an [End.Violated] whose [code] is the close code the carrier sent
 * for it. Constants only; an open set.
 */
public class WsViolation private constructor(
    public val id: Int,
    private val name: String,
    override val code: WsCloseCode,
    section: String,
    override val at: FrameKind,
) : End.Violated {
    override val spec: SpecRef = SpecRef(section)

    override val path: String get() = "WebSocket/$name"

    override val evidence: Evidence get() = Evidence.None

    override fun toString(): String = render()

    public companion object {
        /** A frame from the server was masked (§5.1). */
        public val MaskedFrame: WsViolation =
            WsViolation(1, "MaskedFrame", WsCloseCode.ProtocolError, "RFC 6455 section 5.1", WsFrames.Header)

        /** RSV2 or RSV3 set, or RSV1 without permessage-deflate, on a control frame or on a continuation (§5.2, RFC 7692 §6). */
        public val ReservedBits: WsViolation =
            WsViolation(2, "ReservedBits", WsCloseCode.ProtocolError, "RFC 6455 section 5.2", WsFrames.Header)

        /** An opcode the spec reserves (§5.2). */
        public val ReservedOpcode: WsViolation =
            WsViolation(3, "ReservedOpcode", WsCloseCode.ProtocolError, "RFC 6455 section 5.2", WsFrames.Header)

        /** A control frame without FIN, or with more than 125 bytes (§5.5). */
        public val BadControlFrame: WsViolation =
            WsViolation(4, "BadControlFrame", WsCloseCode.ProtocolError, "RFC 6455 section 5.5", WsFrames.Header)

        /** A continuation frame with no message to continue (§5.4). */
        public val UnexpectedContinuation: WsViolation =
            WsViolation(5, "UnexpectedContinuation", WsCloseCode.ProtocolError, "RFC 6455 section 5.4", WsFrames.Data)

        /** A new text or binary frame while a fragmented message was still open (§5.4). */
        public val ExpectedContinuation: WsViolation =
            WsViolation(6, "ExpectedContinuation", WsCloseCode.ProtocolError, "RFC 6455 section 5.4", WsFrames.Data)

        /** Text that is not UTF-8, in a message or a close reason (§8.1). */
        public val InvalidUtf8: WsViolation =
            WsViolation(7, "InvalidUtf8", WsCloseCode.InvalidPayload, "RFC 6455 section 8.1", WsFrames.Data)

        /** A close frame of one byte, or with a code no close frame may carry (§5.5.1, §7.4). */
        public val BadClose: WsViolation = WsViolation(8, "BadClose", WsCloseCode.ProtocolError, "RFC 6455 section 7.4", WsFrames.Close)

        /** A compressed message that does not inflate (RFC 7692 §7.2.2). */
        public val InflateFailed: WsViolation =
            WsViolation(9, "InflateFailed", WsCloseCode.InvalidPayload, "RFC 7692 section 7.2.2", WsFrames.Data)

        /** A payload length with its most significant bit set (§5.2). */
        public val BadLength: WsViolation = WsViolation(10, "BadLength", WsCloseCode.ProtocolError, "RFC 6455 section 5.2", WsFrames.Header)

        /** A data frame after the peer's close frame (§5.5.1). */
        public val DataAfterClose: WsViolation =
            WsViolation(11, "DataAfterClose", WsCloseCode.ProtocolError, "RFC 6455 section 5.5.1", WsFrames.Data)
    }
}

/**
 * Why the upgrade was refused: a [Rejected] answer, the call cannot succeed as sent. [Status] when the server answered
 * something other than 101; [Invalid] when it answered 101 in a way RFC 6455 §4.1 says the client must refuse.
 */
public sealed interface WsRefusal : Rejected {
    /** The server answered [status] instead of 101, with [reason] as its text, if any. */
    public class Status(
        public val status: com.ditchoom.http.Status,
        public val reason: PeerReason,
    ) : WsRefusal {
        override fun toString(): String = "Failure/Rejected/WsRefusal/Status($status)"
    }

    /** The 101 broke the rule [fault]. */
    public class Invalid(
        public val fault: HandshakeFault,
    ) : WsRefusal {
        override fun toString(): String = "Failure/Rejected/WsRefusal/Invalid($fault)"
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
