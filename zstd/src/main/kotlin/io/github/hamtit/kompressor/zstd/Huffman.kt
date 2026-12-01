package io.github.hamtit.kompressor.zstd

/**
 * A Huffman decoding table for literals (RFC 8878, 4.2). Each of the `1 shl maxBits` entries holds
 * `symbol shl 8 or codeLength`, indexed by the next [maxBits] bits of the stream.
 */
internal class HuffmanTable(val maxBits: Int, val entries: IntArray) {
    companion object {
        private const val MAX_BITS = 11
        private const val MAX_WEIGHT_LOG = 6

        /** Reads a Huffman tree description from `b[from until to]`, returning the table and the bytes it used. */
        fun read(b: ByteArray, from: Int, to: Int, reader: BackwardBitReader): Pair<HuffmanTable, Int> {
            if (from >= to) corrupted("missing Huffman tree description")
            val header = b[from].toInt() and 0xFF
            val weights = IntArray(256)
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
                val nc = Fse.readCounts(b, from + 1, end, 255, MAX_WEIGHT_LOG)
                val fse = Fse.build(nc)
                val streamStart = from + 1 + nc.bytesRead
                if (streamStart >= end) corrupted("missing Huffman weight stream")
                numWeights = decodeWeights(fse, b, streamStart, end, weights, reader)
                used = 1 + header
            }
            return Pair(build(weights, numWeights), used)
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

        private fun build(weights: IntArray, numWeights: Int): HuffmanTable {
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

            val rankStart = IntArray(maxBits + 2)
            for (s in 0 until numSymbols) {
                val w = weights[s]
                if (w > 0) rankStart[w + 1] += 1 shl (w - 1)
            }
            for (w in 1..maxBits) rankStart[w + 1] += rankStart[w]
            val entries = IntArray(1 shl maxBits)
            for (s in 0 until numSymbols) {
                val w = weights[s]
                if (w == 0) continue
                val len = 1 shl (w - 1)
                val p = rankStart[w]
                entries.fill((s shl 8) or (maxBits + 1 - w), p, p + len)
                rankStart[w] = p + len
            }
            return HuffmanTable(maxBits, entries)
        }
    }

    /** Decodes [count] literals from the backward bit stream `b[from until to]` into `out[outPos...]`. */
    fun decodeStream(b: ByteArray, from: Int, to: Int, out: ByteArray, outPos: Int, count: Int, br: BackwardBitReader) {
        br.init(b, from, to)
        val t = entries
        val mb = maxBits
        var p = outPos
        val end = outPos + count
        // After a reload at least 57 bits are available: 5 symbols of up to 11 bits.
        while (end - p >= 5) {
            br.reload()
            var e = t[br.peek(mb)]
            br.skip(e and 0xFF)
            out[p] = (e ushr 8).toByte()
            e = t[br.peek(mb)]
            br.skip(e and 0xFF)
            out[p + 1] = (e ushr 8).toByte()
            e = t[br.peek(mb)]
            br.skip(e and 0xFF)
            out[p + 2] = (e ushr 8).toByte()
            e = t[br.peek(mb)]
            br.skip(e and 0xFF)
            out[p + 3] = (e ushr 8).toByte()
            e = t[br.peek(mb)]
            br.skip(e and 0xFF)
            out[p + 4] = (e ushr 8).toByte()
            p += 5
            if (br.overflowed()) corrupted("Huffman stream too short")
        }
        br.reload()
        while (p < end) {
            val e = t[br.peek(mb)]
            br.skip(e and 0xFF)
            out[p++] = (e ushr 8).toByte()
        }
        br.reload()
        if (!br.finished()) corrupted("Huffman stream size mismatch")
    }
}
