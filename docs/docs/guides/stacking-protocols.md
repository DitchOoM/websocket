---
id: stacking-protocols
title: Stacking a protocol
sidebar_position: 1
---

# Stacking a protocol on a WebSocket

A protocol that rides WebSocket messages (MQTT, STOMP, graphql-transport-ws) has no WebSocket client of its own: its sans-io
machine runs in a `Session` on a `Transport` that has the WebSocket underneath.

## Over a socket

```kotlin
val request = WsRequest("broker.example.com", "/mqtt")
    .withSubprotocol(Subprotocol.Mqtt)
    .withBoundary(WsBoundary.AtMark)

val transport = WebSocket.over(ClientSocket.transport("broker.example.com", 443, config), request)
session.runOn(transport)
```

`WebSocket.over(below, request)` is `below` with the WebSocket carrier stacked on it: the carrier does the upgrade and the
framing, and the machine above reads and writes message bytes. `WsBoundary.EachFlush` (the default) ends a message at the end
of each flush, for protocols that never mark their units, such as MQTT; `WsBoundary.AtMark` ends one only at
`cut(Mark.EndOfMessage)`.

A machine can ask for the message kind through the `WsMessages` capability: `receiving` is the kind of the message being
offered, `sending(kind)` the kind of the next one sent (default: `WsRequest.kind`, binary), `closeWith(code, reason)` the
close frame its `cut(Mark.Finished)` sends.

## In a browser

```kotlin
val transport = WebSocket.transport(request.withScheme(WsScheme.Secure))
session.runOn(transport)
```

`WebSocket.transport(request)` is the platform's `WebSocket` as a `Transport`. The browser keeps message boundaries, so every
inbound message is offered whole and ends in `Mark.EndOfMessage`, and every outbound `cut(Mark.EndOfMessage)` (or the end of a
flush, under `EachFlush`) is one binary message. A unit of the machine never straddles two messages: bytes it leaves unread
at the end of a message end the link with `End.Truncated`.

`WebSocket.connect(request) { ws -> ... }` is the same transport under the `WebSocket` API.

## Redialing

A `Session` with a `Reconnect` plan redials over either transport when the link ends; the socket transport also redials
at once when the network returns, when its config has a network monitor.
