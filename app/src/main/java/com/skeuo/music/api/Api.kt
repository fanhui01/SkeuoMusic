package com.skeuo.music.api

import com.skeuo.music.App
import com.skeuo.music.R
import com.skeuo.music.util.BugLog
import com.skeuo.music.util.Prefs
import com.skeuo.music.util.md5
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * 网易云音乐官方 WEAPI 客户端。
 * 只保留：搜索 / 榜单 / 播放地址 / 评论 / 登录 五个能力。
 */
object Api {

    private const val HOST = "https://music.163.com"
    /** 云音乐热歌榜，作为首页默认歌单（不需要登录） */

    /* ---------------- 底层 WEAPI ---------------- */

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    /** optString 会把 JSON null 变成字面量 "null"，统一在这里挡掉 */
    private fun str(o: JSONObject, key: String): String {
        if (!o.has(key) || o.isNull(key)) return ""
        val s = o.optString(key)
        return if (s == "null") "" else s
    }

    /**
     * CSRF 令牌。
     *
     * 网易云的写接口（点红心等）采用双提交校验：请求里带的 csrf_token 必须与
     * Cookie 中的 __csrf 完全一致，否则一律返回 301「需要登录」。
     * 二维码登录只会下发 MUSIC_U，不会下发 __csrf，所以这里必须在缺失时自己
     * 生成一个随机值并写回 Cookie —— 服务端只做"两边相等"的比对，不校验来源。
     */
    @Volatile
    private var csrfCache: String = ""

    private fun csrf(): String {
        for (part in Prefs.cookie.split(";")) {
            val kv = part.trim()
            if (kv.startsWith("__csrf=")) {
                val v = kv.substring(7).trim()
                if (v.isNotEmpty()) { csrfCache = v; return v }
            }
        }
        val cached = csrfCache
        if (cached.isNotEmpty()) {
            // 缓存可能来自上一个会话；Cookie 里没有 __csrf 时补写，避免 301
            Prefs.cookie = Prefs.mergeCookies(listOf("__csrf=$cached"))
            return cached
        }
        val rnd = randomCsrf()
        csrfCache = rnd
        // 写回 Cookie，保证后续所有请求和服务端比对的是同一个值
        Prefs.cookie = Prefs.mergeCookies(listOf("__csrf=$rnd"))
        return rnd
    }

    private fun randomCsrf(): String {
        val chars = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        val rnd = java.security.SecureRandom()
        val sb = StringBuilder(16)
        repeat(16) { sb.append(chars[rnd.nextInt(chars.length)]) }
        return sb.toString()
    }

    private fun cookieHeader(): String {
        val base = "os=pc; appver=8.9.70"
        val c = Prefs.cookie.trim()
        return if (c.isEmpty()) base else "$c; $base"
    }

    private fun weapi(
        path: String,
        payload: JSONObject,
        allow: Set<Int> = setOf(200),
        tag: String? = null
    ): JSONObject {
        val (params, secKey) = Weapi.encrypt(payload.toString())
        val body = "params=${enc(params)}&encSecKey=${enc(secKey)}".toByteArray()
        val r = Http.req(
            "$HOST$path?csrf_token=${csrf()}", true,
            mapOf(
                "Referer" to "https://music.163.com/",
                "Cookie" to cookieHeader(),
                "Content-Type" to "application/x-www-form-urlencoded",
                "Accept" to "*/*"
            ), body
        )
        // tag 非空时才打点：歌词通道要靠这几个数判断"是端点挂了还是参数不对"
        if (tag != null) BugLog.log("lrc", "$tag http=${r.code} body=${r.body.size}B")
        if (r.code !in 200..299) throw ApiException("HTTP ${r.code}")
        val setCookies = r.headers.filter { it.key.equals("Set-Cookie", true) }.values.flatten()
        if (setCookies.isNotEmpty()) Prefs.cookie = Prefs.mergeCookies(setCookies)
        val text = String(r.body, Charsets.UTF_8)
        if (text.isBlank()) {
            if (tag != null) BugLog.log("lrc", "$tag EMPTY body（端点返回 200 但没有内容）")
            throw ApiException(App.ctx.getString(R.string.api_empty_response))
        }
        val json = JSONObject(text)
        val code = json.optInt("code", -1)
        if (code !in allow) {
            val msg = json.optString("message").ifEmpty { json.optString("msg") }
            if (tag != null) BugLog.log("lrc", "$tag code=$code msg=${msg.ifEmpty { "-" }}")
            throw ApiException(msg.ifEmpty { App.ctx.getString(R.string.api_http_code, code) })
        }
        if (tag != null) BugLog.log("lrc", "$tag code=$code ok")
        return json
    }

    /** 旧版免加密 HTTP 接口（/api/...）：WEAPI 不通或返回异常时的降级通道 */
    private fun legacy(path: String, allow: Set<Int> = setOf(200), tag: String? = null): JSONObject {
        val r = Http.req(
            "$HOST$path", false,
            mapOf(
                "Referer" to "https://music.163.com/",
                "Cookie" to cookieHeader(),
                "Accept" to "*/*"
            )
        )
        if (tag != null) BugLog.log("lrc", "$tag http=${r.code} body=${r.body.size}B")
        if (r.code !in 200..299) throw ApiException("HTTP ${r.code}")
        val setCookies = r.headers.filter { it.key.equals("Set-Cookie", true) }.values.flatten()
        val text = String(r.body, Charsets.UTF_8)
        if (text.isBlank()) {
            if (tag != null) BugLog.log("lrc", "$tag EMPTY body")
            throw ApiException(App.ctx.getString(R.string.api_empty_response))
        }
        val json = JSONObject(text)
        val code = json.optInt("code", -1)
        if (code in allow) {
            if (setCookies.isNotEmpty()) Prefs.cookie = Prefs.mergeCookies(setCookies)
        } else {
            val msg = json.optString("message").ifEmpty { json.optString("msg") }
            if (tag != null) BugLog.log("lrc", "$tag code=$code msg=${msg.ifEmpty { "-" }}")
            throw ApiException(msg.ifEmpty { App.ctx.getString(R.string.api_http_code, code) })
        }
        if (tag != null) BugLog.log("lrc", "$tag code=$code ok")
        return json
    }

    /* ---------------- 解析 ---------------- */

    private fun artists(o: JSONObject): String {
        val arr = o.optJSONArray("artists") ?: o.optJSONArray("ar") ?: return ""
        val sb = StringBuilder()
        for (i in 0 until arr.length()) {
            val it = arr.optJSONObject(i) ?: continue
            if (i > 0) sb.append(" / ")
            sb.append(it.optString("name"))
        }
        return sb.toString()
    }

    private fun albums(o: JSONObject): JSONObject? =
        o.optJSONObject("album") ?: o.optJSONObject("al")

    private fun track(o: JSONObject): Song = Song(
        id = o.optLong("id"),
        name = o.optString("name").ifEmpty { App.ctx.getString(R.string.api_unknown_track) },
        artist = artists(o).ifEmpty { App.ctx.getString(R.string.api_unknown_artist) },
        album = albums(o)?.optString("name") ?: "",
        pic = albums(o)?.optString("picUrl") ?: "",
        duration = if (o.has("duration")) o.optLong("duration") else o.optLong("dt"),
        albumId = albums(o)?.optLong("id") ?: 0,
        trackNo = o.optInt("no"),
        maxLevel = maxLevelOf(o)
    )

    /** 音源上限：旧接口用 hrMusic/sqMusic/hMusic，v3 song/detail 用 hr/sq/h */
    private fun maxLevelOf(o: JSONObject): Int = when {
        o.optJSONObject("hrMusic") != null || o.optJSONObject("hr") != null -> 3
        o.optJSONObject("sqMusic") != null || o.optJSONObject("sq") != null -> 2
        o.optJSONObject("hMusic") != null || o.optJSONObject("h") != null -> 1
        else -> 0
    }

    /** 歌曲详情（用于取专辑序号与音源上限） */
    data class Detail(
        val trackNo: Int,
        val albumId: Long,
        val maxLevel: Int,
        val albumName: String,
        val albumPic: String
    )

    fun songDetail(id: Long): Detail? = try {
        val j = legacy("/api/song/detail?ids=[$id]")
        val s = j.optJSONArray("songs")?.optJSONObject(0) ?: return null
        val a = s.optJSONObject("album")
        Detail(
            trackNo = s.optInt("no"),
            albumId = a?.optLong("id") ?: 0,
            maxLevel = maxLevelOf(s),
            albumName = a?.optString("name") ?: "",
            albumPic = a?.optString("picUrl") ?: ""
        )
    } catch (t: Throwable) {
        null
    }

    data class Album(
        val id: Long,
        val name: String,
        val pic: String,
        val artist: String,
        val songs: List<Song>,
        /** 发行年份（4 位），接口没给就是空串 */
        val year: String = ""
    )

    /** 专辑详情：曲目按专辑内顺序返回，trackNo 用接口的 no 字段 */
    fun album(id: Long): Album? = try {
        val j = legacy("/api/album/$id")
        val a = j.optJSONObject("album") ?: return null
        val arr = a.optJSONArray("songs") ?: JSONArray()
        val list = ArrayList<Song>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val song = track(o)
            list.add(
                song.copy(
                    albumId = id,
                    trackNo = if (song.trackNo > 0) song.trackNo else i + 1,
                    album = song.album.ifEmpty { a.optString("name") },
                    pic = song.pic.ifEmpty { a.optString("picUrl") }
                )
            )
        }
        Album(
            id = id,
            name = a.optString("name").ifEmpty { App.ctx.getString(R.string.api_unknown_album) },
            pic = a.optString("picUrl"),
            artist = a.optJSONArray("artists")?.optJSONObject(0)?.optString("name")
                ?: a.optJSONObject("artist")?.optString("name") ?: "",
            songs = list,
            year = yearOf(a.optLong("publishTime", 0L))
        )
    } catch (t: Throwable) {
        null
    }

    /**
     * publishTime 是北京时间的时间戳（毫秒）。用 UTC 格式化会把 1 月 1 日
     * 00:00 的专辑算成上一年，所以固定按东八区取年份。
     */
    private fun yearOf(ms: Long): String {
        if (ms <= 0) return ""
        return try {
            val f = java.text.SimpleDateFormat("yyyy", java.util.Locale.US)
            f.timeZone = java.util.TimeZone.getTimeZone("Asia/Shanghai")
            f.format(java.util.Date(ms))
        } catch (t: Throwable) {
            ""
        }
    }

    private fun tracks(arr: JSONArray?): List<Song> {
        val out = ArrayList<Song>(arr?.length() ?: 0)
        arr ?: return out
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optLong("id")
            if (id == 0L) continue
            out.add(track(o))
        }
        return out
    }

    /* ---------------- 业务接口 ---------------- */

    fun search(keyword: String, offset: Int = 0, limit: Int = 30): List<Song> {
        return try {
            val p = JSONObject().apply {
                put("s", keyword)
                put("type", "1")
                put("limit", limit.toString())
                put("offset", offset.toString())
                put("total", "true")
                put("csrf_token", "")
            }
            tracks(weapi("/weapi/cloudsearch/get/web", p).optJSONObject("result")?.optJSONArray("songs"))
        } catch (t: Throwable) {
            tracks(
                legacy("/api/search/get?s=${enc(keyword)}&type=1&limit=$limit&offset=$offset")
                    .optJSONObject("result")?.optJSONArray("songs")
            )
        }
    }


    /** 拿播放直链；无版权 / VIP 的歌曲会拿不到 url */
    /** 播放流信息：直链 + 实际下发格式 */
    data class Stream(val url: String, val type: String, val br: Int)

    /** 音质档位 → 接口 level 参数 / 旧接口码率 */
    private val LEVELS = arrayOf("standard", "exhigh", "lossless", "hires")
    private val BRATES = intArrayOf(128000, 320000, 999000, 1900000)

    /**
     * 拿播放直链。level: 0=STD 1=HQ 2=SQ 3=Hi-Res。
     * 无版权 / VIP 的歌曲可能拿不到 url。
     */
    fun urls(ids: List<Long>, level: Int = 1): Map<Long, Stream> {
        if (ids.isEmpty()) return emptyMap()
        val lv = LEVELS[level.coerceIn(0, 3)]
        val br = BRATES[level.coerceIn(0, 3)]
        val idArray = JSONArray().apply { ids.forEach { put(it) } }.toString()

        fun parse(j: JSONObject?): Map<Long, Stream> {
            if (j == null) return emptyMap()
            val out = HashMap<Long, Stream>(ids.size)
            j.optJSONArray("data")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val u = str(o, "url")
                    if (u.isEmpty()) continue
                    val type = str(o, "type").ifEmpty { if (u.contains(".flac")) "flac" else "mp3" }
                    out[o.optLong("id")] = Stream(url = u, type = type, br = o.optInt("br", br))
                }
            }
            return out
        }

        // v1 端点有时 HTTP 200 但 data 为空（版权/风控），不能当成"真没源"，
        // 必须继续走老 weapi 和 legacy，与歌词"200 空 body"是同一类问题。
        var got = try {
            parse(weapi("/weapi/song/enhance/player/url/v1", JSONObject().apply {
                put("ids", idArray)
                put("level", lv)
                put("encodeType", "flac")
                put("csrf_token", "")
            }))
        } catch (t: Throwable) {
            emptyMap()
        }
        if (got.isNotEmpty()) return got

        got = try {
            parse(weapi("/weapi/song/enhance/player/url", JSONObject().apply {
                put("ids", idArray)
                put("br", br.toString())
                put("csrf_token", "")
            }))
        } catch (t: Throwable) {
            emptyMap()
        }
        if (got.isNotEmpty()) return got

        return try {
            parse(legacy("/api/song/enhance/player/url?ids=${enc(idArray)}&br=$br"))
        } catch (t: Throwable) {
            emptyMap()
        }
    }

    /** 评论：offset==0 时把热门评论拼在前面 */
    fun comments(songId: Long, offset: Int = 0, limit: Int = 20): Pair<List<Comment>, Int> {
        val thread = "R_SO_4_$songId"
        val j = try {
            try {
                weapi("/weapi/comment/resource/comments/get", JSONObject().apply {
                    put("threadId", thread)
                    put("pageNo", (offset / limit + 1).toString())
                    put("pageSize", limit.toString())
                    put("cursor", "0")
                    put("showInner", "true")
                    put("orderType", "1")
                    put("csrf_token", "")
                })
            } catch (t: Throwable) {
                weapi("/weapi/v1/resource/comments/$thread", JSONObject().apply {
                    put("rid", songId.toString())
                    put("offset", offset.toString())
                    put("limit", limit.toString())
                    put("total", "true")
                    put("csrf_token", "")
                })
            }
        } catch (t: Throwable) {
            legacy("/api/v1/resource/comments/$thread?limit=$limit&offset=$offset")
        }
        val d = j.optJSONObject("data") ?: j
        val parsed = { arr: JSONArray? ->
            val out = ArrayList<Comment>(arr?.length() ?: 0)
            arr?.let {
                for (i in 0 until it.length()) {
                    val o = it.optJSONObject(i) ?: continue
                    val u = o.optJSONObject("user")
                    out.add(
                        Comment(
                            id = o.optLong("commentId", o.optLong("id")),
                            user = u?.optString("nickname") ?: App.ctx.getString(R.string.api_anonymous_user),
                            avatar = u?.optString("avatarUrl") ?: "",
                            content = o.optString("content"),
                            time = o.optLong("time"),
                            likes = o.optInt("likedCount")
                        )
                    )
                }
            }
            out
        }
        val list = ArrayList<Comment>()
        if (offset == 0) list.addAll(parsed(d.optJSONArray("hotComments")))
        list.addAll(parsed(d.optJSONArray("comments")))
        val total = d.optInt("totalCount", d.optInt("total", list.size))
        return list to total
    }

    /** 用户歌单（含"我喜欢的音乐"，specialType = 5） */
    fun userPlaylists(uid: Long): List<Playlist> {
        if (uid <= 0) return emptyList()
        val out = ArrayList<Playlist>()
        // 失败必须抛给调用方：吞成空列表会让“断网”看起来像“没有歌单”
        val j = try {
            weapi("/weapi/user/playlist", JSONObject().apply {
                put("uid", uid.toString())
                put("limit", "100")
                put("offset", "0")
                put("csrf_token", "")
            })
        } catch (t: Throwable) {
            legacy("/api/user/playlist?uid=$uid&limit=100&offset=0")
        }
        val arr = j.optJSONArray("playlist") ?: return emptyList()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optLong("id")
            if (id == 0L) continue
            out.add(
                Playlist(
                    id = id,
                    name = o.optString("name").ifEmpty { App.ctx.getString(R.string.api_unnamed_playlist) },
                    cover = o.optString("coverImgUrl"),
                    count = o.optInt("trackCount"),
                    special = o.optInt("specialType"),
                    creator = o.optJSONObject("creator")?.optString("nickname") ?: ""
                )
            )
        }
        return out
    }

    /**
     * 批量取歌曲详情（用于补齐 1000 首之后的歌单曲目）。
     *
     * 单次请求不超过 500 首；优先 WEAPI v3，失败再走明文 /api/v3/song/detail，
     * 最后按 100 首一批退回老版 /api/song/detail。任一通道成功返回 songs 数组即止。
     */
    private fun songDetails(ids: List<Long>): List<Song> {
        if (ids.isEmpty()) return emptyList()
        val cJson = JSONArray().apply {
            for (id in ids) put(JSONObject().apply { put("id", id) })
        }.toString()
        // ① WEAPI v3：POST 承载长 c 参数，不受 URL 长度限制
        try {
            val j = weapi("/weapi/v3/song/detail", JSONObject().apply {
                put("c", cJson)
                put("csrf_token", "")
            })
            val arr = j.optJSONArray("songs")
            if (arr != null) return tracks(arr)
        } catch (t: Throwable) {
            BugLog.log("api", "song detail weapi fail n=${ids.size}: ${t.message}")
        }
        // ② 明文 v3（GET）：部分环境 WEAPI 被风控时可用
        try {
            val j = legacy("/api/v3/song/detail?c=${enc(cJson)}")
            val arr = j.optJSONArray("songs")
            if (arr != null) return tracks(arr)
        } catch (t: Throwable) {
            BugLog.log("api", "song detail v3 fail n=${ids.size}: ${t.message}")
        }
        // ③ 老版 ids 接口：URL 更短，按 100 首拆批
        val out = ArrayList<Song>(ids.size)
        for (chunk in ids.chunked(100)) {
            try {
                val j = legacy("/api/song/detail?ids=[${chunk.joinToString(",")}]")
                j.optJSONArray("songs")?.let { out.addAll(tracks(it)) }
            } catch (t: Throwable) {
                BugLog.log("api", "song detail old fail n=${chunk.size}: ${t.message}")
            }
        }
        return out
    }

    /**
     * 歌单详情：返回 (歌曲, 全部曲目 id)。
     *
     * 网易云 playlist/detail 的 tracks 最多只给前 1000 首，但 trackIds 是完整的。
     * 曲目超过 1000 时用缺失的 trackIds 分批查 song/detail 补齐，并按原歌单顺序合并。
     * [onProgress] 在后台线程回调 (已载入可展示曲目数, trackIds 总数)，调用方自行切主线程。
     */
    fun playlistDetail(
        playlistId: Long,
        full: Boolean = true,
        onProgress: ((Int, Int) -> Unit)? = null
    ): Pair<List<Song>, List<Long>> {
        // 同上：网络失败要抛，页面已有 fail 分支负责提示
        val j = try {
            weapi("/weapi/v3/playlist/detail", JSONObject().apply {
                put("id", playlistId.toString())
                put("n", "1000")
                put("csrf_token", "")
            })
        } catch (t: Throwable) {
            legacy("/api/playlist/detail?id=$playlistId&n=1000")
        }
        val pl = j.optJSONObject("playlist") ?: j.optJSONObject("result") ?: return emptyList<Song>() to emptyList()
        val songs = tracks(pl.optJSONArray("tracks"))
        val ids = ArrayList<Long>()
        pl.optJSONArray("trackIds")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optLong("id")
                if (id != 0L) ids.add(id)
            }
        }
        if (ids.isEmpty()) songs.forEach { ids.add(it.id) }
        if (full && ids.size > songs.size) {
            val merged = mergePlaylistTracks(songs, ids, onProgress = onProgress) { chunk ->
                songDetails(chunk)
            }
            BugLog.log(
                "api",
                "playlist $playlistId tracks ids=${ids.size} page=${songs.size} merged=${merged.size}"
            )
            return merged to ids
        }
        return songs to ids
    }

    /**
     * 每日推荐（需登录）：服务端按账号口味每天 6:00 换一批。
     *
     * 主通道用官方 App 那条**明文** v3 接口 `/api/v3/discovery/recommend/songs`：
     * 返回 `data.dailySongs`，每首歌还带 `recommendReason`（"超 76% 人播放"这类理由），
     * 内容和 App 里的"默认推荐"是同一份。
     *
     * 之前的 `/weapi/v3/...` 走的是网页版老链路，返回的是滞后的一批（没有推荐理由），
     * 所以会和 App 对不上——现在只把它当降级通道。
     */
    fun recommendSongs(limit: Int = 20): List<Song> {
        val form = "limit=$limit&offset=0&total=true&n=1000&csrf_token=${enc(csrf())}"
        try {
            val r = Http.req(
                "$HOST/api/v3/discovery/recommend/songs", true,
                mapOf(
                    "Referer" to "https://music.163.com/",
                    "Cookie" to cookieHeader(),
                    "Content-Type" to "application/x-www-form-urlencoded",
                    "Accept" to "*/*"
                ), form.toByteArray()
            )
            if (r.code in 200..299) {
                absorb(r)
                val j = JSONObject(String(r.body, Charsets.UTF_8))
                val arr = j.optJSONObject("data")?.optJSONArray("dailySongs")
                if (arr != null && arr.length() > 0) {
                    BugLog.log("recommend", "v3 plain ok n=${arr.length()}")
                    return recommended(arr)
                }
            }
        } catch (t: Throwable) {
            BugLog.log("recommend", "v3 plain fail: ${t.message}")
        }

        val payload = JSONObject().apply {
            put("offset", "0")
            put("limit", limit)
            put("total", "true")
            put("n", 1000)
            put("csrf_token", "")
        }
        // 降级 1：WEAPI v3
        try {
            val j = weapi("/weapi/v3/discovery/recommend/songs", payload)
            val arr = j.optJSONObject("data")?.optJSONArray("dailySongs")
            if (arr != null && arr.length() > 0) return recommended(arr)
        } catch (t: Throwable) {
            BugLog.log("recommend", "v3 weapi fail: ${t.message}")
        }
        // 降级 2：老版 v2（只有 recommend 数组，没有理由）
        try {
            val j = weapi("/weapi/v2/discovery/recommend/songs", payload)
            val arr = j.optJSONArray("recommend") ?: j.optJSONObject("data")?.optJSONArray("dailySongs")
            if (arr != null && arr.length() > 0) return recommended(arr)
        } catch (t: Throwable) {
            BugLog.log("recommend", "v2 weapi fail: ${t.message}")
        }
        // 降级 3：最老的明文 GET
        return try {
            recommended(legacy("/api/discovery/recommend/songs").optJSONArray("recommend"))
        } catch (t: Throwable) {
            BugLog.log("recommend", "legacy fail: ${t.message}")
            emptyList()
        }
    }

    /** 解析推荐列表，顺带把"推荐理由"带进 Song（App 里那行红字） */
    private fun recommended(arr: JSONArray?): List<Song> {
        arr ?: return emptyList()
        val out = ArrayList<Song>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optLong("id") == 0L) continue
            out.add(track(o).copy(reason = reasonOf(o)))
        }
        return out
    }

    /**
     * 推荐理由。服务端对没有理由的歌返回的是 **JSON null**，
     * `optString` 会把它转成字符串 "null"（列表里就真的显示成 null 了），
     * 所以必须先用 `isNull` 判掉，再把 "null" 这层兜底也挡一下。
     */
    private fun reasonOf(o: JSONObject): String {
        for (key in REASON_KEYS) {
            if (o.isNull(key)) continue
            val v = o.optString(key).trim()
            if (v.isNotEmpty() && v != "null") return v
        }
        return ""
    }

    private val REASON_KEYS = arrayOf("recommendReason", "reason")

    /** 把响应里的 Set-Cookie 合并回本地，保证后续请求继续带着登录态 */
    private fun absorb(r: Http.Resp) {
        val setCookies = r.headers.filter { it.key.equals("Set-Cookie", true) }.values.flatten()
        if (setCookies.isNotEmpty()) Prefs.cookie = Prefs.mergeCookies(setCookies)
    }

    /**
     * 我喜欢的歌曲 id 集合。
     *
     * 失败返回 null，而不是空集合：空集合表示“一首都没红心”，调用方会把
     * 整个会话的红心都画成空心。null 让上层保留“还没同步”的状态并稍后重试。
     */
    fun likedIds(uid: Long): Set<Long>? {
        if (uid <= 0) return emptySet()
        try {
            val j = legacy("/api/likelist?uid=$uid")
            val arr = j.optJSONArray("ids")
            if (arr != null) {
                val set = HashSet<Long>(arr.length())
                for (i in 0 until arr.length()) set.add(arr.optLong(i))
                return set
            }
        } catch (t: Throwable) { }
        // 兜底：从我喜欢的音乐歌单取 trackIds
        return try {
            val pl = userPlaylists(uid).firstOrNull { it.special == 5 } ?: return emptySet()
            playlistDetail(pl.id, full = false).second.toHashSet()
        } catch (t: Throwable) {
            null
        }
    }

    /**
     * 红心 / 取消红心。
     *
     * 三条通道依次尝试：网页版 radio/like（免加密）→ WEAPI 加密 → 老版 /api/like。
     * 三条都必须带 csrf_token，且与 Cookie 里的 __csrf 一致，否则服务端返回 301。
     */
    fun like(songId: Long, like: Boolean): Boolean {
        if (songId <= 0) return false
        if (likeOnce(songId, like)) return true
        // 四条通道全挂：多半是本地这份 __csrf 与账号不匹配（重新登录换了 UUID），
        // 清掉重新生成一次再试，避免用户被迫手动退出重登
        BugLog.log("like", "all channels failed, regenerate csrf and retry")
        resetCsrf()
        return likeOnce(songId, like)
    }

    private fun resetCsrf() {
        csrfCache = ""
        val rest = Prefs.cookie.split(";")
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("__csrf=") }
        Prefs.cookie = rest.joinToString("; ")
    }

    private fun likeOnce(songId: Long, like: Boolean): Boolean {
        val flag = if (like) "true" else "false"
        val token = csrf()

        // 1) 网页版红心接口（WEAPI 加密体 + /api/radio/like 路径），与官方网页同一条链路
        try {
            weapi("/api/radio/like", JSONObject().apply {
                put("trackId", songId.toString())
                put("like", flag)
                put("alg", "itembased")
                put("time", "3")
                put("csrf_token", token)
            })
            BugLog.log("like", "radio/like(weapi) ok id=$songId like=$flag")
            return true
        } catch (t: Throwable) {
            BugLog.log("like", "radio/like(weapi) fail: ${t.message}")
        }

        // 2) 同路径的明文表单 / GET 形式（老客户端仍在用）
        try {
            val j = legacy(
                "/api/radio/like?alg=itembased&trackId=$songId&like=$flag&time=3" +
                    "&csrf_token=${enc(token)}"
            )
            if (j.optInt("code", -1) == 200) {
                BugLog.log("like", "radio/like(get) ok id=$songId like=$flag")
                return true
            }
        } catch (t: Throwable) {
            BugLog.log("like", "radio/like(get) fail: ${t.message}")
        }

        // 3) /weapi/like
        try {
            weapi("/weapi/like", JSONObject().apply {
                put("trackId", songId.toString())
                put("like", flag)
                put("csrf_token", token)
            })
            BugLog.log("like", "weapi/like ok id=$songId like=$flag")
            return true
        } catch (t: Throwable) {
            BugLog.log("like", "weapi/like fail: ${t.message}")
        }

        // 4) 老接口兜底
        return try {
            val j = legacy("/api/like?id=$songId&like=$flag&csrf_token=${enc(token)}")
            j.optInt("code", -1) == 200
        } catch (t: Throwable) {
            BugLog.log("like", "legacy/like fail: ${t.message}")
            false
        }
    }

    /** 歌词：返回 (原文, 翻译)，可能为空串 */
    /** 歌词三件套：普通 LRC、翻译、逐字（yrc，可能为空） */
    class Lyrics(val lrc: String, val trans: String, val yrc: String)

    /**
     * 歌词。
     *
     * 通道顺序按 2026-10-30 的实测结果排（10 首歌逐条比对）：
     *
     * | 通道 | 结果 |
     * |---|---|
     * | `weapi /weapi/song/lyric` | **HTTP 200 + body 0 字节**（连有词的歌也空），端点整体不可用 |
     * | `/api/song/lyric?lv=-1&…&yv=-1` | **10/10 有内容**，标准 LRC ＋ 逐字 yrc，正文最全 |
     * | `/api/song/lyric?lv=1&kv=1` | 只有 2/10 有内容（老格式，赵雷那批全空） |
     *
     * 所以拿 `lv=-1` 当主通道，`lv=1` 与 weapi 只作兜底。三条都带 tag 日志，
     * 下次"某首歌没词"能直接从 logcat 看出是哪一层没给。
     *
     * 另外 `/api/song/lyric/v1` 虽然 100% 有内容，但返回的是 **JSON-LRC**
     * （`{"t":0,"c":[{"tx":"…"}]}`），现有 `Lrc` / `Yrc` 解析器吃不了，暂不使用。
     */
    fun lyrics(songId: Long): Lyrics {
        val lvNeg = channel(songId, "lv-1", "/api/song/lyric?id=$songId&lv=-1&kv=-1&tv=-1&yv=-1")
        if (lvNeg.hasContent()) return lvNeg

        val lvOne = channel(songId, "lv1", "/api/song/lyric?id=$songId&lv=1&kv=1&tv=-1")
        if (lvOne.hasContent()) return lvOne

        val enc = try {
            val j = weapi("/weapi/song/lyric", JSONObject().apply {
                put("id", songId.toString())
                put("lv", "-1")
                put("kv", "-1")
                put("tv", "-1")
                // yv=-1 才会带逐字歌词；不支持的曲目返回空对象，前端自动退回 LRC
                put("yv", "-1")
                put("csrf_token", "")
            }, tag = "id=$songId chan=weapi")
            pick(j)
        } catch (t: Throwable) {
            BugLog.log("lrc", "id=$songId chan=weapi FAIL ${t.javaClass.simpleName}: ${t.message}")
            Lyrics("", "", "")
        }
        if (enc.hasContent()) return enc

        BugLog.log("lrc", "id=$songId 三条通道均无内容")
        return Lyrics("", "", "")
    }

    /** 走一条免加密通道并打点；失败不抛，交给下一层 */
    private fun channel(id: Long, name: String, path: String): Lyrics = try {
        val l = pick(legacy(path, tag = "id=$id chan=$name"))
        BugLog.log("lrc", "id=$id chan=$name -> lrc=${l.lrc.length}B yrc=${l.yrc.length}B")
        l
    } catch (t: Throwable) {
        BugLog.log("lrc", "id=$id chan=$name FAIL ${t.javaClass.simpleName}: ${t.message}")
        Lyrics("", "", "")
    }

    private fun pick(j: JSONObject) = Lyrics(
        lyricOf(j.optJSONObject("lrc")),
        lyricOf(j.optJSONObject("tlyric")),
        lyricOf(j.optJSONObject("yrc"))
    )

    private fun lyricOf(o: JSONObject?): String {
        if (o == null) return ""
        val s = if (o.isNull("lyric")) "" else o.optString("lyric")
        return if (s == "null") "" else s
    }

    private fun Lyrics.hasContent() = lrc.isNotBlank() || yrc.isNotBlank()

    /* ---------------- 登录 ---------------- */

    fun qrKey(): String {
        return try {
            weapi("/weapi/login/qrcode/unikey", JSONObject().apply { put("type", "1") }).optString("unikey")
        } catch (t: Throwable) {
            legacy("/api/login/qrcode/unikey?type=1").optString("unikey")
        }
    }

    /** 返回：801 等待扫码 / 802 待确认 / 803 成功（cookie 已写入） / 800 已过期 */
    fun qrStatus(key: String): Int {
        return try {
            weapi("/weapi/login/qrcode/client/login", JSONObject().apply {
                put("type", "1")
                put("key", key)
                put("csrf_token", "")
            }, allow = setOf(800, 801, 802, 803, 200)).optInt("code", 800)
        } catch (t: Throwable) {
            legacy(
                "/api/login/qrcode/client/login?type=1&key=${enc(key)}",
                allow = setOf(800, 801, 802, 803, 200)
            ).optInt("code", 800)
        }
    }

    fun loginCellphone(phone: String, password: String) {
        val pwd = md5(password)
        try {
            weapi("/weapi/w/login/cellphone", JSONObject().apply {
                put("phone", phone)
                put("countrycode", "86")
                put("password", pwd)
                put("rememberLogin", "true")
                put("csrf_token", "")
            })
        } catch (t: Throwable) {
            weapi("/weapi/login/cellphone", JSONObject().apply {
                put("phone", phone)
                put("password", pwd)
                put("rememberLogin", "true")
                put("csrf_token", "")
            })
        }
    }

    /** 读取当前登录用户信息；返回 uid / 昵称 / 头像，未登录返回 null */
    /**
     * 账号会员类型：0 = 非会员，>0 = 各类 VIP。
     * 下载功能靠它做门槛；查询失败返回 -1（调用方当作"未知"，不要误判成非会员）。
     */
    fun vipType(uid: Long): Int {
        if (uid <= 0) return 0
        return try {
            val j = weapi("/weapi/v1/user/detail/$uid", JSONObject().apply { put("csrf_token", "") })
            // 拿不到 profile 说明接口结构变了或未登录，返回 -1（未知），
            // 不能当成 0——那会让会员在下载时被误拒
            j.optJSONObject("profile")?.optInt("vipType", 0) ?: -1
        } catch (t: Throwable) {
            try {
                legacy("/api/v1/user/detail/$uid").optJSONObject("profile")?.optInt("vipType", 0) ?: -1
            } catch (e: Throwable) {
                -1
            }
        }
    }

    /**
     * 账号详情：null = 服务端明确说“没有登录态”。
     *
     * 传输/解析失败必须抛出去。以前这里把异常也吞成 null，粘贴 Cookie 时
     * 一次断网就会被上层当成“Cookie 无效”，把刚粘的 Cookie 清掉。
     */
    fun profile(): Triple<Long, String, String>? {
        val j = try {
            weapi("/weapi/w/nuser/account/get", JSONObject())
        } catch (t: Throwable) {
            legacy("/api/w/nuser/account/get")
        }
        val p = j.optJSONObject("profile") ?: return null
        return Triple(p.optLong("userId"), p.optString("nickname"), p.optString("avatarUrl"))
    }
}


/**
 * 把歌单首屏曲目与完整 trackIds 合并：缺失的 id 分批交给 [fetch] 拉详情，
 * 最终按 trackIds 原始顺序输出。测试可注入 fetch 验证超过 1000 首的合并与分批。
 */
internal fun mergePlaylistTracks(
    first: List<Song>,
    ids: List<Long>,
    batchSize: Int = 500,
    onProgress: ((Int, Int) -> Unit)? = null,
    fetch: (List<Long>) -> List<Song>
): List<Song> {
    if (ids.isEmpty()) return first
    val byId = LinkedHashMap<Long, Song>(ids.size * 2)
    for (s in first) byId[s.id] = s
    val missing = ArrayList<Long>()
    val seen = HashSet<Long>()
    for (id in ids) {
        if (id <= 0L || byId.containsKey(id)) continue
        if (seen.add(id)) missing.add(id)
    }
    onProgress?.invoke(byId.size, ids.size)
    var loaded = byId.size
    var pos = 0
    val step = batchSize.coerceAtLeast(1)
    while (pos < missing.size) {
        val end = minOf(pos + step, missing.size)
        val chunk = missing.subList(pos, end)
        val got = try {
            fetch(chunk)
        } catch (t: Throwable) {
            BugLog.log("api", "playlist extra chunk fail n=${chunk.size}: ${t.message}")
            emptyList()
        }
        for (s in got) {
            if (s.id <= 0L) continue
            if (byId.put(s.id, s) == null) loaded++
        }
        onProgress?.invoke(minOf(loaded, ids.size), ids.size)
        pos = end
    }
    val ordered = ArrayList<Song>(ids.size)
    for (id in ids) byId[id]?.let { ordered.add(it) }
    // 拉取全部失败时保留首屏 1000 首，别让整个歌单变空
    return if (ordered.size >= first.size) ordered else first
}
