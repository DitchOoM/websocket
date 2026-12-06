package com.ditchoom.websocket.carrier

import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.End
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.call.Received
import com.ditchoom.sansio.call.Sent
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class WebSocketClientTest {
    private val request = WsRequest("example.com", "/echo")

    /** A link that dies inside the transport, as the old read loop did on an OOM. */
    private class Throwing(
        override val clock: Clock,
    ) : Transport {
        override suspend fun run(session: Driven): End<*> = throw IllegalStateException("read loop died")
    }

    /** B2: the old client's receive() hung forever after its read loop failed. Here it ends, typed. */
    @Test
    fun b2ReceiveEndsWhenTheTransportThrows() =
        runTest {
            val result =
                WebSocket.connect(Throwing(VirtualClock()), request) { ws ->
                    // Virtual time: a hang fails here at once instead of stalling the run.
                    val r = withTimeout(60.seconds) { ws.receive { it.text() } }
                    val s = ws.send("late")
                    r to s
                }
            val (received, sent) = result
            assertIs<Received.Ended<WsCloseCode>>(received)
            val end = received.end
            assertIs<End.Failed.Link.Other>(end, "$end")
            assertEquals(WsFailureKinds.Crashed, end.kind)
            assertIs<Sent.NotSent<WsCloseCode>>(sent, "$sent")
        }

    @Test
    fun echoThenCloseInOrder() =
        runTest(UnconfinedTestDispatcher()) {
            val clock = VirtualClock()
            val transport = VirtualTransport(clock)
            val run =
                async {
                    WebSocket.connect(transport, request) { ws ->
                        assertEquals(Sent.Taken, ws.send("hello"))
                        val echoed = ws.receive { it.text() }
                        val text = (echoed as Received.Value).value
                        text to ws.close(WsCloseCode.Normal, "done")
                    }
                }
            val h = transport.open()
            val req = h.written()
            assertTrue(req.startsWith("GET /echo HTTP/1.1"), req)
            val key = req.lineSequence().first { it.startsWith("Sec-WebSocket-Key:", true) }.substringAfter(':').trim()
            h.feed("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: ${acceptFor(key)}\r\n\r\n")
            h.room(1 shl 16)
            val sent = parseClientFrames(h.writtenBytes().toBytes())
            assertEquals(listOf("hello"), sent.map { it.payload.decodeToString() })
            assertEquals(1, sent.single().opcode)
            h.feed(serverFrame(1, "hello".encodeToByteArray()).buffer())
            h.room(1 shl 16)
            val close = parseClientFrames(h.writtenBytes().toBytes()).single()
            assertEquals(8, close.opcode)
            h.feed(serverFrame(8, closePayload(1000)).buffer())
            h.finish()
            val (text, end) = run.await()
            assertEquals("hello", text)
            assertEquals(End.ByUs.Finished, end)
        }
}
