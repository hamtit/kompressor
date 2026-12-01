package io.github.hamtit.kompressor.zstd.okhttp

import io.github.hamtit.kompressor.zstd.Zstd
import io.github.hamtit.kompressor.zstd.ZstdDictionary
import io.github.hamtit.kompressor.zstd.ZstdInputStream
import okhttp3.CompressionInterceptor
import okio.BufferedSource
import okio.Source
import okio.source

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
        ZstdInputStream(compressedSource.inputStream(), maxWindowSize, dictionary).source()
}
