package io.github.hamtit.kompressor.zstd

/** Streaming XXH64 (seed 0), used for the optional content checksum of a frame. */
internal class XxHash64 {
    private var v1 = 0L
    private var v2 = 0L
    private var v3 = 0L
    private var v4 = 0L
    private var total = 0L
    private val pending = ByteArray(32)
    private var pendingSize = 0

    init {
        reset()
    }

    fun reset() {
        v1 = P1 + P2
        v2 = P2
        v3 = 0L
        v4 = -P1
        total = 0L
        pendingSize = 0
    }

    fun update(b: ByteArray, off: Int, len: Int) {
        if (len <= 0) return
        total += len
        var p = off
        val end = off + len
        if (pendingSize > 0) {
            val n = minOf(32 - pendingSize, len)
            System.arraycopy(b, p, pending, pendingSize, n)
            pendingSize += n
            p += n
            if (pendingSize < 32) return
            stripe(pending, 0)
            pendingSize = 0
        }
        if (end - p >= 32) {
            var a1 = v1
            var a2 = v2
            var a3 = v3
            var a4 = v4
            do {
                a1 = round(a1, readLongLE(b, p))
                a2 = round(a2, readLongLE(b, p + 8))
                a3 = round(a3, readLongLE(b, p + 16))
                a4 = round(a4, readLongLE(b, p + 24))
                p += 32
            } while (end - p >= 32)
            v1 = a1
            v2 = a2
            v3 = a3
            v4 = a4
        }
        if (p < end) {
            System.arraycopy(b, p, pending, 0, end - p)
            pendingSize = end - p
        }
    }

    private fun stripe(b: ByteArray, p: Int) {
        v1 = round(v1, readLongLE(b, p))
        v2 = round(v2, readLongLE(b, p + 8))
        v3 = round(v3, readLongLE(b, p + 16))
        v4 = round(v4, readLongLE(b, p + 24))
    }

    fun digest(): Long {
        var h: Long
        if (total >= 32) {
            h = java.lang.Long.rotateLeft(v1, 1) + java.lang.Long.rotateLeft(v2, 7) +
                java.lang.Long.rotateLeft(v3, 12) + java.lang.Long.rotateLeft(v4, 18)
            h = merge(h, v1)
            h = merge(h, v2)
            h = merge(h, v3)
            h = merge(h, v4)
        } else {
            h = P5
        }
        h += total
        var p = 0
        val end = pendingSize
        while (end - p >= 8) {
            h = h xor round(0, readLongLE(pending, p))
            h = java.lang.Long.rotateLeft(h, 27) * P1 + P4
            p += 8
        }
        if (end - p >= 4) {
            h = h xor ((readIntLE(pending, p).toLong() and 0xFFFFFFFFL) * P1)
            h = java.lang.Long.rotateLeft(h, 23) * P2 + P3
            p += 4
        }
        while (p < end) {
            h = h xor ((pending[p].toLong() and 0xFF) * P5)
            h = java.lang.Long.rotateLeft(h, 11) * P1
            p++
        }
        h = h xor (h ushr 33)
        h *= P2
        h = h xor (h ushr 29)
        h *= P3
        h = h xor (h ushr 32)
        return h
    }

    private companion object {
        const val P1 = -7046029288634856825L // 0x9E3779B185EBCA87
        const val P2 = -4417276706812531889L // 0xC2B2AE3D27D4EB4F
        const val P3 = 1609587929392839161L // 0x165667B19E3779F9
        const val P4 = -8796714831421723037L // 0x85EBCA77C2B2AE63
        const val P5 = 2870177450012600261L // 0x27D4EB2F165667C5

        fun round(acc: Long, input: Long): Long = java.lang.Long.rotateLeft(acc + input * P2, 31) * P1

        fun merge(acc: Long, v: Long): Long = (acc xor round(0, v)) * P1 + P4
    }
}
