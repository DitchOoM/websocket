# WebSocket

RFC 6455 WebSocket client for Kotlin Multiplatform, built on the [socket](https://github.com/DitchOoM/socket) sans-io
contract: one `WebSocket` type on JVM, Android, Apple, Linux, Node.js and the browser.

[![Maven Central](https://img.shields.io/maven-central/v/com.ditchoom/websocket.svg)](https://central.sonatype.com/artifact/com.ditchoom/websocket)

- Text and binary messages in and out through one API; `receive` / `receiveEach` hand out each message once.
- Over a socket the library frames the connection itself (RFC 6455, masking, fragmentation, close handshake, ping/pong)
  and negotiates permessage-deflate (RFC 7692). In a browser the platform's own `WebSocket` is the connection.
- A protocol machine (MQTT, STOMP, GraphQL) stacks directly on the WebSocket as a `Transport`.
- Zero-copy `ReadBuffer` / `WriteBuffer` from [buffer](https://github.com/DitchOoM/buffer); no `ByteArray` on the hot path.
- Every end is a typed value (`End.PeerClosed`, `End.WeClosed`, `End.Overrun`, ...), never a string.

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

## Over a socket: JVM, Android, Apple, Linux, Node.js

```kotlin
val config = TransportConfig.Default.withTls(TlsConfig.Default)
val request = WsRequest("echo.example.com", "/chat")

WebSocket.connect(ClientSocket.transport("echo.example.com", 443, config), request) { ws ->
    ws.send("hello")
    ws.receive { it.text() }.fold({ println(it) }, { end -> println("ended: $end") })
}
```

`WebSocket.connect` returns what the block returns, then closes in order (code 1000) if the connection is still open.

## In a browser

```kotlin
WebSocket.connect(WsRequest("echo.example.com", "/chat").withScheme(WsScheme.Secure), BufferFactory.Default) { ws ->
    ws.send("hello")
    ws.receive { it.text() }.fold({ println(it) }, { end -> println("ended: $end") })
}
```

The same `WebSocket`, `WsMessage`, `send`, `close` and `receive`. `connect(request, memory, block)` is available on the JS target
and runs on the platform's `WebSocket` (Node.js 22+ has one too). Browsers send only close code 1000 and 3000 to 4999.

## Messages

```kotlin
ws.send("text message")                       // one text message
ws.send(buffer, WsKind.Binary)                // one binary message, position to limit

ws.receiveEach { message ->                   // until the connection ends; returns the End
    when (message.kind) {
        WsKind.Text -> handle(message.text())
        else -> handle(message.bytes)         // valid inside this block only
    }
}

ws.close(WsCloseCode.Normal, "done")          // End.WeClosed once the server answered
```

## Stacking a protocol

`WebSocket.over(transport, request)` is a `Transport` with the WebSocket carrier on top of `transport`; a protocol machine
runs on it as it would on a socket. In a browser `WebSocket.transport(request, memory)` is that transport: the platform does the
framing, each inbound message arrives whole ending in `Mark.EndOfMessage`, and each `cut` of the machine is one message.

```kotlin
val request = WsRequest("broker.example.com", "/mqtt").withSubprotocol(Subprotocol.Mqtt)

session.runOn(WebSocket.over(ClientSocket.transport("broker.example.com", 443, config), request)) // socket
session.runOn(WebSocket.transport(request.withScheme(WsScheme.Secure)))                           // browser
```

## Compression

```kotlin
val request = WsRequest("echo.example.com", "/chat").withCompression(PerMessageDeflate.Default)
```

permessage-deflate is offered in the upgrade request and used when the server accepts. See [docs](docs/docs).

## Bounds

`Limits` bounds a connection: `maxMessageBytes`, `maxHeldBytes`, `maxHeldMessages`, `maxQueuedSendBytes`. Over a socket
a message past `maxMessageBytes` closes the connection with 1009 and ends it with `End.Overrun`, and the link's flow control
holds the peer back while held bytes are full. A browser pushes and cannot be held back, so held bytes past `maxHeldBytes`
(or a message past `maxMessageBytes`) end the connection with `End.Overrun`.

## Conformance

The [Autobahn](https://github.com/crossbario/autobahn-testsuite) client suite runs against the carrier with
`./gradlew jvmTest -PintegrationTests` and a fuzzingserver (`.github/scripts/start_fuzzingserver.sh`). The browser tests run
in headless Chrome against a local server: `./gradlew jsBrowserTest`.

## License

Apache 2.0.

