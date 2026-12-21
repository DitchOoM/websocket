@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.websocket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.RunRelease
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.buffer.pool.byteSegmentsOfRun
import com.ditchoom.buffer.pool.handleOf
import com.ditchoom.buffer.readString
import com.ditchoom.buffer.writeString
import com.ditchoom.outcome.Busy
import com.ditchoom.outcome.BusyKind
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.WireCode
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.asEnd
import com.ditchoom.sansio.call.StreamState
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.coroutines.resume
import kotlin.time.Duration

/**
 * The app-facing client: a [Session] whose machine hands whole messages up and links sends down, run on [link], a
 * transport that offers the [WsMessages] capability (the WebSocket carrier over a socket, or the browser's own
 * WebSocket). [closeWithin] bounds the orderly close; [sendable] says which close codes [link] can send (a page's WebSocket sends only 1000 and 3000–4999). No reconnect:
 * one connection, one end.
 */
internal class WsClient(
    private val link: Transport,
    private val closeWithin: Duration,
    limits: Limits,
    private val sendable: (SendableCloseCode) -> Boolean = { true },
) : MachineFactory {
    val inbox = Inbox(limits.maxHeldMessages)

    private val session: Session = Session(this, limits, Reconnect.Never)
    private val ws = WebSocket(this)

    /** Sends recorded on the lane, taken by the machine's flush in order. Lane only. */
    private val owed = ArrayDeque<SendOp>()
    private var closeOwed = false
    private var closeCode = SendableCloseCode.Normal
    private var closeReason = CloseReason.None
    private var current: Top? = null

    suspend fun <R> use(block: suspend CoroutineScope.(WebSocket) -> R): R =
        coroutineScope {
            val runner =
                launch {
                    try {
                        inbox.end(session.runOn(link).last.asEnd())
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        // Our own code threw (a machine, the carrier, the pump): the session ended every waiter with
                        // End.Threw; the inbox ends the same way, so no receiver waits forever.
                        inbox.end(End.Threw(e))
                    }
                }
            try {
                block(ws)
            } finally {
                withContext(NonCancellable) {
                    if (inbox.state.value is StreamState.Open) {
                        closeAs(SendableCloseCode.Normal, CloseReason.None)
                        withTimeoutOrNull(closeWithin + closeWithin) { inbox.awaitEnd() }
                    }
                    session.close(closeWithin, EndCode.None)
                    if (inbox.state.value is StreamState.Open) runner.cancel()
                    runner.join()
                    inbox.discardAll()
                }
            }
        }

    suspend fun send(text: String): Outcome<Unit> {
        val body = link.memory.allocate((text.length * 3).bytes)
        body.writeString(text)
        body.resetForRead()
        // Lent to the lane until the send settles; given back once it has (a cancelled send leaves it to the memory's owner).
        val outcome = submit(SendOp(this, WsKind.Text, body))
        body.freeNativeMemory()
        return outcome
    }

    suspend fun send(
        bytes: ReadBuffer,
        kind: WsKind,
    ): Outcome<Unit> = submit(SendOp(this, kind, bytes))

    private suspend fun submit(op: SendOp): Outcome<Unit> =
        session.reserve(
            op,
            full = { Outcome.failed(Busy(BusyKind.Queue)) },
            ended = { Outcome.failed(it) },
            reserved = { seq ->
                op.seq = seq
                suspendCancellableCoroutine<Outcome<Unit>> { c ->
                    op.waiter = c
                    session.submit(seq)
                    c.invokeOnCancellation { session.abandon(seq) }
                }
            },
        )

    suspend fun close(
        code: SendableCloseCode,
        reason: CloseReason,
    ): WsClose {
        if (!sendable(code)) return WsClose.NotSendableHere(code)
        closeAs(code, reason)
        return WsClose.Ended(inbox.awaitEnd())
    }

    private fun closeAs(
        code: SendableCloseCode,
        reason: CloseReason,
    ) {
        val op = CloseOp(this, code, reason)
        session.reserve(op, full = { Unit }, ended = { Unit }, reserved = { seq -> session.submit(seq).let { } })
    }

    // ── MachineFactory ──────────────────────────────────────────────────────────────────────────────────────────

    override fun machine(
        session: Session,
        link: LinkAttempt,
    ): Machine = Top(session).also { current = it }

    override fun verdict(end: Failure): Failure = end

    // ── on the lane ─────────────────────────────────────────────────────────────────────────────────────────────

    fun owe(op: SendOp) {
        owed.addLast(op)
    }

    fun oweClose(
        code: SendableCloseCode,
        reason: CloseReason,
    ) {
        if (closeOwed) return
        closeOwed = true
        closeCode = code
        closeReason = reason
    }

    /** The machine of the one link: whole messages to the inbox, owed sends linked as messages. */
    private inner class Top(
        private val session: Session,
    ) : Machine {
        private var finished = false
        private var overflowed = false

        private fun messages(): WsMessages = session.capability<WsMessages, WsMessages>({ it }, { throw NoCarrier() })

        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            if (mark != Mark.EndOfMessage) return Want.More
            val n = input.bytes.remaining()
            val kind = messages().receiving
            val kept = if (n == 0) EMPTY_MESSAGE else handleOf(input.keep(n))
            if (!inbox.offer(kind, kept)) {
                if (kept != EMPTY_MESSAGE) byteSegmentsOf(kept).close()
                overflowed = true
            }
            return Want.More
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next {
            if (overflowed) return Next.abort(WsCloseCode.PolicyViolation)
            if (finished) return Next.Idle
            val ws = messages()
            while (owed.isNotEmpty()) {
                val op = owed.first()
                ws.sending(op.kind)
                // The caller's body, lent until its send settles: linked as a run with nothing to release.
                val body = byteSegmentsOfRun(op.body, Lent)
                if (out.link(body, Mark.EndOfMessage) == Put.Full) {
                    body.close()
                    return Next.Idle
                }
                owed.removeFirst()
                session.settle(op.seq, OpResult(0)).let { }
            }
            if (closeOwed) {
                finished = true
                ws.closeWith(closeCode, closeReason)
                out.cut(Mark.Finished)
            }
            return Next.Idle
        }

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) {
            inbox.end(end.asEnd())
        }
    }
}

/** One send: recorded on the lane, linked by the next flush, settled once the carrier took it. */
internal class SendOp(
    private val client: WsClient,
    val kind: WsKind,
    val body: ReadBuffer,
) : Op() {
    var seq = Seq(-1)
    var waiter: CancellableContinuation<Outcome<Unit>>? = null

    override fun run(now: Nanos) = client.owe(this)

    override fun settled(outcome: OpResult) {
        waiter?.resume(Outcome.Ok)
    }

    override fun ended(end: Failure) {
        waiter?.resume(Outcome.failed(end))
    }
}

/** The orderly close, recorded on the lane. */
private class CloseOp(
    private val client: WsClient,
    private val code: SendableCloseCode,
    private val reason: CloseReason,
) : Op() {
    override fun run(now: Nanos) = client.oweClose(code, reason)

    override fun settled(outcome: OpResult) = Unit

    override fun ended(end: Failure) = Unit
}

/** The machine was built without a WebSocket carrier beneath it. A bug in the stack's assembly. */
internal class NoCarrier : IllegalStateException()

/** A run over a caller's body, which stays the caller's: nothing to give back. Made once. */
private val Lent = RunRelease { }

/** An empty message: nothing kept, so no handle (a handle's index is never negative). */
private const val EMPTY_MESSAGE = Long.MIN_VALUE

/** The one run of a kept message, read in place: an inlet keeps a whole message as one run. */
private fun ByteSegments.onlyRun(): ReadBuffer {
    var only: ReadBuffer = ReadBuffer.EMPTY_BUFFER
    var runs = 0
    forEachRun {
        only = it
        runs++
    }
    check(runs <= 1) { "a kept message is one run; this one has $runs" }
    return only
}

/**
 * Whole messages from the lane (one producer) to the receiver (one at a time): a ring of [capacity] with no lock; a
 * receiver parks on one continuation, the lane wakes it. The end comes after every message before it, and is a separate
 * signal: [awaitEnd] never takes the receiver's wake-up, and any number of callers may wait on it.
 */
internal class Inbox(
    private val capacity: Int,
    first: Long = 0L, // the index of the first message: 64 bits, so no count of messages wraps; a test starts it high
) {
    private val kinds = IntArray(capacity)

    // Raw handles of the kept messages ([EMPTY_MESSAGE] for an empty one): an array of the value class would box each.
    private val items = LongArray(capacity)
    private val head = AtomicLong(first)
    private val tail = AtomicLong(first)
    private val waiter = AtomicReference<CancellableContinuation<Unit>?>(null)
    private val ended = CompletableDeferred<End>()
    private val flow = MutableStateFlow<StreamState>(StreamState.Open)
    private val message = Message()

    val state: StateFlow<StreamState> = flow.asStateFlow()

    /** Lane: false when [capacity] messages are already waiting. */
    fun offer(
        kind: WsKind,
        kept: Long,
    ): Boolean {
        val t = tail.load()
        if (t - head.load() == capacity.toLong()) return false
        val slot = (t % capacity).toInt()
        kinds[slot] = kind.opcode
        items[slot] = kept
        tail.store(t + 1)
        wake()
        return true
    }

    /** Any thread, the first call wins: no message after it. */
    fun end(end: End) {
        if (ended.complete(end)) {
            wake()
            if (head.load() == tail.load()) flow.value = StreamState.Ended(end)
        }
    }

    /** Releases every message nobody received. After the last receiver returned. */
    fun discardAll() {
        while (true) {
            val h = head.load()
            if (h == tail.load()) return
            val slot = (h % capacity).toInt()
            if (items[slot] != EMPTY_MESSAGE) byteSegmentsOf(items[slot]).close()
            items[slot] = 0L
            head.store(h + 1)
        }
    }

    /** How the stream ended, once it has; any number of callers, none of which disturbs the receiver. */
    suspend fun awaitEnd(): End = ended.await()

    suspend fun receiveEach(each: FlowCollector<WsMessage>): End {
        while (true) {
            if (!take { each.emit(it) }) return endedWith()
        }
    }

    suspend fun <R> receive(block: suspend (WsMessage) -> R): Outcome<R> {
        var result: Outcome<R>? = null
        if (take { result = Outcome.ok(block(it)) }) return result!!
        return Outcome.failed(endedWith())
    }

    @OptIn(ExperimentalCoroutinesApi::class) // read only after the end was seen, so it is complete
    private fun endedWith(): End {
        val end = ended.getCompleted()
        flow.value = StreamState.Ended(end)
        return end
    }

    /** Runs [each] on the next message and answers true, or false once ended with nothing left. */
    private suspend fun take(each: suspend (WsMessage) -> Unit): Boolean {
        while (true) {
            val h = head.load()
            if (h != tail.load()) {
                val slot = (h % capacity).toInt()
                val kept = items[slot]
                items[slot] = 0L
                message.kind = WsKind.ofOpcode(kinds[slot])
                message.bytes = if (kept == EMPTY_MESSAGE) ReadBuffer.EMPTY_BUFFER else byteSegmentsOf(kept).onlyRun()
                try {
                    each(message)
                } finally {
                    message.bytes = ReadBuffer.EMPTY_BUFFER
                    if (kept != EMPTY_MESSAGE) byteSegmentsOf(kept).close()
                    head.store(h + 1)
                }
                return true
            }
            if (ended.isCompleted && head.load() == tail.load()) return false
            park()
        }
    }

    private suspend fun park() {
        suspendCancellableCoroutine { c ->
            waiter.store(c)
            if (head.load() != tail.load() || ended.isCompleted) {
                if (waiter.compareAndSet(c, null)) c.resume(Unit)
            }
        }
    }

    private fun wake() {
        waiter.exchange(null)?.resume(Unit)
    }

    private class Message : WsMessage {
        override var kind: WsKind = WsKind.Binary
        override var bytes: ReadBuffer = ReadBuffer.EMPTY_BUFFER

        override fun text(): String {
            val view = bytes.slice()
            return view.readString(view.remaining())
        }
    }
}
