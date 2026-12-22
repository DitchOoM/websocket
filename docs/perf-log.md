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

## 2026-12-21: direct memory over the Autobahn client suite (JVM, native wstest server)

Memory: `AutobahnClientTest` samples `BufferPoolMXBean("direct")` every 2 ms while a case runs; `AUTOBAHN_AUDIT=1` tracks every buffer the connection
takes from the injected factory by allocation site; `AUTOBAHN_JVM_ARGS=-XX:MaxDirectMemorySize=<n>m`, `AUTOBAHN_COMPRESSION=off`, `AUTOBAHN_QUIET=1`.
All 517 cases at a 64 MiB limit with permessage-deflate: passes. High-water mark by case group (MiB): 1: 3, 2: 3, 3: 4, 4: 4, 5: 6, 6: 15, 7: 17, 9: 60
(large messages; falls back to 20 after a collection), 10: 21, 12: 27, 13: 35. Cases 1-300 with deflate pass at a limit of 8 MiB and of 4 MiB
(plateau 3.5 MiB). Groups 9 (cases 247-301, up to 16 MiB messages) pass at 40 MiB with and without deflate and fail at 24 MiB, where the single
16 MiB `Inbox.appendHeld` growth cannot fit beside the 8 MiB buffer it replaces: the need follows the size of the largest message. Groups 12-13
(cases 302-517, deflate) pass at 24 MiB. Buffers taken from the injected factory: 0 outstanding after every case (audit).
What grows with the number of connections is the direct-memory total between cases, about 52 KiB a connection (1.4 MiB at case 1, 8.7 MiB at case 100, 34 MiB
at case 517 with no limit); under a limit it stops at the limit and nothing fails, so it is memory the JDK reclaims at a collection, not memory still held
(it is not buffers of the injected factory: the audit lists none). Not measured: which allocation that is (the JDK's thread-local temporary buffers or the
transport's own slabs are the candidates), and the old client. A direct-memory limit with no collection to trigger (a pool that is never collected) would turn it
into an out-of-memory error, the failure reported from alien for the old client is of that kind; not reproduced here.
Rig: Apple M5 Ultra (Studio), JDK 25, socket a10 snapshot 5.0.0-a10-SNAPSHOT, buffer 7.0.0-alpha09.

## 2026-12-21: text decodes with the buffer library's `Utf8Checked` proof instead of validating a second time (buffer 7.0.0-alpha09)

Perf: the String decode of a checked text message, `revalidate` (strict read, the bytes validated again) -> `proof` (`readText(proof)`, nothing
validated), medians of 15 rounds (5 JVMs x 3), ns per message including the one in-place check both pay; the range in brackets:
ascii 128 B 26 [23-52] -> 24 [22-48], 4 KiB 269 [224-577] -> 271 [211-479], 64 KiB 4077 [3273-7133] -> 4112 [3278-6520];
mixed 128 B 156 [146-283] -> 154 [143-342], 4 KiB 4625 [4328-14808] -> 4485 [4237-7415], 64 KiB 70640 [66981-106210] -> 69796 [65923-97783];
cjk 128 B 168 [154-289] -> 148 [140-216], 4 KiB 4215 [4017-6492] -> 3925 [3693-6507], 64 KiB 68664 [63587-116466] -> 62331 [57654-108401].
Every cell is *noise* by the rule above (the ranges overlap). The direction is stable only for CJK (-7 to -12% median, -8 to -9% at the
least of the 15 rounds); ASCII and mixed show no gain, because the platform decoder is already near the cost of the check there.
Allocation per message is identical in both cells (the String and the copy the decode makes): 168 / 4136 / 65576 B ascii, 360 / 9624 /
152984 B mixed, 192 / 4160 / 65600 B cjk. The carrier's own gates (`WsAllocationGateTest`: strict text, text split inside a character,
64 KiB of CJK, tolerated) stay at 0.0 B per message.
Rig: Apple M5 Ultra (shared with other agents' builds, hence the wide upper ranges), JDK 25, one thread, 18 cells interleaved in each JVM,
1 s a cell after 2000 warm-up calls; `WsTextDecodeMicro` (jvmTest, runs only when `WSB_OUT` is set). Not measured: the full carrier
read path with a decode (`WsFrameReadMicro` does not decode), JS and native, text under permessage-deflate. The safety is the point of the
type, not the speed: a decode without validation happens only for bytes a proof of exactly that length covers.

## 2026-12-14: the carrier reads `checksText` once per text frame (PeerPolicy tolerance)

Perf: binary 64 B 42.6 -> 42.6 ns, binary 64 KiB 781 -> 775 ns, text 64 B (strict) 77.4 -> 76.7 ns, text 64 KiB (strict) 36.0 -> 35.9 us
(the new field read); within noise on every strict cell (each new range lies inside the old one). Tolerated text, which skips the UTF-8 check:
64 B 76.5 -> 42.7 ns, 64 KiB 36.6 us -> 766 ns, so a tolerated text frame costs what a binary one does; clear (ranges do not overlap).
Medians of 15 rounds (5 JVMs x 3); ranges: strict text 64 B old 75.7-83.4 new 75.5-83.0; strict binary 64 KiB old 760-992 new 759-850.
Rig: Apple M5 Ultra, JDK 25, loopback-free (no sockets), the carrier driven by the sans-io MachineHarness; old = the same tree with
`WsCarrier.kt` from the parent commit (no `checksText`), new = 89a8675 plus this benchmark. Not measured: compressed frames, other targets
(the check is common code; one field read).
