package com.skeuo.music.player

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import com.skeuo.music.App
import com.skeuo.music.api.Api
import com.skeuo.music.util.BugLog
import com.skeuo.music.util.LocalLibrary
import com.skeuo.music.util.Lrc
import com.skeuo.music.util.Tasks
import com.skeuo.music.util.Yrc
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors

/**
 * 歌词仓库：请求、解析、缓存、重试全部收在这里。
 *
 * v6.3 之前歌词是 `PlayerPage` 自己加载的——只有播放页**可见**时才会发请求。
 * 于是后台自动切歌时没人去请求，`NowPlaying` 还停在上一首，状态栏歌词
 * 取不到当前行，ticker 就走兜底显示歌名。现在改成：
 *
 * ```
 * Player.prepare() 切歌 ──► LyricStore.ensure(id)   （后台也照跑）
 * PlayerPage          ──► LyricStore.ensure(id)   （只负责把结果画出来）
 * ```
 *
 * 另外两处顺手修掉的老毛病：
 *  · 请求失败后原来会把 `lrcFor` 锁死，同一页面生命周期内永不重试；
 *    这里用 [RETRY_GAP] 冷却，过期自动重试，用户切进切出也能再来一次。
 *  · yrc 有时只覆盖副歌，原来"有 yrc 就整段替换 lrc"，主歌会凭空消失；
 *    现在行数明显少于 lrc 时以 lrc 为准（见 [pick]）。
 */
object LyricStore {

    /** 加载状态。UI 只需要这四种，别把异常细节漏给用户 */
    sealed class State {
        object Loading : State()
        class Ready(val lines: List<Lrc.Line>) : State()
        object Empty : State()
        object Failed : State()
    }

    /** 内存里最多留几首：来回切歌不用重复请求，也不会无限涨 */
    private const val MAX_CACHE = 12

    /** 失败后的冷却时间：这段时间内不再发请求，避免连点切歌把接口打爆 */
    private const val RETRY_GAP = 20_000L

    /** 磁盘最多留几首：一首 LRC 约 3–15 KB，八百首不超过 10 MB */
    private const val MAX_DISK = 800

    private val lock = Any()

    /** 写盘互斥：回填线程和前台播放可能同时写同一首，共用一个 .tmp 会互相截断 */
    private val ioLock = Any()

    /** 每写若干次才扫一次目录（见 [trimDisk]） */
    private var sinceTrim = 0
    // 懒加载：单测里只调 pick()，不需要主线程 Looper
    private val main by lazy { Handler(Looper.getMainLooper()) }

    private val cache = object : LinkedHashMap<Long, List<Lrc.Line>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, List<Lrc.Line>>?): Boolean =
            size > MAX_CACHE
    }

    private val inflight = HashSet<Long>()
    private val failedAt = HashMap<Long, Long>()
    private val waiters = HashMap<Long, MutableList<(State) -> Unit>>()

    fun cached(id: Long): List<Lrc.Line>? = synchronized(lock) { cache[id] }

    /**
     * 保证 [id] 的歌词被加载。
     *
     * @param force 忽略失败冷却（用户主动重进页面时用）
     * @param cb 结果回调；命中缓存时**同步**回调，切歌不会闪一下"无歌词"
     */
    fun ensure(id: Long, force: Boolean = false, cb: ((State) -> Unit)? = null) {
        // 本地歌走 LocalLibrary 的路径，不进 lyrlc 网络通道；id<=0 也直接忽略
        if (id <= 0) {
            BugLog.log("lrc", "ensure id=$id skip: invalid id")
            return
        }

        val hit = synchronized(lock) { cache[id] }
        if (hit != null) {
            BugLog.log("lrc", "ensure id=$id hit cache ${hit.size}行")
            NowPlaying.begin(id)
            NowPlaying.lines = hit
            cb?.invoke(State.Ready(hit))
            return
        }

        var fetch = false
        var cooling = false
        synchronized(lock) {
            if (inflight.contains(id)) {
                // 已经在请求：挂个回调等结果，不要重复发
                if (cb != null) waiters.getOrPut(id) { ArrayList() }.add(cb)
            } else {
                val f = failedAt[id] ?: 0L
                if (!force && f > 0 && System.currentTimeMillis() - f < RETRY_GAP) {
                    cooling = true
                } else {
                    inflight.add(id)
                    if (cb != null) waiters.getOrPut(id) { ArrayList() }.add(cb)
                    fetch = true
                }
            }
        }
        if (cooling) {
            BugLog.log("lrc", "ensure id=$id skip: cooling down")
            cb?.invoke(State.Failed); return
        }
        if (!fetch) {
            BugLog.log("lrc", "ensure id=$id skip: already inflight")
            return
        }
        BugLog.log("lrc", "ensure id=$id fetch (force=$force)")
        NowPlaying.begin(id)
        fetch(id)
    }

    /** 丢弃某首歌的缓存（目前只有测试用） */
    fun forget(id: Long) {
        synchronized(lock) {
            cache.remove(id)
            failedAt.remove(id)
        }
    }

    fun clearAll() {
        synchronized(lock) {
            cache.clear()
            failedAt.clear()
        }
    }

    /** 清掉磁盘歌词（含写了一半的 .tmp）；返回删除文件数 */
    fun clearDisk(): Int {
        val dir = diskDir() ?: return 0
        var n = 0
        try {
            dir.listFiles()?.forEach {
                if (it.isFile && (it.name.endsWith(".json") || it.name.endsWith(".tmp")) && it.delete()) n++
            }
        } catch (t: Throwable) {
            BugLog.log("lrc", "clearDisk 失败: ${t.message}")
        }
        synchronized(lock) { cache.clear(); failedAt.clear() }
        return n
    }

    // ---------------- 磁盘层：离线也要能看歌词 ----------------

    /** 回填专用线程：不占 Tasks 那 4 个位置（那里还排着封面和列表请求） */
    private val bg = Executors.newSingleThreadExecutor { r ->
        Thread(r, "lrc-prefetch").apply { isDaemon = true }
    }

    /**
     * 静默补词：给"音频已经在本地、歌词还没落盘"的歌补一份离线歌词。
     *
     * 升级上来的用户手里可能已经有上百首缓存，但它们的歌词从来没存过盘，
     * 断网时照样是空白。启动后补一小批，下次离线就有词了。
     *
     * 刻意**不碰** `NowPlaying` / `inflight`：这是后台维护，
     * 不该和正在播的那首抢状态，也不该让界面闪一下"加载中"。
     */
    fun prefetch(ids: List<Long>, limit: Int = 12) {
        if (ids.isEmpty()) return
        bg.execute {
            var done = 0
            for (id in ids) {
                if (done >= limit) break
                if (id <= 0) continue
                if (readDisk(id) != null) continue
                if (!hasNetwork()) break
                try {
                    val r = Api.lyrics(id)
                    val lines = pick(Lrc.parse(r.lrc), Yrc.parse(r.yrc), r.lrc)
                    if (lines.isNotEmpty()) {
                        writeDisk(id, r.lrc, r.yrc)
                        done++
                    }
                } catch (t: Throwable) {
                    // 单首失败不影响后面的；整体断网会在下一轮的 hasNetwork 处退出
                    BugLog.log("lrc", "prefetch id=$id 失败 ${t.javaClass.simpleName}")
                }
            }
            if (done > 0) BugLog.log("lrc", "prefetch 补齐 $done 首离线歌词")
        }
    }

    /**
     * 歌词落盘，理由只有一个：缓存了音频的歌在断网时也要有词。
     *
     * 几条刻意的取舍：
     *  · **只落解析出内容的**。纯音乐占位、空结果都不写盘，否则"没词"会被
     *    固化成永久结论，以后这首歌有了歌词也翻不了身。
     *  · 存**原文**（lrc/yrc）而不是解析后的行，选源策略以后改了不用洗缓存。
     *  · 目录放 `cacheDir/lrc`，和音频缓存同一个 cacheDir：用户或系统清缓存时
     *    两者一起走，不会留下没歌可配的孤儿歌词。
     *  · 淘汰按条数（[MAX_DISK]）独立做，不参与音频那套"天数 / 容量"裁决——
     *    歌词体积差两个数量级，混在一起只会让策略变复杂。
     */
    private fun diskDir(): File? = try {
        val d = File(App.ctx.cacheDir, "lrc")
        if (d.isDirectory || d.mkdirs()) d else null
    } catch (t: Throwable) {
        null
    }

    /** 读磁盘原文；没有 / 损坏返回 null（损坏的文件会被删掉，下次联网重来） */
    internal fun readDisk(id: Long): Pair<String, String>? {
        val f = try { diskDir()?.let { File(it, "$id.json") } } catch (t: Throwable) { null } ?: return null
        if (!f.isFile || f.length() <= 0L) return null
        return try {
            // 命中时刷新 mtime：磁盘淘汰按"最久没听"排序，常听的歌不能被清掉
            f.setLastModified(System.currentTimeMillis())
            val j = JSONObject(f.readText())
            val lrc = j.optString("lrc")
            val yrc = j.optString("yrc")
            if (lrc.isBlank() && yrc.isBlank()) null else lrc to yrc
        } catch (t: Throwable) {
            try { f.delete() } catch (x: Throwable) { }
            null
        }
    }

    /** 写磁盘：先写 `.tmp` 再改名，进程被杀不会留下半截 JSON */
    internal fun writeDisk(id: Long, lrc: String, yrc: String): Unit = synchronized(ioLock) {
        val f = try { diskDir()?.let { File(it, "$id.json") } } catch (t: Throwable) { null } ?: return
        val tmp = File(f.parentFile, f.name + ".tmp")
        try {
            tmp.writeText(JSONObject().apply {
                put("lrc", lrc)
                put("yrc", yrc)
                put("at", System.currentTimeMillis())
            }.toString())
            if (!tmp.renameTo(f)) {
                f.delete()
                tmp.renameTo(f)
            }
        } catch (t: Throwable) {
            try { tmp.delete() } catch (x: Throwable) { }
            return
        }
        trimDisk()
    }

    /** 每写 16 次才扫一次目录：几百个文件的 listFiles 不该每次写盘都做 */
    private fun trimDisk() {
        val dir = diskDir() ?: return
        val due = synchronized(lock) { (++sinceTrim % 16) == 0 }
        if (!due) return
        try {
            val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: return
            if (files.size <= MAX_DISK) return
            files.sortBy { it.lastModified() }
            for (i in 0 until files.size - MAX_DISK) files[i].delete()
        } catch (t: Throwable) {
        }
    }

    /** 一次取词的成果：留原文，磁盘与网络共用同一套解析和选源 */
    private class Payload(val lrc: String, val yrc: String, val fromDisk: Boolean)

    /**
     * 有没有可用网络。
     *
     * 判断不出来时一律当作"有"，宁可让请求自己失败，也不要因为权限/ROM 差异
     * 把正常的加载挡掉。
     */
    private fun hasNetwork(): Boolean = try {
        val cm = App.ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false)
        caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    } catch (t: Throwable) {
        true
    }

    private fun fetch(id: Long) {
        // 防抖：手指连点切歌时，中间那几首不必真的发请求，
        // 200ms 后如果当前歌已经不是它，直接放弃（省接口也省线程池）。
        main.postDelayed({
            if (Player.current()?.id != id) {
                finish(id, State.Failed)
                return@postDelayed
            }
            Tasks.then(
                work = {
                    if (id >= LocalLibrary.ID_BASE) {
                        // 本地歌：id 是曲库分配的假 id，联网取不到词。
                        // 从同名 .lrc / FLAC 内嵌 LYRICS 读，老索引现场兜底回填。
                        val raw = LocalLibrary.lyricsForPlayback(App.ctx, id)
                        Payload(raw, "", true)
                    } else {
                        // 先磁盘后网络：离线/弱网时磁盘是唯一来源，命中还能省一次请求
                        val d = readDisk(id)
                        if (d != null) {
                            Payload(d.first, d.second, true)
                        } else {
                            // 断网时立刻收工。Api 里的 HttpURLConnection 没有设超时，
                            // 真挂上去会占住 Tasks 的线程（池子只有 4 个），
                            // 连封面和列表加载都会被拖住。
                            if (!hasNetwork()) throw IOException("offline")
                            val r = Api.lyrics(id)
                            Payload(r.lrc, r.yrc, false)
                        }
                    }
                },
                ok = { p ->
                    val isLocal = id >= LocalLibrary.ID_BASE
                    var lrc = Lrc.parse(p.lrc)
                    val yrc = Yrc.parse(p.yrc)
                    var lines = pick(lrc, yrc, p.lrc)
                    // 本地内嵌歌词有些是纯文本（无 [mm:ss.xx] 时间轴），Lrc.parse 会返回空。
                    // 这种情况按行均分到整首时长，至少能逐行显示，不当成"暂无歌词"。
                    if (isLocal && lines.isEmpty() && p.lrc.isNotBlank()) {
                        val dur = Player.current()?.takeIf { it.id == id }?.duration ?: 0L
                        lines = plainTextLines(p.lrc, dur)
                        lrc = lines
                    }
                    val src = if (isLocal) "local" else if (p.fromDisk) "disk" else "net"
                    BugLog.log("lrc", "id=$id $src lrc=${lrc.size}行(${p.lrc.length}B) yrc=${yrc.size}行(${p.yrc.length}B) -> ${lines.size}行")
                    if (lines.isEmpty()) {
                        // 磁盘里存着却解析不出词 → 文件坏了，删掉等下次联网
                        if (p.fromDisk) {
                            try { diskDir()?.let { File(it, "$id.json") }?.delete() } catch (t: Throwable) { }
                        }
                        synchronized(lock) { failedAt[id] = System.currentTimeMillis() }
                        // 没有歌词也要把上一首的残留清掉，否则状态栏还挂着旧句子
                        if (NowPlaying.songId == id) NowPlaying.lines = emptyList()
                        finish(id, State.Empty)
                    } else {
                        // 写盘放到 IO 线程：ok 是主线程回调，几十 KB 也不该在这里写
                        if (!p.fromDisk) Tasks.io { writeDisk(id, p.lrc, p.yrc) }
                        synchronized(lock) {
                            cache[id] = lines
                            failedAt.remove(id)
                        }
                        if (NowPlaying.songId == id) NowPlaying.lines = lines
                        finish(id, State.Ready(lines))
                    }
                },
                fail = { t ->
                    BugLog.log("lrc", "id=$id 请求失败 ${t.javaClass.simpleName}: ${t.message}")
                    synchronized(lock) { failedAt[id] = System.currentTimeMillis() }
                    if (NowPlaying.songId == id) NowPlaying.lines = emptyList()
                    finish(id, State.Failed)
                }
            )
        }, 200L)
    }

    private fun finish(id: Long, st: State) {
        val list = synchronized(lock) {
            inflight.remove(id)
            waiters.remove(id)
        } ?: return
        list.forEach { it(st) }
    }

    /**
     * 在 lrc 与 yrc 之间选一份。
     *
     * 逐字（yrc）优先级高，但它有时只做了副歌/高潮部分——行数比 lrc 少一大截时
     * 用它反而会丢主歌，所以按"不少于 lrc 的 85%"来判。
     * 只有一行"纯音乐，请欣赏"的当作没有歌词。
     */
    fun pick(lrc: List<Lrc.Line>, yrc: List<Lrc.Line>, lrcRaw: String = ""): List<Lrc.Line> {
        val lrcBody = lrc.filter { it.text.isNotBlank() }
        val yrcBody = yrc.filter { it.text.isNotBlank() }
        val chosen = when {
            yrcBody.isEmpty() -> lrcBody
            lrcBody.isEmpty() -> yrcBody
            yrcBody.size * 100 >= lrcBody.size * 85 -> yrcBody
            else -> lrcBody
        }
        // "纯音乐，请欣赏" 这类占位行不算歌词
        val onlyPlaceholder = chosen.size <= 2 && chosen.all { it.text.contains("纯音乐") }
        return if (onlyPlaceholder) emptyList() else chosen
    }

    /**
     * 纯文本歌词兜底：本地内嵌的 LYRICS 没有时间轴时，按行均分到 [durationMs]。
     * 这样至少能逐行跟随显示，不会整首卡在一行或直接显示"暂无歌词"。
     * 元数据里的分行用 \n / \r\n，空行跳过。
     */
    internal fun plainTextLines(raw: String, durationMs: Long): List<Lrc.Line> {
        val text = raw.replace("\r\n", "\n").replace("\r", "\n")
            .lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (text.isEmpty()) return emptyList()
        val total = if (durationMs > 0) durationMs else (text.size * 4000L).toLong()
        val step = total / text.size
        return text.mapIndexed { i, s -> Lrc.Line(i * step, s) }
    }
}
