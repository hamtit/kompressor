package io.github.hamtit.kompressor.zstd.okhttp

import io.github.hamtit.kompressor.zstd.ZstdException
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.CompressionInterceptor
import okhttp3.Gzip
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import com.github.luben.zstd.Zstd as Ref

class ZstdDecompressionTest {
    private val server = MockWebServer()
    private val client = OkHttpClient.Builder()
        .addInterceptor(CompressionInterceptor(ZstdDecompression(), Gzip))
        .build()

    @BeforeTest
    fun start() = server.start()

    @AfterTest
    fun stop() = server.close()

    private fun get() = client.newCall(Request.Builder().url(server.url("/")).build()).execute()

    @Test
    fun decodesZstdResponse() {
        val text = buildString { repeat(20_000) { append("line $it of a zstd response\n") } }
        server.enqueue(
            MockResponse.Builder()
                .addHeader("Content-Encoding", "zstd")
                .body(Buffer().write(Ref.compress(text.toByteArray(), 3)))
                .build(),
        )
        get().use { response ->
            assertNull(response.header("Content-Encoding"))
            assertEquals(text, response.body.string())
        }
        assertEquals("zstd, gzip", server.takeRequest().headers["Accept-Encoding"])
    }

    @Test
    fun corruptedBodyFailsWithZstdException() {
        val body = Ref.compress(ByteArray(50_000) { (it % 7).toByte() }, 3)
        server.enqueue(
            MockResponse.Builder()
                .addHeader("Content-Encoding", "zstd")
                .body(Buffer().write(body.copyOf(body.size - 3)))
                .build(),
        )
        get().use { response -> assertFailsWith<ZstdException> { response.body.bytes() } }
    }
}
