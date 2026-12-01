package io.github.hamtit.kompressor.zstd

/**
 * Reads a zstd backward bit stream (RFC 8878, 4.1): the stream is read from its last byte towards its
 * first, the highest set bit of the last byte marks the start, and each field is read from the most
 * significant remaining bits.
 *
 * Bits are kept in a 64-bit container, the last 8 bytes not yet fully consumed. Reading past the start
 * of the stream yields zero bits and is reported by [overflowed]; callers check [finished] at the end.
 */
internal class BackwardBitReader {
    private var buf: ByteArray = EMPTY
    private var start = 0
    private var ptr = 0
    private var container = 0L

    /** Number of bits of [container] already consumed, counted from its most significant bit. */
    private var consumed = 0

    fun init(b: ByteArray, from: Int, to: Int) {
        val size = to - from
        if (size <= 0) corrupted("empty bit stream")
        val last = b[to - 1].toInt() and 0xFF
        if (last == 0) corrupted("bit stream without end mark")
        buf = b
        start = from
        if (size >= 8) {
            ptr = to - 8
            container = readLongLE(b, ptr)
            consumed = 8 - highBit(last)
        } else {
            ptr = from
            var c = 0L
            for (i in 0 until size) c = c or ((b[from + i].toLong() and 0xFF) shl (8 * i))
            container = c
            consumed = 8 - highBit(last) + (8 - size) * 8
        }
    }

    /** The next [n] bits (0..56) without consuming them. Bits beyond the start of the stream read as 0. */
    fun peek(n: Int): Int {
        val c = consumed
        if (c >= 64) return 0
        return (((container shl c) ushr 1) ushr (63 - n)).toInt()
    }

    fun skip(n: Int) {
        consumed += n
    }

    fun read(n: Int): Int {
        val v = peek(n)
        consumed += n
        return v
    }

    /** Refills the container so that at least 57 bits are available, unless the stream start is reached. */
    fun reload() {
        val c = consumed
        if (c > 64) return
        if (ptr >= start + 8) {
            ptr -= c ushr 3
            consumed = c and 7
            container = readLongLE(buf, ptr)
            return
        }
        if (ptr == start) return
        var nbBytes = c ushr 3
        if (ptr - nbBytes < start) nbBytes = ptr - start
        ptr -= nbBytes
        consumed = c - nbBytes * 8
        container = readLongLE(buf, ptr)
    }

    /** True when more bits were read than the stream holds. */
    fun overflowed(): Boolean = consumed > 64

    /** True when exactly all bits of the stream were read. */
    fun finished(): Boolean = ptr == start && consumed == 64

    private companion object {
        val EMPTY = ByteArray(0)
    }
}
