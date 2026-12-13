package com.ditchoom.websocket.conformance

import com.ditchoom.sansio.Mark
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.sansio.testkit.conformance.Step as KitStep
import com.ditchoom.websocket.Rig
import com.ditchoom.websocket.WsBoundary
import com.ditchoom.websocket.WsRequest
import com.ditchoom.websocket.buffer
import com.ditchoom.websocket.parseClientFrames
import com.ditchoom.websocket.toBytes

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

/** What the echo writes in one flush: the machine above fits its output in the room the carrier lends (16 KiB). */
private const val PIECE = 8 * 1024

/** The most one read of the link delivers: the harness's hold bound is its default 256 KiB, a read is a quarter of it. */
private const val READ = 64 * 1024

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


/** What the fuzzingserver writes in one burst (between two of its waits): [closing] when a close frame is among them. */
internal class Burst(
    val frames: List<Step>,
    val closing: Boolean,
)

/** The bursts of [row], in order: burst `j` is written before wait `j`, and the last follows the last wait. A second close frame in a burst is never written (the fuzzingserver's state is no longer open). */
internal fun bursts(row: AutobahnRow): List<Burst> {
    val out = ArrayList<Burst>()
    var frames = ArrayList<Step>()
    var closing = false
    for (s in row.steps) {
        when (s) {
            is Step.Pause -> {
                out += Burst(frames, closing)
                frames = ArrayList()
                closing = false
            }
            is Step.Frame ->
                if (!s.closing || !closing) {
                    frames += s
                    if (s.closing) closing = true
                }
            is Step.Raw -> frames += s
        }
    }
    out += Burst(frames, closing)
    return out
}

private fun ByteArray.readBuffer(): ReadBuffer = buffer()

/**
 * [row] as the kit's script: each burst one read of the link (coalesced) or one read per frame, and per chop of a frame
 * the case writes in chops (framed); each of the case's waits an `advance`.
 */
internal fun scriptOf(
    row: AutobahnRow,
    framed: Boolean,
): com.ditchoom.sansio.testkit.conformance.Script =
    com.ditchoom.sansio.testkit.conformance.script {
        val all = bursts(row)
        all.forEachIndexed { j, burst ->
            if (framed) {
                for (f in burst.frames) {
                    val bytes = if (f is Step.Frame) encode(f) else (f as Step.Raw).bytes.b
                    val chop = (f as? Step.Frame)?.chop
                    if (chop == null || bytes.size <= chop) {
                        peer(bytes.readBuffer())
                    } else {
                        var from = 0
                        while (from < bytes.size) {
                            peer(bytes.copyOfRange(from, minOf(bytes.size, from + chop)).readBuffer())
                            from += chop
                        }
                    }
                }
            } else if (burst.frames.isNotEmpty()) {
                val parts = burst.frames.map { if (it is Step.Frame) encode(it) else (it as Step.Raw).bytes.b }
                val whole = ByteArray(parts.sumOf { it.size })
                var at = 0
                for (p in parts) {
                    p.copyInto(whole, at)
                    at += p.size
                }
                peer(whole.readBuffer())
            }
            if (j < all.size - 1) advance(WAIT)
        }
    }

private val WAIT = kotlin.time.Duration.parse("1ms")

/** Runs [row] against a fresh client carrier, the kit's [played] steps being what the link delivers. */
internal fun runRow(
    row: AutobahnRow,
    played: List<KitStep>,
): Observed = RowRun(row, played).execute()

private class RowRun(
    val row: AutobahnRow,
    val played: List<KitStep>,
) {
    // AtMark: an echo longer than the room the carrier lends goes out in pieces of one message (see PIECE)
    private val rig = Rig(WsRequest("example.com", "/chat").withBoundary(WsBoundary.AtMark)).open()
    private val events = ArrayList<Ev>()
    private var clientClose: ClientClose? = null
    private var serverClosed = false
    private var serverClosedFirst = false
    private var echoed = 0
    private var assembling: Boolean? = null
    private var assembled = ByteArray(0)
    private var assembledSize = 0

    init {
        rig.above.kindOf = { rig.carrier.receiving }
        rig.above.decodeText = false
    }

    private fun isOpen() = !serverClosed && clientClose == null

    fun execute(): Observed {
        val bursts = bursts(row)
        val pauses = row.steps.filterIsInstance<Step.Pause>()
        var wait = 0
        var begun = -1
        var aborted = false
        for (step in played) {
            when (step) {
                is KitStep.Peer -> {
                    if (begun != wait) {
                        begun = wait
                        if (bursts[wait].closing) {
                            serverClosed = true
                            if (clientClose == null) serverClosedFirst = true
                        }
                    }
                    feed(step.bytes.readByteArray(step.bytes.remaining()))
                }
                is KitStep.Advance -> {
                    autoClose()
                    if (!isOpen()) {
                        aborted = true
                        break
                    }
                    pauses[wait].tag?.let { events += Ev.Timeout(it) }
                    wait++
                }
                else -> throw IllegalStateException("an Autobahn script has no $step")
            }
        }
        if (!aborted) {
            autoClose()
            if (row.tail == Tail.CloseAfter && isOpen()) {
                serverClosed = true
                serverClosedFirst = true
                feed(encode(Step.Frame(8)))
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
        feed(encode(Step.Frame(8, Bytes(byteArrayOf((code shr 8).toByte(), code.toByte())))))
    }

    /** A link never delivers more than one read of its buffer, whatever the script cut. */
    private fun feed(bytes: ByteArray) {
        var from = 0
        while (from < bytes.size) {
            val to = minOf(from + READ, bytes.size)
            val read = if (from == 0 && to == bytes.size) bytes else bytes.copyOfRange(from, to)
            if (!rig.h.isEnded) rig.feed(read)
            settle()
            from = to
        }
    }

    /** The machine above echoes every message; whatever the client wrote is read back as the fuzzingserver would. */
    private fun settle() {
        drain()
        var queued = false
        val above = rig.above
        while (echoed < above.messageBytes.size) {
            val at = echoed++
            rig.carrier.sending(above.kinds[at])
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
                        assembledSize = 0
                    }
                    if (assembledSize + f.payload.size > assembled.size) {
                        assembled = assembled.copyOf(maxOf(assembledSize + f.payload.size, assembled.size * 2))
                    }
                    f.payload.copyInto(assembled, assembledSize)
                    assembledSize += f.payload.size
                    if (f.fin) {
                        events += Ev.Msg(assembling == true, Bytes(assembled.copyOf(assembledSize)))
                        assembling = null
                        assembledSize = 0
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
