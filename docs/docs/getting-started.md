---
id: getting-started
title: Getting started
sidebar_position: 2
---

# Getting started

## Install

```kotlin
dependencies {
    implementation("com.ditchoom:websocket:<version>")
    // Over a socket (JVM, Android, Apple, Linux, Node.js) also add the TCP transport:
    implementation("com.ditchoom:tcp:<version>")
}
```

`websocket` publishes for JVM (Java 17), Android, iOS, macOS, tvOS, watchOS, Linux x64/arm64 and JS (Node.js and browser).
The browser needs no socket dependency.

## JVM, Android, Apple and Linux

```kotlin
val config = TransportConfig.Default.withTls(TlsConfig.Default)
val request = WsRequest("echo.example.com", "/chat")

WebSocket.connect(ClientSocket.transport("echo.example.com", 443, config), request) { ws ->
    ws.send("hello")
    ws.receive { it.text() }.fold({ println(it) }, { end -> println("ended: $end") })
}
```

`ClientSocket.transport` (package `com.ditchoom.tcp`) is the TCP link; the WebSocket carrier does the upgrade and the framing
on top of it. `WebSocket.connect` returns what the block returns, then closes in order (1000) if the connection is still open.
The `host` of a `WsRequest` is the authority, with the port when it is not the scheme's default (`"localhost:8080"`).

## Node.js

The same code runs on Node.js: `ClientSocket.transport` uses `net.Socket`, and permessage-deflate uses Node's zlib.

## Browser

```kotlin
WebSocket.connect(WsRequest("echo.example.com", "/chat").withScheme(WsScheme.Secure)) { ws ->
    ws.send("hello")
    ws.receive { it.text() }.fold({ println(it) }, { end -> println("ended: $end") })
}
```

`connect(request, block)` has no transport argument: the platform's `WebSocket` is the connection, dialed at
`ws://` or `wss://` (`WsRequest.withScheme`) plus the request's host and path, offering the request's subprotocols.
Request fields and compression are the browser's to decide. Browsers send close code 1000 and 3000 to 4999 only; any
other code passed to `close` throws `UnsendableCloseCode`. A server that cannot be reached ends a transport's run with
`WsDialFailure`.

## Messages

```kotlin
ws.send("text")                          // one text message
ws.send(buffer, WsKind.Binary)           // one binary message, position to limit; copied before send returns

val end = ws.receiveEach { message ->
    when (message.kind) {
        WsKind.Text -> println(message.text())
        else -> consume(message.bytes)   // valid inside this block only
    }
}
```

`receive { }` takes one message and returns an `Outcome`: the block's value, or the `End` the stream came to. A message is
handed to one receiver, once.

Next: [Messages and ends](core-concepts/messages-and-ends.md), [Compression](core-concepts/compression.md),
[Stacking a protocol](guides/stacking-protocols.md).
