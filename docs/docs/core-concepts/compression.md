---
id: compression
title: Compression
sidebar_position: 2
---

# Compression

permessage-deflate (RFC 7692) is offered in the upgrade request:

```kotlin
val request = WsRequest("echo.example.com", "/chat").withCompression(PerMessageDeflate.Default)
```

The server's answer decides whether it is used. `PerMessageDeflate` is built from `Default` (level 6, context takeover both
ways) with `withLevel(1..9)`, `withClient(Takeover.Reset)` and `withServer(Takeover.Reset)`; `Takeover.Reset` offers
`client_no_context_takeover` / `server_no_context_takeover`, which costs memory only while a message is in flight.

The JVM and Android deflate with a 15-bit window and never offer `client_max_window_bits`; Apple, Linux and Node.js use
zlib and can narrow the window the server asks for. Inflating handles any window.

In a browser the platform negotiates compression itself and `withCompression` has no effect.
