package io.github.hamtit.kompressor.zstd

/**
 * An FSE table for one of the sequence fields, with the value of each state's code already resolved.
 * Each entry in [entries] packs:
 * - bits 0..9: `nextBase` (0..511)
 * - bits 10..15: `nbBits` (0..9)
 * - bits 16..23: `extraBits` (0..31)
 * - bits 32..63: `baseValue` (unsigned 32-bit integer)
 */
internal class SequenceTable(
    val accuracyLog: Int,
    val entries: LongArray,
)

internal enum class SequenceField(
    val maxSymbol: Int,
    val maxLog: Int,
    private val baseValues: IntArray,
    private val extraBits: IntArray,
    defaultCounts: IntArray,
    defaultLog: Int,
) {
    LiteralLength(
        35, 9,
        intArrayOf(
            0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15,
            16, 18, 20, 22, 24, 28, 32, 40, 48, 64, 128, 256, 512, 1024, 2048, 4096,
            8192, 16384, 32768, 65536,
        ),
        intArrayOf(
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            1, 1, 1, 1, 2, 2, 3, 3, 4, 6, 7, 8, 9, 10, 11, 12,
            13, 14, 15, 16,
        ),
        intArrayOf(
            4, 3, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 1, 1, 1,
            2, 2, 2, 2, 2, 2, 2, 2, 2, 3, 2, 1, 1, 1, 1, 1,
            -1, -1, -1, -1,
        ),
        6,
    ),
    MatchLength(
        52, 9,
        intArrayOf(
            3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18,
            19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32, 33, 34,
            35, 37, 39, 41, 43, 47, 51, 59, 67, 83, 99, 131, 259, 515, 1027, 2051,
            4099, 8195, 16387, 32771, 65539,
        ),
        intArrayOf(
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            1, 1, 1, 1, 2, 2, 3, 3, 4, 4, 5, 7, 8, 9, 10, 11,
            12, 13, 14, 15, 16,
        ),
        intArrayOf(
            1, 4, 3, 2, 2, 2, 2, 2, 2, 1, 1, 1, 1, 1, 1, 1,
            1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
            1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, -1, -1,
            -1, -1, -1, -1, -1,
        ),
        6,
    ),

    /** Offset codes: the value is `(1 shl code) + read(code)`. Codes above 31 are not supported. */
    Offset(
        31, 8,
        IntArray(32) { if (it == 31) Int.MIN_VALUE else 1 shl it },
        IntArray(32) { it },
        intArrayOf(
            1, 1, 1, 1, 1, 1, 2, 2, 2, 1, 1, 1, 1, 1, 1, 1,
            1, 1, 1, 1, 1, 1, 1, 1, -1, -1, -1, -1, -1,
        ),
        5,
    ),
    ;

    val predefined: SequenceTable = toSequenceTable(Fse.build(defaultCounts, defaultCounts.size - 1, defaultLog))

    fun toSequenceTable(fse: FseTable): SequenceTable {
        val size = fse.symbol.size
        val entries = LongArray(size)
        val sym = fse.symbol
        val nb = fse.nbBits
        val bl = fse.baseline
        for (i in 0 until size) {
            val s = sym[i]
            entries[i] = packEntry(baseValues[s], extraBits[s], nb[i], bl[i])
        }
        return SequenceTable(fse.accuracyLog, entries)
    }

    fun rle(symbol: Int): SequenceTable {
        if (symbol > maxSymbol) corrupted("$name code out of range")
        return SequenceTable(0, longArrayOf(packEntry(baseValues[symbol], extraBits[symbol], 0, 0)))
    }

    /** Reads an FSE table description; returns the table and the number of bytes it used. */
    fun read(b: ByteArray, from: Int, to: Int): Pair<SequenceTable, Int> {
        val nc = Fse.readCounts(b, from, to, maxSymbol, maxLog)
        return Pair(toSequenceTable(Fse.build(nc)), nc.bytesRead)
    }
}

private fun packEntry(baseValue: Int, extraBits: Int, nbBits: Int, nextBase: Int): Long =
    ((baseValue.toLong() and 0xFFFFFFFFL) shl 32) or
        (extraBits.toLong() shl 16) or
        (nbBits.toLong() shl 10) or
        nextBase.toLong()
