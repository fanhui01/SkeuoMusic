package com.skeuo.music.player

import com.skeuo.music.App
import com.skeuo.music.api.Song
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/**
 * 播放状态落盘：队列、当前曲目下标、断点位置、播放模式与音质。
 *
 * 文件：`App.ctx.filesDir/playback.json`（UTF-8 JSON，v1）。
 * 只做纯数据读写，不依赖 Android UI；[encode]/[decode] 是纯函数，便于单测。
 */
object PlaybackStore {

    const val VERSION = 1
    const val MAX_QUEUE = 200
    const val FILE_NAME = "playback.json"
    private const val TMP_NAME = "playback.json.tmp"

    /** 防止被异常大文件拖垮内存 */
    private const val MAX_FILE_BYTES = 16 * 1024 * 1024

    /** 落盘 / 读盘得到的播放快照 */
    data class Snapshot(
        val queue: List<Song>,
        val index: Int,
        val posMs: Int,
        val mode: Int,
        val quality: Int
    )

    /** 文件层读写在同进程内串行，避免 tmp 文件互相踩 */
    private val lock = Any()

    private fun storeFile(): File = File(App.ctx.filesDir, FILE_NAME)
    private fun tmpFile(): File = File(App.ctx.filesDir, TMP_NAME)

    /**
     * 纯函数：把播放状态编码成 JSON 文本。
     *
     * 队列最多保留 [MAX_QUEUE] 首；超长队列以当前曲目为中心截取一段窗口，
     * 保证恢复后仍是同一首歌（同时快照里的 index 对应截取后的队列）。
     */
    internal fun encode(queue: List<Song>, index: Int, posMs: Int, mode: Int, quality: Int): String {
        var start = 0
        if (queue.size > MAX_QUEUE && index in queue.indices) {
            start = (index - MAX_QUEUE / 2).coerceIn(0, queue.size - MAX_QUEUE)
        }
        val end = minOf(queue.size, start + MAX_QUEUE)
        val arr = JSONArray()
        for (i in start until end) arr.put(songToJson(queue[i]))
        val savedIndex = if (index in queue.indices) index - start else index
        val root = JSONObject()
        root.put("v", VERSION)
        root.put("index", savedIndex)
        root.put("posMs", posMs.coerceAtLeast(0))
        root.put("mode", mode.coerceIn(0, 2))
        root.put("quality", quality.coerceIn(0, 3))
        root.put("timestamp", System.currentTimeMillis())
        root.put("queue", arr)
        return root.toString()
    }

    /** 纯函数：解码 JSON 文本；损坏、版本不符、空队列或下标越界返回 null */
    internal fun decode(text: String): Snapshot? {
        return try {
            val root = JSONObject(text)
            if (root.optInt("v", -1) != VERSION) return null
            val arr = root.optJSONArray("queue") ?: return null
            val n = minOf(arr.length(), MAX_QUEUE)
            if (n <= 0) return null
            val list = ArrayList<Song>(n)
            for (i in 0 until n) {
                val o = arr.optJSONObject(i) ?: return null
                list.add(songFromJson(o) ?: return null)
            }
            val index = root.optInt("index", -1)
            if (index !in list.indices) return null
            Snapshot(
                queue = list,
                index = index,
                posMs = root.optInt("posMs", 0).coerceAtLeast(0),
                mode = root.optInt("mode", 0).coerceIn(0, 2),
                quality = root.optInt("quality", 1).coerceIn(0, 3)
            )
        } catch (t: Throwable) {
            null
        }
    }

    /** 同步写盘：先写 `.tmp` 再 rename 原子替换（调用方负责放到后台线程） */
    fun save(snapshot: Snapshot): Boolean =
        save(snapshot.queue, snapshot.index, snapshot.posMs, snapshot.mode, snapshot.quality)

    /** 同步写盘：先写 `.tmp` 再 rename 原子替换（调用方负责放到后台线程） */
    fun save(queue: List<Song>, index: Int, posMs: Int, mode: Int, quality: Int): Boolean {
        return synchronized(lock) {
            val tmp = tmpFile()
            val out = storeFile()
            try {
                val text = encode(queue, index, posMs, mode, quality)
                out.parentFile?.let { if (!it.exists()) it.mkdirs() }
                FileOutputStream(tmp).use { fos ->
                    fos.write(text.toByteArray(Charsets.UTF_8))
                    try { fos.fd.sync() } catch (t: Throwable) { }
                }
                if (!tmp.renameTo(out)) {
                    // 少数文件系统 rename 不能直接覆盖：删旧后再 rename 一次
                    try { out.delete() } catch (t: Throwable) { }
                    if (!tmp.renameTo(out)) {
                        try { tmp.delete() } catch (t: Throwable) { }
                        return@synchronized false
                    }
                }
                true
            } catch (t: Throwable) {
                try { tmp.delete() } catch (e: Throwable) { }
                false
            }
        }
    }

    /** 读取落盘状态；文件不存在 / 损坏 / 版本不符返回 null */
    fun load(): Snapshot? {
        return synchronized(lock) {
            try {
                val f = storeFile()
                if (!f.isFile) return@synchronized null
                val len = f.length()
                if (len <= 0L || len > MAX_FILE_BYTES) return@synchronized null
                decode(f.readText(Charsets.UTF_8))
            } catch (t: Throwable) {
                null
            }
        }
    }

    /** 删除落盘状态（含残留的 `.tmp`） */
    fun clear() {
        synchronized(lock) {
            try { storeFile().delete() } catch (t: Throwable) { }
            try { tmpFile().delete() } catch (t: Throwable) { }
        }
    }

    private fun songToJson(s: Song): JSONObject = JSONObject().apply {
        put("id", s.id)
        put("name", s.name)
        put("artist", s.artist)
        put("album", s.album)
        put("pic", s.pic)
        put("duration", s.duration)
        put("albumId", s.albumId)
        put("trackNo", s.trackNo)
        put("maxLevel", s.maxLevel)
        put("reason", s.reason)
        put("localUri", s.localUri)
        put("neteaseId", s.neteaseId)
        put("year", s.year)
        put("albumKey", s.albumKey)
        put("localLyrics", s.localLyrics)
    }

    private fun songFromJson(o: JSONObject): Song? {
        // id / name 是歌曲的最小必需字段；缺失或类型不对视为损坏
        if (o.opt("id") !is Number) return null
        if (o.opt("name") !is String) return null
        return Song(
            id = o.optLong("id"),
            name = o.optString("name"),
            artist = str(o, "artist"),
            album = str(o, "album"),
            pic = str(o, "pic"),
            duration = o.optLong("duration", 0L),
            albumId = o.optLong("albumId", 0L),
            trackNo = o.optInt("trackNo", 0),
            maxLevel = o.optInt("maxLevel", 3),
            reason = str(o, "reason"),
            localUri = str(o, "localUri"),
            neteaseId = o.optLong("neteaseId", 0L),
            year = str(o, "year"),
            albumKey = str(o, "albumKey"),
            localLyrics = str(o, "localLyrics")
        )
    }

    private fun str(o: JSONObject, key: String, def: String = ""): String {
        if (!o.has(key) || o.isNull(key)) return def
        return try { o.getString(key) } catch (t: Throwable) { def }
    }
}
