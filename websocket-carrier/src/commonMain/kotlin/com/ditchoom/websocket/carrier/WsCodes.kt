package com.ditchoom.websocket.carrier

/**
 * A WebSocket close code (RFC 6455 §7.4), the codes a WebSocket [com.ditchoom.sansio.End] carries by default. The
 * standard codes are singletons; a code the spec reserves for libraries, frameworks or applications is [Registered] or
 * [Private]; any other value is [Unrecognized]. Closed: a `when` over it needs no `else`.
 */
public sealed interface WsCloseCode {
    /** The code as it travels on the wire. */
    public val raw: Int

    /** 1000: the purpose of the connection was fulfilled. */
    public object Normal : WsCloseCode {
        override val raw: Int get() = 1000

        override fun toString(): String = "Normal"
    }

    /** 1001: the endpoint is going away (a server shutting down, a page navigated away). */
    public object GoingAway : WsCloseCode {
        override val raw: Int get() = 1001

        override fun toString(): String = "GoingAway"
    }

    /** 1002: a protocol error. */
    public object ProtocolError : WsCloseCode {
        override val raw: Int get() = 1002

        override fun toString(): String = "ProtocolError"
    }

    /** 1003: a data type the endpoint cannot accept. */
    public object UnsupportedData : WsCloseCode {
        override val raw: Int get() = 1003

        override fun toString(): String = "UnsupportedData"
    }

    /** 1005: the close frame carried no code. Never sent. */
    public object NoStatus : WsCloseCode {
        override val raw: Int get() = 1005

        override fun toString(): String = "NoStatus"
    }

    /** 1006: the connection ended without a close frame. Never sent. */
    public object Abnormal : WsCloseCode {
        override val raw: Int get() = 1006

        override fun toString(): String = "Abnormal"
    }

    /** 1007: data inconsistent with the message type (invalid UTF-8 in text, a payload that does not inflate). */
    public object InvalidPayload : WsCloseCode {
        override val raw: Int get() = 1007

        override fun toString(): String = "InvalidPayload"
    }

    /** 1008: a message that violates the endpoint's policy. */
    public object PolicyViolation : WsCloseCode {
        override val raw: Int get() = 1008

        override fun toString(): String = "PolicyViolation"
    }

    /** 1009: a message too big to process. */
    public object MessageTooBig : WsCloseCode {
        override val raw: Int get() = 1009

        override fun toString(): String = "MessageTooBig"
    }

    /** 1010: the server did not negotiate an extension the client needs. */
    public object MandatoryExtension : WsCloseCode {
        override val raw: Int get() = 1010

        override fun toString(): String = "MandatoryExtension"
    }

    /** 1011: the server met a condition that kept it from fulfilling the request. */
    public object InternalError : WsCloseCode {
        override val raw: Int get() = 1011

        override fun toString(): String = "InternalError"
    }

    /** 3000–3999: registered with IANA for libraries and frameworks. */
    public class Registered(
        override val raw: Int,
    ) : WsCloseCode {
        override fun equals(other: Any?): Boolean = other is Registered && other.raw == raw

        override fun hashCode(): Int = raw

        override fun toString(): String = "Registered($raw)"
    }

    /** 4000–4999: private use, agreed between the application's two ends. */
    public class Private(
        override val raw: Int,
    ) : WsCloseCode {
        override fun equals(other: Any?): Boolean = other is Private && other.raw == raw

        override fun hashCode(): Int = raw

        override fun toString(): String = "Private($raw)"
    }

    /** Any other value: one the spec does not define (1004, 1012–2999 and the rest). */
    public class Unrecognized(
        override val raw: Int,
    ) : WsCloseCode {
        override fun equals(other: Any?): Boolean = other is Unrecognized && other.raw == raw

        override fun hashCode(): Int = raw

        override fun toString(): String = "Unrecognized($raw)"
    }
}

/**
 * How close codes map to the application's own exhaustive code type [C], both ways. The carrier reads a peer's code
 * through [of] and writes the application's through [raw]. [Standard] maps to [WsCloseCode]; an application with its
 * own sealed set (every leaf a singleton, so no allocation) implements this instead.
 */
public interface WsCodes<C> {
    /** The code [raw] (a close frame's, or one the carrier chose) in the application's type. */
    public fun of(raw: Int): C

    /** The wire value of [code]; it must be one a close frame may carry (1000–1003, 1007–1011, 3000–4999). */
    public fun raw(code: C): Int

    public companion object {
        /** The codes of RFC 6455 §7.4 as [WsCloseCode]. */
        public val Standard: WsCodes<WsCloseCode> =
            object : WsCodes<WsCloseCode> {
                override fun of(raw: Int): WsCloseCode =
                    when (raw) {
                        1000 -> WsCloseCode.Normal
                        1001 -> WsCloseCode.GoingAway
                        1002 -> WsCloseCode.ProtocolError
                        1003 -> WsCloseCode.UnsupportedData
                        1005 -> WsCloseCode.NoStatus
                        1006 -> WsCloseCode.Abnormal
                        1007 -> WsCloseCode.InvalidPayload
                        1008 -> WsCloseCode.PolicyViolation
                        1009 -> WsCloseCode.MessageTooBig
                        1010 -> WsCloseCode.MandatoryExtension
                        1011 -> WsCloseCode.InternalError
                        in 3000..3999 -> WsCloseCode.Registered(raw)
                        in 4000..4999 -> WsCloseCode.Private(raw)
                        else -> WsCloseCode.Unrecognized(raw)
                    }

                override fun raw(code: WsCloseCode): Int = code.raw

                override fun toString(): String = "WsCodes.Standard"
            }
    }
}

/** A close code a close frame may carry (RFC 6455 §7.4.1, §7.4.2): what a peer may send and what we may send. */
internal fun isSendableCloseCode(raw: Int): Boolean = raw in 1000..1003 || raw in 1007..1011 || raw in 3000..4999

/** [WsCodes.raw] answered [raw] for a code, which no close frame may carry. */
public class UnsendableCloseCode(
    public val raw: Int,
) : IllegalArgumentException() {
    override fun toString(): String = "UnsendableCloseCode($raw)"
}
