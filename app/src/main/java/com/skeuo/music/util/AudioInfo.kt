package com.skeuo.music.util

import android.media.MediaExtractor
import android.media.MediaFormat
import com.skeuo.music.api.Http
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 读取正在播放的音频流的真实规格（采样率 / 位深 / 声道 / 编码）。
 *
 * · 采样率：MediaExtractor 读容器头，最可靠
 * · 位深：无损 FLAC 从 STREAMINFO 里解析（20bit 采样率 + 5bit 位深都在头部）；
 *         有损格式解码后是 16bit PCM，按 16 计
 */
object AudioInfo {

    data class Info(
        val sampleRate: Int,
        val bits: Int,
        val channels: Int,
        val codec: String
    ) {
        val rateText: String get() = fmtRate(sampleRate)
        val bitsText: String get() = if (bits > 0) "$bits bit" else "-- bit"
    }

    fun probe(url: String): Info? {
        if (url.isEmpty()) return null
        // 探测只拿音频头，不需要登录态。把 MUSIC_U 发给任意 CDN/跳转域名
        // 既无必要，也会在重定向时把 Cookie 泄到第三方。
        val headers = HashMap<String, String>().apply {
            put("User-Agent", Http.UA)
        }

        var rate = 0
        var channels = 0
        var mime = ""
        var ex: MediaExtractor? = null
        try {
            ex = MediaExtractor()
            if (url.startsWith("content:", true)) {
                ex.setDataSource(com.skeuo.music.App.ctx, android.net.Uri.parse(url), headers)
            } else {
                ex.setDataSource(url, headers)
            }
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                val m = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (!m.startsWith("audio/")) continue
                if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                mime = m
                break
            }
        } catch (t: Throwable) {
            // 有些 CDN 不允许 MediaExtractor 二次连接，退回只解析头部
        } finally {
            // setDataSource 失败时旧写法不会走到 release，每次探测都会漏一个解封装器
            try { ex?.release() } catch (t: Throwable) { }
        }

        val isFlac = mime.contains("flac") || url.contains(".flac", true)
        var bits = if (isFlac) 0 else 16
        if (isFlac) {
            val h = flacHeader(url, headers)
            if (h != null) {
                if (rate == 0) rate = h.sampleRate
                if (channels == 0) channels = h.channels
                bits = h.bits
            }
            if (bits == 0) bits = 16
        }
        if (rate <= 0) return null
        if (channels <= 0) channels = 2
        return Info(rate, bits, channels, codecName(mime, url))
    }

    internal data class Flac(val sampleRate: Int, val bits: Int, val channels: Int)

    /** FLAC 前 8KB：fLaC + STREAMINFO（20bit 采样率 / 3bit 声道 / 5bit 位深都打包在第 10~17 字节） */
    private fun flacHeader(url: String, headers: Map<String, String>): Flac? {
        // 纯本地模式的 SAF Uri / 绝对路径：直接读前 8KB，不走 HTTP Range
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) {
            return localFlacHeader(url)
        }
        var conn: HttpURLConnection? = null
        val buf = ByteArray(8192)
        var n = 0
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 6000
                readTimeout = 6000
                for ((k, v) in headers) setRequestProperty(k, v)
                setRequestProperty("Range", "bytes=0-8191")
            }
            conn.inputStream.use { ins ->
                while (n < buf.size) {
                    val r = ins.read(buf, n, buf.size - n)
                    if (r <= 0) break
                    n += r
                }
            }
        } catch (t: Throwable) {
            return null
        } finally {
            try { conn?.disconnect() } catch (t: Throwable) { }
        }
        return parseFlac(buf, n)
    }

    private fun localFlacHeader(url: String): Flac? {
        val buf = ByteArray(8192)
        var n = 0
        try {
            val ins: java.io.InputStream? = if (url.startsWith("content:", true)) {
                com.skeuo.music.App.ctx.contentResolver.openInputStream(android.net.Uri.parse(url))
            } else {
                java.io.FileInputStream(url)
            }
            ins?.use {
                while (n < buf.size) {
                    val r = it.read(buf, n, buf.size - n)
                    if (r <= 0) break
                    n += r
                }
            }
        } catch (t: Throwable) {
            return null
        }
        return parseFlac(buf, n)
    }

    /** 从 FLAC 头部字节解析 STREAMINFO（纯函数，可单测） */
    internal fun parseFlac(buf: ByteArray, n: Int): Flac? {
        if (n < 42) return null

        // 文件头可能带 id3 等标签，前 64 字节内找 fLaC
        var off = -1
        for (i in 0 until minOf(n - 4, 64)) {
            if (buf[i] == 'f'.code.toByte() && buf[i + 1] == 'L'.code.toByte() &&
                buf[i + 2] == 'a'.code.toByte() && buf[i + 3] == 'C'.code.toByte()
            ) {
                off = i
                break
            }
        }
        if (off < 0) return null

        val blockType = buf[off + 4].toInt() and 0x7F
        if (blockType != 0) return null // 第一个元数据块必须是 STREAMINFO

        val s = off + 8
        if (s + 18 > n) return null
        val b10 = buf[s + 10].toInt() and 0xFF
        val b11 = buf[s + 11].toInt() and 0xFF
        val b12 = buf[s + 12].toInt() and 0xFF
        val b13 = buf[s + 13].toInt() and 0xFF

        val rate = (b10 shl 12) or (b11 shl 4) or (b12 shr 4)
        val ch = ((b12 and 0x0E) shr 1) + 1
        val bits = (((b12 and 0x01) shl 4) or ((b13 and 0xF0) shr 4)) + 1
        if (rate <= 0 || bits <= 0) return null
        return Flac(rate, bits, ch)
    }

    private fun codecName(mime: String, url: String): String = when {
        mime.contains("flac") || url.contains(".flac", true) -> "FLAC"
        mime.contains("alac") -> "ALAC"
        mime.contains("mp4a") || mime.contains("aac") -> "AAC"
        mime.contains("mpeg") || url.contains(".mp3", true) -> "MP3"
        mime.contains("opus") -> "OPUS"
        mime.contains("vorbis") -> "VORBIS"
        else -> if (mime.isEmpty()) "AUDIO" else mime.substringAfter('/').uppercase()
    }

    /** 44100 → 44.1 kHz，48000 → 48 kHz */
    fun fmtRate(r: Int): String {
        if (r <= 0) return "-- kHz"
        val k = r / 1000.0
        return if (abs(k - k.roundToInt()) < 0.05) "${k.roundToInt()} kHz"
        else String.format(java.util.Locale.US, "%.1f kHz", k)
    }
}
