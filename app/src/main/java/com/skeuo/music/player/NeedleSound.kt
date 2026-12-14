package com.skeuo.music.player

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.skeuo.music.util.UsbAudio
import com.skeuo.music.App
import kotlin.concurrent.thread
import kotlin.math.max
import kotlin.math.min

/**
 * 放针 / 抬针时的那一声"咚"。
 *
 * 只是机械噪声，不是音乐，所以仍然合成——但它必须跟正在播的东西区分开：
 * 独占输出（UAC / AAudio）时另开一条流会抢不到设备，干脆不出声，由画面负责。
 */
object NeedleSound {

    private const val RATE = 48_000
    private const val CHUNK = 240              // 5ms
    private const val DURATION_SEC = 0.32f
    private const val FADE_SEC = 0.08f

    @Volatile private var busy = false

    /** 直出独占时不要调用（见 [Player.needleDrop]） */
    fun playDrop(strength: Float = 0.4f) {
        if (busy) return
        busy = true
        thread(name = "skeuo-needle", isDaemon = true) {
            var track: AudioTrack? = null
            try {
                track = open() ?: return@thread
                val synth = CrackleSynth(System.nanoTime())
                synth.pop(strength.coerceIn(0f, 1f))
                // 合成器出的是单声道；音轨是立体声，必须复制到左右声道再写，
                // 否则 240 个 short 会被拆成 120 个立体声帧：时长减半、音色错位
                val mono = ShortArray(CHUNK)
                val buf = ShortArray(CHUNK * 2)
                val total = (DURATION_SEC * RATE).toInt()
                val fadeFrom = (total - FADE_SEC * RATE).toInt()
                var done = 0
                while (done < total) {
                    synth.render(mono, CHUNK, 0f, RATE)
                    val gain = if (done < fadeFrom) 1f
                    else max(0f, (total - done).toFloat() / (total - fadeFrom))
                    var i = 0
                    while (i < CHUNK) {
                        val v = if (gain < 0.999f) (mono[i] * gain).toInt().toShort() else mono[i]
                        buf[i * 2] = v
                        buf[i * 2 + 1] = v
                        i++
                    }
                    if (track.write(buf, 0, CHUNK * 2) < 0) break
                    done += CHUNK
                }
            } catch (t: Throwable) {
                // 没有音频设备时静默失败
            } finally {
                if (track != null) {
                    try { track.pause() } catch (e: Throwable) { }
                    try { track.flush() } catch (e: Throwable) { }
                    try { track.release() } catch (e: Throwable) { }
                }
                busy = false
            }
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
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val t = AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(fmt)
            .setBufferSizeInBytes(CHUNK * 4 * 3)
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
}
