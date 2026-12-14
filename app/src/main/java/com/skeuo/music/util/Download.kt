package com.skeuo.music.util

import android.content.ContentValues
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import com.skeuo.music.App
import com.skeuo.music.R
import com.skeuo.music.api.Api
import com.skeuo.music.api.Http
import com.skeuo.music.api.Song
import com.skeuo.music.player.FlacTags
import com.skeuo.music.player.Id3Tags
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 下载：直接存 **FLAC**，不做 ncm 加密。
 *
 * 落盘位置是**公共音乐库** `Music/唱机/<专辑名>/`：
 *
 * - Android 10+ 走 MediaStore（`RELATIVE_PATH`），不需要任何权限，
 *   文件会出现在系统音乐 App 里，卸载应用也不会丢；
 * - Android 8/9 直接写公共目录，需要 `WRITE_EXTERNAL_STORAGE`。
 *
 * 按专辑分子目录，是为了在文件管理器/车载 U 盘里也能一眼按专辑找歌。
 * 文件名 `<歌曲id>-<标题>-<歌手>.flac`：id 前缀既保证唯一，也让"这首歌下没下过"
 * 只靠一次查询就能判断，不用维护索引文件（索引坏了比文件坏了更难恢复）。
 */
object Download {

    data class Item(
        val id: Long,
        val title: String,
        val artist: String,
        val album: String,
        /** content:// 或绝对路径，可直接交给 [com.skeuo.music.player.FlacSource] */
        val uri: String,
        val size: Long,
        val at: Long,
        /** 落盘文件名（含扩展名）：标签没写成功时靠它兜底判断"下没下过" */
        val fileName: String = ""
    )

    private val pool = Executors.newSingleThreadExecutor()
    /** 索引刷新独立成一个线程：下载队列很长时，refreshIndex 不能排在整批下载后面 */
    private val refreshPool = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val queue = LinkedHashSet<Long>()
    private val meta = ConcurrentHashMap<Long, Song>()

    /** 已请求取消的歌曲 id；重新 enqueue / 新任务开始时清除 */
    private val cancelledIds: MutableSet<Long> = ConcurrentHashMap.newKeySet<Long>()
    private val busy = AtomicBoolean(false)
    private val currentId = AtomicLong(-1L)

    /** 当前正在执行的下载任务的取消令牌：旧任务被取消后即使同名重新入队，也不会被新任务"复活" */
    private class CancelToken {
        val cancelled = AtomicBoolean(false)
    }
    private var activeToken: CancelToken? = null

    /** 正在下载的进度（0~100），UI 每 300ms 读一次 */
    private val progress = ConcurrentHashMap<Long, Int>()

    /** 已下载索引（全量条目）。首次用到时在后台构建，之后靠内存命中 */
    @Volatile
    private var index: List<Item>? = null

    /** 队列/完成状态变化（列表与设置页据此刷新） */
    @Volatile
    var onChange: (() -> Unit)? = null

    private const val ROOT = "唱机"
    private val CANCELLED_MSG: String get() = App.ctx.getString(R.string.util_download_cancelled)
    private const val MAX_RETRIES = 2
    private const val STALE_MS = 24L * 60L * 60L * 1000L

    /** 给设置页显示的位置说明 */
    fun locationText(): String = App.ctx.getString(R.string.util_download_location, ROOT)

    /* ---------------- 存储位置 ---------------- */

    /** 公共音乐目录下的自建根目录（Android 9 及以下直接用它建子目录） */
    fun legacyRoot(): File {
        @Suppress("DEPRECATION")
        val music = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
        val d = File(music, ROOT)
        if (!d.exists()) d.mkdirs()
        return d
    }

    /**
     * MediaStore 的相对路径。**必须带 `Music/` 前缀**：
     * Audio 集合的 primary directory 就是 Music，只写 "唱机/专辑" 会被
     * MediaProvider 当成"非法主目录"直接抛 IllegalArgumentException，
     * 表现就是下载完成后弹"保存到音乐目录失败"。
     */
    private fun relativePath(album: String): String = "${Environment.DIRECTORY_MUSIC}/$ROOT/${cleanDir(album)}"

    /** 8/9 需要写外部存储的运行时权限；10 以上走 MediaStore 不需要 */
    fun needsPermission(): Boolean =
        Build.VERSION.SDK_INT < 29 &&
            App.ctx.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED

    /* ---------------- 查询 ---------------- */

    /**
     * 已下载就直接返回可播放位置（content:// 或绝对路径）。
     *
     * 文件名现在是"歌名-歌手"，不再带 id 前缀，所以匹配靠三元组。用**标题+歌手**
     * 而不是专辑：用户可能在文件管理器里改专辑名，改完就不该当成没下载过。
     */
    /**
     * 已下载就直接返回可播放位置（content:// 或绝对路径）。
     *
     * 只看内存索引：索引由 [refreshIndex] 在后台建立，每次下载完也会重建。
     * 这里绝不能同步查 MediaStore——调用点在播放起播的主线程上。
     */
    fun find(song: Song): String? = findItem(song)?.uri

    /** 已下载条目（含真实扩展名），播放器据此决定 FLAC 自解码还是系统解码 */
    fun findItem(song: Song): Item? = index?.firstOrNull { same(it, song) }

    fun isDownloaded(song: Song): Boolean = index?.any { same(it, song) } == true

    /** 旧版本的文件名带 `id-` 前缀，匹配时剥掉再比一次，避免升级后"下载过的歌变成没下过" */
    private val legacyPrefix = Regex("^\\d+-")

    private fun same(i: Item, s: Song): Boolean {
        // 文件名就是"歌名-歌手"时直接认——不依赖系统把标签解析进 MediaStore，
        // 有些 ROM 对 mp3 的 TITLE 解析结果是文件名，靠标签比会永远对不上
        if (i.fileName.isNotEmpty()) {
            val base = i.fileName.substringBeforeLast('.')
            if (base.equals(baseName(s), true)) return true
        }
        if (!i.artist.trim().equals(s.artist.trim(), true)) return false
        val name = s.name.trim()
        val t = i.title.trim()
        if (t.equals(name, true)) return true
        val stripped = t.replace(legacyPrefix, "")
        return stripped != t && stripped.equals(name, true)
    }

    fun progressOf(id: Long): Int = progress[id] ?: 0

    /** 已入队或正在下（列表行据此画进度环而不是箭头） */
    fun isQueued(id: Long): Boolean =
        progress.containsKey(id) || synchronized(queue) { queue.contains(id) }

    // 查询失败退回上次成功的索引；把"查不到"当成"没有文件"会让用户以为文件丢了
    fun list(): List<Item> = query(null) ?: index.orEmpty()

    fun totalBytes(): Long = list().sumOf { it.size }

    fun isBusy(): Boolean = busy.get()

    fun pendingCount(): Int = synchronized(queue) { queue.size }

    /** 后台重建索引；完成后回调（列表据此把按钮切成"已下载"） */
    fun refreshIndex(done: (() -> Unit)? = null) {
        refreshPool.execute {
            val got = query(null)
            // 查询失败（MediaProvider 抖动 / 权限异常）**不能**把已有索引清空：
            // 那会让所有已下载的歌瞬间变回"未下载"，用户会重复下载整批
            if (got != null) index = got
            main.post { done?.invoke() }
        }
    }

    /**
     * 统一查询入口。Android 10+ 查 MediaStore，低版本遍历目录。
     * 返回的 uri 对播放器透明——content:// 与绝对路径两边都认。
     */
    private fun query(filter: ((Item) -> Boolean)?): List<Item>? = try {
        val out = ArrayList<Item>()
        if (Build.VERSION.SDK_INT >= 29) {
            val uri = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            val cols = arrayOf(
                MediaStore.Audio.Media._ID,
                MediaStore.Audio.Media.DISPLAY_NAME,
                MediaStore.Audio.Media.TITLE,
                MediaStore.Audio.Media.ARTIST,
                MediaStore.Audio.Media.ALBUM,
                MediaStore.Audio.Media.SIZE,
                MediaStore.Audio.Media.DATE_ADDED,
                MediaStore.Audio.Media.RELATIVE_PATH
            )
            // RELATIVE_PATH 不支持 LIKE 的 % 前缀时也能用：路径固定以 Music/唱机 开头
            val cursor = App.ctx.contentResolver.query(
                uri, cols,
                "${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ?",
                arrayOf("Music/$ROOT/%"),
                null
            ) ?: return null
            cursor.use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(1) ?: continue
                    if (!name.endsWith(".flac", true) && !name.endsWith(".mp3", true)) continue
                    // TITLE / ARTIST 是我们写进 Vorbis Comment 的，系统扫描后会读出来；
                    // 万一没读到（个别 ROM 不解析 FLAC 标签），退回文件名解析
                    val fallback = name.substringBeforeLast('.')
                    val row = Item(
                        id = 0L,
                        title = c.getString(2)?.takeIf { it.isNotBlank() } ?: fallback.substringBeforeLast('-'),
                        artist = c.getString(3)?.takeIf { it.isNotBlank() && it != "<unknown>" }
                            ?: fallback.substringAfterLast('-', ""),
                        album = c.getString(4) ?: "",
                        uri = Uri.withAppendedPath(uri, c.getLong(0).toString()).toString(),
                        size = c.getLong(5),
                        at = c.getLong(6) * 1000L,
                        fileName = name
                    )
                    if (filter == null || filter(row)) out.add(row)
                }
            }
        } else {
            val root = legacyRoot()
            // 一级是专辑目录；旧版本直接把文件放在根目录，一并认掉
            val files = ArrayList<File>()
            val top = root.listFiles() ?: return null
            top.forEach { f ->
                if (f.isDirectory) f.listFiles()?.let { files.addAll(it) } else files.add(f)
            }
            for (f in files) {
                val ext = f.extension.lowercase()
                if (!f.isFile || (ext != "flac" && ext != "mp3") || f.length() <= 4096) continue
                val base = f.nameWithoutExtension
                val row = Item(
                    id = 0L,
                    title = base.substringBeforeLast('-'),
                    artist = base.substringAfterLast('-', ""),
                    album = f.parentFile?.name.orEmpty(),
                    uri = f.absolutePath,
                    size = f.length(),
                    at = f.lastModified(),
                    fileName = f.name
                )
                if (filter == null || filter(row)) out.add(row)
            }
        }
        out.sortedByDescending { it.at }
    } catch (t: Throwable) {
        BugLog.log("download", "query fail: ${t.message}")
        null
    }

    /* ---------------- 入队 ---------------- */

    /**
     * 加入下载队列。返回实际入队数量（已下过 / 已在队列 / 正在下载 / 同批重复的都会被跳过）。
     * 会员门槛在后台线程里再确认一次——UI 层不该因为 vipType 还没拉到就误拒。
     */
    fun enqueue(songs: List<Song>): Int {
        if (!Prefs.logged) {
            toast(App.ctx.getString(R.string.util_download_login_required))
            return 0
        }
        val added = synchronized(queue) {
            var n = 0
            for (s in songs) {
                val id = s.id
                if (isDownloaded(s)) continue
                if (queue.contains(id) || progress.containsKey(id)) continue
                if (currentId.get() == id) {
                    // 正在下载：未取消时上面的 progress 检查已挡住；只有 cancel() 刚清掉 progress
                    // 且留下取消标记时，才允许重新入队等旧任务收尾后重下。
                    // 清掉取消集合，但旧任务靠各自的 CancelToken 仍会停下。
                    if (!cancelledIds.contains(id)) continue
                    meta[id] = s
                    if (queue.add(id)) {
                        cancelledIds.remove(id)
                        n++
                    }
                    continue
                }
                meta[id] = s
                if (queue.add(id)) {
                    cancelledIds.remove(id)
                    n++
                }
            }
            n
        }
        if (added > 0) pump()
        return added
    }

    /**
     * 取消下载：从等待队列移除、清理进度、标记取消。
     * 若该 id 正在传输，Http.download 的 cancelled 回调会返回 true，
     * 后台线程清理 tmp 后返回“已取消”，不弹失败 toast。线程安全，不做文件 IO。
     */
    fun cancel(id: Long) {
        var changed = false
        synchronized(queue) {
            if (queue.remove(id)) changed = true
            meta.remove(id)
            cancelledIds.add(id)
            if (progress.remove(id) != null) changed = true
            if (currentId.get() == id) {
                activeToken?.cancelled?.set(true)
                changed = true
            }
        }
        if (changed) main.post { onChange?.invoke() }
    }

    /**
     * 清扫缓存目录里下载残留的 `dl-<id>.part`（未完成音频）与 `dl-<id>.tag`（标签中间文件）：
     * 超过 24 小时，或对应 id 不在当前队列/进度/正在下载中。只碰 `cacheDir`，
     * 绝不触碰公共 Music 目录。会做文件 IO，应由后台线程调用（主线程调用会自动转后台）。
     */
    fun cleanupStale() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Thread({ cleanupStaleInternal() }, "download-cleanup").apply {
                isDaemon = true
                start()
            }
            return
        }
        cleanupStaleInternal()
    }

    private fun cleanupStaleInternal() {
        val dir = try { App.ctx.cacheDir } catch (t: Throwable) { null } ?: return
        val files = try { dir.listFiles() } catch (t: Throwable) { null } ?: return
        val now = System.currentTimeMillis()
        val pattern = Regex("^dl-(\\d+)\\.(part|tag)$")
        for (f in files) {
            val m = pattern.matchEntire(f.name) ?: continue
            val id = m.groupValues[1].toLongOrNull() ?: continue
            val isFile = try { f.isFile } catch (t: Throwable) { false }
            if (!isFile) continue
            val old = try { now - f.lastModified() > STALE_MS } catch (t: Throwable) { false }
            // 检查与删除放在 queue 锁内：避免刚删掉新入队任务即将续传的 tmp
            synchronized(queue) {
                val live = queue.contains(id) || progress.containsKey(id) || currentId.get() == id
                if (old || !live) {
                    try {
                        if (f.delete()) BugLog.log("download", "cleanup stale ${f.name}")
                    } catch (t: Throwable) {
                    }
                }
            }
        }
    }

    /**
     * 清空本 App 写入公共音乐库的文件。
     *
     * 返回值：实际删除条数；**-1 = 失败**。失败时绝不清空内存索引，
     * 否则界面会显示"0 首"，但文件其实还在，用户会以为删干净了。
     */
    fun clearAll(): Int {
        var n = 0
        val ok: Boolean = if (Build.VERSION.SDK_INT >= 29) {
            try {
                n = App.ctx.contentResolver.delete(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    "${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ?",
                    arrayOf("Music/$ROOT/%")
                )
                true
            } catch (t: Throwable) {
                BugLog.log("download", "clearAll(MediaStore) 失败: ${t.message}")
                false
            }
        } else {
            try {
                val root = legacyRoot()
                val top = root.listFiles() ?: return -1
                for (f in top) {
                    if (f.isDirectory) {
                        f.listFiles()?.forEach { if (it.delete()) n++ }
                        try { f.delete() } catch (t: Throwable) { }
                    } else if (f.delete()) n++
                }
                true
            } catch (t: Throwable) {
                BugLog.log("download", "clearAll(legacy) 失败: ${t.message}")
                false
            }
        }
        if (!ok) return -1
        index = emptyList()
        main.post { onChange?.invoke() }
        return n
    }

    /* ---------------- 后台串行下载 ---------------- */

    /** 下载期间持有的 CPU 锁：切后台被系统冻结会让 HTTP 连接干等，白耗时间 */
    private var wake: android.os.PowerManager.WakeLock? = null

    private fun acquireWake() {
        if (wake?.isHeld == true) return
        try {
            val pm = App.ctx.getSystemService(android.content.Context.POWER_SERVICE)
                as? android.os.PowerManager ?: return
            wake = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "skeuo:download").apply {
                setReferenceCounted(false)
                acquire(30 * 60_000L)
            }
        } catch (t: Throwable) {
        }
    }

    private fun releaseWake() {
        try {
            if (wake?.isHeld == true) wake?.release()
        } catch (t: Throwable) {
        }
        wake = null
    }

    private fun pump() {
        if (!busy.compareAndSet(false, true)) return
        acquireWake()
        pool.execute {
            try {
                while (true) {
                    var pickedId = -1L
                    var pickedSong: Song? = null
                    var pickedToken: CancelToken? = null
                    synchronized(queue) {
                        while (true) {
                            val first = queue.firstOrNull() ?: break
                            queue.remove(first)
                            val s = meta.remove(first) ?: continue
                            pickedId = first
                            pickedSong = s
                            val t = CancelToken()
                            pickedToken = t
                            activeToken = t
                            currentId.set(first)
                            progress[first] = 0
                            cancelledIds.remove(first)
                            break
                        }
                    }
                    val id = pickedId
                    val song = pickedSong
                    val token = pickedToken
                    if (song == null || token == null) break
                    val err = downloadOne(song, token)
                    synchronized(queue) {
                        progress.remove(id)
                        if (currentId.get() == id) currentId.set(-1L)
                        if (activeToken === token) activeToken = null
                    }
                    if (err != null && err != CANCELLED_MSG && !token.cancelled.get() && !cancelledIds.contains(id)) {
                        main.post { toast(App.ctx.getString(R.string.util_download_failed_toast, song.name, err)) }
                    }
                    // 每首完成就重建一次索引：整张下载时前几首先下完，
                    // 列表上的下载键要立刻变成对勾，而不是等整队列跑完
                    refreshIndex { main.post { onChange?.invoke() } }
                }
            } finally {
                busy.set(false)
                currentId.set(-1L)
                synchronized(queue) { activeToken = null }
                releaseWake()
                main.post {
                    onChange?.invoke()
                    refreshIndex { onChange?.invoke() }
                }
                // 队列取空 break 后、busy 置 false 前可能刚好有人 enqueue：
                // 那次 pump() 看到 busy=true 直接返回，必须在这里补一次。
                val again = synchronized(queue) { queue.isNotEmpty() }
                if (again) pump()
            }
        }
    }

    private class Picked(val url: String, val flac: Boolean)

    /**
     * 选音源：**从最高档往下试**，优先 FLAC。
     *
     * 之前是从 `song.maxLevel` 起步，这是错的——那个值只是接口声明的上限：
     * 一首最高只有 320k 的歌 `maxLevel == 1`，按 1 去请求只会拿回 mp3，
     * 紧接着被判成"不是 FLAC"直接失败，连降级都没走。表现就是点一下
     * 立刻弹"下载失败"，一个请求就结束。
     */
    private fun pickSource(song: Song, cancelled: () -> Boolean = { false }): Picked? {
        var fallback: Picked? = null
        // 服务端对"没有该档位"的歌经常直接回同一首 mp3：记下来，别为同一个地址重复请求
        val seen = HashSet<String>(4)
        for (level in 3 downTo 0) {
            if (cancelled()) return null
            val st = try {
                Api.urls(listOf(song.id), level)[song.id]
            } catch (t: Throwable) {
                BugLog.log("download", "${song.id} level=$level 取流异常: ${t.message}")
                null
            }
            if (st == null || st.url.isEmpty()) continue
            if (!seen.add(st.url)) continue
            val flac = st.type.contains("flac", true) || st.url.contains(".flac", true)
            BugLog.log("download", "${song.id} level=$level -> ${if (flac) "flac" else "mp3"} ${safeUrl(st.url)}")
            if (flac) return Picked(st.url, true)
            // 先记下最高一档的 mp3，整圈都没 FLAC 时用它兜底
            if (fallback == null) fallback = Picked(st.url, false)
        }
        return fallback
    }

    /** 返回 null 表示成功，否则是给用户看的原因 */
    private fun downloadOne(song: Song, token: CancelToken): String? {
        val id = song.id
        val cancelled = { isCancelled(id, token) }
        // 先落到缓存目录，验完文件头再"入库"：MediaStore 一旦插入就会在音乐库里
        // 留下条目，半截文件被扫描进去比下载失败更难收拾
        val tmp = File(App.ctx.cacheDir, "dl-$id.part")
        // 每次任务从干净的 tmp 开始；只有本次任务的重试之间才保留 tmp 续传。
        // 进程被杀留下的跨会话残片由 cleanupStale() 清扫，避免跨音源/跨格式拼接。
        try { tmp.delete() } catch (t: Throwable) { }
        if (cancelled()) {
            BugLog.log("download", "$id 已取消")
            cleanupFiles(id, tmp)
            return CANCELLED_MSG
        }

        val pick = pickSource(song, cancelled)
        if (cancelled()) {
            BugLog.log("download", "$id 已取消")
            cleanupFiles(id, tmp)
            return CANCELLED_MSG
        }
        if (pick == null) {
            // 取不到流才回头查会员：本地预检会误伤（vipType 没拉到就被当成 0）
            var vip = Prefs.vipType
            if (vip <= 0) {
                vip = Api.vipType(Prefs.uid)
                if (vip >= 0) Prefs.vipType = vip
            }
            BugLog.log("download", "${song.id} 无可用音源 vip=$vip")
            cleanupFiles(id, tmp)
            return App.ctx.getString(
                if (vip == 0) R.string.util_download_vip_only else R.string.util_download_no_source
            )
        }

        val ext = if (pick.flac) "flac" else "mp3"
        var ok = false
        var wasCancelled = false
        var attempt = 0
        while (true) {
            if (cancelled()) { wasCancelled = true; break }
            ok = Http.download(
                pick.url, headers(), tmp,
                onProgress = { done, total ->
                    if (total > 0) {
                        val pct = ((done * 100) / total).toInt().coerceIn(0, 100)
                        synchronized(queue) {
                            if (!isCancelled(id, token)) progress[id] = pct
                        }
                    }
                },
                cancelled = cancelled,
                append = true,
                keepPartial = true
            )
            if (ok) break
            if (cancelled()) { wasCancelled = true; break }
            if (attempt >= MAX_RETRIES) break
            // 第一次重试前等 200ms，第二次前等 600ms；sleep 分片以便取消及时打断
            val delay = if (attempt == 0) 200L else 600L
            attempt++
            BugLog.log("download", "$id 传输失败，${delay}ms 后重试($attempt/$MAX_RETRIES)")
            if (!sleepCancellable(id, token, delay)) {
                if (cancelled()) wasCancelled = true
                break
            }
        }
        if (wasCancelled || cancelled()) {
            BugLog.log("download", "$id 已取消")
            cleanupFiles(id, tmp)
            return CANCELLED_MSG
        }
        if (!ok) {
            BugLog.log("download", "$id 传输失败 ${safeUrl(pick.url)}")
            cleanupFiles(id, tmp)
            return App.ctx.getString(R.string.util_download_network_error)
        }
        if (!looksAudio(tmp, pick.flac)) {
            BugLog.log("download", "$id 文件头不对 size=${tmp.length()}")
            cleanupFiles(id, tmp)
            return App.ctx.getString(R.string.util_download_not_audio)
        }

        // 内嵌标签：第三方播放器（椒盐、Poweramp、车机）认的是文件里的元数据，
        // 不是文件名。FLAC 写 Vorbis Comment，MP3 写 ID3v2.3。
        var payload = tmp
        val tagged = writeTags(song, tmp, pick.flac)
        if (tagged != null) payload = tagged else BugLog.log("download", "$id 写标签失败，保留原文件")
        if (cancelled()) {
            BugLog.log("download", "$id 已取消")
            cleanupFiles(id, tmp, payload)
            return CANCELLED_MSG
        }

        val saved = try {
            if (Build.VERSION.SDK_INT >= 29) publishToMediaStore(song, payload, ext)
            else moveToPublic(song, payload, ext)
        } catch (t: Throwable) {
            BugLog.log("download", "$id 入库失败: ${t.message}")
            false
        }
        cleanupFiles(id, tmp, payload)
        if (!saved) return App.ctx.getString(R.string.util_download_save_failed)

        if (!pick.flac) {
            main.post { toast(App.ctx.getString(R.string.util_download_mp3_fallback, song.name)) }
        }
        return null
    }

    private fun isCancelled(id: Long, token: CancelToken): Boolean =
        token.cancelled.get() || cancelledIds.contains(id)

    /** 分片 sleep，取消或线程中断时尽快返回 false */
    private fun sleepCancellable(id: Long, token: CancelToken, ms: Long): Boolean {
        var left = ms
        while (left > 0) {
            if (isCancelled(id, token)) return false
            val step = if (left > 25L) 25L else left
            try {
                Thread.sleep(step)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
            left -= step
        }
        return !isCancelled(id, token)
    }

    /** 清理本次下载的缓存临时文件：tmp、标签输出文件、残留 .tag（只在后台下载线程调用） */
    private fun cleanupFiles(id: Long, tmp: File, payload: File? = null) {
        try { tmp.delete() } catch (t: Throwable) { }
        if (payload != null && payload !== tmp) try { payload.delete() } catch (t: Throwable) { }
        try {
            val tag = File(App.ctx.cacheDir, "dl-$id.tag")
            if (tag != tmp && tag !== payload) tag.delete()
        } catch (t: Throwable) { }
    }

    /** 封面小缓存：整张专辑共用一张图，别为一首歌下 12 次 */
    private val coverCache = HashMap<String, ByteArray?>()

    /**
     * 把标题/歌手/专辑/曲序/歌词/封面写进 FLAC。
     *
     * 任何一步失败都返回 null，调用方用原文件继续入库——标签是锦上添花，
     * 不能因为它让整首歌下不来。
     */
    private fun writeTags(song: Song, raw: File, flac: Boolean): File? {
        val out = File(App.ctx.cacheDir, "dl-${song.id}.tag")
        try { out.delete() } catch (t: Throwable) { }

        val lyrics = try {
            Api.lyrics(song.id).lrc
        } catch (t: Throwable) {
            BugLog.log("download", "${song.id} 取歌词失败: ${t.message}")
            ""
        }

        val meta = albumMeta(song)
        val tags = ArrayList<Pair<String, String>>(12)
        tags.add("TITLE" to song.name)
        if (song.artist.isNotEmpty()) tags.add("ARTIST" to song.artist)
        if (song.album.isNotEmpty()) {
            tags.add("ALBUM" to song.album)
            val aa = albumArtistOf(song, meta)
            if (aa.isNotEmpty()) tags.add("ALBUMARTIST" to aa)
        }
        // 专辑内序号：播放器按 TRACKNUMBER 排序，没有它会退化成按文件名排
        if (song.trackNo > 0) tags.add("TRACKNUMBER" to song.trackNo.toString())
        meta.year.takeIf { it.isNotEmpty() }?.let { tags.add("DATE" to it) }
        if (flac && lyrics.isNotBlank()) {
            // 两个键都写：UNSYNCEDLYRICS 是 Vorbis 规范里的标准名，
            // LYRICS 是不少国产播放器实际读的那个
            tags.add("UNSYNCEDLYRICS" to lyrics)
            tags.add("LYRICS" to lyrics)
        }
        tags.add("ENCODER" to "Skeuo Music")

        val cover = coverOf(song)
        val ok = if (flac) {
            FlacTags.write(raw, out, tags, cover)
        } else {
            Id3Tags.write(raw, out, tags, cover, lyrics)
        }
        return if (ok) out else null
    }

    /** 专辑级信息：年份与专辑艺术家。歌曲接口都拿不到，只能查专辑详情 */
    private class AlbumMeta(val year: String, val artist: String)

    /**
     * 按 albumId 缓存专辑元信息。
     *
     * 整张下载时同一专辑会被问 12 次，缓存后只查一次；取不到就返回空，
     * 标签里干脆不写这两项（写错比不写更糟）。
     */
    private val albumCache = HashMap<Long, AlbumMeta>()

    private fun albumMeta(song: Song): AlbumMeta {
        val aid = song.albumId
        if (aid <= 0) return AlbumMeta("", "")
        synchronized(albumCache) { albumCache[aid]?.let { return it } }
        val m = try {
            val a = Api.album(aid)
            if (a != null) AlbumMeta(a.year, a.artist) else AlbumMeta("", "")
        } catch (t: Throwable) {
            BugLog.log("download", "${song.id} 取专辑信息失败: ${t.message}")
            AlbumMeta("", "")
        }
        synchronized(albumCache) {
            if (albumCache.size >= 32) albumCache.clear()
            albumCache[aid] = m
        }
        return m
    }

    /**
     * 专辑艺术家只取**专辑**的主艺人。
     *
     * 一首 `陈奕迅 feat. 王菲` 的歌，ARTIST 该写完整的两组人，但 ALBUMARTIST
     * 必须还是"陈奕迅"——否则播放器会把这首 feat 曲目当成另一张专辑，
     * 整张专在资料库里被拆成好几份。
     */
    private fun albumArtistOf(song: Song, meta: AlbumMeta): String {
        if (meta.artist.isNotBlank()) return meta.artist.trim()
        // 拿不到专辑信息时，退而取歌曲艺人的第一个（feat 之前那段）
        return Artists.primary(song.artist)
    }



    private fun coverOf(song: Song): ByteArray? {
        val url = pic(song.pic, 600)
        if (url.isEmpty()) return null
        synchronized(coverCache) {
            if (coverCache.containsKey(url)) return coverCache[url]
        }
        val b = try {
            Http.get(url).takeIf { it.size in 1024..4_000_000 }
        } catch (t: Throwable) {
            null
        }
        synchronized(coverCache) {
            if (coverCache.size >= 12) coverCache.clear()
            coverCache[url] = b
        }
        return b
    }

    /** Android 10+：插入 MediaStore，相对路径按专辑分子目录 */
    private fun publishToMediaStore(song: Song, tmp: File, ext: String): Boolean {
        val resolver = App.ctx.contentResolver
        val uri = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val rel = relativePath(song.album)
        val finalName = fileName(song, ext)

        // 先记下同名旧条目的 id，但**不删**：新文件写入成功后再删。
        // 旧实现先 delete 再 insert，写入失败时用户同时失去新旧两个副本。
        val oldIds = ArrayList<Long>(2)
        try {
            resolver.query(
                uri, arrayOf(MediaStore.Audio.Media._ID),
                "(${MediaStore.Audio.Media.RELATIVE_PATH} = ? OR ${MediaStore.Audio.Media.RELATIVE_PATH} = ?) AND " +
                    "(${MediaStore.Audio.Media.DISPLAY_NAME} = ? OR ${MediaStore.Audio.Media.DISPLAY_NAME} = ?)",
                arrayOf(rel, "$rel/", "${baseName(song)}.flac", "${baseName(song)}.mp3"),
                null
            )?.use { c -> while (c.moveToNext()) oldIds.add(c.getLong(0)) }
        } catch (t: Throwable) {
            BugLog.log("download", "查询旧条目失败: ${t.message}")
        }

        // 用临时文件名插入：同名文件还在时，直接插入 finalName 会被
        // MediaProvider 自动改名成 "xxx (1).flac"，之后无法再把名字改回去。
        val tempName = "skeuo-${song.id}-${System.currentTimeMillis()}.part"
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, tempName)
            put(MediaStore.Audio.Media.TITLE, song.name)
            put(MediaStore.Audio.Media.ARTIST, song.artist.ifEmpty { App.ctx.getString(R.string.util_unknown_artist) })
            put(MediaStore.Audio.Media.ALBUM, song.album.ifEmpty { App.ctx.getString(R.string.util_unknown_album) })
            put(MediaStore.Audio.Media.MIME_TYPE, if (ext == "flac") "audio/flac" else "audio/mpeg")
            put(MediaStore.Audio.Media.RELATIVE_PATH, rel)
            // 写完才让系统扫描，避免列表里出现半首歌
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }
        val target = try {
            resolver.insert(uri, values)
        } catch (t: Throwable) {
            BugLog.log("download", "MediaStore insert 失败: ${t.javaClass.simpleName} ${t.message}")
            null
        } ?: run {
            BugLog.log("download", "MediaStore insert 返回 null, rel=$rel")
            return false
        }
        val written = try {
            resolver.openOutputStream(target)?.use { os ->
                tmp.inputStream().use { ins -> ins.copyTo(os, 64 * 1024) }
                os.flush()
                true
            } ?: false
        } catch (t: Throwable) {
            BugLog.log("download", "写入输出流失败: ${t.message}")
            false
        }
        if (!written) {
            try { resolver.delete(target, null, null) } catch (t: Throwable) { }
            return false
        }

        // 先让新文件可见（仍用临时名），成功后再删旧条目，最后改成正式名。
        // 任何一步失败都至少保留一份可播放文件，不会出现“旧的删了、新的没成”。
        val published = try {
            resolver.update(target, ContentValues().apply {
                put(MediaStore.Audio.Media.IS_PENDING, 0)
            }, null, null)
        } catch (t: Throwable) {
            BugLog.log("download", "MediaStore 发布失败: ${t.message}")
            0
        }
        if (published <= 0) {
            try { resolver.delete(target, null, null) } catch (t: Throwable) { }
            return false
        }

        for (id in oldIds) {
            try {
                resolver.delete(Uri.withAppendedPath(uri, id.toString()), null, null)
            } catch (t: Throwable) {
                BugLog.log("download", "清理旧条目 $id 失败: ${t.message}")
            }
        }

        // 恢复正式文件名；失败时文件仍以临时名可播放，至少不丢数据
        try {
            resolver.update(target, ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, finalName)
            }, null, null)
        } catch (t: Throwable) {
            BugLog.log("download", "MediaStore 改名失败: ${t.message}")
        }
        return true
    }

    /** Android 8/9：直接写 Music/唱机/<专辑>/ */
    private fun moveToPublic(song: Song, tmp: File, ext: String): Boolean {
        val d = File(legacyRoot(), cleanDir(song.album))
        if (!d.exists() && !d.mkdirs()) return false
        val target = File(d, fileName(song, ext))
        val part = File(d, "${target.name}.part")
        try { part.delete() } catch (t: Throwable) { }

        // cacheDir 与公共 Music 很可能不在同一个挂载点，renameTo 会直接 EXDEV。
        // 先在目标目录写 .part，fsync + 校验长度，成功后才删旧文件并改名。
        val copied = try {
            tmp.inputStream().use { ins ->
                FileOutputStream(part).use { os ->
                    ins.copyTo(os, 64 * 1024)
                    os.flush()
                    os.fd.sync()
                }
            }
            part.length() == tmp.length()
        } catch (t: Throwable) {
            BugLog.log("download", "legacy copy 失败: ${t.message}")
            false
        }
        if (!copied) {
            try { part.delete() } catch (t: Throwable) { }
            return false
        }

        // 同名的旧文件（可能是上次的 .flac 或兜底的 .mp3）在复制成功后才删
        val base = baseName(song)
        d.listFiles()?.forEach {
            if (it != part && (it.name == "$base.flac" || it.name == "$base.mp3")) it.delete()
        }
        val renamed = try { part.renameTo(target) } catch (t: Throwable) { false }
        if (!renamed) {
            try { part.delete() } catch (t: Throwable) { }
            return false
        }
        // 8/9 没有 MediaStore 自动扫描，必须主动通知，否则系统音乐 App 看不到
        try {
            MediaScannerConnection.scanFile(
                App.ctx, arrayOf(target.absolutePath),
                arrayOf(if (ext == "flac") "audio/flac" else "audio/mpeg"), null
            )
        } catch (t: Throwable) {
        }
        return true
    }

    /** 音频请求头：直链已签名，不带 Cookie（避免把登录态发给 CDN / 明文过网） */
    private fun headers(): HashMap<String, String> = HashMap<String, String>(2).apply {
        put("User-Agent", Http.UA)
    }

    /**
     * 校验文件头：CDN 有时会 200 返回一段 HTML，不验就会存下个打不开的"歌"。
     * FLAC 认 `fLaC`；MP3 认 ID3 头或 MPEG 帧同步（0xFF 0xE0 掩码）。
     */
    private fun looksAudio(f: File, flac: Boolean): Boolean = try {
        f.inputStream().use { ins ->
            val b = ByteArray(4)
            val n = ins.read(b)
            if (n < 4) {
                false
            } else if (flac) {
                String(b, Charsets.ISO_8859_1) == "fLaC"
            } else {
                val id3 = b[0] == 'I'.code.toByte() && b[1] == 'D'.code.toByte() && b[2] == '3'.code.toByte()
                val frame = (b[0].toInt() and 0xFF) == 0xFF && (b[1].toInt() and 0xE0) == 0xE0
                id3 || frame
            }
        }
    } catch (t: Throwable) {
        false
    }

    /** 日志里只留 host/path：签名直链的 query 含 token，不该被复制/分享出去 */
    private fun safeUrl(u: String): String = try {
        val x = java.net.URL(u)
        "${x.host}${x.path}".take(80)
    } catch (t: Throwable) {
        "?"
    }

    private fun clean(s: String): String =
        s.replace(Regex("""[/\\:*?"<>|\n\r\t]"""), " ").replace(Regex("\\s+"), " ").trim()

    private fun cleanDir(album: String): String =
        clean(album).take(48).ifEmpty { App.ctx.getString(R.string.util_unknown_album) }

    /** 文件名：`歌曲名-歌手名.flac`，和大多数播放器/文件管理器的习惯一致 */
    private fun fileName(song: Song, ext: String = "flac"): String {
        // ext4/F2FS 单个文件名上限 255 字节；中文一个字 3 字节，
        // 80+60 个 CJK 字符会直接超过上限，MediaStore insert 失败。
        val t = utf8Cut(clean(song.name), 96).ifEmpty { App.ctx.getString(R.string.util_download_untitled) }
        val a = utf8Cut(clean(song.artist), 64)
        return if (a.isEmpty()) "$t.$ext" else "$t-$a.$ext"
    }

    /** 按 UTF-8 字节数截断，不切断多字节字符 */
    private fun utf8Cut(s: String, maxBytes: Int): String {
        if (s.isEmpty()) return s
        var used = 0
        val sb = StringBuilder(s.length)
        for (ch in s) {
            val n = ch.toString().toByteArray(Charsets.UTF_8).size
            if (used + n > maxBytes) break
            sb.append(ch)
            used += n
        }
        return sb.toString()
    }

    private fun baseName(song: Song): String = fileName(song, "x").removeSuffix(".x")
}
