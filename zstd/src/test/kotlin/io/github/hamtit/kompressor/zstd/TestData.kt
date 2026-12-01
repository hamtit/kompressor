package io.github.hamtit.kompressor.zstd

import java.io.InputStream
import kotlin.random.Random

/** Inputs with different statistics, so that the encoder uses every block and table mode. */
object TestData {
    private val words = listOf(
        "the", "quick", "brown", "fox", "jumps", "over", "lazy", "dog", "lorem", "ipsum", "dolor", "sit",
        "amet", "<div class=\"item\">", "</div>", "\n", "{\"id\":", "\"name\":", "null", "true", "false",
        "データ", "圧縮", "展開", "テスト", "🙂",
    )

    fun text(size: Int, seed: Int): ByteArray {
        val r = Random(seed)
        val sb = StringBuilder()
        while (sb.length < size) {
            sb.append(words[r.nextInt(words.size)])
            sb.append(if (r.nextInt(8) == 0) ", " else " ")
            if (r.nextInt(30) == 0) sb.append(r.nextInt(100000))
        }
        return sb.toString().toByteArray().copyOf(size)
    }

    fun random(size: Int, seed: Int): ByteArray = Random(seed).nextBytes(size)

    /** Few distinct byte values: compressible literals but few matches. */
    fun skewed(size: Int, seed: Int): ByteArray {
        val r = Random(seed)
        return ByteArray(size) {
            val x = r.nextDouble()
            (if (x < 0.5) 'a' else if (x < 0.75) 'b' else if (x < 0.9) 'c' else 'a' + r.nextInt(20)).code.toByte()
        }
    }

    /** Long runs and repeats at many distances, including far ones. */
    fun repetitive(size: Int, seed: Int): ByteArray {
        val r = Random(seed)
        val out = ByteArray(size)
        var p = 0
        while (p < size) {
            when (r.nextInt(4)) {
                0 -> {
                    val n = minOf(size - p, r.nextInt(1, 2000))
                    out.fill(r.nextInt(256).toByte(), p, p + n)
                    p += n
                }
                1 -> {
                    val n = minOf(size - p, r.nextInt(1, 300))
                    for (i in 0 until n) out[p + i] = r.nextInt(256).toByte()
                    p += n
                }
                else -> {
                    if (p == 0) continue
                    val dist = 1 + r.nextInt(minOf(p, if (r.nextBoolean()) 64 else 1 shl 22))
                    val n = minOf(size - p, r.nextInt(3, 5000))
                    for (i in 0 until n) out[p + i] = out[p + i - dist]
                    p += n
                }
            }
        }
        return out
    }

    fun mixed(size: Int, seed: Int): ByteArray {
        val r = Random(seed)
        val out = ByteArray(size)
        var p = 0
        var s = seed
        while (p < size) {
            val n = minOf(size - p, r.nextInt(1, 70_000))
            val part = when (r.nextInt(4)) {
                0 -> text(n, s++)
                1 -> random(n, s++)
                2 -> skewed(n, s++)
                else -> repetitive(n, s++)
            }
            System.arraycopy(part, 0, out, p, n)
            p += n
        }
        return out
    }

    val kinds: List<Pair<String, (Int, Int) -> ByteArray>> = listOf(
        "text" to ::text,
        "random" to ::random,
        "skewed" to ::skewed,
        "repetitive" to ::repetitive,
        "mixed" to ::mixed,
    )
}

/** Returns at most [chunk] bytes per read, like a slow network stream. */
class ChunkedInputStream(private val data: ByteArray, private val chunk: Int) : InputStream() {
    private var pos = 0

    override fun read(): Int = if (pos < data.size) data[pos++].toInt() and 0xFF else -1

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (pos >= data.size) return -1
        val n = minOf(len, chunk, data.size - pos)
        System.arraycopy(data, pos, b, off, n)
        pos += n
        return n
    }
}
