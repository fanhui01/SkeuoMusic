package com.skeuo.music.player

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * MP3 的 ID3v2.3 写入。
 *
 * 与 FLAC 那条一样，关键不是"标签写进去了"，而是**音频帧一位不动**：
 * 写标签只是把新的 header 拼到原音频前面，中间任何一个长度算错都会让整首歌变成噪音。
 */
class Id3TagsTest {

    private fun temp(name: String): File =
        File(System.getProperty("java.io.tmpdir"), "skeuo-id3-${System.nanoTime()}-$name")

    private fun resource(name: String): ByteArray =
        javaClass.classLoader!!.getResourceAsStream(name)?.readBytes()
            ?: throw AssertionError("缺少测试资源 $name")

    @Test
    fun writesTagsAndKeepsAudioUntouched() {
        val src = temp("a.mp3").apply { writeBytes(resource("flac/t_44_stereo.mp3")) }
        val dst = temp("b.mp3")
        val cover = resource("flac/cover.jpg")

        val tags = listOf(
            "TITLE" to "迷途羔羊",
            "ARTIST" to "陈奕迅",
            "ALBUM" to "…3mm",
            "ALBUMARTIST" to "陈奕迅",
            "TRACKNUMBER" to "3",
            "DATE" to "2012"
        )
        assertTrue("写标签应成功", Id3Tags.write(src, dst, tags, cover, "[00:01.00]第一句"))

        // 音频部分必须逐字节一致
        assertArrayEquals("音频数据应原样搬运", audioOf(dst), audioOf(src))

        val parsed = readTags(dst)
        assertEquals("迷途羔羊", parsed["TIT2"])
        assertEquals("陈奕迅", parsed["TPE1"])
        assertEquals("…3mm", parsed["TALB"])
        assertEquals("陈奕迅", parsed["TPE2"])
        assertEquals("3", parsed["TRCK"])
        assertEquals("2012", parsed["TYER"])
        assertTrue("应有歌词帧", parsed.containsKey("USLT"))
        assertTrue("应有封面帧", parsed.containsKey("APIC"))
    }

    @Test
    fun replacesExistingTagsInsteadOfStacking() {
        // 模拟"重复下载"：第二次写入应替换第一次，而不是叠两层
        val src = temp("x.mp3").apply { writeBytes(resource("flac/t_44_stereo.mp3")) }
        val mid = temp("y.mp3")
        val dst = temp("z.mp3")

        assertTrue(Id3Tags.write(src, mid, listOf("TITLE" to "旧标题"), null, null))
        assertTrue(Id3Tags.write(mid, dst, listOf("TITLE" to "新标题"), null, null))

        val parsed = readTags(dst)
        assertEquals("新标题", parsed["TIT2"])
        assertFalse(parsed.values.any { it == "旧标题" })
        // 两次之后音频仍然只有一份
        assertArrayEquals(audioOf(src), audioOf(dst))
    }

    @Test
    fun dropsLegacyId3v1() {
        // 带 ID3v1 的旧文件：不删掉的话，不少播放器会优先读它，显示上一次的信息
        val base = temp("v1.mp3").apply { writeBytes(resource("flac/t_44_stereo.mp3")) }
        val withV1 = temp("v1b.mp3")
        withV1.writeBytes(base.readBytes())
        val v1 = ByteArray(128)
        "TAG".toByteArray(Charsets.ISO_8859_1).copyInto(v1, 0)
        "OLD".toByteArray(Charsets.ISO_8859_1).copyInto(v1, 3)
        withV1.appendBytes(v1)

        val dst = temp("v1c.mp3")
        assertTrue(Id3Tags.write(withV1, dst, listOf("TITLE" to "新"), null, null))

        val tail = dst.readBytes().takeLast(128).toByteArray()
        assertFalse("末尾不应再有 ID3v1", String(tail, 0, 3, Charsets.ISO_8859_1) == "TAG")
    }

    /* ---------------- 辅助 ---------------- */

    /** 取出去掉 ID3v2 头与 ID3v1 尾之后的纯音频字节 */
    private fun audioOf(f: File): ByteArray {
        val all = f.readBytes()
        var start = 0
        if (all.size > 10 && all[0] == 'I'.code.toByte() && all[1] == 'D'.code.toByte() && all[2] == '3'.code.toByte()) {
            val size = ((all[6].toInt() and 0x7F) shl 21) or ((all[7].toInt() and 0x7F) shl 14) or
                ((all[8].toInt() and 0x7F) shl 7) or (all[9].toInt() and 0x7F)
            start = 10 + size
        }
        var end = all.size
        if (end - start >= 128 &&
            all[end - 128] == 'T'.code.toByte() && all[end - 127] == 'A'.code.toByte() && all[end - 126] == 'G'.code.toByte()
        ) {
            end -= 128
        }
        return all.copyOfRange(start, end)
    }

    /** 解析 ID3v2.3 帧：文本帧用 UTF-16（BOM）解码 */
    private fun readTags(f: File): Map<String, String> {
        val map = HashMap<String, String>()
        val all = f.readBytes()
        if (all.size < 10) return map
        val size = ((all[6].toInt() and 0x7F) shl 21) or ((all[7].toInt() and 0x7F) shl 14) or
            ((all[8].toInt() and 0x7F) shl 7) or (all[9].toInt() and 0x7F)
        var p = 10
        val end = 10 + size
        while (p + 10 <= end) {
            val id = String(all, p, 4, Charsets.ISO_8859_1)
            if (id[0] == '\u0000') break
            val len = ((all[p + 4].toInt() and 0xFF) shl 24) or ((all[p + 5].toInt() and 0xFF) shl 16) or
                ((all[p + 6].toInt() and 0xFF) shl 8) or (all[p + 7].toInt() and 0xFF)
            val body = all.copyOfRange(p + 10, (p + 10 + len).coerceAtMost(all.size))
            map[id] = when {
                id == "APIC" || id == "USLT" -> body.size.toString()
                body.isNotEmpty() && body[0] == 0x01.toByte() ->
                    String(body, 1, body.size - 1, Charsets.UTF_16)
                body.isNotEmpty() -> String(body, 1, body.size - 1, Charsets.ISO_8859_1)
                else -> ""
            }
            p += 10 + len
        }
        return map
    }
}
