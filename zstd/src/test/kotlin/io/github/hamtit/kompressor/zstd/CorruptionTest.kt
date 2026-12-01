package io.github.hamtit.kompressor.zstd

import com.github.luben.zstd.ZstdCompressCtx
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.fail

/** Broken input must fail with [ZstdException], never with another exception or a hang. */
class CorruptionTest {
    // -Pkompressor.fuzzScale=100 で回数を増やせる
    private val scale = System.getProperty("kompressor.fuzzScale")?.toInt() ?: 1

    private fun compress(data: ByteArray, level: Int, checksum: Boolean): ByteArray = ZstdCompressCtx().use {
        it.setLevel(level)
        it.setChecksum(checksum)
        it.compress(data)
    }

    private fun decodeOrZstdException(input: ByteArray, message: String) {
        try {
            Zstd.decompress(input, maxWindowSize = 1 shl 24)
        } catch (_: ZstdException) {
        } catch (e: Throwable) {
            fail("$message: ${e::class.simpleName}: ${e.message}", e)
        }
    }

    @Test
    fun truncated() {
        val data = TestData.mixed(200_000, 1)
        val c = compress(data, 3, true)
        for (len in (0 until c.size step 97) + (c.size - 5 until c.size)) {
            if (len == 0) continue
            assertFailsWith<ZstdException>("length $len") { Zstd.decompress(c.copyOf(len)) }
        }
    }

    @Test
    fun notZstd() {
        assertFailsWith<ZstdException> { Zstd.decompress("hello world".toByteArray()) }
        val c = compress(TestData.text(100, 1), 3, false)
        assertFailsWith<ZstdException> { Zstd.decompress(c + byteArrayOf(1, 2, 3, 4)) }
        assertContentEquals(TestData.text(100, 1), Zstd.decompress(c))
    }

    @Test
    fun randomMutations() {
        val r = Random(99 + scale)
        val inputs = TestData.kinds.flatMap { (_, make) ->
            listOf(make(3000, 1), make(150_000, 2))
        }.flatMap { data -> listOf(compress(data, 1, false), compress(data, 19, true), compress(data, -3, false)) }
        for ((n, c) in inputs.withIndex()) {
            repeat(300 * scale) { i ->
                val m = c.copyOf()
                repeat(r.nextInt(1, 4)) {
                    // Keep the magic number so that the frame is actually parsed
                    val p = r.nextInt(4, m.size)
                    when (r.nextInt(3)) {
                        0 -> m[p] = r.nextInt(256).toByte()
                        1 -> m[p] = (m[p].toInt() xor (1 shl r.nextInt(8))).toByte()
                        else -> m[p] = 0
                    }
                }
                decodeOrZstdException(m, "input $n mutation $i")
            }
        }
    }

    @Test
    fun randomBytesAfterHeader() {
        val r = Random(7 + scale)
        repeat(3000 * scale) { i ->
            val m = ByteArray(r.nextInt(5, 400))
            r.nextBytes(m)
            m[0] = 0x28
            m[1] = 0xB5.toByte()
            m[2] = 0x2F
            m[3] = 0xFD.toByte()
            decodeOrZstdException(m, "random $i")
        }
    }

    @Test
    fun brokenDictionary() {
        val magic = byteArrayOf(0x37, 0xA4.toByte(), 0x30, 0xEC.toByte(), 1, 0, 0, 0)
        assertFailsWith<ZstdException> { ZstdDictionary(magic) }
        assertFailsWith<ZstdException> { ZstdDictionary(magic + ByteArray(40) { 0x55 }) }
    }
}
