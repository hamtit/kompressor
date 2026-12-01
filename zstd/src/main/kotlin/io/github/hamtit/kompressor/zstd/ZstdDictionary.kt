package io.github.hamtit.kompressor.zstd

/**
 * A Zstandard dictionary (RFC 8878, 5).
 *
 * The bytes may be a dictionary in the zstd format (starting with the magic number `0xEC30A437`,
 * as made by `zstd --train`), or any other bytes, which are used as raw content: the frame may then
 * refer to them as if they preceded its output.
 *
 * @throws ZstdException if the bytes start with the dictionary magic number but are not a valid dictionary.
 */
public class ZstdDictionary(bytes: ByteArray) {
    /** The dictionary ID, or 0 for a raw content dictionary. */
    public val id: Int

    internal val content: ByteArray
    internal val huffman: HuffmanTable?
    internal val literalLengths: SequenceTable?
    internal val offsets: SequenceTable?
    internal val matchLengths: SequenceTable?
    internal val repeatOffsets: IntArray?

    init {
        if (bytes.size >= 8 && readIntLE(bytes, 0) == MAGIC) {
            id = readIntLE(bytes, 4)
            var p = 8
            val huf: HuffmanTable
            val of: SequenceTable
            val ml: SequenceTable
            val ll: SequenceTable
            try {
                val (h, hufSize) = HuffmanTable.read(bytes, p, bytes.size, BackwardBitReader())
                huf = h
                p += hufSize
                val (o, ofSize) = SequenceField.Offset.read(bytes, p, bytes.size)
                of = o
                p += ofSize
                val (m, mlSize) = SequenceField.MatchLength.read(bytes, p, bytes.size)
                ml = m
                p += mlSize
                val (l, llSize) = SequenceField.LiteralLength.read(bytes, p, bytes.size)
                ll = l
                p += llSize
            } catch (e: ZstdException) {
                throw ZstdException("Invalid zstd dictionary: entropy tables", e)
            }
            if (p + 12 > bytes.size) throw ZstdException("Invalid zstd dictionary: truncated")
            val reps = IntArray(3) { readIntLE(bytes, p + 4 * it) }
            p += 12
            val contentSize = bytes.size - p
            for (r in reps) {
                if (r == 0 || (r.toLong() and 0xFFFFFFFFL) > contentSize) {
                    throw ZstdException("Invalid zstd dictionary: repeat offset out of range")
                }
            }
            huffman = huf
            offsets = of
            matchLengths = ml
            literalLengths = ll
            repeatOffsets = reps
            content = bytes.copyOfRange(p, bytes.size)
        } else {
            id = 0
            content = bytes.copyOf()
            huffman = null
            offsets = null
            matchLengths = null
            literalLengths = null
            repeatOffsets = null
        }
    }

    /** Size of the content that frames can refer to. */
    public val contentSize: Int get() = content.size

    internal companion object {
        const val MAGIC = 0xEC30A437.toInt()
    }
}
