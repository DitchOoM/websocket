package com.ditchoom.websocket.conformance

import com.ditchoom.sansio.testkit.conformance.Case
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.LedgerSuite
import com.ditchoom.sansio.testkit.conformance.Split
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/*
 * Autobahn|Testsuite over the WebSocket carrier, in process. Every section is a kit `ConformanceTable`: each row (the
 * testsuite's own frames and expectations) runs against a fresh `WsCarrier` at every split of its wire, judged by
 * Autobahn's own criteria. A failing row prints its `Replay(...)` line; every failing row of a section is reported at once.
 */
internal class Autobahn1Test : AutobahnTable("autobahn-1", sectionRows(1))

internal class Autobahn2Test : AutobahnTable("autobahn-2", sectionRows(2))

internal class Autobahn3Test : AutobahnTable("autobahn-3", sectionRows(3))

internal class Autobahn4Test : AutobahnTable("autobahn-4", sectionRows(4))

internal class Autobahn5Test : AutobahnTable("autobahn-5", sectionRows(5))

internal class Autobahn6Test : AutobahnTable("autobahn-6", sectionRows(6))

internal class Autobahn7Test : AutobahnTable("autobahn-7", sectionRows(7))

internal class Autobahn10Test : AutobahnTable("autobahn-10", sectionRows(10))

internal class Autobahn1FramedTest : AutobahnTable("autobahn-1", sectionRows(1), framed = true)

internal class Autobahn2FramedTest : AutobahnTable("autobahn-2", sectionRows(2), framed = true)

internal class Autobahn3FramedTest : AutobahnTable("autobahn-3", sectionRows(3), framed = true)

internal class Autobahn4FramedTest : AutobahnTable("autobahn-4", sectionRows(4), framed = true)

internal class Autobahn5FramedTest : AutobahnTable("autobahn-5", sectionRows(5), framed = true)

internal class Autobahn6FramedTest : AutobahnTable("autobahn-6", sectionRows(6), framed = true)

internal class Autobahn7FramedTest : AutobahnTable("autobahn-7", sectionRows(7), framed = true)

internal class Autobahn10FramedTest : AutobahnTable("autobahn-10", sectionRows(10), framed = true)

/** The kit's coverage check: the pinned case list is accounted for exactly, and every in-process entry names a live row. */
internal class AutobahnLedgerTest : LedgerSuite() {
    override val ledger get() = autobahnLedger
    override val tables: List<ConformanceTable<*>> get() = autobahnTables

    @Test
    fun thePinnedListIsAsLongAsAutobahnsAndAgreesWithItsCaseNumbers() {
        assertEquals(autobahnPinned.size, autobahnPinned.toSet().size, "a case listed twice")
        for ((text, number) in autobahnAnchors) {
            assertEquals(number, autobahnPinned.indexOf(AutobahnId.of(text)) + 1, "case number of $text")
        }
        assertEquals(autobahnRows.size, autobahnRows.map { it.id }.toSet().size, "a row written twice")
        val unknown = autobahnRows.map { it.id }.filter { it !in autobahnPinned }
        assertTrue(unknown.isEmpty(), "rows for cases the testsuite does not have: ${unknown.map { it.text }}")
    }

    /** The judge can go red: a wrong echo, a wrong close code and a client that does not fail the connection each fail. */
    @Test
    fun aRowThatIsWrongGoesRed() {
        fun verdict(row: AutobahnRow): Verdict {
            val table = tableOf("wrong", listOf(row))
            val case: Case<Verdict> = table.cases.single()
            return table.observe(case, case.script.played(Split.Whole))
        }
        val real = autobahnRows.first { it.id == AutobahnId.of("1.1.2") }
        assertEquals(Verdict.Passes, verdict(real))
        val shortEcho =
            AutobahnRow(
                real.id,
                real.what,
                real.steps,
                real.tail,
                real.autoClose,
                Expect(listOf(Ev.Msg(false, Bytes(ByteArray(124) { '*'.code.toByte() }))), emptyList(), real.expect.close),
            )
        assertTrue(verdict(shortEcho) is Verdict.Fails)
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
        assertTrue(verdict(other) is Verdict.Fails)
    }
}
