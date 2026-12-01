package io.github.hamtit.kompressor.zstd

/** Normalized symbol counts read from an FSE table description (RFC 8878, 4.1.1). */
internal class NormalizedCounts(val counts: IntArray, val maxSymbol: Int, val accuracyLog: Int, val bytesRead: Int)

/** A decoded FSE table: for each state, the symbol, the number of bits to read and the base of the next state. */
internal class FseTable(val accuracyLog: Int, val symbol: IntArray, val nbBits: IntArray, val baseline: IntArray)

/** Reusable scratch buffers owned by a [FrameDecoder] to avoid per-block table-build allocations. */
internal class DecoderScratch {
    val counts = IntArray(256)
    val next = IntArray(256)
    val symbol = IntArray(512)
    val rankStart = IntArray(13)
}

internal object Fse {
    /**
     * Reads an FSE table description from `b[from until to]`.
     * Symbols above [maxSymbol] or an accuracy log above [maxLog] are rejected.
     */
    fun readCounts(
        b: ByteArray,
        from: Int,
        to: Int,
        maxSymbol: Int,
        maxLog: Int,
        countsBuf: IntArray = IntArray(maxSymbol + 1),
    ): NormalizedCounts {
        if (from >= to) corrupted("missing FSE table description")
        val counts = countsBuf
        var bitPos = 0
        val limitBits = (to - from) * 8

        fun peek(n: Int): Int {
            // Up to 25 bits from an arbitrary bit position; bytes past the end read as 0.
            var p = from + (bitPos ushr 3)
            var v = 0
            for (i in 0 until 4) {
                if (p < to) v = v or ((b[p].toInt() and 0xFF) shl (8 * i))
                p++
            }
            return (v ushr (bitPos and 7)) and ((1 shl n) - 1)
        }

        val log = peek(4) + 5
        bitPos += 4
        if (log > maxLog) corrupted("FSE accuracy log $log too large")
        var remaining = (1 shl log) + 1
        var threshold = 1 shl log
        var nbBits = log + 1
        var symbol = 0
        var previousZero = false
        while (remaining > 1) {
            if (bitPos > limitBits) corrupted("truncated FSE table description")
            if (previousZero) {
                var n0 = symbol
                while (true) {
                    val flag = peek(2)
                    bitPos += 2
                    n0 += flag
                    if (flag != 3) break
                    if (bitPos > limitBits) corrupted("truncated FSE table description")
                }
                if (n0 > maxSymbol) corrupted("FSE symbol out of range")
                while (symbol < n0) counts[symbol++] = 0
                previousZero = false
                continue
            }
            if (symbol > maxSymbol) corrupted("FSE symbol out of range")
            val max = 2 * threshold - 1 - remaining
            var count: Int
            val low = peek(nbBits - 1)
            if (low < max) {
                count = low
                bitPos += nbBits - 1
            } else {
                count = peek(nbBits)
                if (count >= threshold) count -= max
                bitPos += nbBits
            }
            count--
            remaining -= if (count < 0) -count else count
            counts[symbol++] = count
            previousZero = count == 0
            if (remaining < 1) corrupted("invalid FSE table description")
            while (remaining < threshold) {
                nbBits--
                threshold = threshold ushr 1
            }
        }
        if (remaining != 1 || bitPos > limitBits) corrupted("invalid FSE table description")
        return NormalizedCounts(counts, symbol - 1, log, (bitPos + 7) ushr 3)
    }

    fun build(nc: NormalizedCounts, scratch: DecoderScratch? = null): FseTable =
        build(nc.counts, nc.maxSymbol, nc.accuracyLog, scratch)

    fun build(counts: IntArray, maxSymbol: Int, log: Int, scratch: DecoderScratch? = null): FseTable {
        val tableSize = 1 shl log
        val symbol = IntArray(tableSize)
        val nbBits = IntArray(tableSize)
        val baseline = IntArray(tableSize)
        val next = scratch?.next ?: IntArray(maxSymbol + 1)
        spreadSymbols(counts, maxSymbol, tableSize, symbol, next)
        for (u in 0 until tableSize) {
            val s = symbol[u]
            val n = next[s]++
            val nb = log - highBit(n)
            nbBits[u] = nb
            baseline[u] = (n shl nb) - tableSize
        }
        return FseTable(log, symbol, nbBits, baseline)
    }

    /**
     * Builds a packed [SequenceTable] entry array directly from normalized counts,
     * avoiding intermediate `symbol`, `nbBits`, and `baseline` allocations.
     */
    fun buildSequenceEntries(
        counts: IntArray,
        maxSymbol: Int,
        log: Int,
        baseValues: IntArray,
        extraBits: IntArray,
        scratch: DecoderScratch? = null,
    ): LongArray {
        val tableSize = 1 shl log
        val symbol = scratch?.symbol ?: IntArray(tableSize)
        val next = scratch?.next ?: IntArray(maxSymbol + 1)
        spreadSymbols(counts, maxSymbol, tableSize, symbol, next)
        val entries = LongArray(tableSize)
        for (u in 0 until tableSize) {
            val s = symbol[u]
            val n = next[s]++
            val nb = log - highBit(n)
            val bl = (n shl nb) - tableSize
            entries[u] = ((baseValues[s].toLong() and 0xFFFFFFFFL) shl 32) or
                (extraBits[s].toLong() shl 16) or
                (nb.toLong() shl 10) or
                bl.toLong()
        }
        return entries
    }

    private fun spreadSymbols(counts: IntArray, maxSymbol: Int, tableSize: Int, symbol: IntArray, next: IntArray) {
        var high = tableSize - 1
        for (s in 0..maxSymbol) {
            if (counts[s] == -1) {
                symbol[high--] = s
                next[s] = 1
            } else {
                next[s] = counts[s]
            }
        }
        val mask = tableSize - 1
        val step = (tableSize ushr 1) + (tableSize ushr 3) + 3
        var pos = 0
        for (s in 0..maxSymbol) {
            for (i in 0 until counts[s]) {
                symbol[pos] = s
                do {
                    pos = (pos + step) and mask
                } while (pos > high)
            }
        }
        if (pos != 0) corrupted("invalid FSE distribution")
    }
}
