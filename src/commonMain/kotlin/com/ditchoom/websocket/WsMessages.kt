package com.ditchoom.websocket

import com.ditchoom.outcome.End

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
     * The close frame our `cut(Mark.Finished)` sends: [code] and [reason]. Without a call, 1000 and no reason.
     */
    public fun closeWith(
        code: SendableCloseCode,
        reason: CloseReason,
    )
}

/** What [WebSocket.close] came to. */
public sealed interface WsClose {
    /** Our close frame went out and the link ended with [end]: [End.WeClosed] when the peer answered it. */
    public class Ended(
        public val end: End,
    ) : WsClose

    /** The platform cannot send [code]: no frame went out and the link is as it was. */
    public class NotSendableHere(
        public val code: SendableCloseCode,
    ) : WsClose
}
