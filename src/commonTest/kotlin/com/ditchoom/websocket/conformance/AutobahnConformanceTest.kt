package com.ditchoom.websocket.conformance

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.TimeSource

/**
 * Autobahn|Testsuite sections 1-7 and 10 over the WebSocket carrier, in process: every case is a row of
 * [autobahnRows] (the testsuite's own frames and expectations), run against a fresh [com.ditchoom.websocket.WsCarrier]
 * at every byte split of its wire (rows up to 4 KiB: every offset, plus byte by byte, whole and frame by frame; larger
 * rows: whole, frame by frame and seeded offsets) and judged by Autobahn's own criteria. A failing row prints its
 * `Replay(...)` line; every failing row of a section is reported at once.
 */
class AutobahnConformanceTest {
    @Test
    fun section1Framing() = section(1)

    @Test
    fun section2PingPong() = section(2)

    @Test
    fun section3ReservedBits() = section(3)

    @Test
    fun section4Opcodes() = section(4)

    @Test
    fun section5Fragmentation() = section(5)

    @Test
    fun section6Utf8() = section(6)

    @Test
    fun section7Close() = section(7)

    @Test
    fun section10Misc() = section(10)

    @Test
    fun theLedgerMapsEveryCaseOfTheTestsuite() {
        assertEquals(247, autobahnPinned.size)
        assertEquals(autobahnPinned.size, autobahnPinned.toSet().size, "a case listed twice")
        val unmapped = autobahnPinned.filter { it !in autobahnLedger }
        assertTrue(unmapped.isEmpty(), "cases with neither a row nor an external reason (or both): ${unmapped.map { it.text }}")
        val unknown = autobahnRows.map { it.id }.filter { it !in autobahnPinned }
        assertTrue(unknown.isEmpty(), "rows for cases the testsuite does not have: ${unknown.map { it.text }}")
        assertEquals(autobahnRows.size, autobahnRows.map { it.id }.toSet().size, "a row written twice")
    }

    @Test
    fun thePinnedListAgreesWithAutobahnsOwnCaseNumbers() {
        for ((text, number) in autobahnAnchors) {
            assertEquals(number, autobahnPinned.indexOf(AutobahnId.of(text)) + 1, "case number of $text")
        }
        // section 9 (54 cases) sits between 7.13.2 and 10.1.1
        assertEquals(246, autobahnPinned.indexOf(AutobahnId.of("7.13.2")) + 1)
        assertEquals(301, autobahnPinned.indexOf(AutobahnId.of("10.1.1")) + 1 + 54)
    }

    @Test
    fun aRowThatIsWrongGoesRed() {
        val real = autobahnRows.first { it.id == AutobahnId.of("1.1.2") }
        // the echo expected one octet short: the judge must see the difference
        val shortEcho =
            AutobahnRow(
                real.id,
                real.what,
                real.steps,
                real.tail,
                real.autoClose,
                Expect(listOf(Ev.Msg(false, Bytes(ByteArray(124) { '*'.code.toByte() }))), emptyList(), real.expect.close),
            )
        assertTrue(judge(shortEcho, runRow(shortEcho, Plan.Whole)) is Behavior.Failed)
        // the close code expected is not the one the client answers with
        val wrongCode = autobahnRows.first { it.id == AutobahnId.of("3.1") }
        val other =
            AutobahnRow(
                wrongCode.id,
                wrongCode.what,
                wrongCode.steps,
                wrongCode.tail,
                wrongCode.autoClose,
                Expect(emptyList(), emptyList(), CloseExpect.Required(false, listOf(1007), false)),
            )
        assertTrue(judge(other, runRow(other, Plan.Whole)) is Behavior.Failed)
        // and the real rows are green
        assertEquals(Behavior.Ok, judge(real, runRow(real, Plan.Whole)))
    }

    private fun section(number: Int) {
        val rows = autobahnRows.filter { it.id.parts.first() == number }
        assertTrue(rows.isNotEmpty(), "no rows for section $number")
        val started = TimeSource.Monotonic.markNow()
        val failures = ArrayList<String>()
        var runs = 0
        var nonStrict = 0
        for (row in rows) {
            for (plan in plansFor(row, SEEDED_SPLITS)) {
                runs++
                val line = Replay(CaseId.Autobahn(row.id), plan)
                val behavior =
                    try {
                        judge(row, runRow(row, plan))
                    } catch (e: Throwable) {
                        failures += "$line threw $e"
                        continue
                    }
                when (behavior) {
                    is Behavior.Failed -> failures += "$line ${behavior.why}"
                    Behavior.NonStrict -> nonStrict++
                    Behavior.Ok, Behavior.Informational -> Unit
                }
            }
        }
        println("Autobahn section $number: ${rows.size} rows, $runs runs, $nonStrict non-strict, ${started.elapsedNow()}")
        assertTrue(failures.isEmpty(), "${failures.size} of $runs runs failed:\n" + failures.take(40).joinToString("\n"))
    }

    private companion object {
        const val SEEDED_SPLITS = 64
    }
}
