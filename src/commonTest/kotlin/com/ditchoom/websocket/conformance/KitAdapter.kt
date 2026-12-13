package com.ditchoom.websocket.conformance

/*
 * The thin local adapter for the generic conformance kit.
 *
 * Socket's `sans-io-testkit` (branch a6/conformance-kit) is going to publish the generic half: `CaseId`, the ledger
 * types, the `Replay` line and `ConformanceTable`, whose split loop runs every row at every split. Until it is
 * published, this file holds the same names and shapes (DESIGN.md section 4 and 6.3), and nothing else in this package
 * names a type that is not here or in the Autobahn files.
 *
 * When the kit lands: delete this file; `AutobahnRow` becomes the kit's row (its `CaseId.Autobahn` carries
 * [AutobahnId]); `AutobahnRunner.plansFor` and the loop in `AutobahnConformanceTest` are replaced by
 * `ConformanceTable`'s split engine; `AutobahnLedger` is checked by the kit's coverage check. The rows, the ledger
 * entries and the pinned case list stay here, next to the carrier.
 */

/** The external case a row stands for. */
internal sealed interface CaseId {
    val text: String

    data class Autobahn(
        val id: AutobahnId,
    ) : CaseId {
        override val text: String get() = "Autobahn(${id.text})"
    }
}

/** Why a case the suite runs has no in-process row. Typed, so the ledger says what is left to the external run. */
internal sealed interface ExternalReason {
    /** The verdict depends on wall-clock delivery by a real TCP stack, which the in-process model replaces by order. */
    data object RealTcpTiming : ExternalReason

    /** The case measures time or throughput. */
    data object Performance : ExternalReason

    /** The case needs a peer implementation the in-process script cannot be (a real server's extension offer). */
    data object PeerImplementation : ExternalReason
}

/** How a case's verdict is judged in process. */
internal enum class VerdictClass {
    /** Autobahn's OK or NON-STRICT: events and close are checked. */
    Checked,

    /** Autobahn's INFORMATIONAL: the spec leaves the outcome open; the run must complete cleanly, nothing is asserted. */
    Informational,
}

/** Where one external case is checked. */
internal sealed interface LedgerEntry {
    data class InProcess(
        val case: CaseId,
        val verdict: VerdictClass,
    ) : LedgerEntry

    data class ExternalOnly(
        val reason: ExternalReason,
    ) : LedgerEntry
}

/** The paste-ready line a failing row prints: reruns exactly that row at exactly that split. */
internal class Replay(
    val case: CaseId,
    val plan: Plan,
) {
    override fun toString(): String = "Replay(${case.text}, plan = $plan)"
}
