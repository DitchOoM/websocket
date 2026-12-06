package com.ditchoom.websocket.carrier

import com.ditchoom.buffer.ReadBuffer

/**
 * Resumable UTF-8 validation (RFC 3629): bytes are checked as they arrive, across frames and inflate chunks, so invalid
 * text fails at the first bad byte (RFC 6455 §8.1, Autobahn 6.4 fail-fast) and nothing is decoded. Rejects overlongs,
 * surrogates and code points past U+10FFFF. No allocation.
 */
internal class Utf8Check {
    /** Continuation bytes still owed by the sequence in progress. */
    private var need = 0

    /** The range the next continuation byte must fall in (narrower right after E0, ED, F0, F4). */
    private var lo = 0x80
    private var hi = 0xBF

    /** Whether no sequence is open: a message may end here. */
    val atBoundary: Boolean get() = need == 0

    fun reset() {
        need = 0
        lo = 0x80
        hi = 0xBF
    }

    /** Checks `[from, to)` of [bytes] (absolute indices; position and limit untouched). False at the first bad byte. */
    fun check(
        bytes: ReadBuffer,
        from: Int,
        to: Int,
    ): Boolean {
        var i = from
        while (i < to) {
            if (need == 0) {
                // ASCII runs, eight at a time.
                while (i + 8 <= to && bytes.getLong(i) and ASCII_MASK == 0L) i += 8
                if (i == to) return true
                val b = bytes[i].toInt() and 0xFF
                i++
                if (b < 0x80) continue
                when (b) {
                    in 0xC2..0xDF -> open(1, 0x80, 0xBF)
                    0xE0 -> open(2, 0xA0, 0xBF)
                    in 0xE1..0xEC, 0xEE, 0xEF -> open(2, 0x80, 0xBF)
                    0xED -> open(2, 0x80, 0x9F)
                    0xF0 -> open(3, 0x90, 0xBF)
                    in 0xF1..0xF3 -> open(3, 0x80, 0xBF)
                    0xF4 -> open(3, 0x80, 0x8F)
                    else -> return false
                }
            } else {
                val b = bytes[i].toInt() and 0xFF
                i++
                if (b < lo || b > hi) return false
                need--
                lo = 0x80
                hi = 0xBF
            }
        }
        return true
    }

    private fun open(
        continuations: Int,
        low: Int,
        high: Int,
    ) {
        need = continuations
        lo = low
        hi = high
    }

    private companion object {
        const val ASCII_MASK: Long = -0x7f7f7f7f7f7f7f80L // 0x8080808080808080
    }
}
