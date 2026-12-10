---
id: messages-and-ends
title: Messages and ends
sidebar_position: 1
---

# Messages and ends

## Closing

```kotlin
val end = ws.close(WsCloseCode.Normal, "done")
```

`close` sends a close frame with the code and reason (UTF-8, cut to 123 bytes) and waits for the end. `WsCloseCode` is a closed
set of the RFC 6455 codes plus `Registered(3000..3999)` and `Private(4000..4999)`; a code that may not travel in a close frame
throws `UnsendableCloseCode`.

## How a connection ends

`receiveEach` returns, and `receive` / `send` fail with, an `End`:

| End | Meaning |
|-----|---------|
| `End.PeerClosed(code, reason)` | the server closed; `code` is a `WsCloseCode`, `reason` the server's text |
| `End.WeClosed(code)` | we closed and the server answered |
| `End.PeerFinished` / `End.WeFinished` | the link finished in order without a close frame |
| `End.Lost(why)` | the link went away (`LossKind.Other` for an abnormal close; `WsLoss.CloseTimedOut`) |
| `End.Overrun(limit, bound)` | a bound was passed: `Limit.MessageBytes`, `HeldBytes`, `QueuedSendBytes` |
| `End.Violated` | the peer broke RFC 6455 (the connection was closed with the matching code) |
| `End.Threw(cause)` | code on our side threw |

Messages that arrived before the end are delivered first. A link that was never made is not an `End`: a transport's `run`
answers `WsDialFailure` (browser) or the socket transport's failure.

## Bounds

`Limits` (from sans-io) bounds a connection: `maxMessageBytes`, `maxHeldBytes`, `maxHeldMessages`, `maxQueuedSendBytes`.
Pass them to the second `connect`:

```kotlin
WebSocket.connect(transport, request, WsCloseCode.Decoder, Limits.Default.withMaxHeldBytes(8L shl 20)) { ws -> ... }
```

Over a socket the connection reads only what the held bytes have room for, so the link's flow control holds the peer back.
A browser pushes every message the moment it arrives and cannot be told to wait, so held bytes past `maxHeldBytes`, or one
message past `maxMessageBytes`, end the connection with `End.Overrun`. `send` answers `Busy` when the queue of sends is full;
in a browser the platform's `bufferedAmount` is the send room.
