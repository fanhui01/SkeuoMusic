package com.skeuo.music.util

import com.skeuo.music.App

object Prefs {
    private fun p() = App.ctx.getSharedPreferences("skeuo", 0)

    /** 登录态四个字段必须一次提交，否则进程被杀会留下 cookie/uid 不一致的半套会话 */
    private val sessionLock = Any()

    /** 旧明文 cookie 只在进程内尝试升级一次；Keystore 不可用时不反复尝试/写回 */
    @Volatile
    private var legacyMigrationAttempted = false

    /** logout 时顺带清理的旧版独立 csrf 缓存键（csrf 当前存在 Cookie 的 __csrf 字段里） */
    private val csrfPrefKeys = listOf("csrf", "csrf_token", "csrf_cache", "__csrf")

    /** 解密结果缓存（raw 密文 -> 明文）；避免每次 API 读 Cookie 都跑一遍 Keystore IPC */
    @Volatile
    private var cookieCache: Pair<String, String>? = null

    var cookie: String
        get() {
            val raw = p().getString("cookie", "") ?: ""
            if (raw.isEmpty()) return ""
            cookieCache?.let { if (it.first == raw) return it.second }
            val value = if (CookieCipher.isEncrypted(raw)) {
                // 密文损坏 / Keystore 不可用：按未登录处理，不崩溃也不把密文当明文返回
                CookieCipher.decryptOrNull(raw) ?: ""
            } else {
                // 老版本明文：照常返回，并首次读取时尝试原地升级为密文（失败保留明文）
                migrateLegacyCookie(raw)
                raw
            }
            cookieCache = raw to value
            return value
        }
        set(v) = synchronized(sessionLock) {
            val stored = if (v.isEmpty()) "" else CookieCipher.encrypt(v)
            p().edit().putString("cookie", stored).apply()
            cookieCache = stored to v
        }

    /** 仅在当前存储仍是同一条旧明文时替换，避免覆盖并发的登录态更新 */
    private fun migrateLegacyCookie(raw: String) {
        if (legacyMigrationAttempted) return
        synchronized(sessionLock) {
            if (legacyMigrationAttempted) return
            legacyMigrationAttempted = true
            val enc = CookieCipher.encrypt(raw)
            if (!CookieCipher.isEncrypted(enc) || enc == raw) return
            if ((p().getString("cookie", "") ?: "") == raw) {
                p().edit().putString("cookie", enc).apply()
            }
        }
    }

    var uid: Long
        get() = p().getLong("uid", 0)
        set(v) = p().edit().putLong("uid", v).apply()

    var nickname: String
        get() = p().getString("nick", "") ?: ""
        set(v) = p().edit().putString("nick", v).apply()

    var avatar: String
        get() = p().getString("avatar", "") ?: ""
        set(v) = p().edit().putString("avatar", v).apply()

    /** 音质档位：0 STD / 1 HQ / 2 SQ / 3 Hi-Res */
    var quality: Int
        get() = p().getInt("quality", 1).coerceIn(0, 3)
        set(v) = p().edit().putInt("quality", v.coerceIn(0, 3)).apply()

    /** 播放模式：0 顺序 / 1 随机 / 2 循环 */
    var playMode: Int
        get() = p().getInt("play_mode", 0).coerceIn(0, 2)
        set(v) = p().edit().putInt("play_mode", v.coerceIn(0, 2)).apply()

    /** 主题风格：0 = 纸白 / 1 = 灰蓝（拟物） */
    var theme: Int
        get() = p().getInt("theme", 1).coerceIn(0, 2)
        set(v) = p().edit().putInt("theme", v.coerceIn(0, 2)).apply()

    /** 主题跟随系统深色模式（UiMode）：开启时深色档由系统决定，而不是手动三选一 */
    var themeFollowSystem: Boolean
        get() = p().getBoolean("theme_follow_system", false)
        set(v) = p().edit().putBoolean("theme_follow_system", v).apply()

    /** 强调色序号：-1 = 跟随主题默认 */
    var accent: Int
        get() = p().getInt("accent", -1)
        set(v) = p().edit().putInt("accent", v).apply()

    /** 纯本地模式：开启后「我的」只看本地曲库，除评论匹配外不发任何网络请求 */
    var localMode: Boolean
        get() = p().getBoolean("local_mode", false)
        set(v) = p().edit().putBoolean("local_mode", v).apply()

    /** 纯本地模式选定的文件夹（SAF tree Uri，已 takePersistableUriPermission） */
    var localRootUri: String
        get() = p().getString("local_root_uri", "") ?: ""
        set(v) = p().edit().putString("local_root_uri", v).apply()

    /** Bit-perfect 直出开关 */
    var bitPerfect: Boolean
        get() = p().getBoolean("bit_perfect", false)
        set(v) = p().edit().putBoolean("bit_perfect", v).apply()

    /** USB 独占开关 */
    var usbExclusive: Boolean
        get() = p().getBoolean("usb_ex", false)
        set(v) = p().edit().putBoolean("usb_ex", v).apply()

    /**
     * 这台设备上 MediaPlayer 对**有损**音源（mp3 / aac / ogg 之类）已被证明放不出声。
     *
     * 是设备事实而非播放状态：置位后这类音源直接走 MediaCodec + AudioTrack，
     * 不再为每首歌（尤其每次冷启动的第一首）浪费一次注定失败的 prepare。
     * 卸载 / 清除数据即恢复；也可在设置里随"重置"清掉。
     *
     * 为什么要按音源分两类记：MediaPlayer 能不能响，取决于它能不能解这条流，
     * 而"解不了 mp3"和"解不了 24bit FLAC"是两件事。v5.7 用一个开关通吃，
     * 结果是一首 mp3 踩坑就把 FLAC 一起拉黑——而 FLAC 恰恰是系统解码最稳的格式，
     * 于是自解码通道一旦在它上面出问题（比如 float 输出），整条退路就没了。
     */
    var mediaUnusableLossy: Boolean
        get() = p().getBoolean("media_unusable_lossy", false)
        set(v) = p().edit().putBoolean("media_unusable_lossy", v).apply()

    /** 同上，但针对**无损 / 高码率**音源（FLAC、APE、WAV 以及 ≥900k 的流） */
    var mediaUnusableLossless: Boolean
        get() = p().getBoolean("media_unusable_lossless", false)
        set(v) = p().edit().putBoolean("media_unusable_lossless", v).apply()

    /**
     * UAC 直出的软件音量（千分之一，1000 = 0 dB = 原样）。
     *
     * 只在 UAC 那条通道上生效：它绕开了 AudioFlinger，系统音量对它不起作用。
     * 满档时 PCM 一个比特都不动，bit-perfect 不受影响。
     */
    var usbVolume: Int
        get() = p().getInt("usb_vol", 1000).coerceIn(0, 1000)
        set(v) = p().edit().putInt("usb_vol", v.coerceIn(0, 1000)).apply()

    /**
     * 音频缓存总开关。关掉 = 完全不用缓存（不落盘、下次起播清空目录）。
     *
     * 它和下面两个淘汰参数是**三层不同的东西**，互不替代：
     * 开关决定"要不要缓存"，天数决定"留多久"，容量决定"最多占多大"。
     */
    var cacheEnabled: Boolean
        get() = p().getBoolean("cache_on", true)
        set(v) = p().edit().putBoolean("cache_on", v).apply()

    /**
     * 缓存保留天数：**多久没听过就清掉**。
     *
     * 0 = 不按时间淘汰（一直留着，只受容量约束），**不是关闭缓存**——
     * 关闭是 [cacheEnabled]。两者分开是因为"我想一直留着但别超过 2GB"
     * 是很正常的需求，用 0 兼作关闭会把这条需求表达不出来。
     */
    var cacheDays: Int
        get() = p().getInt("cache_days", 7).coerceIn(0, 365)
        set(v) = p().edit().putInt("cache_days", v.coerceIn(0, 365)).apply()

    /**
     * 缓存容量上限（MB）。0 = 不限（代码支持，设置页不提供这个档位）。
     *
     * 这是**软上限**：正在播 / 已预取的文件受在用保护，哪怕它们本身超了上限
     * 也不会被删——只在超限时按"最久没听"逐首清，清到删不动为止。
     */
    var cacheMaxMb: Int
        get() = p().getInt("cache_max_mb", 2048).coerceIn(0, 16384)
        set(v) = p().edit().putInt("cache_max_mb", v.coerceIn(0, 16384)).apply()

    /** 状态栏歌词（仅 Flyme 生效）。默认开：魅族用户装完就能看到 */
    var lyricBar: Boolean
        get() = p().getBoolean("lyric_bar", true)
        set(v) = p().edit().putBoolean("lyric_bar", v).apply()

    /** 会员类型：0 = 非会员（登录后从账号详情拿一次） */
    var vipType: Int
        get() = p().getInt("vip_type", 0)
        set(v) = p().edit().putInt("vip_type", v).apply()

    /** 是否已经问过通知权限：只问一次，避免每次启动都弹窗 */
    var notifAsked: Boolean
        get() = p().getBoolean("notif_asked", false)
        set(v) = p().edit().putBoolean("notif_asked", v).apply()

    val logged: Boolean get() {
        val c = cookie
        return c.contains("MUSIC_U") || c.contains("MUSIC_A")
    }

    fun saveSession(cookiePart: String, uid: Long, nick: String, avatar: String) {
        synchronized(sessionLock) {
            // 加密失败时 CookieCipher 回退明文，仍在同一次 edit 内提交，保持四字段原子
            val stored = if (cookiePart.isEmpty()) "" else CookieCipher.encrypt(cookiePart)
            p().edit()
                .putString("cookie", stored)
                .putLong("uid", uid)
                .putString("nick", nick)
                .putString("avatar", avatar)
                .apply()
            cookieCache = stored to cookiePart
        }
    }

    fun logout() {
        synchronized(sessionLock) {
            val e = p().edit()
                .putString("cookie", "")
                .putLong("uid", 0)
                .putString("nick", "")
                .putString("avatar", "")
                .putInt("vip_type", 0)
            for (k in csrfPrefKeys) e.remove(k)
            e.apply()
            cookieCache = "" to ""
        }
    }

    /**
     * 老版本可能只写了 bitPerfect / usbExclusive 其中一个（页面崩溃、降级写入），
     * 启动时归一化：任一为 true 就两项一起 true。避免设置页显示“已开启”但
     * 实际播放链路按关闭走。
     */
    fun normalizeExclusive() {
        val a = bitPerfect
        val b = usbExclusive
        if (a == b) return
        val on = a || b
        p().edit().putBoolean("bit_perfect", on).putBoolean("usb_ex", on).apply()
    }

    /** 从 Set-Cookie 里挑出登录所需的关键字段，避免存一堆无关 cookie */
    fun mergeCookies(raw: List<String>): String = synchronized(sessionLock) {
        val out = LinkedHashMap<String, String>()
        val removed = HashSet<String>()
        val keep = setOf("MUSIC_U", "MUSIC_A", "__csrf", "__remember_me", "NMTID", "MUSIC_R_T", "MUSIC_R_TT", "os", "appver")
        for (line in raw) {
            val pair = line.split(";", limit = 2)[0]
            val idx = pair.indexOf('=')
            if (idx <= 0) continue
            val k = pair.substring(0, idx).trim()
            val v = pair.substring(idx + 1).trim()
            if (k !in keep) continue
            // Set-Cookie: k=; Max-Age=0 是服务端在清除该字段，旧值不能继续保留
            if (v.isEmpty()) {
                out.remove(k)
                removed.add(k)
            } else {
                out[k] = v
            }
        }
        val oldCookie = cookie
        for (old in oldCookie.split(";")) {
            val idx = old.indexOf('=')
            if (idx <= 0) continue
            val k = old.substring(0, idx).trim()
            if (k in out || k in removed || k !in keep) continue
            val v = old.substring(idx + 1).trim()
            if (v.isNotEmpty()) out[k] = v
        }
        val merged = out.entries.joinToString("; ") { "${it.key}=${it.value}" }
        // 走 setter 加密写入；已在 sessionLock 内，synchronized 可重入
        if (merged != oldCookie) cookie = merged
        merged
    }
}
