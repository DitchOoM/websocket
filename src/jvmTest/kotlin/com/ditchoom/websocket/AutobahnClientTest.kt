package com.ditchoom.websocket

import com.ditchoom.sansio.Limits
import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.tcp.transport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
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
    private val transport = ClientSocket.transport(host, 9001, TransportConfig.Default.withNoDelay())
    private val compression =
        if (reset) PerMessageDeflate.Default.withClient(Takeover.Reset).withServer(Takeover.Reset) else PerMessageDeflate.Default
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
                    ws.receive { it.text() }.fold({ it.trim().toInt() }, { error("no case count: $it") })
                }
            val range =
                System.getenv("AUTOBAHN_CASES")?.split('-')?.let { (a, b) -> a.toInt()..b.toInt() } ?: 1..count
            val stuck = mutableListOf<Int>()
            for (case in range) {
                val started = System.nanoTime()
                val end =
                    withTimeoutOrNull(CASE_LIMIT) {
                        WebSocket.connect(
                            transport,
                            request("/runCase?case=$case&agent=$agent").withCompression(compression),
                            WsCloseCode.Decoder,
                            Limits.Default,
                        ) { ws -> ws.receiveEach { m -> ws.send(m.bytes, m.kind) } }
                    }
                val ms = (System.nanoTime() - started) / 1_000_000
                if (end == null) stuck += case
                println("case $case: ${end ?: "TIMED OUT"} in $ms ms")
            }
            WebSocket.connect(transport, request("/updateReports?agent=$agent")) { ws -> ws.receiveEach { } }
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
        val cases =
            (JsonValue.parse(index.readText()) as? Map<*, *>)?.get(agent) as? Map<*, *>
                ?: error("no cases recorded for agent $agent in ${index.absolutePath}")
        return cases
            .map { (id, v) ->
                val r = v as Map<*, *>
                AutobahnVerdict(id as String, r["behavior"] as String, r["behaviorClose"] as String)
            }.sortedWith(
                compareBy({ it.id.substringBefore('.').toInt() }, { it.id.split('.')[1].toInt() }, {
                    it.id
                        .split('.')
                        .getOrNull(2)
                        ?.toInt()
                        ?: 0
                }),
            )
    }

    private companion object {
        const val AGENT = "SansIoJVM"
        val CASE_LIMIT = 120.seconds
    }
}

/** One case's two verdicts as the fuzzingserver wrote them: what the data was echoed as, and how the close went. */
internal class AutobahnVerdict(
    val id: String,
    val behavior: String,
    val behaviorClose: String,
) {
    private val all get() = listOf(behavior, behaviorClose)
    val fails get() = all.any { it !in PASSING && it != UNIMPLEMENTED }
    val unimplemented get() = !fails && all.any { it == UNIMPLEMENTED }

    fun line() = "case $id: behavior=$behavior behaviorClose=$behaviorClose"

    companion object {
        const val UNIMPLEMENTED = "UNIMPLEMENTED"
        val PASSING = setOf("OK", "NON-STRICT", "INFORMATIONAL")

        /** Counts per behavior, per close behavior, and the unimplemented cases with why they are not failures. */
        fun table(all: List<AutobahnVerdict>): String =
            buildString {
                appendLine("Autobahn verdicts over ${all.size} cases")
                appendLine("  behavior:      " + all.groupingBy { it.behavior }.eachCount().toSortedMap())
                appendLine("  behaviorClose: " + all.groupingBy { it.behaviorClose }.eachCount().toSortedMap())
                all.filter { it.unimplemented }.forEach {
                    appendLine(
                        "  ${it.line()} (the fuzzingserver says this client does not implement the feature the case tests; not a failure)",
                    )
                }
                all.filter { it.fails }.forEach { appendLine("  FAILED ${it.line()}") }
            }
    }
}

/** The smallest JSON reader that reads the report index: objects, arrays, strings, numbers, true/false/null. */
private class JsonValue private constructor(
    private val s: String,
) {
    private var i = 0

    private fun ws() {
        while (i < s.length && s[i].isWhitespace()) i++
    }

    private fun value(): Any? {
        ws()
        return when (val c = s[i]) {
            '{' -> {
                i++
                val m = LinkedHashMap<String, Any?>()
                ws()
                if (s[i] == '}') {
                    i++
                } else {
                    do {
                        ws()
                        val k = str()
                        ws()
                        i++ // ':'
                        m[k] = value()
                        ws()
                    } while (s[i++] == ',')
                }
                m
            }
            '[' -> {
                i++
                val l = ArrayList<Any?>()
                ws()
                if (s[i] == ']') {
                    i++
                } else {
                    do {
                        l += value()
                        ws()
                    } while (s[i++] == ',')
                }
                l
            }
            '"' -> str()
            else -> {
                val start = i
                while (i < s.length && s[i] !in ",}] \n\r\t") i++
                s.substring(start, i).also { check(it.isNotEmpty()) { "unexpected '$c' at $start" } }
            }
        }
    }

    private fun str(): String {
        i++ // opening quote
        val b = StringBuilder()
        while (s[i] != '"') {
            if (s[i] == '\\') {
                i++
                when (s[i]) {
                    'n' -> b.append('\n')
                    't' -> b.append('\t')
                    'r' -> b.append('\r')
                    'u' -> {
                        b.append(s.substring(i + 1, i + 5).toInt(16).toChar())
                        i += 4
                    }
                    else -> b.append(s[i])
                }
            } else {
                b.append(s[i])
            }
            i++
        }
        i++
        return b.toString()
    }

    companion object {
        fun parse(text: String): Any? = JsonValue(text).value()
    }
}
