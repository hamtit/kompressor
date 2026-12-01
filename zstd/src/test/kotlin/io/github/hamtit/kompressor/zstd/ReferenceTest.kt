package io.github.hamtit.kompressor.zstd

import com.github.luben.zstd.ZstdCompressCtx
import com.github.luben.zstd.ZstdDictCompress
import com.github.luben.zstd.ZstdDictContentType
import com.github.luben.zstd.ZstdDictTrainer
import com.github.luben.zstd.ZstdOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import com.github.luben.zstd.Zstd as Ref

/** Compresses with the reference implementation (libzstd via zstd-jni) and checks the decoded output. */
class ReferenceTest {
    private fun compress(data: ByteArray, level: Int, configure: ZstdCompressCtx.() -> Unit = {}): ByteArray =
        ZstdCompressCtx().use { ctx ->
            ctx.setLevel(level)
            ctx.configure()
            ctx.compress(data)
        }

    private fun assertDecodes(expected: ByteArray, compressed: ByteArray, message: String, dictionary: ZstdDictionary? = null) {
        assertContentEquals(expected, Zstd.decompress(compressed, dictionary), message)
        // Streaming with small reads from the input and odd-sized reads from the output
        val input = ZstdInputStream(ChunkedInputStream(compressed, 7), dictionary = dictionary)
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1013)
        while (true) {
            val n = input.read(buf, 0, buf.size)
            if (n < 0) break
            out.write(buf, 0, n)
        }
        assertContentEquals(expected, out.toByteArray(), "$message (streaming)")
    }

    @Test
    fun allLevelsAndKinds() {
        val sizes = intArrayOf(0, 1, 5, 100, 1000, 20_000, 140_000, 600_000)
        var seed = 0
        for ((kind, make) in TestData.kinds) {
            for (size in sizes) {
                val data = make(size, seed++)
                for (level in intArrayOf(-7, -1, 1, 2, 3, 5, 7, 9, 12, 16, 19, 22)) {
                    if (size > 200_000 && level > 19) continue
                    assertDecodes(data, compress(data, level), "$kind size=$size level=$level")
                }
            }
        }
    }

    @Test
    fun frameOptions() {
        val data = TestData.mixed(300_000, 42)
        for (checksum in listOf(false, true)) {
            for (contentSize in listOf(false, true)) {
                val c = compress(data, 6) {
                    setChecksum(checksum)
                    setContentSize(contentSize)
                }
                assertDecodes(data, c, "checksum=$checksum contentSize=$contentSize")
            }
        }
    }

    @Test
    fun smallWindowsAndLongDistance() {
        val data = TestData.repetitive(3_000_000, 7)
        for (windowLog in intArrayOf(10, 11, 15, 17, 20, 23)) {
            val c = compress(data, 5) {
                setWindowLog(windowLog)
                setContentSize(false)
            }
            assertDecodes(data, c, "windowLog=$windowLog")
        }
        val far = TestData.random(1_000_000, 3).let { it + TestData.text(500_000, 4) + it }
        val c = compress(far, 3) {
            setLong(24)
            setWindowLog(24)
        }
        assertDecodes(far, c, "long distance matching")
    }

    @Test
    fun streamingEncoderOutput() {
        // Streaming compression has no content size and flushes produce many small blocks.
        val data = TestData.mixed(900_000, 9)
        val bos = ByteArrayOutputStream()
        ZstdOutputStream(bos, 4).use { zos ->
            zos.setChecksum(true)
            val r = Random(5)
            var p = 0
            while (p < data.size) {
                val n = minOf(data.size - p, r.nextInt(1, 40_000))
                zos.write(data, p, n)
                if (r.nextInt(3) == 0) zos.flush()
                p += n
            }
        }
        assertDecodes(data, bos.toByteArray(), "streaming encoder")
    }

    @Test
    fun concatenatedAndSkippableFrames() {
        val a = TestData.text(50_000, 1)
        val b = TestData.random(1000, 2)
        val c = ByteArray(0)
        val skippable = ByteArray(8 + 13).also {
            it[0] = 0x5A
            it[1] = 0x2A
            it[2] = 0x4D
            it[3] = 0x18
            it[4] = 13
        }
        val stream = skippable + compress(a, 3) + compress(c, 3) + skippable + compress(b, 19) + skippable
        assertDecodes(a + c + b, stream, "concatenated")
        assertDecodes(ByteArray(0), skippable, "only skippable")
        assertDecodes(ByteArray(0), ByteArray(0), "empty input")
    }

    @Test
    fun dictionaries() {
        val samples = (0 until 400).map { TestData.text(Random(it).nextInt(100, 3000), 1000 + it) }
        val trained = ZstdDictTrainer(1 shl 20, 16 * 1024).also { t -> samples.forEach { t.addSample(it) } }.trainSamples()
        val dict = ZstdDictionary(trained)
        assertEquals(Ref.getDictIdFromDict(trained).toInt(), dict.id)
        for (i in 0 until 30) {
            val data = TestData.text(Random(i).nextInt(10, 200_000), 5000 + i)
            for (level in intArrayOf(1, 3, 12, 19)) {
                val c = ZstdCompressCtx().use { ctx ->
                    ctx.setLevel(level)
                    ctx.loadDict(ZstdDictCompress(trained, level))
                    ctx.compress(data)
                }
                assertDecodes(data, c, "trained dictionary size=${data.size} level=$level", dict)
            }
        }
        // Raw content dictionary: frames refer to its bytes but carry no dictionary ID
        val raw = TestData.text(50_000, 77)
        val data = raw.copyOfRange(10_000, 40_000) + TestData.text(5000, 78) + raw.copyOfRange(0, 20_000)
        val c = ZstdCompressCtx().use { ctx ->
            ctx.setLevel(9)
            ctx.loadDict(ZstdDictCompress(raw, 0, raw.size, 9, ZstdDictContentType.RAW_CONTENT))
            ctx.compress(data)
        }
        assertDecodes(data, c, "raw dictionary", ZstdDictionary(raw))

        // A frame that names a dictionary cannot be decoded without it
        val withId = ZstdCompressCtx().use { ctx ->
            ctx.loadDict(ZstdDictCompress(trained, 3))
            ctx.compress(samples[0])
        }
        assertFailsWith<ZstdException> { Zstd.decompress(withId) }
        assertFailsWith<ZstdException> { Zstd.decompress(withId, ZstdDictionary(raw)) }
    }

    @Test
    fun windowLimit() {
        val data = TestData.repetitive(2_000_000, 1)
        val c = compress(data, 3) {
            setWindowLog(21)
            setContentSize(false)
        }
        assertFailsWith<ZstdException> { Zstd.decompress(c, maxWindowSize = 1 shl 20) }
        assertContentEquals(data, Zstd.decompress(c, maxWindowSize = 1 shl 21))
        assertFailsWith<IllegalArgumentException> { ZstdInputStream(ByteArrayInputStream(c), maxWindowSize = 0) }
    }

    @Test
    fun manyRandomConfigurations() {
        val r = Random(2024)
        repeat(150) { i ->
            val size = when (r.nextInt(4)) {
                0 -> r.nextInt(0, 300)
                1 -> r.nextInt(300, 20_000)
                else -> r.nextInt(20_000, 400_000)
            }
            val (kind, make) = TestData.kinds[r.nextInt(TestData.kinds.size)]
            val data = make(size, 10_000 + i)
            val level = r.nextInt(-5, 20)
            val c = compress(data, level) {
                setChecksum(r.nextBoolean())
                setContentSize(r.nextBoolean())
                if (r.nextBoolean()) setWindowLog(r.nextInt(10, 24))
                if (r.nextInt(4) == 0) setStrategy(r.nextInt(1, 10))
            }
            assertDecodes(data, c, "case $i $kind size=$size level=$level")
        }
    }

    @Test
    fun checksumMismatch() {
        val data = TestData.text(10_000, 1)
        val c = compress(data, 3) { setChecksum(true) }
        c[c.size - 1] = (c[c.size - 1] + 1).toByte()
        assertFailsWith<ZstdException> { Zstd.decompress(c) }
        val unchecked = ZstdInputStream(ByteArrayInputStream(c), verifyChecksum = false).readBytes()
        assertContentEquals(data, unchecked)
    }
}
