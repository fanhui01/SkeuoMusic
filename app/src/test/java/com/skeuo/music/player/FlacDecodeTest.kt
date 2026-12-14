package com.skeuo.music.player

import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream

/**
 * FLAC 解码的位精确校验。
 *
 * 样本由 ffmpeg 生成（16bit/44.1k 立体声、24bit/96k 立体声、24bit/48k 单声道），
 * 参考数据是 ffmpeg 解出来的 s32le PCM。解码器输出按"原位深左对齐到 32bit"
 * 转成同样的字节序，逐字节比对——只要有一个 bit 不对就会失败。
 */
class FlacDecodeTest {

    private fun check(name: String, sr: Int, ch: Int, bits: Int) {
        val loader = javaClass.classLoader!!
        val flac = loader.getResourceAsStream("flac/$name.flac")
            ?: error("缺少样本 $name.flac")
        val raw = loader.getResourceAsStream("flac/$name.raw")?.readBytes()
            ?: error("缺少参考 $name.raw")

        val dec = FlacDecoder(flac)
        assertEquals("$name 采样率", sr, dec.sampleRate)
        assertEquals("$name 声道数", ch, dec.channels)
        assertEquals("$name 位深", bits, dec.bitsPerSample)

        val buf = IntArray(dec.maxBlockSize * dec.channels)
        val out = ByteArrayOutputStream(raw.size)
        val shift = 32 - bits
        var frames = 0L

        while (true) {
            val n = dec.nextFrame(buf)
            if (n < 0) break
            for (i in 0 until n * ch) {
                val v = buf[i] shl shift
                out.write(v and 0xFF)
                out.write((v ushr 8) and 0xFF)
                out.write((v ushr 16) and 0xFF)
                out.write((v ushr 24) and 0xFF)
            }
            frames += n
        }

        val got = out.toByteArray()
        assertEquals("$name 总帧数", (raw.size / 4 / ch).toLong(), frames)
        assertEquals("$name 输出字节数", raw.size, got.size)

        for (i in got.indices) {
            if (got[i] != raw[i]) {
                val sample = i / 4
                val frameNo = sample / ch
                fail(
                    "$name 第 $i 字节不一致（样本 $sample，帧 $frameNo）：" +
                        "got=0x${(got[i].toInt() and 0xFF).toString(16)} " +
                        "want=0x${(raw[i].toInt() and 0xFF).toString(16)}"
                )
            }
        }
    }

    @Test
    fun decodes16Bit44kStereo() = check("t16_44_stereo", 44_100, 2, 16)

    @Test
    fun decodes24Bit96kStereo() = check("t24_96_stereo", 96_000, 2, 24)

    @Test
    fun decodes24Bit48kMono() = check("t24_48_mono", 48_000, 1, 24)

    @Test
    fun decodes24Bit51Surround() = check("t24_48_51", 48_000, 6, 24)

    /**
     * 多声道不能再被压成前两声道。
     *
     * 直接验证输出链路：解码 6 声道 → [PcmFormat.packSamples] 以 6 声道打包成 S32，
     * 结果必须和 ffmpeg 的 s32le 参考逐字节一致（任何一个声道错位都会在这里暴露）。
     */
    @Test
    fun packsSixChannelsWithoutDownmix() {
        val loader = javaClass.classLoader!!
        val flac = loader.getResourceAsStream("flac/t24_48_51.flac") ?: error("缺少样本")
        val raw = loader.getResourceAsStream("flac/t24_48_51.raw")?.readBytes() ?: error("缺少参考")

        val dec = FlacDecoder(flac)
        val buf = IntArray(dec.maxBlockSize * dec.channels)
        val dst = ByteArray(dec.maxBlockSize * dec.channels * 4)
        var written = 0
        while (true) {
            val n = dec.nextFrame(buf)
            if (n < 0) break
            val len = PcmFormat.packSamples(
                buf, 0, n, dec.channels, dec.bitsPerSample, dec.channels, PcmFormat.ENC_32, dst
            )
            assertEquals("每帧打包字节数", n * dec.channels * 4, len)
            for (i in 0 until len) {
                if (dst[i] != raw[written + i]) {
                    fail("6 声道打包在字节 ${written + i} 不一致（样本 ${(written + i) / 4}）")
                }
            }
            written += len
        }
        assertEquals("总字节数", raw.size, written)
    }
}
