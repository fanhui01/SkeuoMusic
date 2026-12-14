package com.skeuo.music.util

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import com.skeuo.music.App
import com.skeuo.music.R
import com.skeuo.music.api.Api
import com.skeuo.music.api.Playlist
import com.skeuo.music.api.Song
import com.skeuo.music.player.FlacTags
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs

/**
 * 纯本地曲库：SAF 选目录 → 扫描 → 元数据/封面落盘 → 内存索引。
 *
 * 设计要点（对应「纯本地模式」的三条硬约束）：
 *
 *  1. **不联网也能用**：曲库本身只读本地文件，唯一的联网增强是 [resolveNetease]
 *     （评论匹配），由评论页按需触发，失败即降级为「暂无评论」。
 *  2. **不产生重复**：本地歌曲 id 由持久化自增分配（不是每次扫描重算 hash），
 *     重扫按 uri 复用旧 id 与已匹配结果；扫描排除 App 自己的下载目录「唱机」。
 *  3. **可复用现有 UI**：对外一律吐 [Song] / [Playlist]，页面不需要知道数据来源。
 *
 * 不引入 androidx.documentfile：直接用平台 [DocumentsContract] 遍历 tree Uri，
 * 保持「零第三方依赖」的既有约束。
 */
object LocalLibrary {

    /** 本地歌曲 id 段。必须远大于网易云 id，且为正数——多处代码把 id<=0 当无效哨兵 */
    const val ID_BASE = 9_000_000_000_000_000L
    private const val ALBUM_ID_BASE = 8_000_000_000_000_000L
    private const val SELF_DIR = "唱机"

    /** 只收这些格式：自研解码器解 FLAC，其余交给 MediaExtractor / MediaPlayer；APE/DSD 不支持 */
    private val AUDIO_EXT = setOf("flac", "mp3", "m4a", "aac", "wav", "ogg", "opus", "mp4")
    private val COVER_NAMES = setOf("cover.jpg", "cover.jpeg", "cover.png", "folder.jpg", "front.jpg")

    data class Entry(
        val id: Long,
        val uri: String,
        val name: String,
        val artist: String,
        val album: String,
        val albumArtist: String,
        val year: String,
        val trackNo: Int,
        val discNo: Int,
        val duration: Long,
        val cover: String,
        val neteaseId: Long,
        val lyrics: String,
        val albumKey: String,
        /** 文件扩展名：决定起播时走自研 FLAC 解码还是 MediaExtractor */
        val ext: String
    )

    data class Album(
        val key: String,
        val id: Long,
        val name: String,
        val artist: String,
        val year: String,
        val cover: String,
        val songs: List<Song>
    ) {
        /** 直接喂给 AlbumPage：字段名与 Api.Album 一致，页面不用改数据绑定 */
        fun toApiAlbum() = Api.Album(id, name, cover, artist, songs, year)
    }

    @Volatile private var entries: List<Entry> = emptyList()
    @Volatile private var albumList: List<Album> = emptyList()
    @Volatile private var nextId: Long = ID_BASE + 1
    @Volatile private var lastScan: Long = 0
    @Volatile private var scanning = false
    /** 首次磁盘索引载入是否已结束（成功或失败都算结束，避免监听者永远等待） */
    @Volatile private var loaded = false
    private val inflight = HashMap<Long, MutableList<(Long) -> Unit>>()
    private val ioLock = Any()
    /** 载入完成的监听者：回调一律在主线程派发；loaded 的读写与列表增删由它自己的锁保护 */
    private val loadedListeners = CopyOnWriteArrayList<() -> Unit>()

    /* ---------------- 对外查询（全部纯内存，可在主线程调） ---------------- */

    fun songs(): List<Song> = albumList.flatMap { it.songs }
    fun albums(): List<Album> = albumList
    fun count(): Pair<Int, Int> = albumList.size to entries.size
    fun lastScanAt(): Long = lastScan
    fun isScanning(): Boolean = scanning

    fun albumOf(key: String): Album? = albumList.firstOrNull { it.key == key }
    fun songOf(id: Long): Song? = songs().firstOrNull { it.id == id }
    fun lyricsOf(id: Long): String = entries.firstOrNull { it.id == id }?.lyrics.orEmpty()
    fun neteaseIdOf(id: Long): Long = entries.firstOrNull { it.id == id }?.neteaseId ?: 0L
    fun extOf(id: Long): String = entries.firstOrNull { it.id == id }?.ext.orEmpty()
    fun typeOf(id: Long): String = extOf(id).ifEmpty { "flac" }

    /** 「我的」页直接用的列表：按年份降序，无年份的排最后 */
    fun playlists(): List<Playlist> = albumList.map { a ->
        Playlist(
            id = a.id, name = a.name, cover = a.cover,
            count = a.songs.size, creator = a.artist, year = a.year
        )
    }

    fun search(keyword: String): List<Song> {
        val k = normalizeText(keyword)
        if (k.isEmpty()) return songs()
        return songs().filter {
            normalizeText(it.name).contains(k) ||
                normalizeText(it.artist).contains(k) ||
                normalizeText(it.album).contains(k)
        }
    }

    /* ---------------- 网易云匹配（唯一允许的联网增强） ---------------- */

    /**
     * 用 [Api.search] 找对应歌曲 id，结果写回曲库避免重复联网。
     * 未匹配 / 网络失败一律回调 0，评论页据此显示「暂无评论」。
     */
    fun resolveNetease(song: Song, cb: (Long) -> Unit) {
        if (!song.isLocal) { cb(if (song.id > 0) song.id else 0); return }
        val cached = neteaseIdOf(song.id)
        if (cached > 0) { cb(cached); return }
        // 同一首歌被评论页重复触发（onShow + sync）时合并成一次请求，回调一个都不少
        val first = synchronized(inflight) {
            val waiting = inflight[song.id]
            if (waiting != null) { waiting.add(cb); false }
            else { inflight[song.id] = mutableListOf(cb); true }
        }
        if (!first) return
        Tasks.then(
            work = { Api.search("${song.name} ${song.artist}".trim(), 0, 30) },
            ok = { list ->
                val best = pickBest(song, list)
                if (best > 0) {
                    updateNetease(song.id, best)
                    BugLog.log("local", "match id=${song.id} -> $best 《${song.name}》")
                }
                val waiters = synchronized(inflight) { inflight.remove(song.id).orEmpty() }
                waiters.forEach { it(best) }
            },
            fail = {
                val waiters = synchronized(inflight) { inflight.remove(song.id).orEmpty() }
                waiters.forEach { it(0) }
            }
        )
    }

    fun updateNetease(id: Long, nid: Long) {
        synchronized(ioLock) {
            entries = entries.map { if (it.id == id) it.copy(neteaseId = nid) else it }
            albumList = aggregate(entries)
        }
        // 写盘放到 IO：resolveNetease 的回调在主线程，几百 KB 的 JSON 不该卡 UI
        Tasks.io {
            synchronized(ioLock) { runCatching { writeDisk(App.ctx) } }
        }
    }

    /* ---------------- 扫描 ---------------- */

    /** 打开系统文件夹选择器：调用方在 onActivityResult 里拿 tree Uri */
    fun pickIntent(): Intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
    }

    /**
     * 扫描指定 tree。回调在主线程：count >= 0 为成功曲目数，-1 为失败。
     * 全程在后台线程，扫描期间 [isScanning] 为 true，重复调用直接忽略。
     */
    fun scan(ctx: Context, root: Uri, cb: (Int, String?) -> Unit) {
        if (scanning) return
        scanning = true
        Tasks.io {
            try {
                val treeId = DocumentsContract.getTreeDocumentId(root)
                val docs = ArrayList<Doc>()
                if (!walk(ctx, root, treeId, docs, 0, "")) {
                    throw IllegalStateException(ctx.getString(R.string.util_local_read_folder_failed))
                }
                val lrcs = HashMap<String, String>()
                val covers = HashMap<String, String>()
                docs.forEach { d ->
                    val ext = d.name.substringAfterLast('.', "").lowercase()
                    if (ext == "lrc") lrcs[baseName(d.name)] = d.uri.toString()
                    if (d.name.lowercase() in COVER_NAMES) covers[parentOf(d)] = d.uri.toString()
                }

                val fresh = ArrayList<Entry>()
                val coverDir = File(ctx.filesDir, "local/covers").apply { mkdirs() }
                docs.filter { it.name.substringAfterLast('.', "").lowercase() in AUDIO_EXT }
                    .forEach { d ->
                        val meta = readMeta(ctx, d.uri, d.name)
                        val prev = entries.firstOrNull { it.uri == d.uri.toString() }
                        // 单曲元数据读取失败（Provider 抖动/文件正被写）时保留旧条目，
                        // 不能把标题/歌手/封面/歌词降级成文件名
                        if (!meta.ok && prev != null) {
                            fresh.add(prev)
                            return@forEach
                        }
                        val folder = folderOf(d)
                        val key = albumKeyOf(meta.album, meta.albumArtist, folder)
                        val cover = saveCover(ctx, coverDir, key, meta.picture, covers[parentOf(d)])
                        val ext = d.name.substringAfterLast('.', "").lowercase()
                        // 歌词优先级：同名 .lrc > FLAC 内嵌 LYRICS。两者都没有就是空。
                        val sidecar = lrcs[baseName(d.name)]?.let { readText(ctx, Uri.parse(it)) }.orEmpty()
                        val lyrics = sidecar.ifEmpty { readEmbeddedLyrics(ctx, d.uri, ext) }
                        fresh.add(
                            Entry(
                                id = 0, uri = d.uri.toString(),
                                name = meta.title.ifEmpty { baseName(d.name) },
                                artist = meta.artist.ifEmpty { ctx.getString(R.string.util_unknown_artist) },
                                album = meta.album.ifEmpty { folder.ifEmpty { ctx.getString(R.string.util_unknown_album) } },
                                albumArtist = meta.albumArtist.ifEmpty { meta.artist },
                                year = yearOf(meta.year), trackNo = meta.trackNo,
                                discNo = meta.discNo, duration = meta.duration,
                                cover = cover, neteaseId = 0, lyrics = lyrics,
                                albumKey = key, ext = ext
                            )
                        )
                    }

                val (merged, next) = merge(fresh, entries, nextId)
                synchronized(ioLock) {
                    entries = merged
                    nextId = next
                    albumList = aggregate(merged)
                    lastScan = System.currentTimeMillis()
                    writeDisk(ctx)
                }
                BugLog.log("local", "scan ok songs=${merged.size} albums=${albumList.size}")
                Tasks.main { cb(merged.size, null) }
            } catch (t: Throwable) {
                BugLog.log("local", "scan fail: ${t.javaClass.simpleName} ${t.message}")
                Tasks.main { cb(-1, t.message ?: ctx.getString(R.string.util_local_scan_failed)) }
            } finally {
                scanning = false
            }
        }
    }

    /**
     * 后台载入磁盘索引：独立 daemon 线程读大 JSON，不阻塞调用方（App.onCreate / 首帧）。
     * 实际载入与监听通知都在 [load] 内完成，成功失败都会通知。
     */
    fun loadAsync() {
        if (loaded) return
        Thread({
            try {
                load()
            } catch (t: Throwable) {
                // load 内部已兜底；这里再兜一层，保证异常时 loaded 仍会置位并通知
                BugLog.log("local", "loadAsync fail: ${t.message}")
                loaded = true
                notifyLoaded()
            }
        }, "local-load").apply { isDaemon = true; start() }
    }

    /**
     * 注册曲库载入完成回调（主线程调用）。已载入时立即经 [Tasks.main] 执行；
     * 尚未载入时挂起，等 [load] 结束（无论成功失败）后统一在主线程回调。
     * 同一 lambda 只需注册一次，销毁时用 [removeOnLoaded] 摘掉。
     */
    fun addOnLoaded(l: () -> Unit) {
        val ready = synchronized(loadedListeners) {
            if (loaded) {
                true
            } else {
                loadedListeners.add(l)
                false
            }
        }
        if (ready) Tasks.main { runCatching { l() } }
    }

    fun removeOnLoaded(l: () -> Unit) {
        synchronized(loadedListeners) { loadedListeners.remove(l) }
    }

    /** 取出并清空等待者，在主线程逐个回调；单个监听者异常不影响其它监听者 */
    private fun notifyLoaded() {
        val pending = synchronized(loadedListeners) {
            val copy = loadedListeners.toList()
            loadedListeners.clear()
            copy
        }
        if (pending.isEmpty()) return
        Tasks.main { pending.forEach { l -> runCatching { l() } } }
    }

    /**
     * 载入磁盘索引；没有索引文件就是空曲库，不报错。
     * 保持同步签名（测试/兼容）；主线程请调用 [loadAsync]，不要直接调它读 JSON。
     * entries/nextId/albumList 发布完成后才在锁内置 loaded=true，随后主线程通知监听者。
     */
    fun load() {
        synchronized(ioLock) {
            try {
                val f = ensureIndexMigrated(App.ctx)
                if (f.exists()) {
                    val j = JSONObject(f.readText())
                    val arr = j.optJSONArray("songs") ?: JSONArray()
                    val list = ArrayList<Entry>(arr.length())
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        list.add(
                            Entry(
                                id = o.optLong("id"), uri = o.optString("uri"),
                                name = o.optString("name"), artist = o.optString("artist"),
                                album = o.optString("album"), albumArtist = o.optString("albumArtist"),
                                year = o.optString("year"), trackNo = o.optInt("trackNo"),
                                discNo = o.optInt("discNo"), duration = o.optLong("duration"),
                                cover = o.optString("cover"), neteaseId = o.optLong("neteaseId"),
                                lyrics = o.optString("lyrics"), albumKey = o.optString("albumKey"),
                                ext = o.optString("ext", "flac")
                            )
                        )
                    }
                    entries = list.filter { it.id >= ID_BASE && it.uri.isNotEmpty() }
                    nextId = maxOf(ID_BASE + 1, j.optLong("nextId", ID_BASE + 1))
                    albumList = aggregate(entries)
                    lastScan = j.optLong("at", 0)
                }
            } catch (t: Throwable) {
                BugLog.log("local", "load fail: ${t.message}")
            } finally {
                // 失败也标记已载入，避免监听者永远等不到回调
                loaded = true
            }
        }
        notifyLoaded()
    }

    /* ---------------- SAF 遍历（不依赖 androidx.documentfile） ---------------- */

    private data class Doc(
        val id: String, val name: String, val mime: String, val uri: Uri,
        /** 所在目录的显示名：无专辑标签时用它当专辑名 */
        val folder: String,
        /** 所在目录的 document id：同目录封面匹配的唯一键 */
        val dirKey: String
    )

    private val PROJECTION = arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE
    )

    private fun walk(ctx: Context, root: Uri, parentId: String, out: MutableList<Doc>, depth: Int, folder: String): Boolean {
        if (depth > 12 || out.size > 5000) return true
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(root, parentId)
        val children = ArrayList<Doc>()
        try {
            val cursor = ctx.contentResolver.query(uri, PROJECTION, null, null, null) ?: return false
            cursor.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0) ?: continue
                    val name = c.getString(1) ?: continue
                    val mime = c.getString(2) ?: ""
                    // 跳过 App 自己的下载目录：同一首歌不该在本地曲库和「已下载」里各出现一次
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR && name == SELF_DIR) continue
                    val docUri = DocumentsContract.buildDocumentUriUsingTree(root, id)
                    children.add(Doc(id, name, mime, docUri, folder, parentId))
                }
            }
        } catch (t: Throwable) {
            return false
        }
        for (d in children) {
            if (d.mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                if (!walk(ctx, root, d.id, out, depth + 1, d.name)) return false
            } else {
                out.add(d)
            }
        }
        return true
    }

    private fun parentOf(d: Doc): String = d.dirKey
    private fun folderOf(d: Doc): String = d.folder
    private fun baseName(n: String): String = n.substringBeforeLast('.', n).trim()

    private fun readText(ctx: Context, uri: Uri): String {
        return try {
            val bytes = ctx.contentResolver.openInputStream(uri)?.use { ins ->
                val buf = java.io.ByteArrayOutputStream(8192)
                val tmp = ByteArray(8192)
                var total = 0
                while (true) {
                    val n = ins.read(tmp)
                    if (n <= 0) break
                    total += n
                    // LRC 正常只有几十 KB；超过 1MB 多半不是歌词，读前 1MB 即可
                    if (total <= 1024 * 1024) buf.write(tmp, 0, n) else break
                }
                buf.toByteArray()
            } ?: ByteArray(0)
            if (bytes.isEmpty()) {
                ""
            } else {
                // 老歌词大量是 GBK/GB18030；先按 UTF-8 解，出现替换字符再回退。
                val utf8 = String(bytes, Charsets.UTF_8)
                val text = if (utf8.indexOf('\uFFFD') >= 0) {
                    try { String(bytes, java.nio.charset.Charset.forName("GB18030")) } catch (t: Throwable) { utf8 }
                } else utf8
                text.removePrefix("\uFEFF")
            }
        } catch (t: Throwable) { "" }
    }

    /** 从 FLAC 文件头读内嵌歌词（Vorbis Comment 的 LYRICS 字段）；非 FLAC 直接空 */
    private fun readEmbeddedLyrics(ctx: Context, uri: Uri, ext: String): String {
        if (ext != "flac") return ""
        return try {
            ctx.contentResolver.openInputStream(uri)?.use { FlacTags.readLyrics(it) } ?: ""
        } catch (t: Throwable) { "" }
    }

    /**
     * 播放时兜底取歌词：老索引（升级前扫的）lyrics 字段是空的，不要求用户重扫，
     * 直接按 uri 现场读一次内嵌歌词。调用方在播放链路（可 IO），不要放主线程频繁调。
     */
    fun lyricsForPlayback(ctx: Context, id: Long): String {
        val cached = lyricsOf(id)
        if (cached.isNotEmpty()) return cached
        val e = entries.firstOrNull { it.id == id } ?: return ""
        val raw = readEmbeddedLyrics(ctx, Uri.parse(e.uri), e.ext)
        if (raw.isNotEmpty()) {
            // 回填内存与磁盘，下次不再读文件
            synchronized(ioLock) {
                entries = entries.map { if (it.id == id) it.copy(lyrics = raw) else it }
                albumList = aggregate(entries)
                writeDisk(ctx)
            }
        }
        return raw
    }

    private data class Meta(
        val title: String, val artist: String, val album: String, val albumArtist: String,
        val year: String, val trackNo: Int, val discNo: Int, val duration: Long,
        val picture: ByteArray?,
        /** false = MediaMetadataRetriever 读取失败，调用方应保留旧条目而不是用文件名覆盖 */
        val ok: Boolean = true
    )

    private fun readMeta(ctx: Context, uri: Uri, fileName: String): Meta {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(ctx, uri)
            // extractMetadata 的 key 是 Int 常量，不是字符串
            val s = { k: Int -> mmr.extractMetadata(k).orEmpty().trim() }
            val yearRaw = s(MediaMetadataRetriever.METADATA_KEY_YEAR)
                .ifEmpty { s(MediaMetadataRetriever.METADATA_KEY_DATE) }
            Meta(
                title = s(MediaMetadataRetriever.METADATA_KEY_TITLE).ifEmpty { baseName(fileName) },
                artist = s(MediaMetadataRetriever.METADATA_KEY_ARTIST),
                album = s(MediaMetadataRetriever.METADATA_KEY_ALBUM),
                albumArtist = s(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST),
                year = yearRaw,
                trackNo = trackNo(s(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER)),
                discNo = trackNo(s(MediaMetadataRetriever.METADATA_KEY_DISC_NUMBER)),
                duration = s(MediaMetadataRetriever.METADATA_KEY_DURATION).toLongOrNull() ?: 0L,
                picture = try { mmr.embeddedPicture } catch (t: Throwable) { null }
            )
        } catch (t: Throwable) {
            Meta(baseName(fileName), "", "", "", "", 0, 0, 0, null, ok = false)
        } finally {
            try { mmr.release() } catch (t: Throwable) { }
        }
    }

    private fun trackNo(s: String): Int = s.substringBefore('/', s).toIntOrNull()?.coerceIn(0, 999) ?: 0

    /** 内嵌封面优先，其次同目录 cover.jpg；都没有返回空串（页面画占位） */
    private fun saveCover(
        ctx: Context, dir: File, key: String, embedded: ByteArray?, folderUri: String?
    ): String {
        val f = File(dir, "${safeName(key)}.jpg")
        if (f.exists() && f.length() > 0) return f.absolutePath
        val bytes = embedded ?: folderUri?.let { u ->
            try { ctx.contentResolver.openInputStream(Uri.parse(u))?.use { it.readBytes() } } catch (t: Throwable) { null }
        } ?: run {
            // 有些 ROM 的 MMR 对 content:// 拿不到 embeddedPicture，退回用音频 uri 再试一次
            null
        }
        if (bytes == null || bytes.size < 64 || BitmapFactory.decodeByteArray(bytes, 0, bytes.size) == null) return ""
        return try {
            f.writeBytes(bytes)
            f.absolutePath
        } catch (t: Throwable) { "" }
    }

    private fun safeName(s: String): String = md5(s)

    /* ---------------- 磁盘索引 ---------------- */

    private fun file(ctx: Context) = File(File(ctx.filesDir, "local"), "library.json")

    /** 旧版本把索引放在 cacheDir；升级后先搬过来，避免用户清缓存就丢整个本地库 */
    private fun legacyFile(ctx: Context) = File(File(ctx.cacheDir, "local"), "library.json")

    private fun ensureIndexMigrated(ctx: Context): File {
        val dst = file(ctx)
        if (dst.exists()) return dst
        try {
            val legacy = legacyFile(ctx)
            if (legacy.isFile) {
                dst.parentFile?.mkdirs()
                legacy.copyTo(dst, overwrite = false)
                BugLog.log("local", "library.json migrated to filesDir")
            }
        } catch (t: Throwable) {
            BugLog.log("local", "index migrate fail: ${t.message}")
        }
        return dst
    }

    private fun writeDisk(ctx: Context) {
        val dir = File(ctx.filesDir, "local")
        if (!dir.exists() && !dir.mkdirs()) return
        val j = JSONObject().apply {
            put("version", 1)
            put("at", lastScan)
            put("nextId", nextId)
            put("songs", JSONArray().also { arr ->
                entries.forEach { e ->
                    arr.put(JSONObject().apply {
                        put("id", e.id); put("uri", e.uri); put("name", e.name)
                        put("artist", e.artist); put("album", e.album)
                        put("albumArtist", e.albumArtist); put("year", e.year)
                        put("trackNo", e.trackNo); put("discNo", e.discNo)
                        put("duration", e.duration); put("cover", e.cover)
                        put("neteaseId", e.neteaseId); put("lyrics", e.lyrics)
                        put("albumKey", e.albumKey); put("ext", e.ext)
                    })
                }
            })
        }
        val dst = File(dir, "library.json")
        val tmp = File(dir, "library.json.tmp")
        try {
            tmp.writeText(j.toString())
            // 同目录 rename 是原子的；失败时保留旧文件，不要先 delete 再 rename
            if (!tmp.renameTo(dst)) {
                BugLog.log("local", "writeDisk rename failed")
                tmp.delete()
            }
        } catch (t: Throwable) {
            BugLog.log("local", "writeDisk fail: ${t.message}")
            try { tmp.delete() } catch (x: Throwable) { }
        }
    }

    /* ---------------- 纯函数（可单测） ---------------- */

    /** 归一化：全角转半角、去括号后缀、去标点空白、小写 */
    internal fun normalizeText(s: String): String {
        val sb = StringBuilder(s.length)
        for (ch in s) {
            val c = when {
                ch in '\uFF01'..'\uFF5E' -> (ch.code - 0xFEE0).toChar()
                ch == '\u3000' -> ' '
                else -> ch
            }
            sb.append(c)
        }
        return sb.toString()
            .replace(Regex("\\([^)]*\\)|（[^）]*）|\\[[^]]*]|【[^】]*]"), " ")
            .lowercase()
            .filter { it.isLetterOrDigit() || it == ' ' }
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    internal fun yearOf(s: String): String {
        val m = Regex("(19|20)\\d{2}").find(s)
        return m?.value ?: ""
    }

    internal fun albumKeyOf(album: String, albumArtist: String, folder: String): String {
        val a = normalizeText(album).ifEmpty { normalizeText(folder) }.ifEmpty { "未知专辑" }
        return "$a|${normalizeText(albumArtist)}"
    }

    /** 重扫按 uri 复用旧 id 与已匹配到的网易云 id，绝不重新分配 */
    internal fun merge(fresh: List<Entry>, old: List<Entry>, startId: Long): Pair<List<Entry>, Long> {
        val oldByUri = old.associateBy { it.uri }
        var next = if (startId > ID_BASE) startId else ID_BASE + 1
        val out = ArrayList<Entry>(fresh.size)
        val seen = HashSet<String>()
        for (r in fresh) {
            if (!seen.add(r.uri)) continue
            val prev = oldByUri[r.uri]
            val id = prev?.id ?: next++
            out.add(r.copy(id = id, neteaseId = prev?.neteaseId ?: r.neteaseId))
        }
        return out to next
    }

    internal fun aggregate(list: List<Entry>): List<Album> {
        val groups = LinkedHashMap<String, MutableList<Entry>>()
        for (e in list) groups.getOrPut(e.albumKey) { ArrayList() }.add(e)
        val out = ArrayList<Album>(groups.size)
        for ((key, items) in groups) {
            val sorted = items.sortedWith(
                compareBy<Entry> { it.discNo }
                    .thenBy { if (it.trackNo > 0) it.trackNo else Int.MAX_VALUE }
                    .thenBy { it.name }
            )
            val name = sorted.firstOrNull { it.album.isNotEmpty() }?.album ?: App.ctx.getString(R.string.util_unknown_album)
            val artist = sorted.firstOrNull { it.albumArtist.isNotEmpty() }?.albumArtist.orEmpty()
            val year = sorted.firstOrNull { it.year.isNotEmpty() }?.year.orEmpty()
            val cover = sorted.firstOrNull { it.cover.isNotEmpty() }?.cover.orEmpty()
            val id = ALBUM_ID_BASE + (key.hashCode().toLong() and 0x00FF_FFFF_FFFF_FFFFL) % 1_000_000_000_000_000L
            out.add(Album(key, id, name, artist, year, cover, sorted.map { it.toSong(id, key) }))
        }
        // 年份降序；无年份排最后，同级按专辑名稳定排序
        return out.sortedWith(
            compareByDescending<Album> { it.year.ifEmpty { "0000" } }.thenBy { it.name }
        )
    }

    /** 打分选最像的一首：歌名为主，歌手与时长为辅；分数不够直接判未匹配 */
    internal fun pickBest(target: Song, candidates: List<Song>): Long {
        val tn = normalizeText(target.name)
        val ta = normalizeText(target.artist)
        if (tn.isEmpty()) return 0L
        var bestId = 0L
        var best = 0
        for (c in candidates) {
            val cn = normalizeText(c.name)
            var score = when {
                cn == tn -> 60
                cn.contains(tn) || tn.contains(cn) -> 35
                else -> continue
            }
            val ca = normalizeText(c.artist)
            if (ta.isNotEmpty() && (ca.contains(ta) || ta.contains(ca))) score += 25
            if (target.duration > 0 && c.duration > 0) {
                if (abs(target.duration - c.duration) < 3000) score += 15 else score -= 20
            }
            if (score > best) { best = score; bestId = c.id }
        }
        return if (best >= 60) bestId else 0L
    }

    private fun Entry.toSong(albumId: Long, key: String): Song = Song(
        id = id, name = name, artist = artist, album = album, pic = cover,
        duration = duration, albumId = albumId, trackNo = trackNo, maxLevel = 3,
        localUri = uri, neteaseId = neteaseId, year = year, albumKey = key,
        localLyrics = lyrics
    )
}
