package com.skeuo.music.player

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import com.skeuo.music.App
import com.skeuo.music.util.BugLog
import com.skeuo.music.util.UsbAudio
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min

/**
 * MediaPlayer 模式下的擦洗声：另开一条低延迟音轨，把 [JogReader] 放出来的
 * 真实音频（可变速、可倒放）送出去。
 *
 * 为什么不能直接用 MediaPlayer：它没法倒放，变速也只有正向且延迟高。
 * 换音质/切歌时 MediaPlayer 自己会重建，这条音轨只在手指按在唱片上的那一小段时间存在。
 */
object JogAudio {

    private const val RATE = 48_000
    private const val CHUNK = 480          // 10ms
    private const val FADE_IN_SEC = 0.008f
    private const val FADE_OUT_SEC = 0.030f

    @Volatile private var rate = 0f
    private var thread: Thread? = null
    private var alive = AtomicBoolean(false)

    fun start(url: String, headers: Map<String, String>, atMs: Int) {
        stop()
        val flag = AtomicBoolean(true)
        alive = flag
        rate = 0f
        thread = Thread({ loop(url, headers, atMs, flag) }, "skeuo-jog").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    /** 手指角速度（度/秒） */
    fun rate(degPerSec: Float) {
        rate = JogRate.of(degPerSec)
    }

    fun stop() {
        alive.set(false)
        thread = null
    }

    private fun loop(url: String, headers: Map<String, String>, atMs: Int, flag: AtomicBoolean) {
        val reader = JogReader(url, headers, RATE, atMs)
        val track = try { open() } catch (t: Throwable) { null }
        if (track == null || !reader.prepare()) {
            reader.close()
            release(track)
            BugLog.log("jog", "MediaPlayer 擦洗通道打开失败")
            return
        }
        val buf = ShortArray(CHUNK * 2)
        var gain = 0f
        var lastRate = 0f
        try {
            while (flag.get() || gain > 0.001f) {
                val active = flag.get()
                val r = if (active) rate else lastRate
                if (active) lastRate = rate
                reader.render(buf, CHUNK, r)

                val step = CHUNK.toFloat() / RATE
                gain = if (active) min(1f, gain + step / FADE_IN_SEC)
                else max(0f, gain - step / FADE_OUT_SEC)
                if (gain < 0.999f) {
                    var i = 0
                    while (i < CHUNK) {
                        buf[i * 2] = (buf[i * 2] * gain).toInt().toShort()
                        buf[i * 2 + 1] = (buf[i * 2 + 1] * gain).toInt().toShort()
                        i++
                    }
                }
                val n = try { track.write(buf, 0, buf.size) } catch (t: Throwable) { -1 }
                if (n < 0) break
            }
        } catch (t: Throwable) {
            Log.w("SkeuoJog", "jog loop: ${t.message}")
        } finally {
            reader.close()
            release(track)
        }
    }

    private fun open(): AudioTrack? {
        val fmt = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(RATE)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .build()
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val t = AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(fmt)
            .setBufferSizeInBytes(CHUNK * 4 * 4)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        if (t.state != AudioTrack.STATE_INITIALIZED) {
            t.release()
            return null
        }
        try { UsbAudio.device(App.ctx)?.let { t.setPreferredDevice(it) } } catch (e: Throwable) { }
        t.play()
        return t
    }

    private fun release(t: AudioTrack?) {
        if (t == null) return
        try { t.pause() } catch (e: Throwable) { }
        try { t.flush() } catch (e: Throwable) { }
        try { t.release() } catch (e: Throwable) { }
    }
}
