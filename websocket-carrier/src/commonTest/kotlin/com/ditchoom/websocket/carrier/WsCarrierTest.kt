package com.ditchoom.websocket.carrier

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.sansio.End
import com.ditchoom.sansio.Limit
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.PeerReason
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

class WsCarrierTest {
    @Test
    fun upgradeRequestCarriesTheHandshakeFields() {
        val req = Rig(WsRequest("example.com", "/chat").withSubprotocol(Subprotocol.Mqtt)).requestText()
        assertTrue(req.startsWith("GET /chat HTTP/1.1\r\n"), req)
        val lower = req.lowercase()
        assertTrue("host: example.com" in lower, req)
        assertTrue("upgrade: websocket" in lower, req)
        assertTrue("sec-websocket-version: 13" in lower, req)
        assertTrue("sec-websocket-protocol: mqtt" in lower, req)
    }

    @Test
    fun textMessageArrivesWholeWithEndOfMessageWhenFedByteByByte() {
        val rig = Rig().open()
        val frame = serverFrame(1, "hello".encodeToByteArray())
        for (b in frame) rig.feed(byteArrayOf(b))
        assertEquals(listOf("hello"), rig.above.messages.map { it.second })
        rig.h.assertNothingKept()
    }

    @Test
    fun framesInTheSameReadAsThe101AreDelivered() {
        // Red until socket's Next.reoffer lands: http1 holds bytes that followed the 101 until more arrive.
        val rig = Rig()
        val req = rig.requestText()
        rig.feed(rig.response(req).encodeToByteArray() + serverFrame(1, "first".encodeToByteArray()))
        rig.h.room(1024)
        assertEquals(listOf("first"), rig.above.messages.map { it.second })
    }

    @Test
    fun fragmentedMessageIsOneMessage() {
        val rig = Rig().open()
        rig.feed(serverFrame(1, "hel".encodeToByteArray(), fin = false))
        rig.feed(serverFrame(0, "lo ".encodeToByteArray(), fin = false))
        rig.feed(serverFrame(9, "p".encodeToByteArray()))
        rig.feed(serverFrame(0, "world".encodeToByteArray()))
        assertEquals(listOf("hello world"), rig.above.messages.map { it.second })
        val pong = rig.frames().single()
        assertEquals(10, pong.opcode)
        assertTrue(pong.masked)
        assertEquals("p", pong.payload.decodeToString())
    }

    @Test
    fun manyFramesInOneRead() {
        val rig = Rig().open()
        rig.feed(serverFrame(2, byteArrayOf(1)) + serverFrame(2, byteArrayOf(2, 2)) + serverFrame(2, ByteArray(70_000) { 3 }))
        assertEquals(listOf(1, 2, 70_000), rig.above.messageBytes.map { it.size })
    }

    @Test
    fun sendIsOneMaskedBinaryFrame() {
        val rig = Rig().open()
        val expected = ByteArray(300) { it.toByte() }
        rig.above.sends += expected.copyOf() to Mark.EndOfMessage
        rig.h.flush()
        val frame = rig.frames().single()
        assertEquals(2, frame.opcode)
        assertTrue(frame.fin)
        assertTrue(frame.masked)
        assertContentEquals(expected, frame.payload)
    }

    @Test
    fun linkedBodyIsNotMaskedInPlace() {
        val rig = Rig().open()
        val bytes = ByteArray(1000) { (it * 7).toByte() }
        val body = bytes.buffer()
        val linkOnce =
            object : com.ditchoom.sansio.Machine {
                var linked = false

                override fun onBytes(
                    input: com.ditchoom.sansio.Inlet,
                    mark: Mark,
                    now: com.ditchoom.sansio.Nanos,
                ) = rig.above.onBytes(input, mark, now)

                override fun onFlush(
                    out: com.ditchoom.sansio.Outlet,
                    now: com.ditchoom.sansio.Nanos,
                ): com.ditchoom.sansio.Next {
                    if (!linked) {
                        linked = true
                        out.link(body, Mark.EndOfMessage)
                    }
                    return com.ditchoom.sansio.Next.Idle
                }

                override fun onEnd(
                    end: End<*>,
                    now: com.ditchoom.sansio.Nanos,
                ) = rig.above.onEnd(end, now)
            }
        val r = LinkRig(linkOnce)
        r.open()
        val frame = r.frames().single()
        assertContentEquals(bytes, frame.payload)
        body.position(0)
        assertContentEquals(bytes, body.toBytes(), "the caller's body was masked in place")
    }

    @Test
    fun eachFlushIsOneMessageByDefault() {
        val rig = Rig().open()
        rig.above.sends += "ab".encodeToByteArray() to Mark.None
        rig.above.sends += "cd".encodeToByteArray() to Mark.None
        rig.h.flush()
        val frames = rig.frames()
        assertEquals(1, frames.size, "$frames")
        assertTrue(frames[0].fin)
        assertEquals("abcd", frames[0].payload.decodeToString())
    }

    @Test
    fun atMarkBoundaryFragmentsUntilEndOfMessage() {
        val rig = Rig(WsRequest("example.com", "/").withBoundary(WsBoundary.AtMark)).open()
        rig.above.sends += "ab".encodeToByteArray() to Mark.None
        rig.h.flush()
        rig.above.sends += "cd".encodeToByteArray() to Mark.EndOfMessage
        rig.h.flush()
        val frames = rig.frames()
        assertEquals(listOf(false, true), frames.map { it.fin })
        assertEquals(listOf(2, 0), frames.map { it.opcode })
        assertEquals("abcd", frames.joinToString("") { it.payload.decodeToString() })
    }

    @Test
    fun peerCloseIsEchoedAndEndsFinished() {
        val rig = Rig().open()
        rig.feed(serverFrame(8, closePayload(1000, "bye")))
        val echo = rig.frames().single()
        assertEquals(8, echo.opcode)
        assertContentEquals(closePayload(1000), echo.payload)
        assertTrue(rig.above.finishedSeen)
        rig.h.finish()
        val end = rig.above.ends.single()
        assertTrue(end is End.ByPeer.Finished<*>, "$end")
        assertEquals(WsCloseCode.Normal, end.code)
        val reason = end.reason
        assertTrue(reason is PeerReason.Text, "$reason")
    }

    @Test
    fun peerCloseWithAnErrorCodeEndsReset() {
        val rig = Rig().open()
        rig.feed(serverFrame(8, closePayload(1011)))
        rig.h.finish()
        val end = rig.above.ends.single()
        assertTrue(end is End.ByPeer.Reset<*>, "$end")
        assertEquals(WsCloseCode.InternalError, end.code)
    }

    @Test
    fun ourCloseWaitsForThePeersThenEndsFinished() {
        val rig = Rig().open()
        rig.above.finishOnFlush = true
        rig.h.flush()
        val close = rig.frames().single()
        assertEquals(8, close.opcode)
        assertContentEquals(closePayload(1000), close.payload)
        assertTrue(rig.above.ends.isEmpty())
        rig.feed(serverFrame(8, closePayload(1000)))
        rig.h.finish()
        assertEquals(End.ByUs.Finished, rig.above.ends.single())
    }

    @Test
    fun closeWithoutAnAnswerEndsOnTheDeadline() {
        val rig = Rig().open()
        rig.above.finishOnFlush = true
        rig.h.flush()
        rig.frames()
        rig.h.advance(rig.request.closeWithin.inWholeNanoseconds + 1)
        val end = rig.above.ends.single()
        assertTrue(end is End.Failed.Bound.Deadline, "$end")
        assertEquals<Any>(WsFrames.Close, end.which)
    }

    @Test
    fun invalidUtf8ClosesWith1007AndDeliversNothing() {
        val rig = Rig().open()
        rig.feed(serverFrame(1, byteArrayOf(0x68, 0xC3.toByte(), 0x28)))
        assertTrue(rig.above.messages.isEmpty())
        val close = rig.frames().single()
        assertContentEquals(closePayload(1007), close.payload)
        rig.feed(serverFrame(8, closePayload(1000)))
        rig.h.finish()
        val end = rig.above.ends.single()
        assertTrue(end is End.Failed.Protocol.Violation<*>, "$end")
        assertEquals(WsViolation.InvalidUtf8, end.detail)
    }

    @Test
    fun maskedServerFrameIsAProtocolError() {
        val rig = Rig().open()
        rig.feed(serverFrame(2, byteArrayOf(1, 2), mask = true))
        assertContentEquals(closePayload(1002), rig.frames().single().payload)
        rig.h.lose()
        val end = rig.above.ends.single()
        assertTrue(end is End.Failed.Protocol.Violation<*>, "$end")
        assertEquals(WsViolation.MaskedFrame, end.detail)
    }

    @Test
    fun linkEndingMidFrameIsTruncated() {
        val rig = Rig().open()
        rig.feed(serverFrame(2, ByteArray(100)).copyOf(50))
        rig.h.finish()
        val end = rig.above.ends.single()
        assertTrue(end is End.Failed.Protocol.Truncated, "$end")
    }

    @Test
    fun linkEndingWithoutCloseIsAbnormal() {
        val rig = Rig().open()
        rig.h.finish()
        val end = rig.above.ends.single()
        assertTrue(end is End.ByPeer.Reset<*>, "$end")
        assertEquals(WsCloseCode.Abnormal, end.code)
    }

    @Test
    fun messageOverTheBoundClosesWith1009() {
        val rig = Rig(maxMessageBytes = 1000).open()
        rig.feed(serverFrame(2, ByteArray(600), fin = false))
        rig.feed(serverFrame(0, ByteArray(600)))
        assertContentEquals(closePayload(1009), rig.frames().single().payload)
        rig.h.lose()
        val end = rig.above.ends.single()
        assertTrue(end is End.Failed.Bound.Overrun, "$end")
        assertEquals<Any>(Limit.MessageBytes, end.which)
    }

    @Test
    fun refusedStatusIsTyped() {
        val rig = Rig()
        rig.requestText()
        rig.h.feed("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n")
        rig.h.room(1024)
        val end = rig.above.ends.singleOrNull() ?: fail("no end: ${rig.carrier}")
        assertTrue(end is End.Failed.Link.Refused, "$end")
        val detail = end.detail
        assertTrue(detail is WsRefusal.Status, "$detail")
        assertEquals(403, detail.status.code)
    }

    @Test
    fun wrongAcceptIsRefused() {
        val rig = Rig()
        val req = rig.requestText()
        rig.h.feed(rig.response(req, accept = "AAAAAAAAAAAAAAAAAAAAAAAAAAA="))
        rig.h.room(1024)
        val end = rig.above.ends.single()
        assertTrue(end is End.Failed.Link.Refused, "$end")
        assertEquals(HandshakeFault.Accept, (end.detail as WsRefusal.Invalid).fault)
    }

    @Test
    fun handshakeDeadline() {
        val rig = Rig()
        rig.requestText()
        rig.h.advance(rig.request.handshakeWithin.inWholeNanoseconds + 1)
        val end = rig.above.ends.single()
        assertTrue(end is End.Failed.Bound.Deadline, "$end")
        assertEquals<Any>(WsFrames.Handshake, end.which)
    }

    @Test
    fun probePingsAndAPongClearsIt() {
        val rig = Rig().open()
        rig.h.probe()
        assertEquals(9, rig.frames().single().opcode)
        rig.feed(serverFrame(10, ByteArray(0)))
        rig.h.advance(rig.request.probeWithin.inWholeNanoseconds + 1)
        assertTrue(rig.above.ends.isEmpty())
    }

    @Test
    fun probeWithoutPongEndsOnTheDeadline() {
        val rig = Rig().open()
        rig.h.probe()
        rig.frames()
        rig.h.advance(rig.request.probeWithin.inWholeNanoseconds + 1)
        val end = rig.above.ends.single()
        assertTrue(end is End.Failed.Bound.Deadline, "$end")
        assertEquals<Any>(WsFrames.Pong, end.which)
    }
}

/** A carrier with [above] given, for tests that need their own machine on top. */
internal class LinkRig(
    above: com.ditchoom.sansio.Machine,
) {
    private val carrier =
        WsCarrier(
            above,
            WsRequest("example.com", "/"),
            WsCodes.Standard,
            com.ditchoom.sansio.Limits.Default.maxMessageBytes,
            com.ditchoom.sansio.Limits.Default.maxQueuedSendBytes,
            BufferFactory.managed(),
            kotlin.random.Random(3),
        )
    private val h = com.ditchoom.sansio.testkit.MachineHarness(carrier)

    fun open() {
        h.room(60_000)
        val req = h.written()
        val key = req.lineSequence().first { it.startsWith("Sec-WebSocket-Key:", true) }.substringAfter(':').trim()
        h.feed("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: ${acceptFor(key)}\r\n\r\n")
        h.room(60_000)
    }

    fun frames(): List<ClientFrame> = parseClientFrames(h.writtenBytes().toBytes())
}
