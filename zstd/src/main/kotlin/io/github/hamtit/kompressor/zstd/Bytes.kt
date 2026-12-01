package io.github.hamtit.kompressor.zstd

import java.lang.invoke.MethodHandles
import java.lang.invoke.VarHandle
import java.nio.ByteOrder

// byteArrayViewVarHandle is available on JVM 9+ and Android API 33+; fall back to byte shifts on API 31-32.
private val INT_LE: VarHandle? = try {
    MethodHandles.byteArrayViewVarHandle(IntArray::class.java, ByteOrder.LITTLE_ENDIAN)
} catch (_: Throwable) {
    null
}

private val LONG_LE: VarHandle? = try {
    MethodHandles.byteArrayViewVarHandle(LongArray::class.java, ByteOrder.LITTLE_ENDIAN)
} catch (_: Throwable) {
    null
}

internal fun readIntLE(b: ByteArray, p: Int): Int {
    val vh = INT_LE
    if (vh != null) return vh.get(b, p) as Int
    return (b[p].toInt() and 0xFF) or
        ((b[p + 1].toInt() and 0xFF) shl 8) or
        ((b[p + 2].toInt() and 0xFF) shl 16) or
        (b[p + 3].toInt() shl 24)
}

internal fun readLongLE(b: ByteArray, p: Int): Long {
    val vh = LONG_LE
    if (vh != null) return vh.get(b, p) as Long
    return (readIntLE(b, p).toLong() and 0xFFFFFFFFL) or (readIntLE(b, p + 4).toLong() shl 32)
}

internal fun writeLongLE(b: ByteArray, p: Int, v: Long) {
    val vh = LONG_LE
    if (vh != null) {
        vh.set(b, p, v)
        return
    }
    b[p] = v.toByte()
    b[p + 1] = (v ushr 8).toByte()
    b[p + 2] = (v ushr 16).toByte()
    b[p + 3] = (v ushr 24).toByte()
    b[p + 4] = (v ushr 32).toByte()
    b[p + 5] = (v ushr 40).toByte()
    b[p + 6] = (v ushr 48).toByte()
    b[p + 7] = (v ushr 56).toByte()
}

/** Index of the highest set bit of a positive value. */
internal fun highBit(v: Int): Int = 31 - Integer.numberOfLeadingZeros(v)
