package com.ditchoom.websocket.conformance

/**
 * The case list of Autobahn|Testsuite 0.8.2 for sections 1-7 and 10, in the testsuite's own order (`case/__init__.py`),
 * written as the sizes of its groups so it does not depend on the rows it is checked against. 247 cases; with the 54 of
 * section 9 between them, section 10 is case 301 of the 517 the fuzzingserver runs (a client suite's `getCaseCount`).
 */
internal val autobahnPinned: List<AutobahnId> =
    buildList {
        fun group(
            prefix: String,
            vararg counts: Int,
        ) {
            counts.forEachIndexed { sub, n -> repeat(n) { add(AutobahnId.of("$prefix${sub + 1}.${it + 1}")) } }
        }
        // 1.1 text and 1.2 binary messages: payloads of 0, 125, 126, 127, 128, 65535, 65536 and 65536 in chops of 997
        group("1.", 8, 8)
        repeat(11) { add(AutobahnId.of("2.${it + 1}")) }
        repeat(7) { add(AutobahnId.of("3.${it + 1}")) }
        group("4.", 5, 5)
        repeat(20) { add(AutobahnId.of("5.${it + 1}")) }
        // 6.1-6.4 by hand, then the testsuite's UTF-8 sequence table: 6.5 to 6.23
        group("6.", 3, 4, 2, 4, 5, 11, 4, 2, 4, 3, 5, 8, 5, 10, 1, 3, 5, 5, 5, 7, 8, 34, 7)
        group("7.", 6, 0, 6, 0, 1, 0, 13, 0, 9, 0, 0, 0, 2)
        add(AutobahnId.of("10.1.1"))
    }

/** Autobahn's own case number of the first case of each of these, as the old AutobahnCase*Tests ranges give them. */
internal val autobahnAnchors: Map<String, Int> =
    mapOf(
        "1.1.1" to 1,
        "2.1" to 17,
        "3.1" to 28,
        "3.7" to 34,
        "6.1.1" to 65,
        "6.2.1" to 68,
        "6.3.1" to 72,
        "6.5.1" to 78,
        "6.6.2" to 84,
        "6.22.1" to 169,
        "6.23.1" to 203,
        "6.23.7" to 209,
    )

private val externalOnly: Map<AutobahnId, ExternalReason> = emptyMap()

/**
 * Every pinned case, mapped to the row that checks it or the reason it stays with the external run. A case with both or
 * neither is left out, and the ledger test names it.
 */
internal val autobahnLedger: Map<AutobahnId, LedgerEntry> =
    buildMap {
        for (id in autobahnPinned) {
            val row = autobahnRows.firstOrNull { it.id == id }
            val external = externalOnly[id]
            if (row != null && external == null) {
                val verdict = if (row.expect.close is CloseExpect.Informational) VerdictClass.Informational else VerdictClass.Checked
                put(id, LedgerEntry.InProcess(CaseId.Autobahn(id), verdict))
            } else if (row == null && external != null) {
                put(id, LedgerEntry.ExternalOnly(external))
            }
        }
    }
