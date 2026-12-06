package com.ditchoom.websocket.carrier

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.sansio.End
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Kept
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.Outcome
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.ResetCode
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.call.Received
import com.ditchoom.sansio.call.Sent
import com.ditchoom.sansio.call.StreamState
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.coroutines.resume

/**
 * The app-facing client: a [Session] whose machine hands whole messages up and links sends down, run on the carrier
 * stacked over the caller's transport. No reconnect: one connection, one end.
 */
internal class WsClient<C>(
    private val below: Transport,
    private val request: WsRequest,
    private val codes: WsCodes<C>,
    limits: Limits,
) : MachineFactory<C> {
    val inbox = Inbox<C>(limits.maxHeldMessages)
    private val session: Session<C> = Session(this, limits, Reconnect.Never)
    private val ws = WebSocket(this)

    /** Sends recorded on the lane, taken by the machine's flush in order. Lane only. */
    private val owed = ArrayDeque<SendOp<C>>()
    private var closeOwed = false
    private var closeRaw = 1000
    private var closeReason = ""
    private var current: Top? = null

    suspend fun <R> use(block: suspend CoroutineScope.(WebSocket<C>) -> R): R =
        coroutineScope {
            val runner =
                launch {
                    try {
                        inbox.end(session.runOn(WebSocket.over(below, WebSocket.carrier(request, codes, session.limits))).last)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        // A bug below or in a machine: the connection ends typed, no receiver or sender waits forever.
                        inbox.end(End.Failed.Link.Other(WsFailureKinds.Crashed, Thrown(e)))
                    }
                }
            try {
                block(ws)
            } finally {
                withContext(NonCancellable) {
                    if (inbox.state.value is StreamState.Open) {
                        closeAs(1000, "")
                        withTimeoutOrNull(request.closeWithin + request.closeWithin) { inbox.awaitEnd() }
                    }
                    session.close(request.closeWithin, ResetCode(0))
                    if (inbox.state.value is StreamState.Open) runner.cancel()
                    runner.join()
                    inbox.discardAll()
                }
            }
        }

    suspend fun send(text: String): Sent<C> {
        val body = BufferFactory.managed().allocate(text.length * 3)
        body.writeString(text)
        body.resetForRead()
        return submit(SendOp(this, WsKind.Text, body))
    }

    suspend fun send(
        bytes: ReadBuffer,
        kind: WsKind,
    ): Sent<C> = submit(SendOp(this, kind, bytes))

    private suspend fun submit(op: SendOp<C>): Sent<C> =
        session.reserve(
            op,
            full = { Sent.NotSent.Later(Busy) },
            ended = { Sent.NotSent.Ended(it) },
            reserved = { seq ->
                op.seq = seq
                suspendCancellableCoroutine<Sent<C>> { c ->
                    op.waiter = c
                    session.submit(seq)
                    c.invokeOnCancellation { session.abandon(seq) }
                }
            },
        )

    suspend fun close(
        code: C,
        reason: String,
    ): End<C> {
        val raw = codes.raw(code)
        if (!isSendableCloseCode(raw)) throw UnsendableCloseCode(raw)
        closeAs(raw, reason)
        return inbox.awaitEnd()
    }

    private fun closeAs(
        raw: Int,
        reason: String,
    ) {
        val op = CloseOp(this, raw, reason)
        session.reserve(op, full = { Unit }, ended = { Unit }, reserved = { seq -> session.submit(seq).let { } })
    }

    // ── MachineFactory ──────────────────────────────────────────────────────────────────────────────────────────

    override fun machine(
        session: Session<C>,
        link: LinkAttempt<C>,
    ): Machine = Top(session).also { current = it }

    @Suppress("UNCHECKED_CAST") // the carrier ends its machine in C; link and bound ends carry no code
    override fun verdict(end: End<*>): End<C> = end as End<C>

    // ── on the lane ─────────────────────────────────────────────────────────────────────────────────────────────

    fun owe(op: SendOp<C>) {
        owed.addLast(op)
    }

    fun oweClose(
        raw: Int,
        reason: String,
    ) {
        if (closeOwed) return
        closeOwed = true
        closeRaw = raw
        closeReason = reason
    }

    /** The machine of the one link: whole messages to the inbox, owed sends linked as messages. */
    private inner class Top(
        private val session: Session<C>,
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
            val kept = if (n == 0) EmptyKept else input.keep(n)
            if (!inbox.offer(kind, kept)) {
                kept.release()
                overflowed = true
            }
            return Want.More
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next {
            if (overflowed) return Next.abort(ResetCode(1008))
            if (finished) return Next.Idle
            val ws = messages()
            while (owed.isNotEmpty()) {
                val op = owed.first()
                ws.sending(op.kind)
                if (out.link(op.body, Mark.EndOfMessage) == Put.Full) return Next.Idle
                owed.removeFirst()
                session.settle(op.seq, Outcome(0)).let { }
            }
            if (closeOwed) {
                finished = true
                ws.closeWith(closeRaw, closeReason)
                out.cut(Mark.Finished)
            }
            return Next.Idle
        }

        override fun onEnd(
            end: End<*>,
            now: Nanos,
        ) {
            @Suppress("UNCHECKED_CAST")
            inbox.end(end as End<C>)
        }
    }
}

/** One send: recorded on the lane, linked by the next flush, settled once the carrier took it. */
internal class SendOp<C>(
    private val client: WsClient<C>,
    val kind: WsKind,
    val body: ReadBuffer,
) : Op() {
    var seq = Seq(-1)
    var waiter: CancellableContinuation<Sent<C>>? = null

    override fun run(now: Nanos) = client.owe(this)

    override fun settled(outcome: Outcome) {
        waiter?.resume(Sent.Taken)
    }

    @Suppress("UNCHECKED_CAST")
    override fun ended(end: End<*>) {
        waiter?.resume(Sent.NotSent.Ended(end as End<C>))
    }
}

/** The orderly close, recorded on the lane. */
private class CloseOp<C>(
    private val client: WsClient<C>,
    private val raw: Int,
    private val reason: String,
) : Op() {
    override fun run(now: Nanos) = client.oweClose(raw, reason)

    override fun settled(outcome: Outcome) = Unit

    override fun ended(end: End<*>) = Unit
}

/** A send found every in-flight place taken. */
internal object Busy : com.ditchoom.sansio.Failure.Unavailable {
    override val kind: com.ditchoom.sansio.FailureKind get() = com.ditchoom.sansio.FailureKind.Busy

    override fun toString(): String = "Busy"
}

/** The machine was built without a WebSocket carrier beneath it. A bug in the stack's assembly. */
internal class NoCarrier : IllegalStateException()

private object EmptyKept : Kept {
    override val bytes: ReadBuffer get() = ReadBuffer.EMPTY_BUFFER

    override fun release() = Unit
}

/**
 * Whole messages from the lane (one producer) to the receiver (one at a time): a ring of [capacity] with no lock; a
 * receiver parks on one continuation, the lane wakes it. The end comes after every message before it.
 */
internal class Inbox<C>(
    private val capacity: Int,
) {
    private val kinds = IntArray(capacity)
    private val items = arrayOfNulls<Kept>(capacity)
    private val head = AtomicInt(0)
    private val tail = AtomicInt(0)
    private val waiter = AtomicReference<CancellableContinuation<Unit>?>(null)
    private val ended = AtomicReference<End<C>?>(null)
    private val flow = MutableStateFlow<StreamState<C>>(StreamState.Open)
    private val message = Message()

    val state: StateFlow<StreamState<C>> = flow.asStateFlow()

    /** Lane: false when [capacity] messages are already waiting. */
    fun offer(
        kind: WsKind,
        kept: Kept,
    ): Boolean {
        val t = tail.load()
        if (t - head.load() == capacity) return false
        val slot = t % capacity
        kinds[slot] = kind.opcode
        items[slot] = kept
        tail.store(t + 1)
        wake()
        return true
    }

    /** Any thread, the first call wins: no message after it. */
    fun end(end: End<C>) {
        if (ended.compareAndSet(null, end)) {
            wake()
            if (head.load() == tail.load()) flow.value = StreamState.Ended(end)
        }
    }

    /** Releases every message nobody received. After the last receiver returned. */
    fun discardAll() {
        while (true) {
            val h = head.load()
            if (h == tail.load()) return
            val slot = h % capacity
            items[slot]?.release()
            items[slot] = null
            head.store(h + 1)
        }
    }

    suspend fun awaitEnd(): End<C> {
        while (true) {
            ended.load()?.let { return it }
            park()
        }
    }

    suspend fun receiveEach(each: suspend (WsMessage) -> Unit): End<C> {
        while (true) {
            if (!take(each)) return endedWith()
        }
    }

    suspend fun <R> receive(block: suspend (WsMessage) -> R): Received<R, C> {
        var result: Received<R, C>? = null
        if (take { result = Received.Value(block(it)) }) return result!!
        return Received.Ended(endedWith())
    }

    private fun endedWith(): End<C> {
        val end = ended.load()!!
        flow.value = StreamState.Ended(end)
        return end
    }

    /** Runs [each] on the next message and answers true, or false once ended with nothing left. */
    private suspend fun take(each: suspend (WsMessage) -> Unit): Boolean {
        while (true) {
            val h = head.load()
            if (h != tail.load()) {
                val slot = h % capacity
                val kept = items[slot]!!
                items[slot] = null
                message.kind = WsKind.ofOpcode(kinds[slot])
                message.bytes = kept.bytes
                try {
                    each(message)
                } finally {
                    message.bytes = ReadBuffer.EMPTY_BUFFER
                    kept.release()
                    head.store(h + 1)
                }
                return true
            }
            if (ended.load() != null && head.load() == tail.load()) return false
            park()
        }
    }

    private suspend fun park() {
        suspendCancellableCoroutine { c ->
            waiter.store(c)
            if (head.load() != tail.load() || ended.load() != null) {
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
