package com.ditchoom.websocket.carrier

import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.call.Received
import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.IoTuning
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.sansio.transport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The Autobahn fuzzingserver's client suite against this carrier: every case echoed, then the server writes its report
 * (per-case verdicts and durations) under [AGENT]. Runs only with `-PintegrationTests` and a fuzzingserver at
 * `AUTOBAHN_HOST:9001`; `AUTOBAHN_CASES=first-last` runs a range; `AUTOBAHN_TAKEOVER=reset` offers no context takeover
 * both ways (the old client's default) instead of [PerMessageDeflate.Default]'s kept windows.
 */
class AutobahnClientTest {
    private val host = System.getenv("AUTOBAHN_HOST") ?: "::1"
    private val agent = System.getenv("AUTOBAHN_AGENT") ?: AGENT
    private val transport = ClientSocket.transport(9001, host, TransportConfig(io = IoTuning(tcpNoDelay = true)))
    private val compression =
        when (System.getenv("AUTOBAHN_TAKEOVER")) {
            "reset" -> PerMessageDeflate.Default.withClient(Takeover.Reset).withServer(Takeover.Reset)
            else -> PerMessageDeflate.Default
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
                    when (val r = ws.receive { it.text() }) {
                        is Received.Value -> r.value.trim().toInt()
                        is Received.Ended -> error("no case count: ${r.end}")
                    }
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
                            WsCodes.Standard,
                            Limits.Default,
                        ) { ws -> ws.receiveEach { m -> ws.send(m.bytes, m.kind) } }
                    }
                val ms = (System.nanoTime() - started) / 1_000_000
                if (end == null) stuck += case
                println("case $case: ${end ?: "TIMED OUT"} in $ms ms")
            }
            WebSocket.connect(transport, request("/updateReports?agent=$agent")) { ws -> ws.receiveEach { } }
            assertTrue(stuck.isEmpty(), "cases that never ended: $stuck")
        }
    }

    private companion object {
        const val AGENT = "SansIoJVM"
        val CASE_LIMIT = 120.seconds
    }
}
