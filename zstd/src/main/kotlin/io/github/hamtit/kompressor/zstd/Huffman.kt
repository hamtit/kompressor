package io.github.hamtit.kompressor.zstd

/**
 * A Huffman decoding table for literals (RFC 8878, 4.2). Each of the `1 shl maxBits` entries holds
 * `symbol shl 8 or codeLength`, indexed by the next [maxBits] bits of the stream.
 */
internal class HuffmanTable(val maxBits: Int, val entries: ShortArray) {
    companion object {
        private const val MAX_BITS = 11
        private const val MAX_WEIGHT_LOG = 6

        /** Reads a Huffman tree description from `b[from until to]`, returning the table and the bytes it used. */
        fun read(
            b: ByteArray,
            from: Int,
            to: Int,
            reader: BackwardBitReader,
            scratch: DecoderScratch? = null,
        ): Pair<HuffmanTable, Int> {
            if (from >= to) corrupted("missing Huffman tree description")
            val header = b[from].toInt() and 0xFF
            val weights = scratch?.symbol ?: IntArray(256)
            val numWeights: Int
            val used: Int
            if (header >= 128) {
                numWeights = header - 127
                val bytes = (numWeights + 1) / 2
                if (from + 1 + bytes > to) corrupted("truncated Huffman weights")
                for (i in 0 until numWeights) {
                    val v = b[from + 1 + i / 2].toInt() and 0xFF
                    weights[i] = if (i % 2 == 0) v ushr 4 else v and 15
                }
                used = 1 + bytes
            } else {
                val end = from + 1 + header
                if (header == 0 || end > to) corrupted("truncated Huffman weights")
                val nc = Fse.readCounts(b, from + 1, end, 255, MAX_WEIGHT_LOG, scratch?.counts ?: IntArray(256))
                val fse = Fse.build(nc, scratch)
                val streamStart = from + 1 + nc.bytesRead
                if (streamStart >= end) corrupted("missing Huffman weight stream")
                numWeights = decodeWeights(fse, b, streamStart, end, weights, reader)
                used = 1 + header
            }
            return Pair(build(weights, numWeights, scratch), used)
        }

        private fun decodeWeights(
            fse: FseTable,
            b: ByteArray,
            from: Int,
            to: Int,
            out: IntArray,
            br: BackwardBitReader,
        ): Int {
            br.init(b, from, to)
            val log = fse.accuracyLog
            var s1 = br.read(log)
            var s2 = br.read(log)
            br.reload()
            var n = 0
            while (true) {
                if (n > 253) corrupted("too many Huffman weights")
                out[n++] = fse.symbol[s1]
                s1 = fse.baseline[s1] + br.read(fse.nbBits[s1])
                br.reload()
                if (br.overflowed()) {
                    out[n++] = fse.symbol[s2]
                    break
                }
                if (n > 253) corrupted("too many Huffman weights")
                out[n++] = fse.symbol[s2]
                s2 = fse.baseline[s2] + br.read(fse.nbBits[s2])
                br.reload()
                if (br.overflowed()) {
                    out[n++] = fse.symbol[s1]
                    break
                }
            }
            return n
        }

        private fun build(weights: IntArray, numWeights: Int, scratch: DecoderScratch?): HuffmanTable {
            var sum = 0
            for (i in 0 until numWeights) {
                val w = weights[i]
                if (w > MAX_BITS) corrupted("Huffman weight too large")
                if (w > 0) sum += 1 shl (w - 1)
            }
            if (sum == 0) corrupted("empty Huffman tree")
            val maxBits = highBit(sum) + 1
            if (maxBits > MAX_BITS) corrupted("Huffman code too long")
            val rest = (1 shl maxBits) - sum
            if (rest and (rest - 1) != 0) corrupted("incomplete Huffman tree")
            val numSymbols = numWeights + 1
            weights[numWeights] = highBit(rest) + 1

            val rankStart = scratch?.rankStart ?: IntArray(maxBits + 2)
            rankStart.fill(0, 0, maxBits + 2)
            for (s in 0 until numSymbols) {
                val w = weights[s]
                if (w > 0) rankStart[w + 1] += 1 shl (w - 1)
            }
            for (w in 1..maxBits) rankStart[w + 1] += rankStart[w]
            val entries = ShortArray(1 shl maxBits)
            for (s in 0 until numSymbols) {
                val w = weights[s]
                if (w == 0) continue
                val len = 1 shl (w - 1)
                val p = rankStart[w]
                entries.fill(((s shl 8) or (maxBits + 1 - w)).toShort(), p, p + len)
                rankStart[w] = p + len
            }
            return HuffmanTable(maxBits, entries)
        }
    }

    /** Decodes [count] literals from the backward bit stream `b[from until to]` into `out[outPos...]`. */
    fun decodeStream(b: ByteArray, from: Int, to: Int, out: ByteArray, outPos: Int, count: Int) {
        val size = to - from
        if (size <= 0) corrupted("empty bit stream")
        val lastByte = b[to - 1].toInt() and 0xFF
        if (lastByte == 0) corrupted("bit stream without end mark")
        var ptr: Int
        var container: Long
        var consumed: Int
        if (size >= 8) {
            ptr = to - 8
            container = readLongLE(b, ptr)
            consumed = 8 - highBit(lastByte)
        } else {
            ptr = from
            var c = 0L
            for (i in 0 until size) c = c or ((b[from + i].toLong() and 0xFF) shl (8 * i))
            container = c
            consumed = 8 - highBit(lastByte) + (8 - size) * 8
        }

        val t = entries
        val shift = 64 - maxBits
        var p = outPos
        val end = outPos + count
        // After a reload at least 57 bits are available: 5 symbols of up to 11 bits.
        while (end - p >= 5) {
            if (consumed <= 64) {
                if (ptr >= from + 8) {
                    ptr -= consumed ushr 3
                    consumed = consumed and 7
                    container = readLongLE(b, ptr)
                } else if (ptr > from) {
                    var nb = consumed ushr 3
                    if (ptr - nb < from) nb = ptr - from
                    ptr -= nb
                    consumed -= nb * 8
                    container = readLongLE(b, ptr)
                }
            }
            var e = t[((container shl consumed) ushr shift).toInt()].toInt()
            consumed += e and 0xFF
            out[p] = (e ushr 8).toByte()
            e = t[((container shl consumed) ushr shift).toInt()].toInt()
            consumed += e and 0xFF
            out[p + 1] = (e ushr 8).toByte()
            e = t[((container shl consumed) ushr shift).toInt()].toInt()
            consumed += e and 0xFF
            out[p + 2] = (e ushr 8).toByte()
            e = t[((container shl consumed) ushr shift).toInt()].toInt()
            consumed += e and 0xFF
            out[p + 3] = (e ushr 8).toByte()
            e = t[((container shl consumed) ushr shift).toInt()].toInt()
            consumed += e and 0xFF
            out[p + 4] = (e ushr 8).toByte()
            p += 5
            if (consumed > 64) corrupted("Huffman stream too short")
        }
        if (consumed <= 64) {
            if (ptr >= from + 8) {
                ptr -= consumed ushr 3
                consumed = consumed and 7
                container = readLongLE(b, ptr)
            } else if (ptr > from) {
                var nb = consumed ushr 3
                if (ptr - nb < from) nb = ptr - from
                ptr -= nb
                consumed -= nb * 8
                container = readLongLE(b, ptr)
            }
        }
        while (p < end) {
            val e = t[((container shl consumed) ushr shift).toInt()].toInt()
            consumed += e and 0xFF
            out[p++] = (e ushr 8).toByte()
        }
        if (consumed <= 64) {
            if (ptr >= from + 8) {
                ptr -= consumed ushr 3
                consumed = consumed and 7
            } else if (ptr > from) {
                var nb = consumed ushr 3
                if (ptr - nb < from) nb = ptr - from
                ptr -= nb
                consumed -= nb * 8
            }
        }
        if (ptr != from || consumed != 64) corrupted("Huffman stream size mismatch")
    }

    /** Decodes 4 independent Huffman streams in parallel (interleaved) to hide table-lookup latency. */
    fun decode4Streams(
        b: ByteArray,
        start1: Int,
        start2: Int,
        start3: Int,
        start4: Int,
        end: Int,
        out: ByteArray,
        segment: Int,
        last: Int,
    ) {
        val sz1 = start2 - start1
        val sz2 = start3 - start2
        val sz3 = start4 - start3
        val sz4 = end - start4
        if (sz1 <= 0 || sz2 <= 0 || sz3 <= 0 || sz4 <= 0) corrupted("empty bit stream")
        val lb1 = b[start2 - 1].toInt() and 0xFF
        val lb2 = b[start3 - 1].toInt() and 0xFF
        val lb3 = b[start4 - 1].toInt() and 0xFF
        val lb4 = b[end - 1].toInt() and 0xFF
        if (lb1 == 0 || lb2 == 0 || lb3 == 0 || lb4 == 0) corrupted("bit stream without end mark")

        // Fall back to sequential decoding for very short streams.
        if (sz1 < 8 || sz2 < 8 || sz3 < 8 || sz4 < 8 || last < 5) {
            decodeStream(b, start1, start2, out, 0, segment)
            decodeStream(b, start2, start3, out, segment, segment)
            decodeStream(b, start3, start4, out, 2 * segment, segment)
            decodeStream(b, start4, end, out, 3 * segment, last)
            return
        }

        var ptr1 = start2 - 8
        var ptr2 = start3 - 8
        var ptr3 = start4 - 8
        var ptr4 = end - 8
        var c1 = readLongLE(b, ptr1)
        var c2 = readLongLE(b, ptr2)
        var c3 = readLongLE(b, ptr3)
        var c4 = readLongLE(b, ptr4)
        var n1 = 8 - highBit(lb1)
        var n2 = 8 - highBit(lb2)
        var n3 = 8 - highBit(lb3)
        var n4 = 8 - highBit(lb4)

        val t = entries
        val shift = 64 - maxBits
        var p1 = 0
        var p2 = segment
        var p3 = 2 * segment
        var p4 = 3 * segment
        val end1 = segment
        val end2 = 2 * segment
        val end3 = 3 * segment
        val end4 = 3 * segment + last

        val fast1 = start1 + 8
        val fast2 = start2 + 8
        val fast3 = start3 + 8
        val fast4 = start4 + 8

        while (end4 - p4 >= 5) {
            if (ptr1 >= fast1) {
                ptr1 -= n1 ushr 3; n1 = n1 and 7; c1 = readLongLE(b, ptr1)
            } else if (ptr1 > start1) {
                var nb = n1 ushr 3; if (ptr1 - nb < start1) nb = ptr1 - start1
                ptr1 -= nb; n1 -= nb * 8; c1 = readLongLE(b, ptr1)
            }
            if (ptr2 >= fast2) {
                ptr2 -= n2 ushr 3; n2 = n2 and 7; c2 = readLongLE(b, ptr2)
            } else if (ptr2 > start2) {
                var nb = n2 ushr 3; if (ptr2 - nb < start2) nb = ptr2 - start2
                ptr2 -= nb; n2 -= nb * 8; c2 = readLongLE(b, ptr2)
            }
            if (ptr3 >= fast3) {
                ptr3 -= n3 ushr 3; n3 = n3 and 7; c3 = readLongLE(b, ptr3)
            } else if (ptr3 > start3) {
                var nb = n3 ushr 3; if (ptr3 - nb < start3) nb = ptr3 - start3
                ptr3 -= nb; n3 -= nb * 8; c3 = readLongLE(b, ptr3)
            }
            if (ptr4 >= fast4) {
                ptr4 -= n4 ushr 3; n4 = n4 and 7; c4 = readLongLE(b, ptr4)
            } else if (ptr4 > start4) {
                var nb = n4 ushr 3; if (ptr4 - nb < start4) nb = ptr4 - start4
                ptr4 -= nb; n4 -= nb * 8; c4 = readLongLE(b, ptr4)
            }

            var e = t[((c1 shl n1) ushr shift).toInt()].toInt()
            n1 += e and 0xFF; out[p1] = (e ushr 8).toByte()
            e = t[((c2 shl n2) ushr shift).toInt()].toInt()
            n2 += e and 0xFF; out[p2] = (e ushr 8).toByte()
            e = t[((c3 shl n3) ushr shift).toInt()].toInt()
            n3 += e and 0xFF; out[p3] = (e ushr 8).toByte()
            e = t[((c4 shl n4) ushr shift).toInt()].toInt()
            n4 += e and 0xFF; out[p4] = (e ushr 8).toByte()

            e = t[((c1 shl n1) ushr shift).toInt()].toInt()
            n1 += e and 0xFF; out[p1 + 1] = (e ushr 8).toByte()
            e = t[((c2 shl n2) ushr shift).toInt()].toInt()
            n2 += e and 0xFF; out[p2 + 1] = (e ushr 8).toByte()
            e = t[((c3 shl n3) ushr shift).toInt()].toInt()
            n3 += e and 0xFF; out[p3 + 1] = (e ushr 8).toByte()
            e = t[((c4 shl n4) ushr shift).toInt()].toInt()
            n4 += e and 0xFF; out[p4 + 1] = (e ushr 8).toByte()

            e = t[((c1 shl n1) ushr shift).toInt()].toInt()
            n1 += e and 0xFF; out[p1 + 2] = (e ushr 8).toByte()
            e = t[((c2 shl n2) ushr shift).toInt()].toInt()
            n2 += e and 0xFF; out[p2 + 2] = (e ushr 8).toByte()
            e = t[((c3 shl n3) ushr shift).toInt()].toInt()
            n3 += e and 0xFF; out[p3 + 2] = (e ushr 8).toByte()
            e = t[((c4 shl n4) ushr shift).toInt()].toInt()
            n4 += e and 0xFF; out[p4 + 2] = (e ushr 8).toByte()

            e = t[((c1 shl n1) ushr shift).toInt()].toInt()
            n1 += e and 0xFF; out[p1 + 3] = (e ushr 8).toByte()
            e = t[((c2 shl n2) ushr shift).toInt()].toInt()
            n2 += e and 0xFF; out[p2 + 3] = (e ushr 8).toByte()
            e = t[((c3 shl n3) ushr shift).toInt()].toInt()
            n3 += e and 0xFF; out[p3 + 3] = (e ushr 8).toByte()
            e = t[((c4 shl n4) ushr shift).toInt()].toInt()
            n4 += e and 0xFF; out[p4 + 3] = (e ushr 8).toByte()

            e = t[((c1 shl n1) ushr shift).toInt()].toInt()
            n1 += e and 0xFF; out[p1 + 4] = (e ushr 8).toByte()
            e = t[((c2 shl n2) ushr shift).toInt()].toInt()
            n2 += e and 0xFF; out[p2 + 4] = (e ushr 8).toByte()
            e = t[((c3 shl n3) ushr shift).toInt()].toInt()
            n3 += e and 0xFF; out[p3 + 4] = (e ushr 8).toByte()
            e = t[((c4 shl n4) ushr shift).toInt()].toInt()
            n4 += e and 0xFF; out[p4 + 4] = (e ushr 8).toByte()

            p1 += 5; p2 += 5; p3 += 5; p4 += 5
            if (n1 > 64 || n2 > 64 || n3 > 64 || n4 > 64) corrupted("Huffman stream too short")
        }

        finishStream(b, start1, ptr1, c1, n1, out, p1, end1)
        finishStream(b, start2, ptr2, c2, n2, out, p2, end2)
        finishStream(b, start3, ptr3, c3, n3, out, p3, end3)
        finishStream(b, start4, ptr4, c4, n4, out, p4, end4)
    }

    private fun finishStream(
        b: ByteArray,
        from: Int,
        initPtr: Int,
        initContainer: Long,
        initConsumed: Int,
        out: ByteArray,
        initP: Int,
        end: Int,
    ) {
        var ptr = initPtr
        var container = initContainer
        var consumed = initConsumed
        var p = initP
        val t = entries
        val shift = 64 - maxBits
        while (p < end) {
            if (consumed <= 64) {
                if (ptr >= from + 8) {
                    ptr -= consumed ushr 3
                    consumed = consumed and 7
                    container = readLongLE(b, ptr)
                } else if (ptr > from) {
                    var nb = consumed ushr 3
                    if (ptr - nb < from) nb = ptr - from
                    ptr -= nb
                    consumed -= nb * 8
                    container = readLongLE(b, ptr)
                }
            }
            val e = t[((container shl consumed) ushr shift).toInt()].toInt()
            consumed += e and 0xFF
            out[p++] = (e ushr 8).toByte()
        }
        if (consumed <= 64) {
            if (ptr >= from + 8) {
                ptr -= consumed ushr 3
                consumed = consumed and 7
            } else if (ptr > from) {
                var nb = consumed ushr 3
                if (ptr - nb < from) nb = ptr - from
                ptr -= nb
                consumed -= nb * 8
            }
        }
        if (ptr != from || consumed != 64) corrupted("Huffman stream size mismatch")
    }
}
