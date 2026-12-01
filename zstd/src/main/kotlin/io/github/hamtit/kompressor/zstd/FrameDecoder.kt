package io.github.hamtit.kompressor.zstd

import java.io.InputStream

/**
 * Decodes a sequence of zstd frames (RFC 8878) from [input], one block at a time.
 *
 * Output is written to a sliding window buffer: [fill] decodes until at least one byte is available in
 * `window[readPos until writePos]` (or the input ends), and the caller consumes it by advancing [readPos].
 * The buffer keeps the bytes that later blocks may refer to (the frame's window, plus the dictionary
 * content until the window is full) and grows only as output is produced, so a frame that declares a large
 * window but is small does not allocate the whole window.
 */
internal class FrameDecoder(
    private val input: InputStream,
    private val maxWindowSize: Int,
    private val dictionary: ZstdDictionary?,
    private val verifyChecksum: Boolean,
    private val preallocLimit: Long = 0L,
) {
    var window = EMPTY
        private set
    var readPos = 0
    var writePos = 0
        private set

    private val header = ByteArray(18)
    private var block = EMPTY
    private var literals = EMPTY
    private val bits = BackwardBitReader()
    private val hash = XxHash64()
    private var scratch: DecoderScratch? = null

    private fun getScratch(): DecoderScratch = scratch ?: DecoderScratch().also { scratch = it }

    private var inFrame = false
    private var endOfInput = false

    // Frame state
    private var windowSize = 0
    private var blockMax = 0
    private var contentSize = -1L
    private var hasChecksum = false
    private var dictSize = 0

    /** Index in [window] where the dictionary content starts (where frame output starts minus [dictSize]). */
    private var frameBase = 0L
    private var lastBlock = false

    // Entropy state carried between the blocks of a frame
    private var huffman: HuffmanTable? = null
    private var llTable: SequenceTable? = null
    private var ofTable: SequenceTable? = null
    private var mlTable: SequenceTable? = null
    private var rep1 = 1
    private var rep2 = 4
    private var rep3 = 8

    // Literals of the current block: literalBuf[litPos until litEnd]
    private var literalBuf = literals
    private var litPos = 0
    private var litEnd = 0

    /** Decodes until output is available. Returns false at the end of the input. */
    fun fill(): Boolean {
        check(readPos == writePos)
        while (true) {
            if (!inFrame) {
                if (endOfInput || !startFrame()) {
                    endOfInput = true
                    return false
                }
                continue
            }
            if (lastBlock) {
                endFrame()
                continue
            }
            if (decodeBlock() > 0) return true
        }
    }

    /**
     * Decodes all frames from [input] into a single [ByteArray].
     * For a single frame that fits in its window, returns a single slice of [window] directly
     * without intermediate stream buffering or resizing copies.
     */
    fun decompressAll(): ByteArray {
        var chunks: ArrayList<ByteArray>? = null
        var totalSize = 0L
        while (true) {
            if (!startFrame()) break
            var streaming = chunks != null
            while (!lastBlock) {
                if (!streaming && writePos - dictSize + blockMax > windowSize) {
                    streaming = true
                    val list = ArrayList<ByteArray>()
                    if (writePos > dictSize) {
                        val len = writePos - dictSize
                        list.add(window.copyOfRange(dictSize, writePos))
                        totalSize += len
                    }
                    chunks = list
                }
                val n = decodeBlock()
                if (streaming && n > 0) {
                    chunks!!.add(window.copyOfRange(writePos - n, writePos))
                    totalSize += n
                }
            }
            endFrame()
            if (!streaming) {
                val firstOut = if (writePos == dictSize) EMPTY else window.copyOfRange(dictSize, writePos)
                if (!startFrame()) return firstOut
                val list = ArrayList<ByteArray>()
                if (firstOut.isNotEmpty()) {
                    list.add(firstOut)
                    totalSize += firstOut.size
                }
                chunks = list
                // Decode the frame already started by startFrame() above.
                while (!lastBlock) {
                    val n = decodeBlock()
                    if (n > 0) {
                        list.add(window.copyOfRange(writePos - n, writePos))
                        totalSize += n
                    }
                }
                endFrame()
            }
        }
        val list = chunks ?: return EMPTY
        if (totalSize > Int.MAX_VALUE - 8) throw ZstdException("Decompressed output too large")
        val result = ByteArray(totalSize.toInt())
        var pos = 0
        for (chunk in list) {
            System.arraycopy(chunk, 0, result, pos, chunk.size)
            pos += chunk.size
        }
        return result
    }

    private fun ensureBlock(size: Int): ByteArray {
        val need = size + COPY_PAD
        if (block.size < need) {
            block = ByteArray(minOf(maxOf(need, block.size * 2), MAX_BLOCK_SIZE + COPY_PAD))
        }
        return block
    }

    private fun ensureLiterals(size: Int): ByteArray {
        val need = size + COPY_PAD
        if (literals.size < need) {
            literals = ByteArray(minOf(maxOf(need, literals.size * 2), MAX_BLOCK_SIZE + COPY_PAD))
        }
        return literals
    }

    // ---------------------------------------------------------------- input

    private fun readFully(b: ByteArray, off: Int, len: Int) {
        var n = 0
        while (n < len) {
            val r = input.read(b, off + n, len - n)
            if (r < 0) throw ZstdException("Truncated zstd data")
            n += r
        }
    }

    private fun skipFully(len: Long) {
        var left = len
        while (left > 0) {
            val tmp = ensureBlock(minOf(left, 8192L).toInt())
            val n = minOf(left, tmp.size.toLong()).toInt()
            readFully(tmp, 0, n)
            left -= n
        }
    }

    // ---------------------------------------------------------------- frames

    /** Reads the next frame header, skipping skippable frames. Returns false at the end of the input. */
    private fun startFrame(): Boolean {
        while (true) {
            // End of input is only allowed between frames.
            var n = 0
            while (n < 4) {
                val r = input.read(header, n, 4 - n)
                if (r < 0) {
                    if (n == 0) return false
                    throw ZstdException("Truncated zstd data")
                }
                n += r
            }
            val magic = readIntLE(header, 0)
            if (magic and SKIPPABLE_MASK == SKIPPABLE_MAGIC) {
                readFully(header, 0, 4)
                skipFully(readIntLE(header, 0).toLong() and 0xFFFFFFFFL)
                continue
            }
            if (magic != FRAME_MAGIC) throw ZstdException("Not zstd data (unknown frame magic number)")
            readFrameHeader()
            return true
        }
    }

    private fun readFrameHeader() {
        readFully(header, 0, 1)
        val fhd = header[0].toInt() and 0xFF
        val fcsFlag = fhd ushr 6
        val singleSegment = fhd and 0x20 != 0
        if (fhd and 0x08 != 0) corrupted("reserved frame header bit set")
        hasChecksum = fhd and 0x04 != 0
        val dictIdSize = DICT_ID_SIZES[fhd and 3]
        val fcsSize = if (fcsFlag == 0) (if (singleSegment) 1 else 0) else 1 shl fcsFlag
        val rest = (if (singleSegment) 0 else 1) + dictIdSize + fcsSize
        readFully(header, 0, rest)
        var p = 0
        var declaredWindow = -1L
        if (!singleSegment) {
            val wd = header[p++].toInt() and 0xFF
            val log = 10 + (wd ushr 3)
            val base = 1L shl log
            declaredWindow = base + (base / 8) * (wd and 7)
        }
        var dictId = 0
        when (dictIdSize) {
            1 -> dictId = header[p].toInt() and 0xFF
            2 -> dictId = (header[p].toInt() and 0xFF) or ((header[p + 1].toInt() and 0xFF) shl 8)
            4 -> dictId = readIntLE(header, p)
        }
        p += dictIdSize
        contentSize = when (fcsSize) {
            0 -> -1L
            1 -> header[p].toLong() and 0xFF
            2 -> ((header[p].toLong() and 0xFF) or ((header[p + 1].toLong() and 0xFF) shl 8)) + 256
            4 -> readIntLE(header, p).toLong() and 0xFFFFFFFFL
            else -> readLongLE(header, p).also { if (it < 0) throw ZstdException("Frame content size too large") }
        }
        val win = if (singleSegment) contentSize else declaredWindow
        if (win > maxWindowSize) {
            throw ZstdException("Frame requires a window of $win bytes, larger than the limit of $maxWindowSize")
        }
        windowSize = win.toInt()
        blockMax = minOf(windowSize, MAX_BLOCK_SIZE)

        val dict = when {
            dictId == 0 -> dictionary
            dictionary == null -> throw ZstdException("Frame requires dictionary $dictId")
            dictionary.id != dictId -> throw ZstdException("Frame requires dictionary $dictId, not ${dictionary.id}")
            else -> dictionary
        }
        huffman = dict?.huffman
        llTable = dict?.literalLengths
        ofTable = dict?.offsets
        mlTable = dict?.matchLengths
        val reps = dict?.repeatOffsets
        if (reps != null) {
            rep1 = reps[0]
            rep2 = reps[1]
            rep3 = reps[2]
        } else {
            rep1 = 1
            rep2 = 4
            rep3 = 8
        }

        // Start the output at the beginning of the buffer, after the dictionary content.
        val content = dict?.content
        dictSize = content?.size ?: 0
        val initialCap = if (preallocLimit > 0 && contentSize > 0 && contentSize <= windowSize && contentSize <= preallocLimit) {
            minOf(dictSize.toLong() + contentSize + COPY_PAD, Int.MAX_VALUE.toLong() - 8).toInt()
        } else {
            dictSize
        }
        if (window.size < initialCap) window = ByteArray(initialCap)
        if (content != null) System.arraycopy(content, 0, window, 0, dictSize)
        frameBase = 0
        writePos = dictSize
        readPos = dictSize
        if (hasChecksum && verifyChecksum) hash.reset()
        lastBlock = false
        inFrame = true
    }

    private fun endFrame() {
        val produced = writePos - frameBase - dictSize
        if (contentSize >= 0 && produced != contentSize) corrupted("frame content size mismatch")
        if (hasChecksum) {
            readFully(header, 0, 4)
            if (verifyChecksum && readIntLE(header, 0) != hash.digest().toInt()) {
                throw ZstdException("Zstd content checksum mismatch")
            }
        }
        inFrame = false
    }

    // ---------------------------------------------------------------- blocks

    /** Decodes one block; returns the number of bytes it produced. */
    private fun decodeBlock(): Int {
        readFully(header, 0, 3)
        val bh = (header[0].toInt() and 0xFF) or ((header[1].toInt() and 0xFF) shl 8) or
            ((header[2].toInt() and 0xFF) shl 16)
        lastBlock = bh and 1 != 0
        val type = (bh ushr 1) and 3
        val size = bh ushr 3
        if (size > blockMax) corrupted("block larger than the maximum block size")
        reserve(blockMax)
        val start = writePos
        when (type) {
            0 -> {
                readFully(window, writePos, size)
                writePos += size
            }
            1 -> {
                readFully(header, 0, 1)
                window.fill(header[0], writePos, writePos + size)
                writePos += size
            }
            2 -> {
                val b = ensureBlock(size)
                readFully(b, 0, size)
                decodeCompressedBlock(size)
            }
            else -> corrupted("reserved block type")
        }
        if (contentSize >= 0 && writePos - frameBase - dictSize > contentSize) {
            corrupted("frame larger than its content size")
        }
        if (hasChecksum && verifyChecksum) hash.update(window, start, writePos - start)
        return writePos - start
    }

    /**
     * Makes room for [n] more bytes at [writePos] while keeping the bytes that may still be referenced:
     * the whole frame output and dictionary while the output is within the window size, else the last
     * window size bytes.
     */
    private fun reserve(n: Int) {
        if (writePos + n + COPY_PAD <= window.size) return
        val produced = writePos - frameBase - dictSize
        val keep = if (produced <= windowSize) (produced + dictSize).toInt() else windowSize
        val needed = keep.toLong() + n + COPY_PAD
        val target = needed + maxOf(keep / 4, n)
        val dest = if (target > window.size) {
            ByteArray(minOf(target, Int.MAX_VALUE.toLong() - 8).toInt().also {
                if (it < needed) throw ZstdException("Window too large")
            })
        } else {
            window
        }
        System.arraycopy(window, writePos - keep, dest, 0, keep)
        val shift = writePos - keep
        window = dest
        writePos = keep
        readPos = keep
        frameBase -= shift
    }

    private fun decodeCompressedBlock(size: Int) {
        val p = decodeLiterals(size)
        decodeSequences(p, size)
    }

    /** Decodes the literals section of [block]; returns the position of the sequences section. */
    private fun decodeLiterals(size: Int): Int {
        val b = block
        if (size < 1) corrupted("empty compressed block")
        val b0 = b[0].toInt() and 0xFF
        val type = b0 and 3
        val sizeFormat = (b0 ushr 2) and 3
        if (type < 2) {
            val headerSize: Int
            val regenerated: Int
            when (sizeFormat) {
                0, 2 -> {
                    headerSize = 1
                    regenerated = b0 ushr 3
                }
                1 -> {
                    headerSize = 2
                    if (size < 2) corrupted("truncated literals header")
                    regenerated = (b0 ushr 4) or ((b[1].toInt() and 0xFF) shl 4)
                }
                else -> {
                    headerSize = 3
                    if (size < 3) corrupted("truncated literals header")
                    regenerated = (b0 ushr 4) or ((b[1].toInt() and 0xFF) shl 4) or ((b[2].toInt() and 0xFF) shl 12)
                }
            }
            if (regenerated > blockMax) corrupted("too many literals")
            if (type == 0) {
                if (headerSize + regenerated > size) corrupted("truncated literals")
                literalBuf = b
                litPos = headerSize
                litEnd = headerSize + regenerated
                return litEnd
            }
            if (headerSize + 1 > size) corrupted("truncated literals")
            val lit = ensureLiterals(regenerated)
            lit.fill(b[headerSize], 0, regenerated)
            literalBuf = lit
            litPos = 0
            litEnd = regenerated
            return headerSize + 1
        }

        val headerSize = if (sizeFormat < 2) 3 else sizeFormat + 2
        if (size < headerSize) corrupted("truncated literals header")
        var h = 0L
        for (i in 0 until headerSize) h = h or ((b[i].toLong() and 0xFF) shl (8 * i))
        h = h ushr 4
        val fieldBits = when (sizeFormat) {
            0, 1 -> 10
            2 -> 14
            else -> 18
        }
        val mask = (1 shl fieldBits) - 1
        val regenerated = (h and mask.toLong()).toInt()
        val compressed = ((h ushr fieldBits) and mask.toLong()).toInt()
        if (regenerated > blockMax) corrupted("too many literals")
        val end = headerSize + compressed
        if (end > size) corrupted("truncated literals")
        var p = headerSize
        val table: HuffmanTable
        if (type == 2) {
            val (t, used) = HuffmanTable.read(b, p, end, bits, getScratch())
            table = t
            huffman = t
            p += used
        } else {
            table = huffman ?: corrupted("repeated Huffman table without a previous table")
        }
        val lit = ensureLiterals(regenerated)
        if (sizeFormat == 0) {
            table.decodeStream(b, p, end, lit, 0, regenerated)
        } else {
            if (end - p < 10) corrupted("truncated Huffman streams")
            val s1 = (b[p].toInt() and 0xFF) or ((b[p + 1].toInt() and 0xFF) shl 8)
            val s2 = (b[p + 2].toInt() and 0xFF) or ((b[p + 3].toInt() and 0xFF) shl 8)
            val s3 = (b[p + 4].toInt() and 0xFF) or ((b[p + 5].toInt() and 0xFF) shl 8)
            val start1 = p + 6
            val start2 = start1 + s1
            val start3 = start2 + s2
            val start4 = start3 + s3
            if (start4 >= end) corrupted("invalid Huffman jump table")
            val segment = (regenerated + 3) / 4
            val last = regenerated - 3 * segment
            if (last < 0) corrupted("too few literals for 4 streams")
            table.decode4Streams(b, start1, start2, start3, start4, end, lit, segment, last)
        }
        literalBuf = lit
        litPos = 0
        litEnd = regenerated
        return end
    }

    private fun decodeSequences(from: Int, size: Int) {
        val b = block
        var p = from
        if (p >= size) corrupted("missing sequences section")
        val b0 = b[p++].toInt() and 0xFF
        val count = when {
            b0 < 128 -> b0
            b0 < 255 -> {
                if (p >= size) corrupted("truncated sequences header")
                ((b0 - 128) shl 8) + (b[p++].toInt() and 0xFF)
            }
            else -> {
                if (p + 2 > size) corrupted("truncated sequences header")
                val v = (b[p].toInt() and 0xFF) + ((b[p + 1].toInt() and 0xFF) shl 8) + 0x7F00
                p += 2
                v
            }
        }
        if (count == 0) {
            if (p != size) corrupted("data after an empty sequences section")
            copyLiterals(litEnd - litPos)
            return
        }
        if (p >= size) corrupted("truncated sequences header")
        val modes = b[p++].toInt() and 0xFF
        if (modes and 3 != 0) corrupted("reserved sequence mode bits set")
        var r = readTable(SequenceField.LiteralLength, modes ushr 6, llTable, p, size)
        val ll = r.first
        p += r.second
        r = readTable(SequenceField.Offset, (modes ushr 4) and 3, ofTable, p, size)
        val of = r.first
        p += r.second
        r = readTable(SequenceField.MatchLength, (modes ushr 2) and 3, mlTable, p, size)
        val ml = r.first
        p += r.second
        llTable = ll
        ofTable = of
        mlTable = ml
        executeSequences(count, ll, of, ml, p, size)
    }

    private fun readTable(
        field: SequenceField,
        mode: Int,
        previous: SequenceTable?,
        p: Int,
        size: Int,
    ): Pair<SequenceTable, Int> = when (mode) {
        0 -> Pair(field.predefined, 0)
        1 -> {
            if (p >= size) corrupted("truncated sequences header")
            Pair(field.rle(block[p].toInt() and 0xFF), 1)
        }
        2 -> field.read(block, p, size, getScratch())
        else -> Pair(previous ?: corrupted("repeated ${field.name} table without a previous table"), 0)
    }

    private fun copyLiterals(n: Int) {
        System.arraycopy(literalBuf, litPos, window, writePos, n)
        litPos += n
        writePos += n
    }

    private fun executeSequences(count: Int, ll: SequenceTable, of: SequenceTable, ml: SequenceTable, from: Int, size: Int) {
        val b = block
        val streamSize = size - from
        if (streamSize <= 0) corrupted("empty bit stream")
        val lastByte = b[size - 1].toInt() and 0xFF
        if (lastByte == 0) corrupted("bit stream without end mark")
        var brPtr: Int
        var brContainer: Long
        var brConsumed: Int
        if (streamSize >= 8) {
            brPtr = size - 8
            brContainer = readLongLE(b, brPtr)
            brConsumed = 8 - highBit(lastByte)
        } else {
            brPtr = from
            var c = 0L
            for (i in 0 until streamSize) c = c or ((b[from + i].toLong() and 0xFF) shl (8 * i))
            brContainer = c
            brConsumed = 8 - highBit(lastByte) + (8 - streamSize) * 8
        }

        val llLog = ll.accuracyLog
        var llState = if (llLog == 0 || brConsumed >= 64) 0 else (((brContainer shl brConsumed) ushr 1) ushr (63 - llLog)).toInt()
        brConsumed += llLog
        val ofLog = of.accuracyLog
        var ofState = if (ofLog == 0 || brConsumed >= 64) 0 else (((brContainer shl brConsumed) ushr 1) ushr (63 - ofLog)).toInt()
        brConsumed += ofLog
        val mlLog = ml.accuracyLog
        var mlState = if (mlLog == 0 || brConsumed >= 64) 0 else (((brContainer shl brConsumed) ushr 1) ushr (63 - mlLog)).toInt()
        brConsumed += mlLog
        if (brConsumed <= 64) {
            if (brPtr >= from + 8) {
                brPtr -= brConsumed ushr 3
                brConsumed = brConsumed and 7
                brContainer = readLongLE(b, brPtr)
            } else if (brPtr > from) {
                var nbBytes = brConsumed ushr 3
                if (brPtr - nbBytes < from) nbBytes = brPtr - from
                brPtr -= nbBytes
                brConsumed -= nbBytes * 8
                brContainer = readLongLE(b, brPtr)
            }
        }

        val llEntries = ll.entries
        val ofEntries = of.entries
        val mlEntries = ml.entries
        val out = window
        var op = writePos
        val blockEnd = writePos + blockMax
        val lits = literalBuf
        var lp = litPos
        val le = litEnd
        val winSize = windowSize.toLong()
        val dict = dictSize
        val base = frameBase
        val maxOffset = winSize + dict
        var r1 = rep1
        var r2 = rep2
        var r3 = rep3

        for (i in count - 1 downTo 0) {
            val ofEntry = ofEntries[ofState]
            val mlEntry = mlEntries[mlState]
            val llEntry = llEntries[llState]

            val ofBits = (ofEntry.toInt() ushr 16) and 0xFF
            val ofExtra = if (ofBits == 0 || brConsumed >= 64) 0 else (((brContainer shl brConsumed) ushr 1) ushr (63 - ofBits)).toInt()
            brConsumed += ofBits
            val ofValue = (ofEntry ushr 32) + ofExtra

            // mlBits + llBits <= 32, so reload only when fewer than 32 bits remain in the container.
            if (brConsumed > 32 && brConsumed <= 64) {
                if (brPtr >= from + 8) {
                    brPtr -= brConsumed ushr 3
                    brConsumed = brConsumed and 7
                    brContainer = readLongLE(b, brPtr)
                } else if (brPtr > from) {
                    var nbBytes = brConsumed ushr 3
                    if (brPtr - nbBytes < from) nbBytes = brPtr - from
                    brPtr -= nbBytes
                    brConsumed -= nbBytes * 8
                    brContainer = readLongLE(b, brPtr)
                }
            }

            val mlBits = (mlEntry.toInt() ushr 16) and 0xFF
            val mlExtra = if (mlBits == 0 || brConsumed >= 64) 0 else (((brContainer shl brConsumed) ushr 1) ushr (63 - mlBits)).toInt()
            brConsumed += mlBits
            val matchLength = (mlEntry ushr 32).toInt() + mlExtra

            val llBits = (llEntry.toInt() ushr 16) and 0xFF
            val llExtra = if (llBits == 0 || brConsumed >= 64) 0 else (((brContainer shl brConsumed) ushr 1) ushr (63 - llBits)).toInt()
            brConsumed += llBits
            val literalLength = (llEntry ushr 32).toInt() + llExtra

            val offset: Int
            if (ofValue > 3) {
                if (ofValue - 3 > maxOffset) corrupted("offset beyond the window")
                offset = (ofValue - 3).toInt()
                r3 = r2
                r2 = r1
                r1 = offset
            } else {
                val idx = ofValue.toInt() - 1 + (if (literalLength == 0) 1 else 0)
                if (idx == 0) {
                    offset = r1
                } else {
                    offset = when (idx) {
                        1 -> r2
                        2 -> r3
                        else -> r1 - 1
                    }
                    if (offset == 0) corrupted("zero offset")
                    if (idx != 1) r3 = r2
                    r2 = r1
                    r1 = offset
                }
            }

            if (i != 0) {
                // llNb + mlNb + ofNb <= 26, so reload only when fewer than 26 bits remain.
                if (brConsumed > 38 && brConsumed <= 64) {
                    if (brPtr >= from + 8) {
                        brPtr -= brConsumed ushr 3
                        brConsumed = brConsumed and 7
                        brContainer = readLongLE(b, brPtr)
                    } else if (brPtr > from) {
                        var nbBytes = brConsumed ushr 3
                        if (brPtr - nbBytes < from) nbBytes = brPtr - from
                        brPtr -= nbBytes
                        brConsumed -= nbBytes * 8
                        brContainer = readLongLE(b, brPtr)
                    }
                }
                val llInt = llEntry.toInt()
                val llNb = (llInt ushr 10) and 0x3F
                llState = (llInt and 0x3FF) + if (llNb == 0 || brConsumed >= 64) 0 else (((brContainer shl brConsumed) ushr 1) ushr (63 - llNb)).toInt()
                brConsumed += llNb

                val mlInt = mlEntry.toInt()
                val mlNb = (mlInt ushr 10) and 0x3F
                mlState = (mlInt and 0x3FF) + if (mlNb == 0 || brConsumed >= 64) 0 else (((brContainer shl brConsumed) ushr 1) ushr (63 - mlNb)).toInt()
                brConsumed += mlNb

                val ofInt = ofEntry.toInt()
                val ofNb = (ofInt ushr 10) and 0x3F
                ofState = (ofInt and 0x3FF) + if (ofNb == 0 || brConsumed >= 64) 0 else (((brContainer shl brConsumed) ushr 1) ushr (63 - ofNb)).toInt()
                brConsumed += ofNb

                if (brConsumed <= 64) {
                    if (brPtr >= from + 8) {
                        brPtr -= brConsumed ushr 3
                        brConsumed = brConsumed and 7
                        brContainer = readLongLE(b, brPtr)
                    } else if (brPtr > from) {
                        var nbBytes = brConsumed ushr 3
                        if (brPtr - nbBytes < from) nbBytes = brPtr - from
                        brPtr -= nbBytes
                        brConsumed -= nbBytes * 8
                        brContainer = readLongLE(b, brPtr)
                    }
                }
            }

            if (literalLength > le - lp) corrupted("not enough literals")
            if (literalLength.toLong() + matchLength > blockEnd - op) corrupted("block larger than the maximum block size")
            if (literalLength > 0) {
                if (literalLength <= 8) {
                    writeLongLE(out, op, readLongLE(lits, lp))
                } else if (literalLength <= 32) {
                    var k = 0
                    do {
                        writeLongLE(out, op + k, readLongLE(lits, lp + k))
                        k += 8
                    } while (k < literalLength)
                } else {
                    System.arraycopy(lits, lp, out, op, literalLength)
                }
                lp += literalLength
                op += literalLength
            }

            // The output so far (and the dictionary while within the window) may be referenced.
            val available = op - base
            val limit = if (available <= maxOffset) available else winSize
            if (offset > limit) corrupted("offset beyond the available data")
            val src = op - offset
            if (offset >= 8) {
                if (matchLength <= 8) {
                    writeLongLE(out, op, readLongLE(out, src))
                    op += matchLength
                } else if (offset >= matchLength && matchLength > 64) {
                    System.arraycopy(out, src, out, op, matchLength)
                    op += matchLength
                } else {
                    var s = src
                    var d = op
                    val matchEndOp = op + matchLength
                    do {
                        writeLongLE(out, d, readLongLE(out, s))
                        s += 8
                        d += 8
                    } while (d < matchEndOp)
                    op = matchEndOp
                }
            } else if (offset == 1) {
                val pattern = (out[src].toLong() and 0xFF) * 0x0101010101010101L
                var d = op
                val matchEndOp = op + matchLength
                do {
                    writeLongLE(out, d, pattern)
                    d += 8
                } while (d < matchEndOp)
                op = matchEndOp
            } else {
                var s = src
                val matchEndOp = op + matchLength
                while (op < matchEndOp) out[op++] = out[s++]
            }
        }
        if (brConsumed <= 64) {
            if (brPtr >= from + 8) {
                brPtr -= brConsumed ushr 3
                brConsumed = brConsumed and 7
            } else if (brPtr > from) {
                var nbBytes = brConsumed ushr 3
                if (brPtr - nbBytes < from) nbBytes = brPtr - from
                brPtr -= nbBytes
                brConsumed -= nbBytes * 8
            }
        }
        if (brPtr != from || brConsumed != 64) corrupted("sequence bit stream size mismatch")
        rep1 = r1
        rep2 = r2
        rep3 = r3
        val rest = le - lp
        if (rest > blockEnd - op) corrupted("block larger than the maximum block size")
        System.arraycopy(lits, lp, out, op, rest)
        writePos = op + rest
        litPos = le
    }

    companion object {
        const val FRAME_MAGIC = 0xFD2FB528.toInt()
        const val SKIPPABLE_MAGIC = 0x184D2A50
        const val SKIPPABLE_MASK = 0xFFFFFFF0.toInt()
        const val MAX_BLOCK_SIZE = 128 * 1024
        private const val COPY_PAD = 16
        private val EMPTY = ByteArray(0)
        private val DICT_ID_SIZES = intArrayOf(0, 1, 2, 4)
    }
}
