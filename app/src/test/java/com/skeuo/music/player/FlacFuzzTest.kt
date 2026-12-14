package com.skeuo.music.player

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

/**
 * 解码器的"坏输入"行为。
 *
 * 正常文件的位精确比对在 [FlacDecodeTest]；这里只管三件事：
 * 截断的流能不能解出前半段、篡改的字节会不会把解码器卡死、垃圾数据是不是被快速拒绝。
 *
 * 每个用例都带超时——真正的失败形态不是抛异常，而是帧同步原地打转。
 */
class FlacFuzzTest {

    private fun sample(): ByteArray =
        javaClass.classLoader!!.getResourceAsStream("flac/t24_96_stereo.flac")!!.readBytes()

    private fun decodeQuietly(bytes: ByteArray): Long {
        val dec = try {
            FlacDecoder(ByteArrayInputStream(bytes))
        } catch (t: Throwable) {
            return -1
        }
        val buf = IntArray(dec.maxBlockSize * dec.channels)
        var frames = 0L
        while (frames < 20_000_000L) {
            val n = try {
                dec.nextFrame(buf)
            } catch (t: Throwable) {
                break
            }
            if (n < 0) break
            frames += n
        }
        return frames
    }

    @Test(timeout = 15_000)
    fun truncatedStreamStillYieldsLeadingAudio() {
        val full = sample()
        for (cut in intArrayOf(full.size / 4, full.size / 2, full.size * 3 / 4)) {
            val frames = decodeQuietly(full.copyOf(cut))
            assertTrue("截断到 $cut 字节时应能解出前段音频，实际 $frames 帧", frames > 0)
        }
    }

    @Test(timeout = 20_000)
    fun corruptedBytesNeverHang() {
        val rnd = java.util.Random(20261025L)
        val full = sample()
        repeat(20) {
            val bytes = full.copyOf()
            // 避开文件头，专挑帧数据下手：帧头/子帧/残差各有可能被破坏
            repeat(16) {
                val i = 64 + rnd.nextInt(bytes.size - 64)
                bytes[i] = rnd.nextInt(256).toByte()
            }
            val frames = decodeQuietly(bytes)
            // 解出多少不重要，重要的是在超时内返回
            assertTrue("篡改后不应报告异常帧数 $frames", frames <= 20_000_000L)
        }
    }

    @Test(timeout = 8_000)
    fun garbageIsRejectedQuickly() {
        val junk = ByteArray(200_000) { (it * 31 and 0xFF).toByte() }
        val frames = decodeQuietly(junk)
        // 没有 fLaC 头，构造就该失败（返回 -1）；万一被当成流，也不能解出大量"音频"
        assertTrue("垃圾数据不该被当成有效流解出 $frames 帧", frames <= 0)
    }

    @Test(timeout = 15_000)
    fun zeroFilledStreamDoesNotLoopForever() {
        // 带合法 fLaC 头的全零流：最容易被误判成"同步成功、永远读不完"
        val head = byteArrayOf(
            'f'.code.toByte(), 'L'.code.toByte(), 'a'.code.toByte(), 'C'.code.toByte(),
            0x80.toByte(), 0x00, 0x00, 0x22
        )
        val bytes = ByteArray(120_000)
        head.copyInto(bytes)
        // STREAMINFO 里必须给出合法采样率，否则构造阶段就会被拒
        bytes[18] = 0x0A.toByte()  // 采样率高位，保证 STREAMINFO 合法
        bytes[19] = 0x00.toByte()
        val frames = decodeQuietly(bytes)
        // 构造失败（-1）也算受控；只要能快速返回
        assertTrue("全零流应在有限步内结束，实际 $frames 帧", frames < 1_000_000L)
    }
}
