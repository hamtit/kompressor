package io.github.hamtit.kompressor.zstd

internal fun readIntLE(b: ByteArray, p: Int): Int =
    (b[p].toInt() and 0xFF) or
        ((b[p + 1].toInt() and 0xFF) shl 8) or
        ((b[p + 2].toInt() and 0xFF) shl 16) or
        (b[p + 3].toInt() shl 24)

internal fun readLongLE(b: ByteArray, p: Int): Long =
    (readIntLE(b, p).toLong() and 0xFFFFFFFFL) or (readIntLE(b, p + 4).toLong() shl 32)

/** Index of the highest set bit of a positive value. */
internal fun highBit(v: Int): Int = 31 - Integer.numberOfLeadingZeros(v)
