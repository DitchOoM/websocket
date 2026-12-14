# Performance log

What was tried for speed and memory, what it measured, and what became of it, newest first. Rejected ideas stay.

**How to add to it.** A commit that changes speed or memory carries its numbers in its message, and one entry here:

    Perf: <case> <old> -> <new> (<change>), ...; <clear | within noise>
    Rig: <machine class, JDK, rounds>; base <sha>, new <sha>

A change is *clear* when the old and new rounds' ranges do not overlap; otherwise it is *noise*. Negative results are entries too.
Say what was not measured. No host names or addresses.

`WsFrameReadMicro` (jvmTest, runs only when `WSB_OUT` is set) feeds one server frame to the carrier and offers the message in place:
small (64 B) and large (64 KiB), text and binary, UTF-8 check on and skipped; ns per message, one thread, the cells interleaved inside a
JVM. The A/B alternates one JVM of each side, five pairs, three rounds of 1 s a cell after warm-up.

## 2026-12-14: the carrier reads `checksText` once per text frame (PeerPolicy tolerance)

Perf: binary 64 B 42.6 -> 42.6 ns, binary 64 KiB 781 -> 775 ns, text 64 B (strict) 77.4 -> 76.7 ns, text 64 KiB (strict) 36.0 -> 35.9 us
(the new field read); within noise on every strict cell (each new range lies inside the old one). Tolerated text, which skips the UTF-8 check:
64 B 76.5 -> 42.7 ns, 64 KiB 36.6 us -> 766 ns, so a tolerated text frame costs what a binary one does; clear (ranges do not overlap).
Medians of 15 rounds (5 JVMs x 3); ranges: strict text 64 B old 75.7-83.4 new 75.5-83.0; strict binary 64 KiB old 760-992 new 759-850.
Rig: Apple M5 Ultra, JDK 25, loopback-free (no sockets), the carrier driven by the sans-io MachineHarness; old = the same tree with
`WsCarrier.kt` from the parent commit (no `checksText`), new = 89a8675 plus this benchmark. Not measured: compressed frames, other targets
(the check is common code; one field read).
