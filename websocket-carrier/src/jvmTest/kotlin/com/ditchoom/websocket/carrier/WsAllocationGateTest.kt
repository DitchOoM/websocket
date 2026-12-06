package com.ditchoom.websocket.carrier

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.sansio.End
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock
import java.lang.management.ManagementFactory
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Steady state allocates nothing: messages in (offered in place, or inflated), messages out (framed, masked, deflated),
 * pings answered. Run under C2 (`jvmTest`) and under C1 only (`jvmTestC1`), so a pass does not lean on escape analysis.
 * Each figure is the least of [ROUNDS] rounds: a JIT compile request charges the measuring thread a few bytes once.
 */
class WsAllocationGateTest {
    /** Reads every byte, sends [reply] when [replies]; allocates nothing. */
    private class Quiet(
        private val reply: PlatformBuffer,
    ) : Machine {
        var replies = false
        var received = 0L
        var owed = 0

        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            val b = input.bytes
            received += b.remaining()
            b.position(b.limit())
            if (mark == Mark.EndOfMessage && replies) owed++
            return Want.More
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next {
            while (owed > 0) {
                owed--
                reply.position(0)
                out.buffer().write(reply)
                out.cut(Mark.EndOfMessage)
            }
            return Next.Idle
        }

        override fun onEnd(
            end: End<*>,
            now: Nanos,
        ) = Unit
    }

    private fun bytes(content: ByteArray): PlatformBuffer =
        BufferFactory.managed().allocate(content.size).also {
            it.writeBytes(content)
            it.resetForRead()
        }

    private fun open(
        compression: WsCompression,
        extensions: String,
        reply: PlatformBuffer,
    ): Pair<MachineHarness, Quiet> {
        val quiet = Quiet(reply)
        val request = WsRequest("example.com", "/").withCompression(compression)
        val carrier =
            WsCarrier(quiet, request, WsCodes.Standard, Limits.Default.maxMessageBytes, 1L shl 24, BufferFactory.managed(), Random(1))
        val h = MachineHarness(carrier, VirtualClock(), 1 shl 20, 1 shl 20)
        h.room(1 shl 20)
        val key = h.written().lineSequence().first { it.startsWith("Sec-WebSocket-Key:", true) }.substringAfter(':').trim()
        h.feed(
            "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                "Sec-WebSocket-Accept: ${acceptFor(key)}\r\n$extensions\r\n",
        )
        quiet.replies = true
        return h to quiet
    }

    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    /** Least bytes allocated per message over [ROUNDS] rounds of [PER_ROUND] messages each. */
    private fun bytesPerMessage(
        h: MachineHarness,
        frame: PlatformBuffer,
    ): Double {
        val self = Thread.currentThread().id
        fun once() {
            frame.position(0)
            h.feed(frame)
            h.room(1 shl 20)
            h.discardOutput()
        }
        repeat(WARMUP) { once() }
        var least = Long.MAX_VALUE
        repeat(ROUNDS) {
            val before = threads.getThreadAllocatedBytes(self)
            repeat(PER_ROUND) { once() }
            least = minOf(least, threads.getThreadAllocatedBytes(self) - before)
        }
        return least.toDouble() / PER_ROUND
    }

    @Test
    fun plainEchoAndPingAllocateNothing() {
        val payload = ByteArray(1024) { (it * 31).toByte() }
        val (h, quiet) = open(WsCompression.Off, "", bytes(payload))
        val frame = bytes(serverFrame(2, payload) + serverFrame(9, byteArrayOf(1, 2, 3)))
        assertEquals(0.0, bytesPerMessage(h, frame), "B per message, plain echo + ping")
        check(quiet.received > 0)
        h.assertNothingKept()
    }

    @Test
    fun fragmentedMessageAllocatesNothing() {
        val payload = ByteArray(1024) { (it * 31).toByte() }
        val (h, _) = open(WsCompression.Off, "", bytes(payload))
        val frame = bytes(serverFrame(2, payload.copyOf(300), fin = false) + serverFrame(0, payload.copyOfRange(300, 1024)))
        assertEquals(0.0, bytesPerMessage(h, frame), "B per message, fragmented echo")
    }

    @Test
    fun deflatedEchoAllocatesNothing() {
        val text = "the quick brown fox jumps over the lazy dog ".repeat(30).encodeToByteArray()
        val (h, _) =
            open(
                PerMessageDeflate.Default,
                "Sec-WebSocket-Extensions: permessage-deflate; server_no_context_takeover\r\n",
                bytes(text),
            )
        val d = newDeflater(6, 15)
        val out = Growable(BufferFactory.managed(), 1024, Long.MAX_VALUE)
        d.deflate(bytes(text), out, flush = true)
        val z = ByteArray(out.writeAt - TAIL_LENGTH) { out.buffer[it] }
        d.close()
        val frame = bytes(serverFrame(1, z, rsv1 = true))
        assertEquals(0.0, bytesPerMessage(h, frame), "B per message, deflated echo")
    }

    private companion object {
        const val WARMUP = 30_000
        const val ROUNDS = 8
        const val PER_ROUND = 10_000
    }
}
