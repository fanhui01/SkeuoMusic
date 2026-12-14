package com.skeuo.music.player

import com.skeuo.music.util.BugLog
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream

/**
 * 给 MP3 写 ID3v2.3 标签。
 *
 * 为什么是 v2.3 而不是 v2.4：v2.4 允许 UTF-8，但不少国产播放器（含部分车机）
 * 对 v2.4 的帧长编码（syncsafe）支持不全，读出来是乱码。v2.3 + UTF-16 是兼容性最好的组合。
 *
 * 结构：
 * ```
 * "ID3" 03 00 00 <4 字节 syncsafe 帧区长度>
 *   TIT2 / TPE1 / TALB / TPE2 / TRCK / TYER / USLT / APIC
 * 原音频数据（跳过旧 ID3v2）
 * （不写 ID3v1）
 * ```
 *
 * 旧文件末尾若带 ID3v1（最后 128 字节以 "TAG" 开头）必须去掉——
 * 很多播放器优先读 ID3v1，不去掉就会显示上一次的旧信息。
 */
object Id3Tags {

    /**
     * 把 [src] 重写为带标签的 [dst]。失败返回 false，调用方保留原文件。
     * [picture] 为 JPEG/PNG 原始字节。
     */
    fun write(
        src: File,
        dst: File,
        tags: List<Pair<String, String>>,
        picture: ByteArray?,
        lyrics: String?
    ): Boolean {
        var ok = false
        try {
            val total = src.length()
            var audioStart = 0L
            // 跳过已有的 ID3v2
            src.inputStream().use { ins ->
                val head = ByteArray(10)
                if (ins.read(head) == 10 && head[0] == 'I'.code.toByte() &&
                    head[1] == 'D'.code.toByte() && head[2] == '3'.code.toByte()
                ) {
                    audioStart = 10L + syncSafe(head, 6)
                }
            }
            var audioEnd = total
            // 去掉 ID3v1（末尾 128 字节 "TAG"）
            java.io.RandomAccessFile(src, "r").use { raf ->
                if (total >= 128) {
                    raf.seek(total - 128)
                    val b = ByteArray(3)
                    raf.readFully(b)
                    if (b[0] == 'T'.code.toByte() && b[1] == 'A'.code.toByte() && b[2] == 'G'.code.toByte()) {
                        audioEnd = total - 128
                    }
                }
            }
            if (audioEnd <= audioStart) return false

            val frames = ByteArrayOutputStream(4096)
            for ((k, v) in tags) {
                if (v.isEmpty()) continue
                when (k) {
                    "TITLE" -> frames.write(textFrame("TIT2", v))
                    "ARTIST" -> frames.write(textFrame("TPE1", v))
                    "ALBUM" -> frames.write(textFrame("TALB", v))
                    "ALBUMARTIST" -> frames.write(textFrame("TPE2", v))
                    "TRACKNUMBER" -> frames.write(textFrame("TRCK", v))
                    "DATE" -> frames.write(textFrame("TYER", v))
                    "ENCODER" -> frames.write(textFrame("TENC", v))
                }
            }
            if (!lyrics.isNullOrBlank()) frames.write(uslt(lyrics))
            if (picture != null && picture.size > 64) frames.write(apic(picture))
            val body = frames.toByteArray()

            FileOutputStream(dst).use { os ->
                os.write("ID3".toByteArray(Charsets.ISO_8859_1))
                os.write(3); os.write(0); os.write(0)
                writeSyncSafe(os, body.size)
                os.write(body)
                // 音频数据原样搬运
                src.inputStream().use { ins ->
                    var skip = audioStart
                    while (skip > 0) {
                        val n = ins.skip(skip)
                        if (n <= 0) break
                        skip -= n
                    }
                    var left = audioEnd - audioStart
                    val buf = ByteArray(64 * 1024)
                    while (left > 0) {
                        val n = ins.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                        if (n <= 0) break
                        os.write(buf, 0, n)
                        left -= n
                    }
                }
                os.flush()
            }
            ok = dst.length() > audioEnd - audioStart
        } catch (t: Throwable) {
            BugLog.log("id3", "写入失败: ${t.message}")
            ok = false
        }
        if (!ok) {
            try { dst.delete() } catch (t: Throwable) { }
        }
        return ok
    }

    /* ---------------- 帧 ---------------- */

    /** 文本帧：编码 0x01 = UTF-16 带 BOM，中文与拉丁文都能正确显示 */
    private fun textFrame(id: String, value: String): ByteArray {
        val body = ByteArrayOutputStream(value.length * 2 + 4)
        body.write(0x01)
        body.write(value.toByteArray(Charsets.UTF_16))
        return frame(id, body.toByteArray())
    }

    /** 非同步歌词：编码 + 语言 + 内容描述（空） + 正文 */
    private fun uslt(lyrics: String): ByteArray {
        val body = ByteArrayOutputStream(lyrics.length * 2 + 16)
        body.write(0x01)
        body.write("chi".toByteArray(Charsets.ISO_8859_1))
        body.write(0x00); body.write(0x00)   // UTF-16 描述符终止
        body.write(lyrics.toByteArray(Charsets.UTF_16))
        return frame("USLT", body.toByteArray())
    }

    /** 封面：类型 3 = 正面。MIME 与描述固定用 ISO-8859-1，图片数据原样 */
    private fun apic(img: ByteArray): ByteArray {
        val mime = if (img.size > 8 && img[0] == 0x89.toByte() && img[1] == 'P'.code.toByte())
            "image/png" else "image/jpeg"
        val body = ByteArrayOutputStream(img.size + 32)
        body.write(0x00)                     // 编码（只影响描述文本）
        body.write(mime.toByteArray(Charsets.ISO_8859_1))
        body.write(0x00)
        body.write(3)                        // 正面封面
        body.write(0x00)                     // 空描述
        body.write(img)
        return frame("APIC", body.toByteArray())
    }

    private fun frame(id: String, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(body.size + 10)
        out.write(id.toByteArray(Charsets.ISO_8859_1))
        // v2.3 的帧长是普通 32 位大端，不是 syncsafe（v2.4 才是）
        out.write((body.size ushr 24) and 0xFF)
        out.write((body.size ushr 16) and 0xFF)
        out.write((body.size ushr 8) and 0xFF)
        out.write(body.size and 0xFF)
        out.write(0x00); out.write(0x00)     // flags
        out.write(body)
        return out.toByteArray()
    }

    private fun syncSafe(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0x7F) shl 21) or
            ((b[off + 1].toInt() and 0x7F) shl 14) or
            ((b[off + 2].toInt() and 0x7F) shl 7) or
            (b[off + 3].toInt() and 0x7F)

    private fun writeSyncSafe(os: FileOutputStream, v: Int) {
        os.write((v ushr 21) and 0x7F)
        os.write((v ushr 14) and 0x7F)
        os.write((v ushr 7) and 0x7F)
        os.write(v and 0x7F)
    }
}
