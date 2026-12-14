package com.skeuo.music.player

import com.skeuo.music.App
import com.skeuo.music.util.BugLog
import com.skeuo.music.util.Prefs
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream

/**
 * 音频落盘缓存（只服务自解码 / 独占那条路，MediaPlayer 不接入）。
 *
 * 三个参数，各自管一件事，**互相不重叠**：
 *
 * | 参数 | 管什么 | 为 0 时 |
 * |---|---|---|
 * | 保留天数 `Prefs.cacheDays` | 多久没听就清掉 | 不按时间淘汰（**不等于关缓存**） |
 * | 容量上限 `Prefs.cacheMaxMb` | 目录最多占多大 | 不限容量（设置里最低档 512MB） |
 * | 在用保护（本类 `pinned`） | 当前曲（含无缝切换后的新曲）绝不删 | —— |
 *
 * ### 冲突怎么裁（这是本类存在的意义）
 *
 * 三个条件可能同时命中同一首歌（既过期、又超容量、但正在播），必须有一个
 * **确定的优先级**，否则两套淘汰逻辑会互相"复活"对方的删除动作：
 *
 * 1. **保护优先**：`pinned` 的文件任何规则都不删；哪怕它一个人就超过容量上限，
 *    也只允许超限，不做"删掉正在播的那首让数字好看"的蠢事。
 * 2. **先时间、后容量**：天数淘汰先跑一遍，容量判断基于**剔除后**的剩余量重算，
 *    所以同一文件不会因为"既过期又超量"被算两次。
 * 3. **容量是软上限**：只在超限时按"最久没听"逐首删到线上；删完若仍超
 *    （剩下的全是受保护文件），就停在超限状态，等它们自然过期。
 * 4. **天数 0 = 不按时间删**，不是"关闭缓存"。关缓存是 `Prefs.cacheEnabled`，
 *    两者不要混：用户可能想"一直留着但别超过 2GB"。
 *
 * ### 落盘原子性
 *
 * 写 `.part` → 写完且长度与 `Content-Length` 一致 → `rename` 成 `<key>.flac`。
 * 命中只看 `.flac`，所以**永远不会读到半截文件**；进程被杀留下的 `.part`
 * 由下次 [sweep] 无条件清掉（正在写的那个除外）。
 */
object AudioCache {

    private const val SUB_DIR = "audio"

    /** 保护 + 正在写的 key，两个集合都由 [lock] 守着 */
    private val lock = Any()
    private val pinned = LinkedHashSet<String>()
    private val writing = HashSet<String>()

    // ---------------------------------------------------------------- 目录与 key

    fun dir(): File {
        val d = File(App.ctx.cacheDir, SUB_DIR)
        if (!d.isDirectory) d.mkdirs()
        return d
    }

    /**
     * 缓存 key 必须带音质档位：切音质是**另一条流**，
     * 用同一个 key 会把 320k 的缓存当成 24bit 播出去（声音对不上，长度也可能不够）。
     */
    fun key(songId: Long, quality: Int): String =
        "$songId-q${quality.coerceIn(0, 3)}"

    fun fileOf(key: String): File = File(dir(), "$key.flac")

    fun partOf(key: String): File = File(dir(), "$key.part")

    /**
     * 已经缓存的歌曲 id（去重，不区分音质）。
     *
     * 只给歌词回填用：升级到带磁盘歌词的版本后，之前缓存的歌没有本地歌词，
     * 需要知道"哪些歌已经在本地"才能补（见 `LyricStore.prefetch`）。
     */
    fun cachedSongIds(): List<Long> = try {
        dir().listFiles()?.mapNotNull { f ->
            val n = f.name
            if (!n.endsWith(".flac")) null else n.removeSuffix(".flac").substringBefore('-').toLongOrNull()
        }?.distinct() ?: emptyList()
    } catch (t: Throwable) {
        emptyList()
    }

    fun enabled(): Boolean = Prefs.cacheEnabled

    fun maxBytes(): Long = Prefs.cacheMaxMb.coerceAtLeast(0).toLong() * 1024L * 1024L

    fun days(): Int = Prefs.cacheDays.coerceAtLeast(0)

    // ---------------------------------------------------------------- 命中

    /**
     * 命中返回完整文件（并把它的"最后使用时间"刷新到此刻），否则 null。
     *
     * 刷新 mtime 很重要：只读不写不会改 mtime，若不刷新，"每天都听的老歌"
     * 会在第 8 天被当成"7 天没听"删掉。
     */
    fun hit(key: String?): File? {
        if (key == null || !enabled()) return null
        val f = fileOf(key)
        if (!f.isFile || f.length() <= 0L) return null
        try { f.setLastModified(System.currentTimeMillis()) } catch (t: Throwable) { }
        return f
    }

    // ---------------------------------------------------------------- 在用保护

    fun protect(key: String?) {
        if (key == null) return
        synchronized(lock) { pinned.add(key) }
    }

    fun unprotect(key: String?) {
        if (key == null) return
        synchronized(lock) { pinned.remove(key) }
    }

    fun pinnedKeys(): Set<String> = synchronized(lock) { HashSet(pinned) }

    // ---------------------------------------------------------------- 写入

    /**
     * 为这次网络读取开一条落盘通道。
     *
     * [expect] 是 HTTP 的 `Content-Length`；拿不到（分块传输 / -1）就直接放弃缓存——
     * 没有预期长度就无法判断"写完没写完"，宁可这首不缓存，也不要落一堆半截文件。
     */
    fun tee(key: String, expect: Long): Tee? {
        if (!enabled() || expect <= 0L) return null
        synchronized(lock) {
            // 同一首同时只允许一个写者：并发写同一个 .part 会互相截断
            if (!writing.add(key)) return null
        }
        return try {
            Tee(key, expect)
        } catch (t: Throwable) {
            synchronized(lock) { writing.remove(key) }
            null
        }
    }

    /** 边读边写；close 时决定"提交"还是"丢弃" */
    class Tee internal constructor(
        private val key: String,
        private val expect: Long
    ) : OutputStream() {

        private val part = partOf(key)
        private var out: FileOutputStream? = FileOutputStream(part)
        private var written = 0L
        private var done = false

        override fun write(b: Int) {
            val o = out ?: return
            if (written >= expect) return
            try {
                o.write(b)
                written += 1
            } catch (t: Throwable) {
                abort()
            }
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            val o = out ?: return
            val room = expect - written
            if (room <= 0L) return
            val n = minOf(len.toLong(), room).toInt()
            try {
                o.write(b, off, n)
                written += n
            } catch (t: Throwable) {
                abort()
            }
        }

        override fun flush() {
            try { out?.flush() } catch (t: Throwable) { }
        }

        override fun close() {
            if (done) return
            done = true
            val o = out
            out = null
            try { o?.flush() } catch (t: Throwable) { }
            try { o?.close() } catch (t: Throwable) { }
            val ok = written == expect && part.length() == expect
            if (ok) commit() else abort()
            synchronized(lock) { writing.remove(key) }
        }

        private fun commit() {
            val dst = fileOf(key)
            try {
                if (dst.exists()) dst.delete()
                if (!part.renameTo(dst)) throw IllegalStateException("rename fail")
                BugLog.log("cache", "commit $key ${expect / 1024}KB")
                maybeSweep()
            } catch (t: Throwable) {
                BugLog.log("cache", "commit fail $key: ${t.message}")
                abort()
            }
        }

        private fun abort() {
            try { out?.close() } catch (t: Throwable) { }
            out = null
            try { if (part.exists()) part.delete() } catch (t: Throwable) { }
        }
    }

    // ---------------------------------------------------------------- 清扫

    private val commits = java.util.concurrent.atomic.AtomicInteger()

    /**
     * 落盘几次后抽查一次容量。
     *
     * 不每次 commit 都扫：扫一遍要 stat 整个目录，放在解码线程上会挤掉读盘时间。
     * 也不能只在启动时扫：一次连续下载十几首就能把 2GB 顶穿。
     */
    private fun maybeSweep() {
        if (commits.incrementAndGet() % 4 != 0) return
        val cap = maxBytes()
        if (cap <= 0L || bytes() <= cap) return
        Thread({
            try { sweep() } catch (t: Throwable) { }
        }, "cache-sweep").apply { isDaemon = true; start() }
    }

    /**
     * 清掉残留 `.part`，再按"天数 → 容量"淘汰完整文件。
     *
     * 由 App 启动时的后台线程调用，**不要在音频线程里同步跑**（几百个文件的
     * stat + delete 足以拖出一次欠载）。
     */
    fun sweep(now: Long = System.currentTimeMillis()) {
        // 总开关关掉 = 不缓存：把上一轮留下的文件全清掉，别让"关了还在占空间"。
        // 受保护的（正在播的那首）留着——它可能正被解码线程读着。
        if (!enabled()) {
            val n = clearAll()
            if (n > 0) BugLog.log("cache", "disabled, cleared=$n")
            return
        }
        val d = dir()
        val files = d.listFiles() ?: return
        val inFlight = synchronized(lock) { HashSet(writing) }
        val keep = pinnedKeys()

        var removed = 0
        for (f in files) {
            val n = f.name
            if (!n.endsWith(".part")) continue
            val k = n.removeSuffix(".part")
            if (k in inFlight) continue          // 正在写，别动
            if (f.delete()) removed++
        }

        val entries = ArrayList<Entry>()
        for (f in files) {
            val n = f.name
            if (!n.endsWith(".flac")) continue
            entries.add(
                Entry(
                    key = n.removeSuffix(".flac"),
                    size = f.length(),
                    lastUsed = f.lastModified(),
                    pinned = n.removeSuffix(".flac") in keep
                )
            )
        }
        val victims = planEvict(entries, now, days(), maxBytes())
        for (k in victims) {
            if (fileOf(k).delete()) removed++
        }
        if (removed > 0) BugLog.log("cache", "sweep removed=$removed left=${bytes() / 1024}KB")
    }

    fun bytes(): Long = try {
        dir().listFiles()?.sumOf { it.length() } ?: 0L
    } catch (t: Throwable) {
        0L
    }

    fun count(): Int = try {
        dir().listFiles()?.count { it.name.endsWith(".flac") } ?: 0
    } catch (t: Throwable) {
        0
    }

    /** 清空（受保护的不动：正在播的那首被删会断音） */
    fun clearAll(): Int {
        val keep = pinnedKeys()
        var n = 0
        dir().listFiles()?.forEach { f ->
            val name = f.name
            val k = name.substringBeforeLast('.')
            if (k in keep) return@forEach
            if (f.delete()) n++
        }
        return n
    }

    // ---------------------------------------------------------------- 裁决

    internal data class Entry(
        val key: String,
        val size: Long,
        val lastUsed: Long,
        val pinned: Boolean
    )

    /**
     * 纯函数：给定目录快照，算出该删哪些 key。抽出来是为了能单测"参数不冲突"，
     * 不必造真实文件。
     *
     * 顺序固定：**过期集合** → **容量集合**，后者按剔除后的剩余量算。
     * 保护条目全程跳过；容量降不下来就停在超限状态。
     */
    internal fun planEvict(
        entries: List<Entry>,
        now: Long,
        days: Int,
        maxBytes: Long
    ): List<String> {
        val victims = LinkedHashSet<String>()
        val alive = ArrayList<Entry>(entries.size)

        // ① 时间：days=0 表示这条规则不启用（不是关缓存）
        val cutoff = if (days > 0) now - days * 24L * 60L * 60L * 1000L else Long.MAX_VALUE
        for (e in entries) {
            if (!e.pinned && days > 0 && e.lastUsed < cutoff) victims.add(e.key)
            else alive.add(e)
        }

        // ② 容量：基于剔除后的剩余量，按最久没听逐个删
        if (maxBytes > 0L) {
            var total = alive.sumOf { it.size }
            if (total > maxBytes) {
                val evictable = alive.filter { !it.pinned }.sortedBy { it.lastUsed }
                for (e in evictable) {
                    if (total <= maxBytes) break
                    victims.add(e.key)
                    total -= e.size
                }
            }
        }
        return victims.toList()
    }
}
