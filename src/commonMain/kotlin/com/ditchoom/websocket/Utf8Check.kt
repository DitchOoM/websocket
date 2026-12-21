@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.websocket

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.Utf8Progress
import com.ditchoom.buffer.Utf8Window

/**
 * Resumable UTF-8 validation (RFC 3629; RFC 6455 §8.1 requires it of every text message, §5.6 names the type): bytes are
 * checked in place as each piece arrives, across frames and inflate chunks, so invalid text fails at the piece that holds the
 * first bad byte (Autobahn 6.4 fail-fast) and nothing is decoded. Rejects overlongs, surrogates and code points past U+10FFFF.
 * The check is the buffer library's [Utf8Window.validate]; a code point split across pieces is carried as its [Utf8Progress.Valid]
 * state, one of a fixed set of shared instances. No allocation.
 */
internal class Utf8Check {
    private var state: Utf8Progress.Valid = Utf8Progress.Valid.Start

    /** Whether no sequence is open: a message may end here. */
    val atBoundary: Boolean get() = state.isBoundary

    fun reset() {
        state = Utf8Progress.Valid.Start
    }

    /** Checks `[from, to)` of [bytes] (absolute indices; position and limit untouched). False at the piece with the first bad byte. */
    fun check(
        bytes: ReadBuffer,
        from: Int,
        to: Int,
    ): Boolean =
        when (val progress = Utf8Window.validate(bytes, from, to - from, state)) {
            is Utf8Progress.Valid -> {
                state = progress
                true
            }
            is Utf8Progress.Malformed -> false
        }
}
