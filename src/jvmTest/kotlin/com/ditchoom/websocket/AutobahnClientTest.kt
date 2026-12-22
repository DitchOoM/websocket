package com.ditchoom.websocket

import com.ditchoom.address.Dial
import com.ditchoom.sansio.Limits
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpOptions
import com.ditchoom.tcp.transport
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.lang.management.BufferPoolMXBean
import java.lang.management.ManagementFactory
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The Autobahn fuzzingserver's client suite against this carrier: every case echoed, then the server writes its report
 * and this test reads the fuzzingserver's own verdict for every case it ran. Runs only with `-PintegrationTests` and a
 * fuzzingserver at `AUTOBAHN_HOST:9001` whose report directory is `AUTOBAHN_REPORTS_DIR` (the one holding
 * `clients/index.json`; default `../.docker/reports`). `AUTOBAHN_CASES=first-last` runs a range;
 * `AUTOBAHN_TAKEOVER=reset` offers no context takeover both ways instead of [PerMessageDeflate.Default]'s kept windows.
 *
 * Verdicts ([AutobahnVerdict]): OK, NON-STRICT and INFORMATIONAL pass; UNIMPLEMENTED passes and is listed with the
 * reason; anything else (FAILED, WRONG CODE, UNCLEAN, FAILED BY CLIENT ...) fails the test and is listed by case id.
 */
class AutobahnClientTest {
    private val host = System.getenv("AUTOBAHN_HOST") ?: "::1"
    private val reset = System.getenv("AUTOBAHN_TAKEOVER") == "reset"
    private val agent = System.getenv("AUTOBAHN_AGENT") ?: if (reset) "$AGENT-reset" else AGENT
    private val transport = TcpConnection.transport(Dial(host, 9001), TransportConfig.Default, options = TcpOptions.Default.withNoDelay())
    private val compression =
        if (System.getenv("AUTOBAHN_COMPRESSION") == "off") {
            WsCompression.Off
        } else if (reset) {
            PerMessageDeflate.Default.withClient(Takeover.Reset).withServer(Takeover.Reset)
        } else {
            PerMessageDeflate.Default
        }
    private val hostField = if (':' in host) "[$host]:9001" else "$host:9001"

    private fun request(path: String) = WsRequest(hostField, path).withHandshakeWithin(30.seconds)

    @Test
    fun allCases() {
        if (System.getProperty("integrationTests") != "true") {
            println("AutobahnClientTest SKIPPED: needs -PintegrationTests and a fuzzingserver")
            return
        }
        runBlocking(Dispatchers.Default) {
            val count =
                WebSocket.connect(transport, request("/getCaseCount")) { ws ->
                    ws
                        .read { it.text() }
                        .message()
                        .trim()
                        .toInt()
                }
            val range =
                System.getenv("AUTOBAHN_CASES")?.split('-')?.let { (a, b) -> a.toInt()..b.toInt() } ?: 1..count
            val stuck = mutableListOf<Int>()
            val direct = ManagementFactory.getPlatformMXBeans(BufferPoolMXBean::class.java).first { it.name == "direct" }
            val high = AtomicLong(0)
            // The direct memory in use, sampled while a case runs: a case's high-water mark, and what is left when it ends.
            val sampler =
                Thread {
                    while (!Thread.currentThread().isInterrupted) {
                        val used = direct.memoryUsed
                        high.updateAndGet { maxOf(it, used) }
                        Thread.sleep(2)
                    }
                }.also {
                    it.isDaemon = true
                    it.start()
                }
            for (case in range) {
                high.set(direct.memoryUsed)
                val started = System.nanoTime()
                val end =
                    withTimeoutOrNull(CASE_LIMIT) {
                        WebSocket.connect(
                            transport,
                            request("/runCase?case=$case&agent=$agent").withCompression(compression),
                            WsCloseCode.Decoder,
                            Limits.Default,
                        ) { ws -> ws.readEach { m -> ws.send(m.bytes, m.kind) } }
                    }
                val ms = (System.nanoTime() - started) / 1_000_000
                if (end == null) stuck += case
                println("case $case: ${end ?: "TIMED OUT"} in $ms ms; direct high ${high.get() / 1024} KiB, left ${direct.memoryUsed / 1024} KiB")
            }
            sampler.interrupt()
            WebSocket.connect(transport, request("/updateReports?agent=$agent")) { ws -> ws.readEach { } }
            assertTrue(stuck.isEmpty(), "cases that never ended: $stuck")
            val verdicts = readVerdicts()
            println(AutobahnVerdict.table(verdicts))
            val bad = verdicts.filter { it.fails }
            assertTrue(
                bad.isEmpty(),
                "the fuzzingserver failed ${bad.size} of ${verdicts.size} cases:\n" + bad.joinToString("\n") { "  ${it.line()}" },
            )
        }
    }

    private fun readVerdicts(): List<AutobahnVerdict> {
        val dir = File(System.getenv("AUTOBAHN_REPORTS_DIR") ?: "../.docker/reports")
        val index = File(dir, "clients/index.json")
        // The server writes the index after /updateReports closes: give it a moment.
        val deadline = System.nanoTime() + 15_000_000_000L
        while ((!index.isFile || index.length() == 0L) && System.nanoTime() < deadline) Thread.sleep(250)
        assertTrue(index.isFile, "no report index at ${index.absolutePath}")
        return when (val read = readAutobahnIndex(index.readText(), agent)) {
            is AutobahnIndex.Read -> read.verdicts
            is AutobahnIndex.NoCases -> throw NoCasesRecorded(read.agent, index.path)
        }
    }

    private companion object {
        const val AGENT = "SansIoJVM"
        val CASE_LIMIT = 120.seconds
    }
}

/** The fuzzingserver's index holds no cases for [agent]: nothing ran, which is not a pass. */
internal class NoCasesRecorded(
    val agent: String,
    val index: String,
) : AssertionError() {
    override fun toString(): String = "NoCasesRecorded($agent, $index)"
}
