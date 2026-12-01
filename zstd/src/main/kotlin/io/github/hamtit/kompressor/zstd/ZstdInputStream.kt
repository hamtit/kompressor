package io.github.hamtit.kompressor.zstd

import java.io.IOException
import java.io.InputStream

/**
 * An [InputStream] that decompresses Zstandard data read from [input].
 *
 * Concatenated frames are decompressed one after another and skippable frames are ignored. Output is
 * produced block by block (at most 128 KiB at a time), so data can be read before the whole input has
 * arrived. The end of [input] must fall between two frames; otherwise reading throws [ZstdException].
 *
 * Memory use is about the frame's window size (at most [maxWindowSize]) plus 256 KiB, and the window buffer
 * grows only as output is produced. Not thread safe.
 *
 * @param maxWindowSize frames that need a larger window (the distance back that matches may reach)
 *   are rejected. The default matches the default of the reference implementation (128 MiB).
 * @param dictionary used for frames that name its ID, and for frames that name no dictionary.
 * @param verifyChecksum check the content checksum of frames that have one.
 */
public class ZstdInputStream @JvmOverloads constructor(
    private val input: InputStream,
    maxWindowSize: Int = Zstd.DEFAULT_MAX_WINDOW_SIZE,
    dictionary: ZstdDictionary? = null,
    verifyChecksum: Boolean = true,
) : InputStream() {
    private val decoder: FrameDecoder
    private var closed = false
    private var eof = false
    private val single = ByteArray(1)

    init {
        require(maxWindowSize > 0) { "maxWindowSize must be positive" }
        decoder = FrameDecoder(input, maxWindowSize, dictionary, verifyChecksum)
    }

    override fun read(): Int = if (read(single, 0, 1) < 0) -1 else single[0].toInt() and 0xFF

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (off < 0 || len < 0 || len > b.size - off) throw IndexOutOfBoundsException()
        if (closed) throw IOException("Stream closed")
        if (len == 0) return 0
        val d = decoder
        if (d.readPos == d.writePos) {
            if (eof || !d.fill()) {
                eof = true
                return -1
            }
        }
        val n = minOf(len, d.writePos - d.readPos)
        System.arraycopy(d.window, d.readPos, b, off, n)
        d.readPos += n
        return n
    }

    override fun skip(n: Long): Long {
        var left = n
        val d = decoder
        while (left > 0) {
            if (d.readPos == d.writePos && (eof || !d.fill())) {
                eof = true
                break
            }
            val k = minOf(left, (d.writePos - d.readPos).toLong()).toInt()
            d.readPos += k
            left -= k
        }
        return n - maxOf(left, 0)
    }

    /** Bytes that can be read without decoding more input. */
    override fun available(): Int = if (closed) 0 else decoder.writePos - decoder.readPos

    override fun close() {
        if (!closed) {
            closed = true
            input.close()
        }
    }
}
