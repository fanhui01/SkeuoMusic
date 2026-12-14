package com.skeuo.music.player

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * FLAC 标签写入的正确性。
 *
 * 重点不是"标签写进去了"，而是**写完之后音频还能一位不差地解出来**——
 * 元数据块长度一变，后面所有字节的位置都跟着移，写错一个长度字段整首歌就废了。
 */
class FlacTagsTest {

    private fun temp(name: String): File =
        File(System.getProperty("java.io.tmpdir"), "skeuo-tag-${System.nanoTime()}-$name")

    private fun resource(name: String): ByteArray =
        javaClass.classLoader!!.getResourceAsStream(name)?.readBytes()
            ?: throw AssertionError("缺少测试资源 $name")

    @Test
    fun writesTagsAndKeepsAudioBitPerfect() {
        val src = temp("src.flac").apply { writeBytes(resource("flac/t24_96_stereo.flac")) }
        val dst = temp("dst.flac")
        val cover = resource("flac/cover.jpg")

        val tags = listOf(
            "TITLE" to "迷途羔羊",
            "ARTIST" to "陈奕迅",
            "ALBUM" to "…3mm",
            "ALBUMARTIST" to "陈奕迅",
            "TRACKNUMBER" to "3",
            "UNSYNCEDLYRICS" to "[00:01.00]第一句\n[00:02.00]第二句"
        )
        assertTrue("写标签应成功", FlacTags.write(src, dst, tags, cover))
        assertTrue("产出文件应非空", dst.length() > 1000)

        // 音频必须一位不差
        assertArrayEquals("标签写入后 PCM 应完全一致", decodeAll(src), decodeAll(dst))

        val parsed = readTags(dst)
        assertEquals("迷途羔羊", parsed["TITLE"])
        assertEquals("陈奕迅", parsed["ARTIST"])
        assertEquals("…3mm", parsed["ALBUM"])
        assertEquals("陈奕迅", parsed["ALBUMARTIST"])
        assertEquals("3", parsed["TRACKNUMBER"])
        assertTrue(parsed["UNSYNCEDLYRICS"]!!.startsWith("[00:01.00]"))
        assertTrue("应写入封面", parsed.containsKey("__PICTURE__"))
    }

    @Test
    fun secondPassReplacesInsteadOfAppending() {
        // 重复下载同一首：第二次写标签应替换旧的，而不是叠一层
        val src = temp("a.flac").apply { writeBytes(resource("flac/t16_44_stereo.flac")) }
        val mid = temp("b.flac")
        val dst = temp("c.flac")

        assertTrue(FlacTags.write(src, mid, listOf("TITLE" to "旧标题"), null))
        assertTrue(FlacTags.write(mid, dst, listOf("TITLE" to "新标题"), null))

        val parsed = readTags(dst)
        assertEquals("新标题", parsed["TITLE"])
        // 旧标题不应残留
        assertFalse(parsed.values.any { it == "旧标题" })
        assertArrayEquals(decodeAll(src), decodeAll(dst))
    }

    @Test
    fun keepsOtherBlocks() {
        // SEEKTABLE / CUESHEET / APPLICATION 都要原样保留：
        // 丢了 SEEKTABLE，下载下来的歌在本地 seek 会退化成从头顺序解码
        val src = temp("s.flac").apply { writeBytes(resource("flac/t24_96_stereo.flac")) }
        val dst = temp("s2.flac")
        assertTrue(FlacTags.write(src, dst, listOf("TITLE" to "x"), null))

        val before = blockTypes(src).filter { it != 4 && it != 6 && it != 1 }
        val after = blockTypes(dst).filter { it != 4 && it != 6 && it != 1 }
        assertEquals("除注释/封面/填充外的块应一一保留", before, after)
        assertTrue("应新增 VORBIS_COMMENT", blockTypes(dst).contains(4))
        assertEquals("STREAMINFO 必须仍是第一个块", 0, blockTypes(dst).first())
    }

    @Test
    fun rejectsNonFlac() {
        val src = temp("bad.flac").apply { writeBytes(ByteArray(200) { 0x41 }) }
        val dst = temp("bad2.flac")
        assertFalse(FlacTags.write(src, dst, listOf("TITLE" to "x"), null))
        assertFalse("失败时不应留下半截文件", dst.exists())
    }

    /* ---------------- 辅助 ---------------- */

    private fun decodeAll(f: File): IntArray {
        val dec = FlacDecoder(f.inputStream())
        val buf = IntArray(dec.maxBlockSize * dec.channels)
        val out = ArrayList<Int>()
        while (true) {
            val n = dec.nextFrame(buf)
            if (n < 0) break
            for (i in 0 until n * dec.channels) out.add(buf[i])
        }
        return out.toIntArray()
    }

    private fun blockTypes(f: File): List<Int> {
        val types = ArrayList<Int>()
        f.inputStream().use { ins ->
            ins.skip(4)
            var last = false
            while (!last) {
                val h = ins.read()
                if (h < 0) break
                last = (h and 0x80) != 0
                types.add(h and 0x7F)
                val a = ins.read(); val b = ins.read(); val c = ins.read()
                val len = (a shl 16) or (b shl 8) or c
                var left = len
                while (left > 0) {
                    val n = ins.skip(left.toLong())
                    if (n <= 0) break
                    left -= n.toInt()
                }
            }
        }
        return types
    }

    /** 极简 Vorbis Comment 解析；遇到 PICTURE 只记一个标记 */
    private fun readTags(f: File): Map<String, String> {
        val map = HashMap<String, String>()
        f.inputStream().use { ins ->
            val magic = ByteArray(4)
            ins.read(magic)
            var last = false
            while (!last) {
                val h = ins.read()
                if (h < 0) break
                last = (h and 0x80) != 0
                val type = h and 0x7F
                val len = (ins.read() shl 16) or (ins.read() shl 8) or ins.read()
                val body = ByteArray(len)
                var off = 0
                while (off < len) {
                    val n = ins.read(body, off, len - off)
                    if (n <= 0) break
                    off += n
                }
                if (type == 4) {
                    var p = 0
                    fun le32(): Int {
                        val v = (body[p].toInt() and 0xFF) or ((body[p + 1].toInt() and 0xFF) shl 8) or
                            ((body[p + 2].toInt() and 0xFF) shl 16) or ((body[p + 3].toInt() and 0xFF) shl 24)
                        p += 4
                        return v
                    }
                    val vendorLen = le32()
                    p += vendorLen
                    val count = le32()
                    repeat(count) {
                        val n = le32()
                        val s = String(body, p, n, Charsets.UTF_8)
                        p += n
                        val k = s.substringBefore('=')
                        if (!map.containsKey(k)) map[k] = s.substringAfter('=')
                    }
                } else if (type == 6) {
                    map["__PICTURE__"] = body.size.toString()
                }
            }
        }
        return map
    }
}

/** 内嵌歌词读取：Vorbis Comment 解析（本地模式歌词链路的源头） */
class FlacLyricsReadTest {

    /** 按 little-endian 拼一个 VORBIS_COMMENT body */
    private fun vorbis(vararg pairs: Pair<String, String>): ByteArray {
        val bos = java.io.ByteArrayOutputStream()
        fun le32(v: Int) {
            bos.write(v and 0xFF); bos.write((v ushr 8) and 0xFF)
            bos.write((v ushr 16) and 0xFF); bos.write((v ushr 24) and 0xFF)
        }
        val vendor = "test".toByteArray(Charsets.UTF_8)
        le32(vendor.size); bos.write(vendor)
        le32(pairs.size)
        for ((k, v) in pairs) {
            val b = "$k=$v".toByteArray(Charsets.UTF_8)
            le32(b.size); bos.write(b)
        }
        return bos.toByteArray()
    }

    @Test
    fun readsLyricsField() {
        val lrc = "[00:12.00}你好\n[00:15.00]世界".replace("}", "]")
        val body = vorbis("TITLE" to "歌", "LYRICS" to lrc)
        assertEquals(lrc, FlacTags.parseLyricsFromVorbis(body))
    }

    @Test
    fun lyricsKeyIsCaseInsensitive() {
        val body = vorbis("unsyncedlyrics" to "[00:01.00]A")
        assertEquals("[00:01.00]A", FlacTags.parseLyricsFromVorbis(body))
    }

    @Test
    fun prefersLongestLyricField() {
        val body = vorbis("LYRIC" to "短", "UNSYNCEDLYRICS" to "[00:00.00]长一点的歌词")
        assertEquals("[00:00.00]长一点的歌词", FlacTags.parseLyricsFromVorbis(body))
    }

    @Test
    fun noLyricFieldReturnsEmpty() {
        val body = vorbis("TITLE" to "X", "ARTIST" to "Y")
        assertEquals("", FlacTags.parseLyricsFromVorbis(body))
    }

    @Test
    fun truncatedBodyDoesNotThrow() {
        assertEquals("", FlacTags.parseLyricsFromVorbis(byteArrayOf(1, 2, 3)))
    }
}
