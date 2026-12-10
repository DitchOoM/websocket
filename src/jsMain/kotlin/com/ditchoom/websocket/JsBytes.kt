package com.ditchoom.websocket

import com.ditchoom.buffer.JsBuffer
import com.ditchoom.buffer.ReadBuffer
import org.khronos.webgl.Uint8Array

/** [input]'s next [n] bytes as a Uint8Array: a view of its own memory when it is a JsBuffer, else a copy. */
internal fun bytesOf(
    input: ReadBuffer,
    n: Int,
): Uint8Array {
    val own = input as? JsBuffer
    if (own != null) {
        val b = own.buffer
        return Uint8Array(b.buffer, b.byteOffset + input.position(), n)
    }
    val copy = Uint8Array(n)
    val at = input.position()
    for (i in 0 until n) copy.asDynamic()[i] = input[at + i].toInt() and 0xFF
    return copy
}
