package com.skeuo.music.player

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import com.skeuo.music.util.BugLog
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.min

/**
 * 擦洗"走带"：真解码当前这首歌，按手转唱片的速度放出来，正放倒放都行。
 *
 * 真实唱机上，手转多快音槽就跑多快——转盘正转是正常/加速，反转就是倒放。
 * 这里用「解码到一个几秒的窗口 + 变速读指针」复现：
 *
 *  · MediaCodec 解出的 PCM 统一转成 16bit 立体声，存进 [WINDOW_SEC] 秒的窗口；
 *  · 读指针 [posAbs] 按 `角速度 × 源采样率 / 输出采样率` 每帧推进，可为负；
 *  · 读到窗口边缘就补数据；倒放把窗口前面的历史用完了，就重新 seek 一段回来；
 *  · 采样用线性插值，顺带把 96k 之类的源采样率折算到输出采样率。
 *
 * 输出端只拿 16bit 立体声，由宿主再转成 UAC / AAudio / AudioTrack 需要的格式。
 * 所有方法（除 [close]）都必须在同一个线程调用——解码器不做跨线程加锁。
 */
internal class JogReader(
    private val url: String,
    private val headers: Map<String, String>,
    /** 宿主输出的采样率：读指针按它折算步长 */
    private val outRate: Int,
    private val startMs: Int
) {

    private var ex: MediaExtractor? = null
    private var codec: MediaCodec? = null

    private var srcRate = 48_000
    private var srcCh = 2
    private var srcEnc = PcmFormat.ENC_16

    /** 立体声交织窗口：buf[0]、buf[1] 是 [baseAbs] 这一帧的左右声道 */
    private var buf = ShortArray(0)
    private var capFrames = 0
    private var baseAbs = -1L
    private var filled = 0

    /** 读指针（绝对源帧号，可带小数） */
    private var posAbs = 0.0

    private var eos = false
    private var closed = false
    private var lastRewindAt = 0L

    private val info = MediaCodec.BufferInfo()
    private var raw = ByteArray(0)
    private var conv = ByteArray(0)

    /** 打开并预填窗口；失败返回 false，调用方静音即可 */
    fun prepare(): Boolean {
        return try {
            open()
            true
        } catch (t: Throwable) {
            BugLog.log("jog", "擦洗解码器打开失败: ${t.message}")
            close()
            false
        }
    }

    private fun open() {
        val e = MediaExtractor()
        var c: MediaCodec? = null
        try {
            // 纯本地模式的 SAF Uri 必须走 Context + Uri 重载
            if (url.startsWith("content:", true)) {
                e.setDataSource(com.skeuo.music.App.ctx, android.net.Uri.parse(url), headers)
            } else {
                e.setDataSource(url, headers)
            }
            var idx = -1
            var fmt: MediaFormat? = null
            for (i in 0 until e.trackCount) {
                val f = e.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    idx = i
                    fmt = f
                    break
                }
            }
            if (idx < 0 || fmt == null) error("找不到音频轨")
            e.selectTrack(idx)
            readFormat(fmt)
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: error("未知编码")
            c = MediaCodec.createDecoderByType(mime)
            c.configure(fmt, null, null, 0)
            c.start()
            ex = e
            codec = c
            capFrames = (srcRate * WINDOW_SEC).toInt().coerceAtLeast(srcRate)
            buf = ShortArray(capFrames * 2)
            loadFrom((startMs - PRE_ROLL_MS).coerceAtLeast(0), startMs)
            BugLog.log("jog", "open rate=$srcRate ch=$srcCh start=$startMs")
        } catch (t: Throwable) {
            // 打开失败时这两个局部对象还没挂到字段上，close() 管不到它们
            try { c?.stop() } catch (x: Throwable) { }
            try { c?.release() } catch (x: Throwable) { }
            try { e.release() } catch (x: Throwable) { }
            throw t
        }
    }

    private fun readFormat(fmt: MediaFormat) {
        if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
            srcRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8000)
        }
        if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
            srcCh = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 8)
        }
        if (fmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
            try { srcEnc = PcmFormat.normalize(fmt.getInteger(MediaFormat.KEY_PCM_ENCODING)) } catch (t: Throwable) { }
        }
    }

    /** 从 [fromMs] 重新装载窗口，读指针停在 [cursorMs] */
    private fun loadFrom(fromMs: Int, cursorMs: Int) {
        val e = ex ?: return
        val c = codec ?: return
        val target = fromMs.coerceAtLeast(0)
        e.seekTo(target * 1000L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        try { c.flush() } catch (t: Throwable) { }
        eos = false
        filled = 0
        baseAbs = -1
        posAbs = cursorMs / 1000.0 * srcRate
        fillTo((srcRate * 0.22f).toInt())
    }

    /* ---------------- 解码填窗 ---------------- */

    private fun fillTo(minFrames: Int) {
        val c = codec ?: return
        val e = ex ?: return
        var guard = 0
        while (!closed && !eos && filled < minFrames && filled < capFrames && guard++ < 400) {
            val inIdx = c.dequeueInputBuffer(3_000)
            if (inIdx >= 0) {
                val ib = c.getInputBuffer(inIdx)
                if (ib == null) {
                    c.queueInputBuffer(inIdx, 0, 0, 0, 0)
                } else {
                    val size = try { e.readSampleData(ib, 0) } catch (t: Throwable) { -1 }
                    if (size < 0) {
                        c.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    } else {
                        c.queueInputBuffer(inIdx, 0, size, e.sampleTime, 0)
                        try { e.advance() } catch (t: Throwable) { }
                    }
                }
            }
            when (val outIdx = c.dequeueOutputBuffer(info, 3_000)) {
                in 0..Int.MAX_VALUE -> {
                    if (info.size > 0) {
                        val bb = try { c.getOutputBuffer(outIdx) } catch (t: Throwable) { null }
                        if (bb != null) append(bb, info)
                    }
                    c.releaseOutputBuffer(outIdx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) eos = true
                }
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    // 解码器真正用的格式以这里为准（24bit / float 都可能）
                    try { readFormat(c.outputFormat) } catch (t: Throwable) { }
                }
            }
        }
    }

    private fun append(bb: ByteBuffer, info: MediaCodec.BufferInfo) {
        val size = info.size
        if (size <= 0) return
        if (raw.size < size) raw = ByteArray(size)
        bb.position(info.offset)
        bb.limit(info.offset + size)
        try { bb.get(raw, 0, size) } catch (t: Throwable) { return }

        val need = PcmFormat.convertedSize(size, srcEnc, srcCh, PcmFormat.ENC_16, 2)
        if (need <= 0) return
        if (conv.size < need) conv = ByteArray(need)
        val len = PcmFormat.convert(raw, size, srcEnc, srcCh, PcmFormat.ENC_16, 2, conv)
        if (len <= 0) return

        // 窗口第一帧的绝对帧号来自 PTS：seek 到 sync 帧后位置才对得上
        if (baseAbs < 0) {
            baseAbs = (info.presentationTimeUs / 1_000_000.0 * srcRate).toLong()
        }
        if (filled >= capFrames) return

        val frames = min(len / 4, capFrames - filled)
        var i = 0
        var o = filled * 2
        while (i < frames) {
            buf[o] = ((conv[i * 4].toInt() and 0xFF) or (conv[i * 4 + 1].toInt() shl 8)).toShort()
            buf[o + 1] = ((conv[i * 4 + 2].toInt() and 0xFF) or (conv[i * 4 + 3].toInt() shl 8)).toShort()
            o += 2
            i++
        }
        filled += frames
    }

    /** 丢掉已经放过的头部，保留 [HISTORY_SEC] 秒历史供倒放 */
    private fun compact() {
        if (baseAbs < 0) return
        val keep = (srcRate * HISTORY_SEC).toInt()
        val drop = ((posAbs - baseAbs) - keep).toInt()
        if (drop <= 0) return
        val n = min(drop, filled)
        if (n >= filled) {
            filled = 0
            baseAbs += n
            return
        }
        System.arraycopy(buf, n * 2, buf, 0, (filled - n) * 2)
        filled -= n
        baseAbs += n
    }

    /* ---------------- 变速读 ---------------- */

    /**
     * 按 [rate]（内容秒 / 墙钟秒）读 [frames] 帧到 [out]（立体声交织），返回实际产出帧数。
     * rate = 1 是原速，负数是倒放，接近 0 输出静音（手按停转盘）。
     */
    fun render(out: ShortArray, frames: Int, rate: Float): Int {
        if (closed || srcRate <= 0) {
            out.fill(0, 0, frames * 2)
            return 0
        }
        if (filled <= 0) {
            fillTo((srcRate * 0.2f).toInt())
            if (filled <= 0) {
                out.fill(0, 0, frames * 2)
                return 0
            }
        }
        val step = rate * srcRate.toDouble() / outRate
        if (abs(step) < MIN_STEP) {
            // 手把转盘按停了：静音，但指针别动
            out.fill(0, 0, frames * 2)
            return 0
        }

        var i = 0
        while (i < frames) {
            val ok = if (step > 0) ensureAhead() else ensureBehind()
            if (!ok) break
            val block = min(frames - i, 32)
            var k = 0
            while (k < block) {
                val idx = floor(posAbs).toLong()
                val frac = (posAbs - idx).toFloat()
                val i0 = (idx - baseAbs).toInt()
                var l = 0f
                var r = 0f
                if (i0 >= 0 && i0 < filled) {
                    l = buf[i0 * 2].toFloat()
                    r = buf[i0 * 2 + 1].toFloat()
                    val i1 = i0 + 1
                    if (frac > 0f && i1 < filled) {
                        l += (buf[i1 * 2].toFloat() - l) * frac
                        r += (buf[i1 * 2 + 1].toFloat() - r) * frac
                    }
                }
                out[(i + k) * 2] = l.toInt().toShort()
                out[(i + k) * 2 + 1] = r.toInt().toShort()
                posAbs += step
                k++
            }
            i += block
        }
        // 尾巴补静音，避免残留上一块的声音
        var j = i
        while (j < frames) {
            out[j * 2] = 0
            out[j * 2 + 1] = 0
            j++
        }
        return i
    }

    private fun ensureAhead(): Boolean {
        if (baseAbs < 0) fillTo(1)
        if (baseAbs < 0) return false
        var guard = 0
        while (posAbs + 3 >= baseAbs + filled && !eos && guard++ < 4) {
            if (filled >= capFrames) compact()
            val before = filled
            fillTo(min(capFrames, filled + (srcRate * 0.35f).toInt()))
            if (filled == before) break
        }
        return posAbs + 1 < baseAbs + filled
    }

    private fun ensureBehind(): Boolean {
        if (baseAbs < 0) return false
        if (posAbs - 2 >= baseAbs) return true

        // 一路倒着甩到底：别每 10ms 就 re-seek 一次，冷却一下
        val now = SystemClock.uptimeMillis()
        if (now - lastRewindAt < REWIND_COOLDOWN_MS) {
            posAbs = (baseAbs + 2).toDouble()
            return true
        }
        lastRewindAt = now

        // 历史用完了：往回再解一段（真机上是把针往回放）
        val cursor = posAbs
        val backTo = (cursor / srcRate * 1000.0).toInt() - REWIND_MS
        loadFrom(backTo.coerceAtLeast(0), 0)
        if (baseAbs < 0) return false
        posAbs = cursor
        fillTo((cursor - baseAbs).toInt() + (srcRate * 0.25f).toInt())
        if (posAbs - 1 < baseAbs) posAbs = (baseAbs + 1).toDouble()
        return true
    }

    /** 只在持有本对象的线程调用（释放解码器） */
    fun close() {
        closed = true
        try { codec?.stop() } catch (t: Throwable) { }
        try { codec?.release() } catch (t: Throwable) { }
        try { ex?.release() } catch (t: Throwable) { }
        codec = null
        ex = null
        buf = ShortArray(0)
        filled = 0
    }

    private companion object {
        /** 窗口长度：够擦洗来回甩，又不至于太占内存（48k 立体声约 1.9MB / 5s） */
        const val WINDOW_SEC = 5.0f

        /** 读指针后面保留的历史（倒放用） */
        const val HISTORY_SEC = 1.5f

        /** 打开/重定位时往前多解一点，落针才有"前面"的声音 */
        const val PRE_ROLL_MS = 450

        /** 倒放把历史吃光后，往回重解的余量 */
        const val REWIND_MS = 1_400

        /** 步长低于这个就当转盘没动 */
        const val MIN_STEP = 1e-4

        /** 倒放触底后的重定位冷却，避免疯狂 seek */
        const val REWIND_COOLDOWN_MS = 400L
    }
}

/**
 * 手指角速度 → 走带倍速。
 *
 * 33⅓ 转 = 200°/秒，正好对应原速 1.0；甩到 800°/秒就是 4 倍速的尖啸，
 * 慢慢蹭则是 0.2 倍的低吼——和真机手转唱片一致。
 */
internal object JogRate {
    const val REF_DEG_PER_SEC = 200f
    const val MAX_RATE = 4f

    fun of(degPerSec: Float): Float {
        if (degPerSec.isNaN()) return 0f
        return (degPerSec / REF_DEG_PER_SEC).coerceIn(-MAX_RATE, MAX_RATE)
    }
}
