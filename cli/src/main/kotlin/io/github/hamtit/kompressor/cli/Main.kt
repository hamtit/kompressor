package io.github.hamtit.kompressor.cli

import io.github.hamtit.kompressor.zstd.Zstd
import io.github.hamtit.kompressor.zstd.ZstdDictionary
import io.github.hamtit.kompressor.zstd.ZstdInputStream
import java.io.File
import kotlin.system.exitProcess

private const val USAGE = """usage:
  kompressor zstd-decompress <in.zst> <out> [--dict <dictionary>]
  kompressor zstd-bench <in.zst> [--iterations N] [--dict <dictionary>]"""

fun main(args: Array<String>) {
    if (args.size < 2) {
        System.err.println(USAGE)
        exitProcess(2)
    }
    val positional = mutableListOf<String>()
    var dict: ZstdDictionary? = null
    var iterations = 20
    var i = 0
    while (i < args.size) {
        when (args[i]) {
            "--dict" -> dict = ZstdDictionary(File(args[++i]).readBytes())
            "--iterations" -> iterations = args[++i].toInt()
            else -> positional += args[i]
        }
        i++
    }
    when (positional[0]) {
        "zstd-decompress" -> {
            File(positional[1]).inputStream().buffered().use { input ->
                File(positional[2]).outputStream().buffered().use { out ->
                    ZstdInputStream(input, dictionary = dict).copyTo(out, 1 shl 16)
                }
            }
        }
        "zstd-bench" -> {
            val data = File(positional[1]).readBytes()
            var size = 0
            val times = mutableListOf<Double>()
            repeat(iterations + 5) { n ->
                val t0 = System.nanoTime()
                size = Zstd.decompress(data, dict).size
                val ms = (System.nanoTime() - t0) / 1e6
                if (n >= 5) times += ms
            }
            times.sort()
            val median = times[times.size / 2]
            println("%d -> %d bytes, median %.2f ms (%.0f MB/s)".format(data.size, size, median, size / median / 1000))
        }
        else -> {
            System.err.println(USAGE)
            exitProcess(2)
        }
    }
}
