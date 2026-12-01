package io.github.hamtit.kompressor.zstd

import java.io.ByteArrayInputStream
import java.io.InputStream

/** Zstandard decompression in pure Kotlin (RFC 8878). */
public object Zstd {
    /** Default largest window size accepted: 128 MiB, the default limit of the reference implementation. */
    public const val DEFAULT_MAX_WINDOW_SIZE: Int = 1 shl 27

    /**
     * Decompresses all frames in [data]. Skippable frames are ignored.
     *
     * @throws ZstdException if [data] is not valid zstd data or needs a window larger than [maxWindowSize].
     */
    @JvmStatic
    @JvmOverloads
    public fun decompress(
        data: ByteArray,
        dictionary: ZstdDictionary? = null,
        maxWindowSize: Int = DEFAULT_MAX_WINDOW_SIZE,
    ): ByteArray {
        val input = ZstdInputStream(ByteArrayInputStream(data), maxWindowSize, dictionary)
        return input.readBytes()
    }

    /** Returns a stream that decompresses [input]. See [ZstdInputStream]. */
    @JvmStatic
    @JvmOverloads
    public fun inputStream(
        input: InputStream,
        dictionary: ZstdDictionary? = null,
        maxWindowSize: Int = DEFAULT_MAX_WINDOW_SIZE,
    ): InputStream = ZstdInputStream(input, maxWindowSize, dictionary)

    /** True if [data] starts with the magic number of a zstd frame or of a skippable frame. */
    @JvmStatic
    public fun isZstd(data: ByteArray): Boolean {
        if (data.size < 4) return false
        val magic = readIntLE(data, 0)
        return magic == FrameDecoder.FRAME_MAGIC ||
            magic and FrameDecoder.SKIPPABLE_MASK == FrameDecoder.SKIPPABLE_MAGIC
    }
}
