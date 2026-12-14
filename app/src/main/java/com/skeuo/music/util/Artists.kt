package com.skeuo.music.util

/**
 * 艺人字符串的处理。
 *
 * 网易云的 `artist` 字段把合作歌手拼在一起（`A/B`、`A feat. B`、`A、B`…），
 * 写标签时这两栏的语义完全不同：
 *
 * - `ARTIST` 保留完整两组人（谁唱的）；
 * - `ALBUMARTIST` 只能是专辑的主艺人 —— 写成"陈奕迅 feat. 王菲"的话，
 *   播放器会把这首 feat 曲目当成另一张专辑，整张专在资料库里被拆开。
 */
object Artists {

    private val split = Regex(
        """\s*(?:/|&|、|,|，|\bfeat\.?\b|\bft\.?\b|\bfeaturing\b)\s*""",
        RegexOption.IGNORE_CASE
    )

    /** 取第一个艺人；切不出来就原样返回 */
    fun primary(artist: String): String {
        val s = artist.trim()
        if (s.isEmpty()) return ""
        val first = s.split(split).firstOrNull { it.isNotBlank() }?.trim()
        return first?.takeIf { it.isNotEmpty() } ?: s
    }
}
