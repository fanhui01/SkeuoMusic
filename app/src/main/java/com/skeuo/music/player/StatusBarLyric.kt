package com.skeuo.music.player

import android.os.Build
import com.skeuo.music.util.Lrc

/** 当前播放歌词的共享状态（Player / PlayerPage 写入，状态栏歌词从这里取当前行） */
object NowPlaying {
    @Volatile
    var songId: Long = -1

    @Volatile
    var lines: List<Lrc.Line> = emptyList()

    /**
     * 切到某首歌：**只在换歌时**清空，同一首歌重建输出（切 USB / 换音质）不动它。
     *
     * 以前这里只有 [clear]，由播放页在切歌时调用；后台切歌没人调，状态栏歌词
     * 就一直停在上一首的 id 上取不到行。现在切歌走 Player → [LyricStore]，
     * 这里只负责"当前是哪首"。
     */
    fun begin(id: Long) {
        if (id == songId) return
        // 先清 lines 再写 songId：@Volatile 的写顺序保证读者看到新 id 时
        // 一定也看到空 lines，不会出现"新歌 id + 上一首歌词"的瞬间。
        lines = emptyList()
        songId = id
        // 换歌了：上一首最后一行不该被当成"已推送过"，否则同文歌词不会再刷
        StatusBarLyric.reset()
    }

    fun clear() {
        songId = -1
        lines = emptyList()
    }
}

/**
 * Flyme 状态栏歌词（魅族官方机制，Salt Player 等同款做法）：
 *  · 媒体通知 setTicker(当前行歌词)；
 *  · 通知 flags 打上 Flyme 私有位 0x01000000（一直显示 ticker）与
 *    0x02000000（只更新 ticker，不动通知其它部分，避免闪烁）；
 *  · **不要**往 extras 里放 ticker_icon / ticker_icon_switch：Flyme 只在拿到
 *    ticker_icon 时才画歌词左边的图标，一律不放就一个图标都不画（连透明图占位也没有）。
 *
 * 行变化时用同一个通知 id 重发即可（系统对通知有速率限制，只在行变化时发，天然满足）。
 * 非 Flyme 系统不打私有 flags，也不会发 ticker-only 更新，行为与以前完全一致。
 */
object StatusBarLyric {

    const val FLAG_ALWAYS_SHOW_TICKER = 0x01000000
    const val FLAG_ONLY_UPDATE_TICKER = 0x02000000

    private var lastText: String? = null
    private var lastSentAt = 0L

    fun isFlyme(): Boolean = flyme

    private val flyme: Boolean = try {
        Build.MANUFACTURER.contains("meizu", true) ||
            Build.DISPLAY.contains("flyme", true) ||
            Build.BRAND.contains("meizu", true)
    } catch (t: Throwable) {
        false
    }

    /**
     * 歌词开头的制作人员名单（"作词 : xxx"）不该出现在状态栏上：
     * 前奏那十几秒状态栏停在歌名，比循环滚动"作词 : 赵雷"自然得多。
     */
    private val CREDIT = Regex(
        """^\s*(作词|作曲|编曲|制作人|监制|出品|发行|统筹|企划|混音|母带|录音|和声|吉他|贝斯|鼓|键盘|弦乐|音乐总监|原唱|Program|PGM|OP|SP)\s*[:：]""",
        RegexOption.IGNORE_CASE
    )

    /** 当前应显示的歌词行（无歌词/未播放返回 null） */
    fun currentLine(): String? {
        val song = Player.current() ?: return null
        if (NowPlaying.songId != song.id) return null
        val lines = NowPlaying.lines
        if (lines.isEmpty()) return null
        val pos = Player.position.toLong()
        // lines 按时间升序；二分找最后一个 time <= pos 的行。
        // 300ms 一次的 ticker 不值得线性扫几百行。
        var lo = 0
        var hi = lines.size - 1
        var idx = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (lines[mid].time <= pos) {
                idx = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        if (idx < 0) return null
        return lines[idx].text.takeIf { it.isNotBlank() && !CREDIT.containsMatchIn(it) }
    }

    /**
     * 行变化且距上次发送足够久（系统通知有速率限制）才允许推送。
     */
    fun shouldPush(text: String): Boolean {
        if (!isFlyme()) return false
        val now = System.currentTimeMillis()
        if (text == lastText) return false
        if (now - lastSentAt < 600L) return false
        lastText = text
        lastSentAt = now
        return true
    }

    fun reset() {
        lastText = null
        lastSentAt = 0L
    }
}
