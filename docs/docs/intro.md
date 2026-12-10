---
id: intro
title: Overview
slug: /
sidebar_position: 1
---

# WebSocket

RFC 6455 WebSocket client for Kotlin Multiplatform on the [socket](https://github.com/DitchOoM/socket) sans-io contract:
one `WebSocket` type on JVM, Android, Apple, Linux, Node.js and the browser.

- **One API.** `WebSocket.connect` runs a block with a `WebSocket`: `send(text)`, `send(bytes, kind)`, `close(code, reason)`
  and the `receive` / `receiveEach` stream of `WsMessage`.
- **Over a socket** the carrier frames the connection (masking, fragmentation, close handshake, ping/pong) and negotiates
  permessage-deflate. **In a browser** the platform's `WebSocket` is the connection.
- **Stackable.** A protocol machine (MQTT, STOMP, GraphQL) runs on `WebSocket.over(transport, request)`, or on
  `WebSocket.transport(request)` in a browser.
- **Typed ends.** A connection ends as an `End`: `PeerClosed(code, reason)`, `WeClosed`, `Lost`, `Overrun`, ...
- **Zero-copy buffers.** Messages are `ReadBuffer`s; text is decoded only when asked.

Start with [Getting started](getting-started.md).
