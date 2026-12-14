package com.skeuo.music.player

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.util.Log
import com.skeuo.music.App
import com.skeuo.music.util.BugLog

/**
 * 后台保活的"静音占位流"。
 *
 * 为什么需要它：UAC 直出时我们绕开了 AudioFlinger，系统里**没有任何一条活跃的音频输出**，
 * 于是 Android（尤其是国产 ROM）认为这个进程没有在播放媒体，App 一进后台就被冻结/降权：
 * USB 等时传输直接停摆（日志实测 8.2 秒只完成 22 个 URB），回到前台立刻恢复。
 *
 * 做法：开一条音量 0 的静态循环 AudioTrack。它只写一次静音数据、无限循环，CPU 开销几乎为零，
 * 但会让系统把这个进程登记为"正在播放媒体"，从而获得后台豁免。
 *
 * 关键：这条占位流**必须钉在内置扬声器上**。UAC 独占时那块 USB 声卡已经被
 * force claim 摘掉了（ALSA card 都不存在），默认路由却仍然指向它：
 * 轻则 AudioFlinger 反复重试打开一个不存在的设备，重则触发 HAL 重启把 USB 设备
 * reset 掉，把好不容易拿到的独占打飞。
 *
 * 只在真的走 UAC 直出时才启用；回退到 AAudio / AudioTrack / MediaPlayer 时本来就
 * 有系统音频流，不需要占位。
 */
object KeepAlive {

    private const val TAG = "SkeuoKeep"
    private const val RATE = 44100
    private var track: AudioTrack? = null

    @Volatile
    var active: Boolean = false
        private set

    /** 内置扬声器（拿不到就用听筒，再拿不到就让系统自己选） */
    private fun speaker(): AudioDeviceInfo? = try {
        val am = App.ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null
        val outs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        outs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            ?: outs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
    } catch (t: Throwable) {
        null
    }

    /** 解码线程会 start、主线程会 stop，必须串行化，否则可能同时建/放两条占位流 */
    @Synchronized
    fun start() {
        if (active) return
        var t: AudioTrack? = null
        try {
            val channel = AudioFormat.CHANNEL_OUT_STEREO
            val fmt = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(RATE)
                .setChannelMask(channel)
                .build()
            val silence = ByteArray(RATE * 4 / 2)          // 0.5 秒静音（4 字节/帧）
            t = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(silence.size)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            val written = t.write(silence, 0, silence.size)
            if (written < silence.size) {
                BugLog.log("keep", "静音占位流写入不足，放弃保活")
                return
            }
            // 钉到内置扬声器：别去碰正在被独占的那块 USB 声卡
            val sp = speaker()
            if (sp != null) {
                try { t.setPreferredDevice(sp) } catch (e: Throwable) { }
            }
            val frames = silence.size / 4
            t.setLoopPoints(0, frames, -1)                  // 无限循环
            try { t.setVolume(0f) } catch (e: Throwable) { }
            t.play()
            track = t
            t = null
            active = true
            BugLog.log("keep", "静音占位流已启动（route=${sp?.type ?: -1}）")
        } catch (t2: Throwable) {
            Log.w(TAG, "keep alive failed: ${t2.message}")
            BugLog.log("keep", "占位流启动失败: ${t2.message}")
        } finally {
            // 任何一步失败都要释放局部 track，否则占位流会泄漏到进程结束
            try { t?.release() } catch (e: Throwable) { }
        }
    }

    @Synchronized
    fun stop() {
        val t = track ?: return
        track = null
        active = false
        try { t.stop() } catch (e: Throwable) { }
        try { t.flush() } catch (e: Throwable) { }
        try { t.release() } catch (e: Throwable) { }
        BugLog.log("keep", "静音占位流已停止")
    }
}
