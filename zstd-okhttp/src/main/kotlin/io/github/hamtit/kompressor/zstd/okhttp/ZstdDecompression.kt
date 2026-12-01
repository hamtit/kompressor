package io.github.hamtit.kompressor.zstd.okhttp

import io.github.hamtit.kompressor.zstd.Zstd
import io.github.hamtit.kompressor.zstd.ZstdDictionary
import io.github.hamtit.kompressor.zstd.ZstdInputStream
import okhttp3.CompressionInterceptor
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import java.io.IOException

/**
 * Decompresses `Content-Encoding: zstd` responses for OkHttp's [CompressionInterceptor], in pure Kotlin.
 *
 * ```
 * val client = OkHttpClient.Builder()
 *     .addInterceptor(CompressionInterceptor(ZstdDecompression(), Gzip))
 *     .build()
 * ```
 *
 * @param maxWindowSize responses whose frames need a larger window fail with
 *   [io.github.hamtit.kompressor.zstd.ZstdException] while the body is read. RFC 9659 limits the window
 *   of `zstd` content coding to 8 MiB; the default accepts up to 128 MiB like the reference implementation.
 * @param dictionary dictionary for frames that refer to one (not used by plain `zstd` content coding).
 */
public class ZstdDecompression @JvmOverloads constructor(
    private val maxWindowSize: Int = Zstd.DEFAULT_MAX_WINDOW_SIZE,
    private val dictionary: ZstdDictionary? = null,
) : CompressionInterceptor.DecompressionAlgorithm {
    override val encoding: String get() = "zstd"

    override fun decompress(compressedSource: BufferedSource): Source =
        ZstdSource(compressedSource, maxWindowSize, dictionary)
}

private class ZstdSource(
    private val upstream: BufferedSource,
    maxWindowSize: Int,
    dictionary: ZstdDictionary?,
) : Source {
    private val stream = ZstdInputStream(upstream.inputStream(), maxWindowSize, dictionary)
    private var closed = false
    private var buf: ByteArray? = null

    override fun read(sink: Buffer, byteCount: Long): Long {
        require(byteCount >= 0L) { "byteCount < 0: $byteCount" }
        if (closed) throw IOException("closed")
        if (byteCount == 0L) return 0L
        val available = stream.available()
        val maxChunk = if (available > 0) minOf(available, 65536) else 8192
        val want = minOf(byteCount, maxChunk.toLong()).toInt()
        val tmp = buf?.takeIf { it.size >= want } ?: ByteArray(maxOf(want, 8192)).also { buf = it }
        val n = stream.read(tmp, 0, want)
        if (n < 0) return -1L
        sink.write(tmp, 0, n)
        return n.toLong()
    }

    override fun timeout(): Timeout = upstream.timeout()

    override fun close() {
        if (!closed) {
            closed = true
            buf = null
            stream.close()
        }
    }
}
