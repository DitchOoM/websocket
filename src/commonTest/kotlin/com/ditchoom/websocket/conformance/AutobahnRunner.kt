package com.ditchoom.websocket.conformance

import com.ditchoom.sansio.Mark
import com.ditchoom.websocket.Rig
import com.ditchoom.websocket.WsBoundary
import com.ditchoom.websocket.WsRequest
import com.ditchoom.websocket.parseClientFrames
import com.ditchoom.websocket.toBytes
import kotlin.random.Random

/** How the bytes the fuzzingserver writes reach the machine. */
internal sealed interface Plan {
    /** Everything the server writes at once arrives in one read. */
    data object Whole : Plan

    /** Each frame arrives in its own read (in the case's own chops where it has them). */
    data object ByStep : Plan

    data object ByteByByte : Plan

    /** One read ends at this offset of the wire (counted over everything the server wrote). */
    data class CutAt(
        val offset: Int,
    ) : Plan
}

/** The first close frame the client wrote. [code] is null for an empty close payload. */
internal class ClientClose(
    val code: Int?,
    val reason: Bytes,
)

/** What the client did, as the fuzzingserver saw it. */
internal class Observed(
    /** Autobahn's `received` list: echoed messages, pongs, and the case's own timeouts, in order. */
    val events: List<Ev>,
    val clientClose: ClientClose?,
    /** The fuzzingserver sent the first close frame (`closedByMe`). */
    val serverClosedFirst: Boolean,
)

/** Autobahn's verdicts, as the client suite reports them. */
internal sealed interface Behavior {
    data object Ok : Behavior

    data object NonStrict : Behavior

    data object Informational : Behavior

    data class Failed(
        val why: Why,
    ) : Behavior
}

internal sealed interface Why {
    data class EventsDiffer(
        val got: List<Ev>,
        val wanted: List<Ev>,
    ) : Why

    data class WrongEndpointClosed(
        val serverClosedFirst: Boolean,
    ) : Why

    /** The client never wrote a close frame. */
    data object NoCloseFromClient : Why

    data class WrongCode(
        val code: Int,
        val allowed: List<Int>,
    ) : Why
}

private const val ROOM = 1024 * 1024
private const val PIECE = 8 * 1024

private class Chunk(
    val bytes: ByteArray,
    val chop: Int?,
)

/** One server frame as it travels (server frames are never masked). */
internal fun encode(f: Step.Frame): ByteArray {
    val n = f.payload.size
    val b0 = (if (f.fin) 0x80 else 0) or (f.rsv shl 4) or f.opcode
    val head =
        when {
            n <= 125 -> byteArrayOf(b0.toByte(), n.toByte())
            n <= 0xFFFF -> byteArrayOf(b0.toByte(), 126, (n shr 8).toByte(), n.toByte())
            else -> byteArrayOf(b0.toByte(), 127, 0, 0, 0, 0, (n shr 24).toByte(), (n shr 16).toByte(), (n shr 8).toByte(), n.toByte())
        }
    return head + f.payload.b
}

/** The bytes the fuzzingserver writes for [row] if the connection stays open to the end. */
internal fun wireSize(row: AutobahnRow): Int =
    row.steps.sumOf {
        when (it) {
            is Step.Frame -> encode(it).size
            is Step.Raw -> it.bytes.size
            is Step.Pause -> 0
        }
    }

/** The splits a row is checked at: every offset up to 4 KiB of wire; beyond that the whole, and [seeded] random offsets. */
internal fun plansFor(
    row: AutobahnRow,
    seeded: Int,
): List<Plan> {
    val size = wireSize(row)
    val plans = ArrayList<Plan>()
    plans += Plan.Whole
    plans += Plan.ByStep
    if (size <= 4096) {
        plans += Plan.ByteByByte
        for (p in 1 until size) plans += Plan.CutAt(p)
    } else {
        val random = Random(row.id.parts.fold(17) { a, b -> a * 31 + b })
        repeat(seeded) { plans += Plan.CutAt(1 + random.nextInt(size - 1)) }
    }
    return plans
}

/** Runs [row]'s script against a fresh client carrier, its bytes delivered as [plan] says. */
internal fun runRow(
    row: AutobahnRow,
    plan: Plan,
): Observed = RowRun(row, plan).execute()

private class RowRun(
    val row: AutobahnRow,
    val plan: Plan,
) {
    // AtMark: an echo longer than the harness's write buffer goes out in pieces of one message; the hold bound fits 256 KiB
    private val rig = Rig(WsRequest("example.com", "/chat").withBoundary(WsBoundary.AtMark), holdBound = 1024 * 1024).open()
    private val events = ArrayList<Ev>()
    private var clientClose: ClientClose? = null
    private var serverClosed = false
    private var serverClosedFirst = false
    private var echoed = 0
    private var wireOffset = 0
    private var assembling: Boolean? = null
    private val assembled = ArrayList<Byte>()

    init {
        rig.above.kindOf = { rig.carrier.receiving }
    }

    private fun isOpen() = !serverClosed && clientClose == null

    fun execute(): Observed {
        val steps = row.steps
        var i = 0
        var aborted = false
        while (i < steps.size) {
            val burst = ArrayList<Chunk>()
            var closingSent = false
            while (i < steps.size && steps[i] !is Step.Pause) {
                when (val s = steps[i]) {
                    is Step.Frame ->
                        if (!s.closing || (isOpen() && !closingSent)) {
                            burst += Chunk(encode(s), s.chop)
                            if (s.closing) closingSent = true
                        }
                    is Step.Raw -> burst += Chunk(s.bytes.b, null)
                    is Step.Pause -> Unit
                }
                i++
            }
            if (closingSent) {
                serverClosed = true
                if (clientClose == null) serverClosedFirst = true
            }
            feed(burst)
            val pause = steps.getOrNull(i) as? Step.Pause ?: continue
            autoClose()
            if (!isOpen()) {
                aborted = true
                break
            }
            if (pause.tag != null) events += Ev.Timeout(pause.tag)
            i++
        }
        if (!aborted) {
            autoClose()
            if (row.tail == Tail.CloseAfter && isOpen()) {
                serverClosed = true
                serverClosedFirst = true
                feed(listOf(Chunk(encode(Step.Frame(8)), null)))
            }
        }
        if (!rig.h.isEnded) rig.h.finish()
        drain()
        rig.h.assertNothingKept()
        return Observed(events.toList(), clientClose, serverClosedFirst)
    }

    /** `Case.finishWhenDone`: once the client's events are all of what was expected, the fuzzingserver closes. */
    private fun autoClose() {
        if (!row.autoClose || !isOpen() || events.all { it is Ev.Timeout }) return
        val close = row.expect.close as? CloseExpect.Required ?: return
        if (!close.closedByMe || events != row.expect.ok || row.expect.nonStrict.any { events != it }) return
        serverClosed = true
        serverClosedFirst = true
        val code = close.codes.first()
        feed(listOf(Chunk(encode(Step.Frame(8, Bytes(byteArrayOf((code shr 8).toByte(), code.toByte())))), null)))
    }

    private fun feed(burst: List<Chunk>) {
        if (burst.isEmpty()) return
        for (piece in pieces(burst)) {
            if (!rig.h.isEnded) rig.feed(piece)
            wireOffset += piece.size
            settle()
        }
    }

    private fun pieces(burst: List<Chunk>): List<ByteArray> {
        val all = burst.fold(ByteArray(0)) { a, c -> a + c.bytes }
        return when (plan) {
            Plan.Whole -> listOf(all)
            Plan.ByteByByte -> all.map { byteArrayOf(it) }
            is Plan.CutAt -> {
                val at = plan.offset - wireOffset
                if (at in 1 until all.size) listOf(all.copyOfRange(0, at), all.copyOfRange(at, all.size)) else listOf(all)
            }
            Plan.ByStep ->
                burst.flatMap { c ->
                    val chop = c.chop
                    if (chop == null || c.bytes.size <= chop) {
                        listOf(c.bytes)
                    } else {
                        c.bytes
                            .toList()
                            .chunked(chop)
                            .map { it.toByteArray() }
                    }
                }
        }
    }

    /** The machine above echoes every message; whatever the client wrote is read back as the fuzzingserver would. */
    private fun settle() {
        drain()
        var queued = false
        val above = rig.above
        while (echoed < above.messageBytes.size) {
            val at = echoed++
            rig.carrier.sending(above.messages[at].first)
            val bytes = above.messageBytes[at]
            var from = 0
            while (from < bytes.size) {
                val to = minOf(from + PIECE, bytes.size)
                above.sends += bytes.copyOfRange(from, to) to (if (to == bytes.size) Mark.EndOfMessage else Mark.None)
                from = to
                // one piece a flush: the harness's write buffer holds one flush's output
                rig.h.room(ROOM)
                rig.h.flush()
                drain()
            }
            if (bytes.isEmpty()) above.sends += bytes to Mark.EndOfMessage
            queued = true
        }
        if (queued) {
            rig.h.room(ROOM)
            rig.h.flush()
            drain()
        }
    }

    private fun drain() {
        rig.h.room(ROOM)
        for (f in parseClientFrames(rig.h.writtenBytes().toBytes())) {
            when (f.opcode) {
                1, 2, 0 -> {
                    if (f.opcode != 0) {
                        assembling = f.opcode == 2
                        assembled.clear()
                    }
                    f.payload.forEach { assembled += it }
                    if (f.fin) {
                        events += Ev.Msg(assembling == true, Bytes(assembled.toByteArray()))
                        assembling = null
                        assembled.clear()
                    }
                }
                9 -> events += Ev.Ping(Bytes(f.payload))
                10 -> events += Ev.Pong(Bytes(f.payload))
                8 ->
                    if (clientClose == null) {
                        val code =
                            if (f.payload.size >=
                                2
                            ) {
                                (f.payload[0].toInt() and 0xFF shl 8) or (f.payload[1].toInt() and 0xFF)
                            } else {
                                null
                            }
                        clientClose = ClientClose(code, Bytes(f.payload.copyOfRange(minOf(2, f.payload.size), f.payload.size)))
                    }
            }
        }
    }
}

/** Autobahn's own pass criteria for one case (`Case.onConnectionLost`), over what the client did. */
internal fun judge(
    row: AutobahnRow,
    seen: Observed,
): Behavior {
    val close = row.expect.close
    if (close !is CloseExpect.Required) return Behavior.Informational
    val strict = seen.events == row.expect.ok
    if (!strict && row.expect.nonStrict.none { seen.events == it }) return Behavior.Failed(Why.EventsDiffer(seen.events, row.expect.ok))
    if (close.closedByMe != seen.serverClosedFirst) return Behavior.Failed(Why.WrongEndpointClosed(seen.serverClosedFirst))
    val answer = seen.clientClose ?: return Behavior.Failed(Why.NoCloseFromClient)
    val code = answer.code
    if (code != null && code !in close.codes) return Behavior.Failed(Why.WrongCode(code, close.codes))
    return if (strict) Behavior.Ok else Behavior.NonStrict
}
