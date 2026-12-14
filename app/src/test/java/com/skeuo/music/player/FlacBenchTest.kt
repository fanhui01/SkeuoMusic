package com.skeuo.music.player

import org.junit.Test

class FlacBenchTest {
    @Test
    fun decodeThroughput() {
        val bytes = javaClass.classLoader!!.getResourceAsStream("flac/t24_96_stereo.flac")!!.readBytes()
        // 预热
        repeat(2) { run(bytes) }
        val t0 = System.nanoTime()
        val frames = run(bytes)
        val ms = (System.nanoTime() - t0) / 1_000_000
        val audioMs = frames * 1000L / 96_000
        println("[flac-bench] ${audioMs}ms 音频解码耗时 ${ms}ms → 约 ${audioMs.toDouble() / ms}× 实时")
    }

    private fun run(bytes: ByteArray): Long {
        val dec = FlacDecoder(java.io.ByteArrayInputStream(bytes))
        val buf = IntArray(dec.maxBlockSize * dec.channels)
        var total = 0L
        while (true) {
            val n = dec.nextFrame(buf)
            if (n < 0) break
            total += n
        }
        return total
    }
}
