package com.skeuo.music.player

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 下载后的歌是本地 FLAC，播放链路必须能直接读盘——
 * 这条路径和网络流共用 FlacSource，但 connect() 完全走另一套（FileInputStream + skip）。
 */
class FlacLocalTest {

    private fun sample(name: String): File =
        File(javaClass.classLoader!!.getResource("flac/$name.flac")!!.toURI())

    @Test
    fun opensAndDecodesLocalFile() {
        val f = sample("t24_96_stereo")
        val src = FlacSource.open(f.absolutePath, emptyMap())
            ?: throw AssertionError("本地文件应能直接打开")
        assertTrue("应识别出采样率", src.info.sampleRate == 96_000)
        assertTrue("应识别出声道数", src.info.channels == 2)

        val buf = IntArray(src.info.maxBlockSize * src.info.channels)
        val n = src.nextFrame(buf)
        assertTrue("应能解出样本", n > 0)
        src.close()
    }

    @Test
    fun seeksInsideLocalFile() {
        val f = sample("t24_96_stereo")
        val src = FlacSource.open(f.absolutePath, emptyMap()) ?: throw AssertionError("打不开本地文件")
        // 跳到第 1 秒：样本信号在 0.4 秒后才有内容，这里应当是实音而不是静音
        src.seekToSample(96_000L)
        val buf = IntArray(src.info.maxBlockSize * src.info.channels)
        val n = src.nextFrame(buf)
        assertTrue("seek 后应能继续解码", n > 0)
        var peak = 0
        for (i in 0 until n * src.info.channels) {
            val v = kotlin.math.abs(buf[i])
            if (v > peak) peak = v
        }
        assertTrue("1 秒处应该是实音而不是静音", peak > 0)
        src.close()
    }

    @Test
    fun missingFileReturnsNull() {
        val src = FlacSource.open("/sdcard/definitely-not-here.flac", emptyMap())
        assertTrue("不存在的文件应返回 null", src == null)
    }
}
