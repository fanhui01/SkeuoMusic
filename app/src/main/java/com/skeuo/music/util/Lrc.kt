package com.skeuo.music.util

/** LRC 歌词解析（支持 [mm:ss.xx] 与一行多时间标签） */
object Lrc {

    /**
     * 一行歌词。
     *
     * [words] 非空表示这行有逐字时间（来自 yrc），绘制时会按字推进高亮；
     * 普通 LRC 只有行级时间，words 为空。
     */
    class Line(val time: Long, val text: String, val words: List<Yrc.Word> = emptyList())

    private val TAG = Regex("\\[(\\d{1,2}):(\\d{1,2})(?:[.:](\\d{1,3}))?\\]")

    /** 标准 LRC 的全局偏移（毫秒），可正可负 */
    private val OFFSET = Regex("\\[offset:\\s*([+-]?\\d+)\\s*]", RegexOption.IGNORE_CASE)

    fun parse(text: String): List<Line> {
        val out = ArrayList<Line>()
        val shift = OFFSET.find(text)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        for (raw in text.split('\n')) {
            val marks = TAG.findAll(raw).toList()
            if (marks.isEmpty()) continue
            val content = raw.substring(marks.last().range.last + 1).trim()
            if (content.isEmpty() || content.startsWith("<")) continue
            for (m in marks) {
                val min = m.groupValues[1].toLong()
                val sec = m.groupValues[2].toLong()
                val frac = when (m.groupValues[3].length) {
                    0 -> 0L
                    1 -> m.groupValues[3].toLong() * 100
                    2 -> m.groupValues[3].toLong() * 10
                    else -> m.groupValues[3].take(3).toLong()
                }
                out.add(Line((min * 60000 + sec * 1000 + frac + shift).coerceAtLeast(0), content))
            }
        }
        return out.sortedBy { it.time }
    }
}

/**
 * 逐字歌词（网易云 yrc）。
 *
 * 格式：
 * ```
 * [12345,678](12345,300,0)Hello (12645,300,0)world
 * ```
 * 行头是 `[起始ms,行时长]`，随后每个字一段 `(起始ms,时长ms,未知)` + 文本。
 * 时间是整首歌的绝对值，不是行内偏移。
 */
object Yrc {

    class Word(val start: Long, val dur: Long, val text: String)

    private val LINE = Regex("""^\[(\d+),(\d+)](.*)$""")
    private val WORD_HEAD = Regex("""\((\d+),(\d+),(-?\d+)\)""")

    fun parse(raw: String): List<Lrc.Line> {
        if (raw.isBlank()) return emptyList()
        val out = ArrayList<Lrc.Line>()
        for (line in raw.split('\n')) {
            val m = LINE.find(line.trim()) ?: continue
            val start = m.groupValues[1].toLongOrNull() ?: continue
            val body = m.groupValues[3]
            val marks = WORD_HEAD.findAll(body).toList()
            if (marks.isEmpty()) continue
            val words = ArrayList<Word>(marks.size)
            for ((i, w) in marks.withIndex()) {
                val ws = w.groupValues[1].toLongOrNull() ?: continue
                val wd = w.groupValues[2].toLongOrNull() ?: 0L
                // 文本是两个时间标签之间的全部内容，不能用 [^()]* ——
                // 歌词里本来就可能出现括号，旧写法会在 '(' 处把字截断。
                val end = if (i + 1 < marks.size) marks[i + 1].range.first else body.length
                val txt = body.substring(w.range.last + 1, end)
                if (txt.isEmpty()) continue
                words.add(Word(ws, wd, txt))
            }
            if (words.isEmpty()) continue
            val text = words.joinToString("") { it.text }.trim()
            if (text.isEmpty()) continue
            out.add(Lrc.Line(start, text, words))
        }
        return out.sortedBy { it.time }
    }
}
