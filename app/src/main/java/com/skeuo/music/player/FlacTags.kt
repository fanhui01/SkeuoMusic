package com.skeuo.music.player

import com.skeuo.music.util.BugLog
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream

/**
 * 给 FLAC 写 Vorbis Comment 与封面。
 *
 * 第三方播放器（椒盐、Poweramp、车载机头）认的是**文件内嵌标签**，不是文件名。
 * 下载完只有裸音频的话，导入后是一堆"未知艺术家"。这里在入库前把元数据补上：
 *
 * ```
 * fLaC
 *   STREAMINFO      ← 原样保留（含 MD5、采样率）
 *   VORBIS_COMMENT  ← 新建：TITLE / ARTIST / ALBUM / TRACKNUMBER / UNSYNCEDLYRICS …
 *   PICTURE         ← 新建：封面（type 3 = 正面）
 *   SEEKTABLE …     ← 原样保留，seek 依赖它
 *   音频帧
 * ```
 *
 * 只重写元数据区，音频帧逐字节照搬（流式 copy，不整文件读进内存）。
 * SEEKTABLE 里存的是相对音频起点的偏移，元数据长度变了也不受影响。
 */
object FlacTags {

    private const val TYPE_STREAMINFO = 0
    private const val TYPE_PADDING = 1
    private const val TYPE_COMMENT = 4
    private const val TYPE_PICTURE = 6

    /**
     * 把 [src] 重写为带标签的 [dst]。
     *
     * 失败返回 false，调用方保留原文件即可——标签是锦上添花，不能因为它下不了歌。
     */
    fun write(src: File, dst: File, comments: List<Pair<String, String>>, picture: ByteArray?): Boolean {
        var ok = false
        try {
            FileInputStream(src).use { ins ->
                val magic = ByteArray(4)
                if (ins.read(magic) != 4 || String(magic, Charsets.ISO_8859_1) != "fLaC") return false

                val blocks = ArrayList<Pair<Int, ByteArray>>(6)
                var last = false
                while (!last) {
                    val h = ins.read()
                    if (h < 0) return false
                    last = (h and 0x80) != 0
                    val type = h and 0x7F
                    val len = readUInt24(ins)
                    if (len < 0) return false
                    val body = ByteArray(len)
                    var off = 0
                    while (off < len) {
                        val n = ins.read(body, off, len - off)
                        if (n <= 0) return false
                        off += n
                    }
                    blocks.add(type to body)
                }
                if (blocks.isEmpty() || blocks[0].first != TYPE_STREAMINFO) return false

                // 丢掉旧的注释/封面/填充，保留 STREAMINFO / SEEKTABLE / CUESHEET / APPLICATION
                val kept = blocks.filter {
                    it.first != TYPE_COMMENT && it.first != TYPE_PICTURE && it.first != TYPE_PADDING
                }

                val out = ArrayList<Pair<Int, ByteArray>>(kept.size + 2)
                out.add(kept[0])
                out.add(TYPE_COMMENT to vorbis(comments))
                if (picture != null && picture.size > 64) out.add(TYPE_PICTURE to pictureBlock(picture))
                for (i in 1 until kept.size) out.add(kept[i])

                FileOutputStream(dst).use { os ->
                    os.write("fLaC".toByteArray(Charsets.ISO_8859_1))
                    out.forEachIndexed { i, (type, data) ->
                        val flag = if (i == out.size - 1) 0x80 else 0
                        os.write(flag or type)
                        os.write((data.size ushr 16) and 0xFF)
                        os.write((data.size ushr 8) and 0xFF)
                        os.write(data.size and 0xFF)
                        os.write(data)
                    }
                    // 此刻 ins 正好停在第一个音频帧，直接顺着拷
                    ins.copyTo(os, 64 * 1024)
                    os.flush()
                }
                ok = dst.length() > src.length() / 2
            }
        } catch (t: Throwable) {
            BugLog.log("flacTags", "写入失败: ${t.message}")
            ok = false
        }
        if (!ok) {
            try { dst.delete() } catch (t: Throwable) { }
        }
        return ok
    }

    /* ---------------- Vorbis Comment ---------------- */

    private fun vorbis(list: List<Pair<String, String>>): ByteArray {
        val bos = ByteArrayOutputStream(1024)
        val vendor = "Skeuo Music".toByteArray(Charsets.UTF_8)
        le32(bos, vendor.size)
        bos.write(vendor)
        // count 必须等于实际写出的 comment 数；空 value 被跳过时不能还按 list.size 写
        val valid = list.filter { it.second.isNotEmpty() }
        le32(bos, valid.size)
        for ((k, v) in valid) {
            val b = "$k=$v".toByteArray(Charsets.UTF_8)
            le32(bos, b.size)
            bos.write(b)
        }
        return bos.toByteArray()
    }

    private fun le32(os: ByteArrayOutputStream, v: Int) {
        os.write(v and 0xFF)
        os.write((v ushr 8) and 0xFF)
        os.write((v ushr 16) and 0xFF)
        os.write((v ushr 24) and 0xFF)
    }

    /* ---------------- PICTURE ---------------- */

    private fun pictureBlock(img: ByteArray): ByteArray {
        val mime = when {
            img.size > 8 && img[0] == 0x89.toByte() && img[1] == 'P'.code.toByte() -> "image/png"
            else -> "image/jpeg"
        }
        val (w, h) = imageSize(img)
        val desc = ByteArray(0)
        val bos = ByteArrayOutputStream(img.size + 64)
        be32(bos, 3)                       // picture type 3 = front cover
        val m = mime.toByteArray(Charsets.US_ASCII)
        be32(bos, m.size)
        bos.write(m)
        be32(bos, desc.size)
        bos.write(desc)
        be32(bos, w)
        be32(bos, h)
        be32(bos, 24)                      // color depth
        be32(bos, 0)                       // indexed colors
        be32(bos, img.size)
        bos.write(img)
        return bos.toByteArray()
    }

    private fun be32(os: ByteArrayOutputStream, v: Int) {
        os.write((v ushr 24) and 0xFF)
        os.write((v ushr 16) and 0xFF)
        os.write((v ushr 8) and 0xFF)
        os.write(v and 0xFF)
    }

    /** 从 JPEG / PNG 头里取宽高。取不到就写 0——多数播放器能容忍 */
    private fun imageSize(b: ByteArray): Pair<Int, Int> {
        try {
            if (b.size > 24 && b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte()) {
                val w = ((b[16].toInt() and 0xFF) shl 24) or ((b[17].toInt() and 0xFF) shl 16) or
                    ((b[18].toInt() and 0xFF) shl 8) or (b[19].toInt() and 0xFF)
                val h = ((b[20].toInt() and 0xFF) shl 24) or ((b[21].toInt() and 0xFF) shl 16) or
                    ((b[22].toInt() and 0xFF) shl 8) or (b[23].toInt() and 0xFF)
                return w to h
            }
            if (b.size > 4 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte()) {
                var i = 2
                while (i + 9 < b.size) {
                    if (b[i].toInt() and 0xFF != 0xFF) { i++; continue }
                    val marker = b[i + 1].toInt() and 0xFF
                    // SOF0..SOF15，排除 DHT(C4) / JPG(C8) / DAC(CC)
                    if (marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) {
                        val h = ((b[i + 5].toInt() and 0xFF) shl 8) or (b[i + 6].toInt() and 0xFF)
                        val w = ((b[i + 7].toInt() and 0xFF) shl 8) or (b[i + 8].toInt() and 0xFF)
                        return w to h
                    }
                    val seg = ((b[i + 2].toInt() and 0xFF) shl 8) or (b[i + 3].toInt() and 0xFF)
                    i += 2 + seg
                }
            }
        } catch (t: Throwable) {
        }
        return 0 to 0
    }

    private fun readUInt24(ins: FileInputStream): Int {
        val a = ins.read()
        val b = ins.read()
        val c = ins.read()
        if (a < 0 || b < 0 || c < 0) return -1
        return (a shl 16) or (b shl 8) or c
    }

    /* ---------------- 读取内嵌歌词 ---------------- */

    /**
     * 从 FLAC 文件头读内嵌歌词（Vorbis Comment 的 LYRICS 字段）。
     *
     * 只解析元数据区，遇到第一个音频帧就停；不入内存整文件。
     * 供本地模式扫描用——第三方下载的 FLAC 常把 LRC/纯文本歌词写在
     * `LYRICS` / `UNSYNCEDLYRICS` 里，MediaMetadataRetriever 取不到这一项。
     *
     * @param ins 指向 FLAC 开头的流（content:// 用 ContentResolver 打开）
     * @return 歌词原文（可能是 LRC，也可能是纯文本），没有返回空串
     */
    fun readLyrics(ins: InputStream): String = try {
        val magic = ByteArray(4)
        if (ins.read(magic) != 4 || String(magic, Charsets.ISO_8859_1) != "fLaC") {
            ""
        } else {
            var result = ""
            var last = false
            while (!last && result.isEmpty()) {
                val h = ins.read()
                if (h < 0) break
                last = (h and 0x80) != 0
                val type = h and 0x7F
                val len = readUInt24Stream(ins)
                if (len < 0) break
                if (type == TYPE_COMMENT) {
                    val body = ByteArray(len)
                    var off = 0
                    while (off < len) {
                        val n = ins.read(body, off, len - off)
                        if (n <= 0) break
                        off += n
                    }
                    if (off == len) result = parseLyricsFromVorbis(body)
                } else {
                    // 跳过其他块（ STREAMINFO / PICTURE / SEEKTABLE … ），只读不存
                    var left = len
                    val skip = ByteArray(8192)
                    while (left > 0) {
                        val n = ins.read(skip, 0, minOf(left, skip.size))
                        if (n <= 0) break
                        left -= n
                    }
                }
            }
            result
        }
    } catch (t: Throwable) {
        BugLog.log("flacTags", "读歌词失败: ${t.message}")
        ""
    }

    /**
     * 解析 VORBIS_COMMENT 块，挑出歌词字段。纯函数、可单测。
     *
     * Vorbis Comment 的长度都是 **little-endian**（与 PICTURE 块相反）：
     * vendorLen(4) + vendor + count(4) + [ len(4) + "KEY=value" ] × count
     */
    internal fun parseLyricsFromVorbis(body: ByteArray): String {
        try {
            if (body.size < 8) return ""
            var p = 0
            fun le32(): Int {
                val v = (body[p].toInt() and 0xFF) or
                    ((body[p + 1].toInt() and 0xFF) shl 8) or
                    ((body[p + 2].toInt() and 0xFF) shl 16) or
                    ((body[p + 3].toInt() and 0xFF) shl 24)
                p += 4
                return v
            }
            val vendorLen = le32()
            if (vendorLen < 0 || vendorLen > body.size - p) return ""
            p += vendorLen
            val count = le32()
            if (count < 0 || count > 10000) return ""
            var best = ""
            for (i in 0 until count) {
                if (p + 4 > body.size) break
                val len = le32()
                if (len < 0 || len > body.size - p) break
                val item = String(body, p, len, Charsets.UTF_8)
                p += len
                val eq = item.indexOf('=')
                if (eq <= 0) continue
                val key = item.substring(0, eq).trim().uppercase()
                if (key !in LYRIC_KEYS) continue
                val value = item.substring(eq + 1)
                // 有些写入器把整段歌词塞在一条里，也有的拆成多条；取最长的一条
                if (value.length > best.length) best = value
            }
            return best
        } catch (t: Throwable) {
            return ""
        }
    }

    private val LYRIC_KEYS = setOf("LYRICS", "UNSYNCEDLYRICS", "LYRIC", "LYRICTEXT")

    private fun readUInt24Stream(ins: InputStream): Int {
        val a = ins.read()
        val b = ins.read()
        val c = ins.read()
        if (a < 0 || b < 0 || c < 0) return -1
        return (a shl 16) or (b shl 8) or c
    }
}
