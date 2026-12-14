package com.skeuo.music.util

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import com.skeuo.music.App
import com.skeuo.music.R

/**
 * USB 音频设备探测。
 *
 * 说明：Android 的公开 API 里没有"把 MediaPlayer 钉死在某个 USB 声卡上"的接口，
 * 也没有真正的独占通道（bit-perfect 需要自带 UAC 驱动）。这里做的是：
 *  · 检测是否接了 USB DAC（USB 声卡插入后系统默认输出就是它）
 *  · 独占模式下改用独占音频焦点（其他 App 的媒体会停下且不会自动恢复）
 *  · 读取该 DAC 支持的采样率，配合 [AudioInfo] 展示当前流的真实规格
 */
object UsbAudio {

    fun device(ctx: Context): AudioDeviceInfo? {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null
        return try {
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull {
                it.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_USB_ACCESSORY
            }
        } catch (t: Throwable) {
            null
        }
    }

    /**
     * 按产品名挑出**同一块** USB 声卡。
     *
     * UAC 那条路用 UsbManager 找设备，AAudio/AudioTrack 这条用 AudioManager 找设备，
     * 两块 DAC 同时插着时两者可能不是同一个：UAC 抢 A、AAudio 绑 B。
     * 这里用产品名对齐；对不上就退回第一个 USB 输出（保持旧行为）。
     */
    fun deviceFor(ctx: Context, name: String?): AudioDeviceInfo? {
        val d = device(ctx) ?: return null
        if (name.isNullOrEmpty()) return d
        return try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return d
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull {
                (it.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_USB_ACCESSORY) &&
                    it.productName?.toString() == name
            } ?: d
        } catch (t: Throwable) {
            d
        }
    }

    fun name(d: AudioDeviceInfo): String {
        val n = try { d.productName?.toString().orEmpty() } catch (t: Throwable) { "" }
        return n.ifEmpty { App.ctx.getString(R.string.util_usb_audio_default_name) }
    }

    /** 设备支持的最高采样率，用于校验当前流是否被降频 */
    fun maxRate(d: AudioDeviceInfo): Int = try {
        d.sampleRates.maxOrNull() ?: 0
    } catch (t: Throwable) {
        0
    }

    fun maxChannels(d: AudioDeviceInfo): Int = try {
        d.channelCounts.maxOrNull() ?: 2
    } catch (t: Throwable) {
        2
    }
}
