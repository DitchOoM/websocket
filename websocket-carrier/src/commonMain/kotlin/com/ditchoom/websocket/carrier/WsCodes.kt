package com.ditchoom.websocket.carrier

import com.ditchoom.outcome.CodeDecoder
import com.ditchoom.outcome.WireCode

/**
 * A WebSocket close code (RFC 6455 §7.4): the [WireCode] a WebSocket [com.ditchoom.outcome.End] carries. The standard
 * codes are singletons; a code the spec reserves for libraries, frameworks or applications is [Registered] or
 * [Private]; any other value is [Unrecognized]. Closed: a `when` over it needs no `else`.
 */
public sealed interface WsCloseCode : WireCode {
    /** The code as it travels on the wire. */
    public val raw: Int

    override val wire: Long get() = raw.toLong()

    public companion object {
        /** The [CodeDecoder] a WebSocket link uses by default: the codes of RFC 6455 §7.4 as [WsCloseCode]. */
        public val Decoder: CodeDecoder = CodeDecoder { wire -> of(wire.toInt()) }

        /** [raw] (a close frame's code, or one the carrier chose) as a [WsCloseCode]. */
        public fun of(raw: Int): WsCloseCode =
            when (raw) {
                1000 -> Normal
                1001 -> GoingAway
                1002 -> ProtocolError
                1003 -> UnsupportedData
                1005 -> NoStatus
                1006 -> Abnormal
                1007 -> InvalidPayload
                1008 -> PolicyViolation
                1009 -> MessageTooBig
                1010 -> MandatoryExtension
                1011 -> InternalError
                in 3000..3999 -> Registered(raw)
                in 4000..4999 -> Private(raw)
                else -> Unrecognized(raw)
            }
    }

    /** 1000: the purpose of the connection was fulfilled. */
    public object Normal : WsCloseCode {
        override val raw: Int get() = 1000

        override val name: String get() = "Normal"

        override fun toString(): String = "Normal"
    }

    /** 1001: the endpoint is going away (a server shutting down, a page navigated away). */
    public object GoingAway : WsCloseCode {
        override val raw: Int get() = 1001

        override val name: String get() = "GoingAway"

        override fun toString(): String = "GoingAway"
    }

    /** 1002: a protocol error. */
    public object ProtocolError : WsCloseCode {
        override val raw: Int get() = 1002

        override val name: String get() = "ProtocolError"

        override fun toString(): String = "ProtocolError"
    }

    /** 1003: a data type the endpoint cannot accept. */
    public object UnsupportedData : WsCloseCode {
        override val raw: Int get() = 1003

        override val name: String get() = "UnsupportedData"

        override fun toString(): String = "UnsupportedData"
    }

    /** 1005: the close frame carried no code. Never sent. */
    public object NoStatus : WsCloseCode {
        override val raw: Int get() = 1005

        override val name: String get() = "NoStatus"

        override fun toString(): String = "NoStatus"
    }

    /** 1006: the connection ended without a close frame. Never sent. */
    public object Abnormal : WsCloseCode {
        override val raw: Int get() = 1006

        override val name: String get() = "Abnormal"

        override fun toString(): String = "Abnormal"
    }

    /** 1007: data inconsistent with the message type (invalid UTF-8 in text, a payload that does not inflate). */
    public object InvalidPayload : WsCloseCode {
        override val raw: Int get() = 1007

        override val name: String get() = "InvalidPayload"

        override fun toString(): String = "InvalidPayload"
    }

    /** 1008: a message that violates the endpoint's policy. */
    public object PolicyViolation : WsCloseCode {
        override val raw: Int get() = 1008

        override val name: String get() = "PolicyViolation"

        override fun toString(): String = "PolicyViolation"
    }

    /** 1009: a message too big to process. */
    public object MessageTooBig : WsCloseCode {
        override val raw: Int get() = 1009

        override val name: String get() = "MessageTooBig"

        override fun toString(): String = "MessageTooBig"
    }

    /** 1010: the server did not negotiate an extension the client needs. */
    public object MandatoryExtension : WsCloseCode {
        override val raw: Int get() = 1010

        override val name: String get() = "MandatoryExtension"

        override fun toString(): String = "MandatoryExtension"
    }

    /** 1011: the server met a condition that kept it from fulfilling the request. */
    public object InternalError : WsCloseCode {
        override val raw: Int get() = 1011

        override val name: String get() = "InternalError"

        override fun toString(): String = "InternalError"
    }

    /** 3000–3999: registered with IANA for libraries and frameworks. */
    public class Registered(
        override val raw: Int,
    ) : WsCloseCode {
        override fun equals(other: Any?): Boolean = other is Registered && other.raw == raw

        override fun hashCode(): Int = raw

        override val name: String get() = "Registered"

        override fun toString(): String = "Registered($raw)"
    }

    /** 4000–4999: private use, agreed between the application's two ends. */
    public class Private(
        override val raw: Int,
    ) : WsCloseCode {
        override fun equals(other: Any?): Boolean = other is Private && other.raw == raw

        override fun hashCode(): Int = raw

        override val name: String get() = "Private"

        override fun toString(): String = "Private($raw)"
    }

    /** Any other value: one the spec does not define (1004, 1012–2999 and the rest). */
    public class Unrecognized(
        override val raw: Int,
    ) : WsCloseCode {
        override fun equals(other: Any?): Boolean = other is Unrecognized && other.raw == raw

        override fun hashCode(): Int = raw

        override val name: String get() = "Unrecognized"

        override fun toString(): String = "Unrecognized($raw)"
    }
}

/** A close code a close frame may carry (RFC 6455 §7.4.1, §7.4.2): what a peer may send and what we may send. */
internal fun isSendableCloseCode(raw: Int): Boolean = raw in 1000..1003 || raw in 1007..1011 || raw in 3000..4999

/** A close with [raw], a code no close frame may carry. */
public class UnsendableCloseCode(
    public val raw: Int,
) : IllegalArgumentException() {
    override fun toString(): String = "UnsendableCloseCode($raw)"
}
