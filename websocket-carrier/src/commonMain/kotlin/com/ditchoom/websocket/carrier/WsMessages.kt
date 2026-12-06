package com.ditchoom.websocket.carrier

/**
 * What a WebSocket carrier offers the machine it carries, beyond bytes and `Mark.EndOfMessage`: the type of messages.
 * A capability: the machine finds it with `session.capability<WsMessages, _>(…)` on its link's stack. Lane only.
 */
public interface WsMessages {
    /** The type of the inbound message whose bytes are being offered now (valid inside `onBytes`). */
    public val receiving: WsKind

    /** Sends the next outbound message (the one the next write starts) as [kind]. */
    public fun sending(kind: WsKind)

    /**
     * The close frame our `cut(Mark.Finished)` sends: [code] (a sendable code: 1000–1003, 1007–1011, 3000–4999) and
     * [reason] (UTF-8, at most 123 bytes; longer is cut at a character boundary). Without a call, 1000 and no reason.
     *
     * @throws UnsendableCloseCode when [code] may not travel in a close frame.
     */
    public fun closeWith(
        code: Int,
        reason: String,
    )
}
