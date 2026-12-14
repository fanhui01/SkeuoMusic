package com.skeuo.music.player

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import com.skeuo.music.App
import com.skeuo.music.R
import com.skeuo.music.api.Api
import com.skeuo.music.api.Http
import com.skeuo.music.api.Song
import com.skeuo.music.util.AudioInfo
import com.skeuo.music.util.BugLog
import com.skeuo.music.util.LocalLibrary
import com.skeuo.music.util.Lrc
import com.skeuo.music.util.Prefs
import com.skeuo.music.util.Tasks
import com.skeuo.music.util.UsbAudio
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * 单例播放内核：MediaPlayer + 队列 + 状态广播。
 * 不用 ExoPlayer，保持 APK 体积最小。
 */
object Player {

    const val EV_STATE = 1   // 播放状态/进度变化
    const val EV_QUEUE = 2   // 队列变化
    const val EV_ERROR = 3   // 出错（msg 为原因）
    const val EV_READY = 4   // 直出通道就绪（用于提示是否真独占）

    private var mp: MediaPlayer? = null
    private var pcm: PcmEngine? = null
    private var token = 0
    private var seekTarget = -1
    private var seekAt = 0L
    private var pendingSeek = -1
    private var focusRequest: AudioFocusRequest? = null
    /** 最近一次申请焦点的时刻：用于忽略申请瞬间可能迟到的旧瞬时失焦回调 */
    @Volatile private var focusRequestedAt = 0L
    private val listeners = CopyOnWriteArrayList<(Int, String) -> Unit>()

    /** 当前这首歌实际下发的流（音质 / 编码会随档位变化） */
    var stream: Api.Stream? = null
        private set

    /** USB 独占模式（独占音频焦点，其他 App 媒体不会被自动恢复） */
    var usbExclusive: Boolean = Prefs.usbExclusive
        private set

    /** Bit-perfect 直出：MediaCodec → AudioTrack，原生采样率、不做重采样 */
    var bitPerfect: Boolean = Prefs.bitPerfect
        private set

    /** 直出通道实际使用的输出规格（null = 走 MediaPlayer） */
    var outputInfo: AudioInfo.Info? = null
        private set

    /**
     * 当前歌曲**源流**的真实规格（由播放页 probe 得到）。
     *
     * 设置页拿它和 [outputInfo] 对比，就能一眼看出独占链路有没有偷偷重采样——
     * 开了直出却还在 96k → 48k，说明链路里还有一层在转。
     */
    var sourceInfo: AudioInfo.Info? = null

    /** 是否真的拿到了独占流（UAC 或 AAudio） */
    var exclusiveActive: Boolean = false
        private set

    /**
     * 上一次因为"输出设备被拔掉"而被迫关掉了直出。
     *
     * 用来在重新插上 USB 解码器时自动恢复：用户打开直出的意图不应该因为一次拔插就丢掉。
     */
    var directLost: Boolean = false
        private set

    /**
     * 本机 MediaPlayer 是否已经证明放不出声——**按音源类别分开记**。
     *
     * 部分机型/ROM 在扬声器路由、24bit FLAC 或重定向链接上会让 MediaPlayer
     * 直接进 Error 状态（没有声音也没有报错弹窗）。第一次失败后改用
     * MediaCodec + AudioTrack 共享输出，后续同类音源不再重复踩坑。
     *
     * **这是"这台设备的兼容事实"，不是"本次播放的状态"，所以必须跨进程保留。**
     * 只在内存里记的话，每次冷启动第一首歌都要再交一次学费：先走 MediaPlayer
     * （无声、但进度照走），等报错/看门狗回退共享 PCM 才出声，而第二首起就直接
     * 走 PCM 一切正常——用户看到的就是"每次进去第一首歌播不了"。
     *
     * **判据只有一条：MediaPlayer 自己报错 / 超时。**
     * v5.7 曾写过"共享 PCM 成功 ⇒ MediaPlayer 不可用"，这个推论是反的——
     * PCM 能响只能说明自解码通道通，推不出系统解码器坏了。后果是 mp3 踩一次坑
     * 就把 FLAC 一起拉黑，而 FLAC 是系统解码最稳的格式；等自解码通道在 24bit
     * 上遇到 float 输出写不进去，整条退路已经提前被自己关死了。
     *
     * 分两类而不是一个开关：解不了 mp3 与解不了 24bit FLAC 是两件事，
     * 不能用一次失败把两种源一起判死。MediaPlayer 真出声了就清除对应类别，
     * 让结论可以自愈（换 ROM / 系统更新后不必清数据）。
     */
    private fun mediaUnusableFor(lossless: Boolean): Boolean =
        if (lossless) mediaUnusableLosslessMem || Prefs.mediaUnusableLossless
        else mediaUnusableLossyMem || Prefs.mediaUnusableLossy

    private fun markMediaUnusable(lossless: Boolean) {
        if (lossless) {
            mediaUnusableLosslessMem = true
            Prefs.mediaUnusableLossless = true
        } else {
            mediaUnusableLossyMem = true
            Prefs.mediaUnusableLossy = true
        }
        BugLog.log(
            "player",
            "mediaPlayer unusable for ${if (lossless) "lossless" else "lossy"}: remembered"
        )
    }

    /** MediaPlayer 真的出声了：这台设备对这类音源是好的，把结论收回 */
    private fun clearMediaUnusable(lossless: Boolean) {
        if (lossless) {
            if (mediaUnusableLosslessMem || Prefs.mediaUnusableLossless) {
                BugLog.log("player", "mediaPlayer ok again for lossless")
            }
            mediaUnusableLosslessMem = false
            Prefs.mediaUnusableLossless = false
        } else {
            if (mediaUnusableLossyMem || Prefs.mediaUnusableLossy) {
                BugLog.log("player", "mediaPlayer ok again for lossy")
            }
            mediaUnusableLossyMem = false
            Prefs.mediaUnusableLossy = false
        }
    }

    /** 本次会话内"再给 MediaPlayer 一次机会"（切输出方式时用），不动落盘结论 */
    private fun forgetMediaUnusableInMemory() {
        mediaUnusableLossyMem = false
        mediaUnusableLosslessMem = false
    }

    @Volatile
    private var mediaUnusableLossyMem = false

    @Volatile
    private var mediaUnusableLosslessMem = false

    /** 当前这条流是不是无损档：决定 MediaPlayer 的结论记在哪一类上 */
    private fun losslessOf(st: Api.Stream?): Boolean {
        val t = st?.type?.lowercase().orEmpty()
        return t.contains("flac") || t.contains("ape") || t.contains("wav") ||
            t.contains("alac") || t.contains("dsd") || (st?.br ?: 0) >= 900_000
    }

    /** 看门狗：MediaPlayer 既不回调 prepared、也不报错时，超时切到共享 PCM */
    private val ui: Handler? by lazy {
        try { Looper.getMainLooper()?.let { Handler(it) } } catch (t: Throwable) { null }
    }

    /** 输出端缓冲帧数（0 = 系统未提供，通常见于 UAC / AAudio） */
    val outputBufferFrames: Int
        get() = pcm?.bufferFrames ?: 0

    /** 缓冲延时（毫秒）：帧数 / 采样率；拿不到返回 -1 */
    val outputLatencyMs: Int
        get() {
            val frames = outputBufferFrames
            val rate = outputInfo?.sampleRate ?: 0
            if (frames <= 0 || rate <= 0) return -1
            return (frames * 1000L / rate).toInt()
        }

    /** 是否走的是自带 UAC 驱动（真正的 USB 独占） */
    var uacActive: Boolean = false
        private set

    /** 当前歌曲详情：专辑序号 + 音源上限 */
    var detail: Api.Detail? = null
        private set

    /**
     * 这首歌曲能拿到的最高音质（0 STD / 1 HQ / 2 SQ / 3 Hi-Res）。
     *
     * 搜索结果的音源信息和 song/detail 的音源信息可能只覆盖一部分档位，
     * 取两者的较大值，避免详情接口少给字段时把 SQ/Hi-Res 误判成不可用。
     */
    val maxLevel: Int
        get() {
            val fromDetail = detail?.maxLevel ?: -1
            val fromSong = current()?.maxLevel ?: -1
            val m = maxOf(fromDetail, fromSong)
            return if (m < 0) 3 else m.coerceIn(0, 3)
        }

    /** 重建输出期间（释放/接管 USB）系统可能误发"耳机拔出"或瞬时焦点丢失，这段时间内忽略 */
    private var switchingUntil = 0L

    /** 最近一次输出设备被拔出的时间：用于阻止"直出失败 → 自动切扬声器继续播" */
    @Volatile
    private var deviceLostAt = 0L

    fun isSwitching(): Boolean = SystemClock.uptimeMillis() < switchingUntil

    /**
     * 暂停时冻结的位置（毫秒），-1 = 未冻结。
     *
     * 直出通道的位置来自输出端已消费的帧数；某些 USB DAC 在暂停后仍会继续
     * 消费（我们为了不断流会喂静音），于是计数继续涨，界面就"暂停了还在跳秒"。
     * 这里在暂停瞬间拍一个快照，只要没恢复播放就只认这个快照。
     */
    private var frozenPos = -1

    /** 当前实际在用的输出后端，仅用于日志 */
    val backendName: String
        get() = when {
            pcm != null -> if (uacActive) "UAC" else if (exclusiveActive) "AAudio" else "AudioTrack"
            mp != null -> "MediaPlayer"
            else -> "none"
        }

    /** 播放模式：0 顺序 / 1 随机 / 2 单曲循环（直出线程会实时读取） */
    @Volatile
    var mode: Int = Prefs.playMode
        private set

    fun setMode(m: Int) {
        val v = m.coerceIn(0, 2)
        if (mode == v) return
        mode = v
        Prefs.playMode = v
        // 已预取的下一首是按旧模式算的；模式一变就作废，否则 70% 处切模式
        // 会继续播出旧模式的歌（随机切顺序仍播随机曲）。
        try { pcm?.armNext(null) } catch (t: Throwable) { }
        // 走 MediaPlayer 时用系统循环，切歌间隙最小；直出通道由 loopProvider 实时判断
        try { mp?.isLooping = (v == 2) } catch (t: Throwable) { }
        saveState(true)
        emit(EV_STATE)
    }

    fun cycleMode(): Int {
        setMode((mode + 1) % 3)
        return mode
    }

    private fun randomIndex(): Int {
        if (queue.size <= 1) return 0
        var i = index
        while (i == index) i = (Math.random() * queue.size).toInt().coerceIn(0, queue.size - 1)
        return i
    }

    val queue = ArrayList<Song>()

    @Volatile
    var index = -1
        private set

    val playing: Boolean
        get() = pcm?.isPlaying == true || try { mp?.isPlaying == true } catch (t: Throwable) { false }

    /** seek 后立刻返回目标位置，避免进度条/歌词闪回旧值 */
    val position: Int
        get() {
            val e = pcm
            // 后端能给的位置；-1 = 现在还不知道（正在建输出 / 解封装还没读到格式）。
            // 切独占时这段"不知道"是必然的，绝不能当成 0 报给界面。
            val live = when {
                e != null -> if (e.positionKnown) e.positionMs else -1
                mp != null && mpReady -> rawPosition()
                else -> -1
            }
            if (!playing) {
                val f = frozenPos
                if (f >= 0) return clampPos(f)
                // 只有确实拿到新位置时才重置看门人，避免暂停期间每次读都清状态
                if (live >= 0) {
                    gate.reset(live)
                    gate.hold(live)
                    return clampPos(live)
                }
                return clampPos(gate.heldMs)
            }
            if (live < 0) return clampPos(gate.heldMs)
            return clampPos(gate.accept(live, SystemClock.uptimeMillis()))
        }

    /** 位置不能超过总时长，避免某个后端计数跑飞时界面秒数乱跳 */
    private fun clampPos(ms: Int): Int {
        val v = if (ms < 0) 0 else ms
        val d = duration
        return if (d > 0 && v > d) d else v
    }

    private fun rawPosition(): Int {
        pcm?.let { return it.positionMs }
        val m = mp ?: return 0
        val cp = try { m.currentPosition } catch (t: Throwable) { 0 }
        val target = seekTarget
        if (target >= 0) {
            // 目标位置生效（或超过 2 秒仍未追上，比如越界 seek）就恢复正常读取
            if (abs(cp - target) <= 1500 || SystemClock.uptimeMillis() - seekAt > 2000L) {
                seekTarget = -1
            } else {
                return target
            }
        }
        return cp
    }

    val duration: Int
        get() {
            pcm?.let { if (it.durationMs > 0) return it.durationMs }
            return try { mp?.duration ?: 0 } catch (t: Throwable) { 0 }
        }

    /** 调试日志用：把直出通道的内部计数一起带出来 */
    fun debugStats(): String {
        val e = pcm
        val head = e?.debugStats() ?: "mp=" + (mp != null)
        return head + " frozen=" + frozenPos + " wake=" + (if (e?.wakeHeld == true) 1 else 0)
    }

    /* ---------------- 进度看门人 ---------------- */

    /** 限幅 + 保位，详见 [ProgressGate] */
    private val gate = ProgressGate()

    /** MediaPlayer 是否已经 prepared（未 prepared 时 currentPosition 恒为 0） */
    private var mpReady = false

    fun current(): Song? = if (index in queue.indices) queue[index] else null

    fun watch(l: (Int, String) -> Unit) {
        // 重复 onShow 不能让同一个监听器进两次，否则一次状态变化会触发两遍刷新
        if (!listeners.contains(l)) listeners.add(l)
    }
    fun unwatch(l: (Int, String) -> Unit) = listeners.remove(l)

    private fun emit(ev: Int, msg: String = "") {
        Tasks.main { listeners.forEach { it(ev, msg) } }
    }

    /** 只在需要时拉起前台服务；后台自动切歌时也必须用 startForegroundService */
    private fun sync(ctx: Context) {
        Tasks.main {
            try {
                val i = Intent(ctx, PlaybackService::class.java)
                ctx.startForegroundService(i)
            } catch (t: Throwable) {
                // 系统限制后台启动时静默失败，播放本身不受影响
            }
        }
    }

    /* ---------------- 控制 ---------------- */

    /** 仅装入队列，不自动播放（首页热歌榜用） */
    /** 切换音质：按新档位重新取流，并从原位置继续 */
    fun setQuality(q: Int, ctx: Context) {
        // 档位一变，之前预取的直链就不是这个规格了，直接作废
        urlCache.clear()
        prefetchId.set(-1L)
        val v = q.coerceIn(0, 3)
        if (Prefs.quality == v) return
        Prefs.quality = v
        saveState(true)
        if (current() == null) {
            emit(EV_STATE)
            return
        }
        prepare(ctx, position, play = playing)
    }

    /** 切换 Bit-perfect 直出（同时接管 USB 独占焦点），并从原位置继续 */
    fun setBitPerfect(on: Boolean, ctx: Context) {
        directLost = false
        // 用户重新选择输出方式时，给 MediaPlayer 一次重新证明自己的机会
        forgetMediaUnusableInMemory()
        if (Prefs.bitPerfect == on) {
            // 已经开着但可能是"没权限 → 回退共享"的状态：再给一次机会重建输出
            bitPerfect = on
            usbExclusive = on
            Prefs.usbExclusive = on     // 两个偏好必须一起写，否则冷启动后状态不一致
            if (on && current() != null) prepare(ctx, position, play = playing)
            return
        }
        val wasUac = uacActive
        Prefs.bitPerfect = on
        bitPerfect = on
        usbExclusive = on
        Prefs.usbExclusive = on
        abandonFocus(ctx)
        focusRequest = null
        if (current() == null) {
            emit(EV_STATE)
            return
        }
        if (!on && wasUac) {
            // 刚从 UAC 直出退下来：force claim 期间内核驱动被解绑，ALSA card 要重新
            // probe 才会回到系统里。立刻重建输出会拿不到 USB 设备、直接落到扬声器上
            // ——用户听到的就是"一关独占就外放"。等驱动回来再建。
            val t = token
            sleepHandler.postDelayed({
                if (t == token && current() != null) prepare(ctx, position, play = playing)
            }, 400)
            return
        }
        // 焦点由 prepare 在拿到流后按当前播放状态决定是否申请
        prepare(ctx, position, play = playing)
    }

    /** USB 独占开关（用独占音频焦点模拟） */
    fun setUsbExclusive(on: Boolean, ctx: Context) {
        if (usbExclusive == on) return
        usbExclusive = on
        Prefs.usbExclusive = on
        abandonFocus(ctx)
        focusRequest = null
        if (current() != null) requestFocus(ctx)
        emit(EV_STATE)
    }

    /* ---------------- 睡眠定时器 ---------------- */

    private val sleepHandler = Handler(Looper.getMainLooper())
    private var sleepTask: Runnable? = null

    /** 当前设置的档位（分钟，0 = 未设置） */
    @Volatile
    var sleepMinutes: Int = 0
        private set

    /** 剩余毫秒，0 表示没有定时 */
    @Volatile
    var sleepRemainMs: Long = 0L
        private set

    /**
     * 定时暂停。到点只做"暂停"，不退出服务——用户第二天还能从通知栏继续。
     * 用 elapsedRealtime 而不是墙上时间：改系统时间不该影响计时。
     */
    fun setSleepTimer(minutes: Int) {
        sleepTask?.let { sleepHandler.removeCallbacks(it) }
        sleepTask = null
        sleepMinutes = minutes.coerceAtLeast(0)
        if (sleepMinutes == 0) {
            sleepRemainMs = 0L
            return
        }
        sleepRemainMs = sleepMinutes * 60_000L
        val endAt = SystemClock.elapsedRealtime() + sleepRemainMs
        val r = Runnable {
            sleepTask = null
            sleepMinutes = 0
            sleepRemainMs = 0L
            try {
                pause(App.ctx)
                emit(EV_STATE)
            } catch (t: Throwable) {
            }
        }
        sleepTask = r
        sleepHandler.postDelayed(r, sleepMinutes * 60_000L)
        // 每 30 秒校正一次剩余时间（只是给 UI 用，不参与判定）
        sleepHandler.post(object : Runnable {
            override fun run() {
                if (sleepTask == null) return
                sleepRemainMs = (endAt - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                if (sleepRemainMs > 0) sleepHandler.postDelayed(this, 30_000L)
            }
        })
    }

    /* ---------------- 直链预取 ---------------- */

    private class CachedStream(val st: Api.Stream, val level: Int, val at: Long)

    /** 预取回来的直链：只存 URL，不建解码器 */
    private val urlCache = java.util.concurrent.ConcurrentHashMap<Long, CachedStream>()

    /** 正在预取的歌曲 id（-1 = 空闲），防止 250ms 的计时器重复发请求 */
    private val prefetchId = java.util.concurrent.atomic.AtomicLong(-1L)

    private fun cachedUrl(id: Long, level: Int): Api.Stream? {
        val c = urlCache[id] ?: return null
        if (c.level != level) return null
        // 直链有效期约 20 分钟，预取只提前几分钟用，取 8 分钟这个保守值
        if (SystemClock.elapsedRealtime() - c.at > 8 * 60_000L) {
            urlCache.remove(id)
            return null
        }
        return c.st
    }

    /** 已落盘的音频缓存：断网/接口抽风时的最后一条路。只应在后台线程调用（会 stat 文件） */
    private fun cachedFileStream(id: Long): Api.Stream? = (3 downTo 0).firstNotNullOfOrNull { q ->
        AudioCache.hit(AudioCache.key(id, q))?.let { Api.Stream(it.absolutePath, "flac", 0) }
    }

    /** 用户主动下载到公共 Music 的文件（可能兜底成 MP3），离线时也能直接播 */
    private fun downloadedStream(song: com.skeuo.music.api.Song): Api.Stream? {
        val item = com.skeuo.music.util.Download.findItem(song) ?: return null
        val ext = item.fileName.substringAfterLast('.', "flac").lowercase()
        return Api.Stream(item.uri, ext, 0)
    }

    /**
     * 播到 70% 时把下一首的直链先取回来。
     *
     * 只换 URL、不建解码器：切歌时省掉一次接口往返（200~500ms），
     * 也不会在后台悄悄占音频资源。失败静默——切歌时照常现取，用户无感。
     */
    fun prefetchNextIfNeeded() {
        if (!playing || queue.isEmpty()) return
        val d = duration
        if (d <= 0 || position < d * 7 / 10) return
        val ni = nextIndexOnAuto()
        if (ni < 0 || ni >= queue.size || ni == index) return
        val song = queue[ni]
        // 本地歌没有直链可预取，但 FLAC 仍可无缝接续：直接用文件路径 arm 下一首
        if (song.isLocal) {
            armFlac(Api.Stream(song.localUri, LocalLibrary.typeOf(song.id), 0), song)
            return
        }
        // 用**下一首自己的**音源上限决定档位。
        // 拿当前歌的 maxLevel 去请求下一首，遇到不支持该档位的歌会返回空，
        // 预取白做，gapless 也就跟着失效。
        val lv = if (song.maxLevel > 0) minOf(Prefs.quality, song.maxLevel) else Prefs.quality

        val cached = cachedUrl(song.id, lv)
        if (cached != null) {
            // 之前已经预取过（来回切歌、歌单里重复出现）：URL 还在缓存里。
            // 这里必须再 arm 一次——以前直接 return，引擎手里的 armed 是空的，
            // 同一首歌第二次播就永远接不上。
            armFlac(cached, song)
            return
        }
        if (!prefetchId.compareAndSet(-1L, song.id)) return
        Tasks.then(
            work = { Api.urls(listOf(song.id), lv)[song.id] },
            ok = { st ->
                if (st != null && st.url.isNotEmpty()) {
                    urlCache[song.id] = CachedStream(st, lv, SystemClock.elapsedRealtime())
                    BugLog.log("player", "prefetch ${song.id} ok")
                    armFlac(st, song)
                }
                prefetchId.set(-1L)
            },
            fail = { prefetchId.set(-1L) }
        )
    }

    /** 只有 FLAC 才交给引擎做无缝接续；mp3 换源要重开解码器，间隙不可避免 */
    private fun armFlac(st: Api.Stream, song: Song) {
        val isFlac = st.type.contains("flac", true) || st.url.contains(".flac", true)
        if (!isFlac) return
        pcm?.armNext(PcmEngine.NextTrack(st.url, headers(), song.id, true))
    }

    fun setQueue(list: List<Song>) {
        if (list.isEmpty()) return
        queue.clear()
        queue.addAll(list)
        index = 0
        emit(EV_QUEUE)
    }

    fun start(ctx: Context, list: List<Song>, i: Int) {
        if (list.isEmpty()) return
        // 只比较首尾/长度会在"两个歌单开头相同、长度相同"时误判成同一队列，
        // 结果点了新歌却按旧队列播。这里直接逐首比对（几百首也就几十微秒）。
        val sameList = queue.size == list.size &&
            queue.indices.all { queue[it].id == list[it].id }
        if (sameList && index == i && (mp != null || pcm != null)) {
            // 再次点同一首：从头重播，而不是莫名其妙地暂停
            seekTarget = 0
            seekAt = SystemClock.uptimeMillis()
            frozenPos = -1
            val e = pcm
            if (e != null) {
                e.seekTo(0)
                e.play()
            } else {
                try {
                    mp?.seekTo(0)
                    if (mp?.isPlaying == false) mp?.start()
                } catch (t: Throwable) {
                    prepare(ctx)
                }
            }
            persist(0, true)
            emit(EV_STATE)
            sync(ctx)
            return
        }
        queue.clear()
        queue.addAll(list)
        index = i
        emit(EV_QUEUE)
        prepare(ctx)
    }

    fun toggle(ctx: Context) {
        val e = pcm
        if (e != null) {
            if (e.isPlaying) {
                frozenPos = position
                e.pause()
                pausedByFocus = false
                abandonFocus(ctx)
                focusRequest = null
                BugLog.log("player", "pause(pcm) pos=$frozenPos")
                saveState(true)
            } else {
                frozenPos = -1
                pausedByFocus = false
                requestFocus(ctx)
                needleDrop(0.42f)
                e.play()
                BugLog.log("player", "play(pcm) pos=${position}")
            }
            emit(EV_STATE)
            sync(ctx)
            return
        }
        val m = mp
        if (m != null) {
            try {
                if (m.isPlaying) {
                    frozenPos = position
                    m.pause()
                    pausedByFocus = false
                    abandonFocus(ctx)
                    focusRequest = null
                    BugLog.log("player", "pause(mp) pos=$frozenPos")
                    saveState(true)
                } else {
                    frozenPos = -1
                    requestFocus(ctx)
                    needleDrop(0.42f)
                    // 上一次可能被 DUCK 压低过音量，恢复时一定要回到 1.0
                    try { m.setVolume(1f, 1f) } catch (t: Throwable) { }
                    m.start()
                    BugLog.log("player", "play(mp) pos=${position}")
                }
            } catch (t: Throwable) {
                emit(EV_ERROR, t.message ?: App.ctx.getString(R.string.player_error_unknown))
            }
        } else {
            // 断流/输出丢失后重试：从冻结的断点继续，不能回到 0:00
            if (current() != null) prepare(ctx, startAt = position) else emit(EV_ERROR, App.ctx.getString(R.string.player_no_song))
        }
        emit(EV_STATE)
        sync(ctx)
    }

    fun pause(ctx: Context, syncService: Boolean = true) {
        pausedByFocus = false
        if (playing) frozenPos = position
        pcm?.pause()
        try { if (mp?.isPlaying == true) mp?.pause() } catch (t: Throwable) { }
        // UAC 直出没有系统音频流，暂停后必须把静音占位流一起停掉，否则会一直占着音频 DSP 耗电
        KeepAlive.stop()
        // 用户主动暂停就交还焦点：之后别的 App 播视频不会再把我们唤醒
        abandonFocus(ctx)
        focusRequest = null
        BugLog.log("player", "pause() pos=$frozenPos")
        saveState(true)
        if (syncService) sync(ctx)
        emit(EV_STATE)
    }

    fun next(ctx: Context) {
        if (queue.isEmpty()) return
        // 暂停时切歌就停在下一首的开头，不能"一点下一首就自己响"
        val resume = playing
        when (mode) {
            0 -> {
                // 顺序：到最后一首就停，不回头
                if (index >= queue.size - 1) {
                    // 回到开头再停：否则位置停在总时长，按播放会立刻又播完
                    seek(0)
                    pause(ctx)
                    frozenPos = 0
                    saveState(true)
                    emit(EV_STATE)
                    return
                }
                index += 1
            }
            1 -> index = randomIndex()
            else -> index = (index + 1) % queue.size
        }
        emit(EV_QUEUE)
        prepare(ctx, play = resume)
    }

    /**
     * 一首歌自然播完。
     *
     * 单曲循环必须原地重播同一首（以前不管什么模式都调 next()，所以会跑到下一首）；
     * 顺序模式到最后一首就停下；随机模式换一首不重复的。
     */
    fun onTrackFinished(ctx: Context) {
        if (queue.isEmpty()) return
        // 单曲循环：无论队列下标如何，都原地重播，绝不暂停
        if (mode == 2) {
            replay(ctx)
            return
        }
        val ni = nextIndexOnAuto()
        if (ni == index) {
            replay(ctx)
            return
        }
        if (ni < 0) {
            // 顺序播到最后一首：回到开头停住。
            // 不这么做的话位置停在"总时长"，用户再按播放会立刻又播完，看起来像坏了。
            seek(0)
            pause(ctx)
            // 直出通道的解码线程在自然播完后已经退出，必须一起拆掉，
            // 否则下次按播放会 resume 一条没有线程的"死"通道（没声音）。
            pcm?.release()
            pcm = null
            outputInfo = null
            exclusiveActive = false
            uacActive = false
            KeepAlive.stop()
            frozenPos = 0
            gate.reset(0)
            gate.hold(0)
            persist(0, true)
            emit(EV_STATE)
            return
        }
        index = ni
        emit(EV_QUEUE)
        prepare(ctx)
    }

    /** 自然播完时该去的下标；-1 = 停在原地，与 index 相同 = 单曲重播 */
    internal fun nextIndexOnAuto(): Int {
        if (queue.isEmpty()) return -1
        return when (mode) {
            0 -> if (index >= queue.size - 1) -1 else index + 1
            1 -> randomIndex()
            else -> index
        }
    }

    /** 从头重播当前曲：复用已取到的直链，不再请求一次接口 */
    private fun replay(ctx: Context) {
        if (current() == null) return
        switchingUntil = SystemClock.uptimeMillis() + 2500
        val st = stream
        token++
        val mine = token
        frozenPos = -1
        gate.reset(0)
        gate.hold(0)
        BugLog.log("player", "replay id=${current()?.id}")
        // stop() 在 INITIALIZED / PREPARING / ERROR 态会抛 IllegalStateException，
        // 和 release() 写在一个 try 里会把 release 一起跳过 → native 播放器泄漏。
        // 必须分开：无论 stop 成不成，release 一定要执行。
        try { mp?.stop() } catch (t: Throwable) { }
        try { mp?.release() } catch (t: Throwable) { }
        mp = null
        pcm?.release()
        pcm = null
        outputInfo = null
        exclusiveActive = false
        KeepAlive.stop()
        persist(0, true)
        // 重开输出时重新申请一次焦点（避免释放 USB 时被系统永久夺走）
        requestFocus(ctx)
        emit(EV_STATE)
        if (st != null) {
            pendingSeek = 0
            playUrl(ctx, st, mine)
            return
        }
        prepare(ctx, 0)
    }

    /** 重新打开输出（换设备 / 重新插拔 USB 后重试独占） */
    fun reopenOutput(ctx: Context) {
        if (current() == null) return
        // 拔线时为了不"偷偷外放"关掉了直出；重新插上且已重新授权，就恢复用户的原始意图
        if (directLost && UsbDac.hasPermission(ctx)) {
            directLost = false
            setBitPerfect(true, ctx)
            return
        }
        prepare(ctx, position, play = playing)
    }

    fun prev(ctx: Context) {
        if (queue.isEmpty()) return
        val resume = playing
        when (mode) {
            0 -> index = (index - 1).coerceAtLeast(0)
            1 -> index = randomIndex()
            else -> index = if (index <= 0) queue.size - 1 else index - 1
        }
        emit(EV_QUEUE)
        prepare(ctx, play = resume)
    }

    fun seek(pos: Int) {
        val target = pos.coerceAtLeast(0)
        // 跳转是合法的瞬移，别被限幅当成跑飞；同时把保位值一并挪过去
        gate.reset(target)
        gate.hold(target)
        // 暂停中 seek：快照也要跟着挪，否则松手后进度条又弹回原处
        if (!playing) frozenPos = target
        BugLog.log("player", "seek -> $target (paused=${!playing})")
        pcm?.let {
            it.seekTo(target)
            persist(target, true)
            emit(EV_STATE)
            return
        }
        if (mp == null) {
            // 还没加载音频，没有可 seek 的目标，别把旧值留在那里
            seekTarget = -1
            persist(target, true)
            emit(EV_STATE)
            return
        }
        seekTarget = target
        seekAt = SystemClock.uptimeMillis()
        try { mp?.seekTo(target) } catch (t: Throwable) { }
        persist(target, true)
        emit(EV_STATE)
    }

    /* ---------------- 擦洗（实时爆豆声） ---------------- */

    /** 是否正在用手按住唱片擦洗 */
    var scrubbing: Boolean = false
        private set

    private var scrubResume = false

    /**
     * 开始擦洗。
     *
     * 真实唱机：手按住转盘转，音槽就跟着走，听到的是**这首歌本身**（可正可倒）。
     * 直出通道不拆、不暂停输出流，改由 [JogReader] 解出的音频顶上，
     * 所以 UAC / AAudio 独占时也听得到；走 MediaPlayer 时另开一条低延迟音轨。
     */
    fun beginScrub(ctx: Context) {
        if (scrubbing || current() == null) return
        val at = position
        scrubbing = true
        scrubResume = playing
        frozenPos = at
        gate.reset(at)
        gate.hold(at)
        val e = pcm
        if (e != null) {
            e.beginScrub(at)
        } else {
            // MediaPlayer 没法倒放/变速：暂停它，另开一条走带通道放真实音乐
            try { if (mp?.isPlaying == true) mp?.pause() } catch (t: Throwable) { }
            val st = stream
            if (st != null && st.url.isNotEmpty()) JogAudio.start(st.url, headers(), at)
        }
        BugLog.log("player", "scrub start at=$at resume=$scrubResume pcm=${e != null}")
        emit(EV_STATE)
        sync(ctx)
    }

    /** 手指转动唱片：位置跟手，走带速度（正/倒）跟角速度 */
    fun scrubTo(ms: Int, degPerSec: Float) {
        if (!scrubbing) return
        val v = ms.coerceAtLeast(0)
        frozenPos = v
        gate.hold(v)
        val e = pcm
        if (e != null) e.scrubTo(v, degPerSec) else JogAudio.rate(degPerSec)
    }

    /** 松手落针：从 [ms] 起继续（原来在播就自动接着播） */
    fun endScrub(ctx: Context, ms: Int) {
        if (!scrubbing) return
        val target = if (ms >= 0) ms else frozenPos.coerceAtLeast(0)
        val resume = scrubResume
        scrubbing = false
        scrubResume = false
        frozenPos = target
        // 必须带期望位置：endScrub 只是把 pendingSeek 交给解码线程（实测 350ms 后才
        // 真正 seek），这期间后端报的还是"落针前"的旧值。不带期望的话，那个旧值
        // 会被当成新锚点，等 seek 完成就被 1.5 倍限速压住 → 界面/歌词加速追赶几十秒。
        gate.reset(target)
        gate.hold(target)
        val e = pcm
        if (e != null) {
            e.endScrub(target, resume)
        } else {
            JogAudio.stop()
            seek(target)
            if (resume) try { mp?.start() } catch (t: Throwable) { }
        }
        if (resume && !exclusiveActive) NeedleSound.playDrop(0.3f)
        persist(target, true)
        BugLog.log("player", "scrub end -> $target resume=$resume")
        emit(EV_STATE)
        sync(ctx)
    }

    /** 放针/抬针的轻微"咚"：独占通道时它会打断正在播的流，所以只在共享输出下响 */
    private fun needleDrop(strength: Float) {
        if (exclusiveActive || uacActive) return
        NeedleSound.playDrop(strength)
    }

    fun stop(ctx: Context) {
        token++
        forgetMediaUnusableInMemory()
        abandonFocus(ctx)
        // stop() 在 INITIALIZED / PREPARING / ERROR 态会抛 IllegalStateException，
        // 和 release() 写在一个 try 里会把 release 一起跳过 → native 播放器泄漏。
        // 必须分开：无论 stop 成不成，release 一定要执行。
        try { mp?.stop() } catch (t: Throwable) { }
        try { mp?.release() } catch (t: Throwable) { }
        mp = null
        pcm?.release()
        pcm = null
        outputInfo = null
        exclusiveActive = false
        uacActive = false
        detail = null
        stream = null
        seekTarget = -1
        frozenPos = -1
        mpReady = false
        gate.reset(0)
        gate.hold(0)
        scrubbing = false
        scrubResume = false
        JogAudio.stop()
        KeepAlive.stop()
        // 停止后不再有"正在播"的文件，解除缓存保护，否则清空缓存永远删不掉它
        AudioCache.unprotect(protectedKey)
        protectedKey = null
        NowPlaying.clear()
        pendingSeek = -1
        index = -1
        saveState(true)
        BugLog.log("player", "stop")
        emit(EV_STATE)
        sync(ctx)
    }

    /**
     * 切换「纯本地模式」开关时调用：停播 + 清空队列。
     *
     * 开关一翻转，在线队列和本地曲库就是两个互不相干的数据源；留着旧队列会出现
     * 「我的」页已经换成专辑列表、唱机却还在播网易云的歌这种半新旧状态。
     * 这里连直链缓存一起清，避免回到在线模式时命中上一模式预取的过期 URL。
     */
    fun clearQueue(ctx: Context) {
        stop(ctx)
        queue.clear()
        index = -1
        urlCache.clear()
        prefetchId.set(-1L)
        saveState(true)
        BugLog.log("player", "queue cleared by localMode switch")
        emit(EV_QUEUE)
    }

    /* ---------------- 播放状态落盘与恢复 ---------------- */

    /** 上次落盘时刻（elapsedRealtime）：用于合并高频保存，0 = 尚未保存 */
    @Volatile
    private var lastSavedAt = 0L

    /** 上次落盘内容摘要，仅用于判断"同一位置 1 秒内不重复写" */
    private var lastSavedPos = Int.MIN_VALUE
    private var lastSavedIndex = Int.MIN_VALUE
    private var lastSavedMode = Int.MIN_VALUE
    private var lastSavedQuality = Int.MIN_VALUE

    private val saveLock = Any()

    /** 单线程顺序写盘：不占主线程，也保证后入队的 clear 不会被更早的 save 覆盖 */
    private val storeExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "skeuo-playback-store").apply { isDaemon = true }
    }

    private const val SAVE_MIN_INTERVAL_MS = 1000L

    /**
     * 保存当前播放状态（队列 / 当前下标 / 断点位置 / 模式 / 音质）。
     *
     * 无参调用用于播放中的周期保存：同一位置 1 秒内不重复写。
     * 切歌 / 暂停 / 停止 / seek 等关键时机传 `immediate = true` 立即落盘。
     */
    fun saveState() = saveState(false)

    fun saveState(immediate: Boolean) = persist(position, immediate)

    private fun persist(pos: Int, immediate: Boolean) {
        // 队列为空，或 stop() 后下标为 -1：没有可恢复的"当前曲目"，直接清掉落盘
        val snap: Pair<List<Song>, Int>? = synchronized(queue) {
            if (queue.isEmpty() || index !in queue.indices) null
            else ArrayList(queue) to index
        }
        if (snap == null) {
            lastSavedAt = 0L
            storeExec.execute {
                try { PlaybackStore.clear() } catch (t: Throwable) { }
            }
            return
        }
        val snapQueue: List<Song> = snap.first
        val snapIndex: Int = snap.second
        val p = pos.coerceAtLeast(0)
        val m = mode
        val q = Prefs.quality
        val now = SystemClock.elapsedRealtime()
        synchronized(saveLock) {
            val same = p == lastSavedPos && snapIndex == lastSavedIndex &&
                m == lastSavedMode && q == lastSavedQuality
            if (!immediate && lastSavedAt != 0L && same &&
                now - lastSavedAt >= 0L && now - lastSavedAt < SAVE_MIN_INTERVAL_MS
            ) return
            lastSavedAt = now
            lastSavedPos = p
            lastSavedIndex = snapIndex
            lastSavedMode = m
            lastSavedQuality = q
        }
        // 队列快照已在 synchronized(queue) 内拷贝完成，异步写盘期间 UI 再改队列也不会串数据
        storeExec.execute {
            try {
                PlaybackStore.save(snapQueue, snapIndex, p, m, q)
            } catch (t: Throwable) { }
        }
    }

    /**
     * 进程被杀 / 后台回收后恢复队列、当前曲目、播放模式与断点位置。
     *
     * 只恢复内存状态：不创建 pcm/mp、不申请音频焦点、不自动播放，恢复后保持暂停；
     * 用户按播放时 [toggle] 会走 `prepare(ctx, startAt = position)` 从断点继续。
     * 幂等：已有输出（pcm/mp）或队列非空时直接返回。
     */
    fun restore(ctx: Context) {
        if (pcm != null || mp != null) return
        synchronized(queue) {
            if (queue.isNotEmpty()) return
        }
        val snap = try { PlaybackStore.load() } catch (t: Throwable) { null }
        if (snap == null || snap.queue.isEmpty() || snap.index !in snap.queue.indices) {
            PlaybackStore.clear()
            return
        }
        val pos = snap.posMs.coerceAtLeast(0)
        synchronized(queue) {
            queue.clear()
            queue.addAll(snap.queue)
            index = snap.index
        }
        val m = snap.mode.coerceIn(0, 2)
        mode = m
        Prefs.playMode = m
        Prefs.quality = snap.quality.coerceIn(0, 3)
        frozenPos = pos
        gate.reset(pos)
        gate.hold(pos)
        seekTarget = -1
        pendingSeek = -1
        lastSavedAt = 0L
        BugLog.log("player", "restore n=${snap.queue.size} idx=${snap.index} pos=$pos mode=$m q=${Prefs.quality}")
        emit(EV_QUEUE)
        emit(EV_STATE)
    }

    /**
     * 输出设备被拔出（USB 解码器 / 3.5mm 耳机 / 蓝牙断开）。
     *
     * 绝不能"悄悄切到扬声器继续放"——音乐会突然外放。这里的处理是：
     * 冻结位置、停掉两条通道、关掉直出，然后用共享输出重建但保持暂停，
     * 用户按播放才继续。
     */
    fun handleOutputLost(ctx: Context) {
        deviceLostAt = SystemClock.uptimeMillis()
        // 重建输出期间 position 可能暂时未知（-1），这时沿用上一次冻结的位置，别归零
        val live = position
        val pos = if (live > 0) live else frozenPos.coerceAtLeast(0)
        pausedByFocus = false
        frozenPos = pos
        pcm?.pause()
        try { if (mp?.isPlaying == true) mp?.pause() } catch (t: Throwable) { }
        BugLog.log("player", "output lost at $pos ms (bf=$bitPerfect)")

        if (bitPerfect || usbExclusive) {
            directLost = true
            bitPerfect = false
            usbExclusive = false
            Prefs.bitPerfect = false
            Prefs.usbExclusive = false
            abandonFocus(ctx)
            focusRequest = null
            if (current() != null) prepare(ctx, pos, play = false)
        }
        KeepAlive.stop()
        saveState(true)
        emit(EV_STATE)
        sync(ctx)
    }

    /* ---------------- 音频焦点 ---------------- */

    /** 因为焦点丢失而自动暂停（区别于用户手动暂停） */
    private var pausedByFocus = false

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                // 永久丢失：别的播放器长期占用，不能等它结束就自己续播
                pausedByFocus = false
                if (scrubbing) endScrub(App.ctx, -1)
                if (playing) frozenPos = position
                pcm?.pause()
                try { if (mp?.isPlaying == true) mp?.pause() } catch (t: Throwable) { }
                abandonFocus(App.ctx)
                saveState(true)
                emit(EV_STATE)
                sync(App.ctx)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                // 重建 USB 输出时系统会短暂抢一下焦点，忽略，避免刚开播就被暂停
                if (isSwitching()) return@OnAudioFocusChangeListener
                // 用户刚按播放、我们刚重新申请完焦点时，个别 ROM 会补发一条迟到的
                // 瞬时失焦；此时尚未真正抢占焦点就被回调暂停，表现就是"要点两次播放"。
                if (SystemClock.uptimeMillis() - focusRequestedAt < 600L) return@OnAudioFocusChangeListener
                // 只有"本来在播"才记录为焦点暂停。手动暂停后播视频，焦点回来时绝不能自己响
                if (!playing) {
                    pausedByFocus = false
                    return@OnAudioFocusChangeListener
                }
                if (scrubbing) endScrub(App.ctx, -1)
                pausedByFocus = true
                frozenPos = position
                pcm?.pause()
                try { if (mp?.isPlaying == true) mp?.pause() } catch (t: Throwable) { }
                saveState(true)
                emit(EV_STATE)
                sync(App.ctx)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK ->
                try { mp?.setVolume(0.2f, 0.2f) } catch (t: Throwable) { }
            AudioManager.AUDIOFOCUS_GAIN -> {
                try { mp?.setVolume(1f, 1f) } catch (t: Throwable) { }
                // 电话/其它应用让出焦点后自动续播，而不是永久停住
                if (pausedByFocus) {
                    pausedByFocus = false
                    frozenPos = -1
                    pcm?.play()
                    try { mp?.let { if (!it.isPlaying) it.start() } } catch (t: Throwable) { }
                    emit(EV_STATE)
                    sync(App.ctx)
                }
            }
        }
    }

    private fun requestFocus(ctx: Context) {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        try {
            val gain = if (usbExclusive) AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE
            else AudioManager.AUDIOFOCUS_GAIN
            val req = focusRequest ?: AudioFocusRequest.Builder(gain)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setWillPauseWhenDucked(true)
                .setOnAudioFocusChangeListener(focusListener)
                .build()
                .also { focusRequest = it }
            focusRequestedAt = SystemClock.uptimeMillis()
            am.requestAudioFocus(req)
            BugLog.log("player", if (usbExclusive) "focus req=exclusive" else "focus req=gain")
        } catch (t: Throwable) {
            // 某些机型焦点接口异常，忽略即可
        }
    }

    private fun abandonFocus(ctx: Context) {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        try {
            focusRequest?.let { am.abandonAudioFocusRequest(it) }
        } catch (t: Throwable) { }
    }

    /* ---------------- 内部 ---------------- */

    private fun prepare(ctx: Context, startAt: Int = -1, play: Boolean = true) {
        val song = current() ?: return
        // 纯本地模式：整条取源链路都不碰网络，直接把文件交给既有播放内核
        if (song.isLocal) {
            prepareLocal(ctx, song, startAt, play)
            return
        }
        // 歌词跟着"当前歌"走，而不是跟着"播放页可见性"走：
        // 后台自动切歌时页面不刷新，以前就没人去请求，状态栏只剩歌名。
        // 命中缓存会同步写回 NowPlaying，切歌不会先闪一下"无歌词"。
        NowPlaying.begin(song.id)
        LyricStore.ensure(song.id)
        switchingUntil = SystemClock.uptimeMillis() + 2500
        token++
        val mine = token
        seekTarget = -1
        frozenPos = -1
        mpReady = false
        // 拆旧输出 → 新输出就绪之间，界面必须继续显示"原来的位置"
        gate.reset(startAt.coerceAtLeast(0))
        gate.hold(startAt.coerceAtLeast(0))
        scrubbing = false
        scrubResume = false
        JogAudio.stop()
        KeepAlive.stop()
        pendingSeek = startAt
        BugLog.log("player", "prepare id=${song.id} q=${Prefs.quality} startAt=$startAt bf=${Prefs.bitPerfect}")
        // stop() 在 INITIALIZED / PREPARING / ERROR 态会抛 IllegalStateException，
        // 和 release() 写在一个 try 里会把 release 一起跳过 → native 播放器泄漏。
        // 必须分开：无论 stop 成不成，release 一定要执行。
        try { mp?.stop() } catch (t: Throwable) { }
        try { mp?.release() } catch (t: Throwable) { }
        mp = null
        pcm?.release()
        pcm = null
        outputInfo = null
        exclusiveActive = false
        uacActive = false
        detail = null
        saveState(true)
        emit(EV_STATE)
        // 并行取专辑序号与音源上限，不阻塞开始播放
        Tasks.then(
            work = { Api.songDetail(song.id) },
            ok = { d ->
                if (mine == token && d != null) {
                    detail = d
                    emit(EV_STATE)
                }
            },
            fail = { }
        )
        Tasks.then(
            work = {
                // 用户选了 Hi-Res 但这首没有对应音源（很常见）时逐级退让，
                // 而不是直接报"暂无版权"让整首歌放不出来
                // 有明确音源上限时从上限内最高档开始；元数据缺失（0）时尊重用户档位，
                // 让接口自己返回能给的码率，而不是把用户永久摁在 STD
                var lv = if (maxLevel > 0) minOf(Prefs.quality, maxLevel) else Prefs.quality
                var got: Api.Stream? = null
                while (lv >= 0) {
                    // 预取命中就不用再发一次接口（切歌等待基本只剩建解码器的时间）
                    val s = cachedUrl(song.id, lv) ?: Api.urls(listOf(song.id), lv)[song.id]
                    if (s != null && s.url.isNotEmpty()) {
                        got = s
                        if (lv != Prefs.quality) {
                            BugLog.log("player", "quality fallback ${Prefs.quality}->$lv")
                        }
                        break
                    }
                    lv--
                }
                // 接口回空时在后台线程查一次本地下载/缓存，别把首个主线程回调卡在 stat 上
                got ?: downloadedStream(song) ?: cachedFileStream(song.id)
            },
            ok = { st ->
                if (mine != token) return@then
                if (st == null || st.url.isEmpty()) {
                    emit(EV_ERROR, App.ctx.getString(R.string.player_no_copyright_or_vip, song.name))
                    return@then
                }
                stream = st
                if (play) requestFocus(ctx)
                emit(EV_STATE)
                // 下载过的歌直接读本地 FLAC：不走网络、不受 CDN 抖动影响
                // 下载过的歌直接读本地：不走网络、不受 CDN 抖动影响。
                // 按真实扩展名标 type：兜底下载的 MP3 不能当 FLAC 送进自解码器。
                val local = com.skeuo.music.util.Download.findItem(song)
                if (local != null) {
                    val ext = local.fileName.substringAfterLast('.', "flac").lowercase()
                    playUrl(ctx, st.copy(url = local.uri, type = ext), mine, play)
                } else {
                    playUrl(ctx, st, mine, play)
                }
            },
            fail = { e ->
                if (mine != token) return@then
                val local = downloadedStream(song) ?: cachedFileStream(song.id)
                if (local != null) {
                    BugLog.log("player", "url fail, local fallback ${local.type}")
                    stream = local
                    if (play) requestFocus(ctx)
                    emit(EV_STATE)
                    playUrl(ctx, local, mine, play)
                } else {
                    emit(EV_ERROR, e.message ?: App.ctx.getString(R.string.player_get_url_failed))
                }
            }
        )
    }

    /**
     * 纯本地模式起播。
     *
     * 与在线 [prepare] 的区别是**一次网络请求都不发**：
     *  · 不查 Api.songDetail（专辑名/序号/封面扫描时已存进 Song / detail）
     *  · 不查 Api.urls（播放源就是文件本身）
     *  · 不走 Download.find（它按标题+歌手匹配，本地歌可能误命中已下载的在线文件）
     *  · 歌词只读同目录 .lrc，离线可用
     *
     * 之后仍然复用 [playUrl] 那一整套输出链路，所以 USB 独占 / bit-perfect /
     * seek / 无缝接续在本地文件上一样生效。
     */
    private fun prepareLocal(ctx: Context, song: Song, startAt: Int, play: Boolean) {
        NowPlaying.begin(song.id)
        // 走 LyricStore 统一入口：本地歌从 .lrc / FLAC 内嵌取词（含老索引现场兜底），
        // 同时把结果同步进 NowPlaying，状态栏和播放页看到的是同一份。
        LyricStore.ensure(song.id)
        switchingUntil = SystemClock.uptimeMillis() + 2500
        token++
        val mine = token
        seekTarget = -1
        frozenPos = -1
        mpReady = false
        gate.reset(startAt.coerceAtLeast(0))
        gate.hold(startAt.coerceAtLeast(0))
        scrubbing = false
        scrubResume = false
        JogAudio.stop()
        KeepAlive.stop()
        pendingSeek = startAt
        BugLog.log("player", "prepareLocal id=${song.id} ext=${LocalLibrary.typeOf(song.id)} startAt=$startAt")
        try { mp?.stop() } catch (t: Throwable) { }
        try { mp?.release() } catch (t: Throwable) { }
        mp = null
        pcm?.release()
        pcm = null
        outputInfo = null
        exclusiveActive = false
        uacActive = false
        // 播放页靠 detail 显示专辑名 / 曲目号 / 封面，本地歌自己填，不必联网
        detail = Api.Detail(song.trackNo, song.albumId, 3, song.album, song.pic)
        val st = Api.Stream(song.localUri, LocalLibrary.typeOf(song.id), 0)
        stream = st
        saveState(true)
        emit(EV_STATE)
        if (play) requestFocus(ctx)
        playUrl(ctx, st, mine, play)
    }

    /**
     * 引擎无缝接上了下一首。
     *
     * 只更新"当前是哪首"与直链；**绝不能调 prepare()**——那会把刚保住的输出拆掉，
     * 前面省下的间隙又还回去了。
     */
    private fun onGaplessSwitch(id: Long) {
        val i = queue.indexOfFirst { it.id == id }
        if (i < 0) return
        if (i == index) return
        index = i
        frozenPos = -1
        pendingSeek = -1
        // 无缝换源时引擎内部已经改读下一首（可能正在落盘），保护对象跟着换，
        // 否则清扫仍护着上一首、把这一首当"没在用"删掉
        val nk = if (id > 0) AudioCache.key(id, Prefs.quality) else null
        if (nk != protectedKey) {
            AudioCache.protect(nk)
            AudioCache.unprotect(protectedKey)
            protectedKey = nk
        }
        urlCache[id]?.let { stream = it.st }
        // 无缝接续**不会**走 prepare()，歌词必须在这里单独换一次；
        // 否则专辑连播时状态栏歌词永远停在上一首（只显示歌名）。
        // 顺序放在 emit 之前：sync() 重建通知时就能取到当前行。
        NowPlaying.begin(id)
        LyricStore.ensure(id)
        BugLog.log("player", "gapless -> $id idx=$i")
        persist(0, true)
        emit(EV_QUEUE)
        emit(EV_STATE)
    }

    /**
     * 音频请求头：只带 UA。
     *
     * 直链本身已经签名，不需要登录态；把 MUSIC_U 发给 CDN 既没有必要，
     * 一旦接口返回 http:// 还会让 Cookie 明文过 Wi-Fi。
     */
    private fun headers(): HashMap<String, String> = HashMap<String, String>(2).apply {
        put("User-Agent", Http.UA)
    }

    private fun playUrl(ctx: Context, st: Api.Stream, myToken: Int, play: Boolean = true) {
        val url = st.url
        val lossless = losslessOf(st)
        curLossless = lossless
        var startAt = pendingSeek.coerceAtLeast(0)
        // 同一个起播点连着栽了两次：多半是那个 seek 点本身有毒（自解码器 seek 过去
        // 解不出帧），再原样重试只会原样再死一次。第三次起退回从头开始。
        if (startAt > 0 && startAt == lastFailAt && lastFailCount >= 2) {
            BugLog.log("player", "startAt $startAt already failed ${lastFailCount}x -> restart from 0")
            startAt = 0
            pendingSeek = -1
        }
        val mediaOk = !mediaUnusableFor(lossless)
        BugLog.log(
            "player",
            "playUrl type=${st.type} br=${st.br} bitPerfect=${Prefs.bitPerfect} lossless=$lossless mediaOk=$mediaOk at=$startAt"
        )
        if (Prefs.bitPerfect) {
            startPcm(ctx, url, myToken, play, startAt, exclusive = true, allowMediaFallback = true)
            return
        }
        if (!mediaOk) {
            // 这类音源上 MediaPlayer 已经证明放不出声：直接走自解码 + 共享输出，
            // 不再每首歌先白等一次。但仍留一次回退 MediaPlayer 的机会（见 onFail）：
            // 自解码通道自己也会挂（float 输出写不进去就是一例），那时系统解码器
            // 很可能正是唯一能响的那条路，不能提前把它关死。
            startPcm(ctx, url, myToken, play, startAt, exclusive = false, allowMediaFallback = true)
            return
        }
        playUrlMedia(ctx, url, play, myToken, startAt)
    }

    /** 当前这条流的类别（见 [losslessOf]），onError / onFail 据此决定记在哪一类上 */
    @Volatile
    private var curLossless = false

    /** 上一次失败时的位置；同一个点连续失败说明该点有问题 */
    private var lastFailAt = -1
    private var lastFailCount = 0

    private fun noteFailAt(at: Int) {
        if (at <= 0) {
            lastFailAt = -1
            lastFailCount = 0
            return
        }
        if (lastFailAt == at) lastFailCount++ else {
            lastFailAt = at
            lastFailCount = 1
        }
    }

    private fun clearFailAt() {
        lastFailAt = -1
        lastFailCount = 0
    }

    /** 本次 prepare 里 MediaPlayer 已经原样重建过一次（首播竞态专用） */
    @Volatile
    private var mediaRetriedToken = -1

    /** 本次 prepare 里自解码已经回退过一次系统解码，防止两条通道互相踢皮球 */
    @Volatile
    private var mediaFallbackToken = -1

    /**
     * 启动 MediaCodec → PCM 输出通道。
     *
     * [exclusive] false 时只走 AudioTrack（共享输出），不接管 USB、不开 AAudio 独占；
     * 这是 MediaPlayer 放不出声时的兜底通道，音量/路由与普通媒体一致。
     */
    /**
     * 当前"在用保护"的缓存 key。清扫线程看到它就不删——
     * 删掉正在读的文件在 Linux 上不会立刻断音（fd 还活着），但下一次 seek
     * 或断流重连就要重新下载，等于把缓存的意义抵消掉一半。
     */
    private var protectedKey: String? = null

    private fun startPcm(
        ctx: Context,
        url: String,
        myToken: Int,
        play: Boolean,
        startAt: Int,
        exclusive: Boolean,
        allowMediaFallback: Boolean
    ) {
        // 缓存 key 由 歌曲 id + 音质档 组成：切音质是另一条流，不能共用一份文件
        val ck = current()?.let { if (it.id > 0 && !it.isLocal) AudioCache.key(it.id, Prefs.quality) else null }
        if (ck != protectedKey) {
            AudioCache.protect(ck)
            AudioCache.unprotect(protectedKey)
            protectedKey = ck
        }
        // 先固定本次要用哪块 USB 声卡：onFail 里要靠它判断"是不是真的拔了线"
        val usbMgr = ctx.getSystemService(Context.USB_SERVICE) as? android.hardware.usb.UsbManager
        val usbDev = UsbAudio.deviceFor(
            ctx,
            usbMgr?.let { UsbDac.findDac(it) }?.productName?.toString()
        )
        val eng = PcmEngine(
            url = url,
            headers = headers(),
            startAtMs = startAt,
            usb = usbDev,
            exclusive = exclusive,
            // UAC 直出优先：接管 USB 接口，绕开系统音频栈与 SRC
            usbOpener = if (exclusive) ({ rate, ch, hi -> UsbDac.open(ctx, rate, ch, hi) }) else null,
            // 直出通道自己实现无缝单曲循环，避免重新请求直链造成空隙
            loopProvider = { mode == 2 },
            // 已经是 FLAC 的话直接进自解码器，省掉一次探测请求
            flacHint = stream?.let { it.type.contains("flac", true) } ?: false,
            // 引擎在同一个输出上换源成功：只更新队列位置，绝不 prepare
            // 只有 FLAC 自解码这条路会用到它：MediaPlayer / MediaCodec 拿不到字节流，
            // 塞不进 tee（硬做只能"整首下完再播"，首播反而更慢）
            cacheKey = ck,
            onSwitch = { id -> onGaplessSwitch(id) },
            onReady = { rate, ch, bits, enc, ex, uac ->
                if (myToken == token) {
                    outputInfo = AudioInfo.Info(rate, bits, ch, "PCM")
                    exclusiveActive = ex
                    uacActive = uac
                    frozenPos = -1
                    // 新通道已经能报位置了：重新锚定，接着刚才的位置走。
                    // 带上"应该在的位置"，新通道若先报 0（从头计数）也别立刻把界面拽回 00:00
                    gate.reset(gate.heldMs)
                    // UAC 直出时系统看不到任何音频输出，一进后台就容易被冻结：
                    // 补一条静音占位流，让系统认定"正在播放媒体"。
                    // 归属交给引擎（keepMine）：只有开它的那条引擎能关，
                    // 否则旧引擎的延迟任务会把新引擎的后台豁免一起关掉。
                    // 引擎在 sink 打开且 playing 时就会自己 start，这里只做兜底清理。
                    if (!uac && KeepAlive.active) KeepAlive.stop()
                    // 这里**不能**反过来推出"MediaPlayer 不可用"：
                    // 自解码 + 共享 AudioTrack 出声，只能说明这条路通，说明不了系统
                    // 解码器坏了。v5.7 就是这么推的，结果一首 mp3 踩坑把 FLAC 一起
                    // 拉黑，等自解码在 24bit 上碰到 float 输出写不进去，退路已经没了。
                    clearFailAt()
                    BugLog.log("player", "ready uac=$uac ex=$ex ${rate}Hz/${bits}bit/${ch}ch enc=$enc keep=${KeepAlive.active}")
                    emit(EV_STATE)
                    emit(EV_READY)
                    sync(ctx)
                    // 重建输出但用户本来是暂停的：这里立刻停住，别"一重建就出声"。
                    // 若用户在输出就绪前已经点了播放（当前 playing=true），不能再把它按回去，
                    // 否则第一下播放会被 onReady 吞掉，要点第二次。
                    val eng = pcm
                    if (!play && eng != null && !eng.isPlaying) {
                        eng.pause()
                        frozenPos = startAt
                        emit(EV_STATE)
                    }
                }
            },
            onDone = {
                BugLog.log("player", "pcm done")
                if (myToken == token) onTrackFinished(ctx)
            },
            onFail = { msg ->
                BugLog.log("player", "pcm fail: $msg")
                if (myToken == token) {
                    val pos = position.coerceAtLeast(0)
                    noteFailAt(pos)
                    // 网络断流/文件截断：既不是设备问题也不是编码问题，别回退 MediaPlayer
                    // （同一个 URL 只会再断/再坏一次），也**不能**当成播完去切下一首。
                    // 停在断点，用户点播放会从断点重试。
                    val netMsg = App.ctx.getString(R.string.player_pcm_net_interrupted)
                    val incompleteMsg = App.ctx.getString(R.string.player_pcm_file_incomplete)
                    val netDown = msg.startsWith(netMsg) || msg.startsWith(incompleteMsg)
                    // 必须是"本来就绑在 USB 上"才用设备消失来判定拔线；
                    // AAudio 独占外放时设备不会消失，可以正常回退。
                    // 判据用 UsbManager 里的**DAC**（带等时 OUT 端点），不能用 AudioManager：
                    // UAC 独占后系统会把该输出摘掉，用 AudioManager 会把"正在独占"误判成"已拔出"；
                    // 也不能用"任意音频类设备"，插着 USB 麦克风时会把拔线漏掉。
                    val usbGone = usbDev != null &&
                        (usbMgr == null || UsbDac.findDac(usbMgr) == null)
                    val justLost = SystemClock.uptimeMillis() - deviceLostAt < 10_000L
                    pcm?.release()
                    pcm = null
                    outputInfo = null
                    exclusiveActive = false
                    uacActive = false
                    KeepAlive.stop()
                    if (netDown) {
                        frozenPos = pos
                        gate.reset(pos)
                        gate.hold(pos)
                        emit(
                            EV_ERROR,
                            if (msg.startsWith(incompleteMsg)) App.ctx.getString(R.string.player_paused_incomplete)
                            else App.ctx.getString(R.string.player_paused_net_down)
                        )
                        emit(EV_STATE)
                        sync(ctx)
                    } else if (usbGone || justLost) {
                        // 不能偷偷切到扬声器继续放：停在当前位置
                        deviceLostAt = SystemClock.uptimeMillis()
                        frozenPos = pos
                        if (exclusive) {
                            directLost = true
                            bitPerfect = false
                            usbExclusive = false
                            Prefs.bitPerfect = false
                            Prefs.usbExclusive = false
                        }
                        emit(EV_STATE)
                        sync(ctx)
                    } else if (msg.startsWith(BuiltinDecoder.FAIL_TAG)) {
                        // 内置解码器（ALAC）自己解不了：不再回退 MediaPlayer。
                        // 对这类流系统 MediaPlayer 同样报 -38，回退只会重演
                        // "pcm fail → -38 → fallback → 同一个坏 codec"的失败链，
                        // 白等几秒还是没声音。直接停住并给出可行动的提示。
                        emit(EV_ERROR, App.ctx.getString(R.string.player_cannot_play_file, msg.removePrefix(BuiltinDecoder.FAIL_TAG)))
                        emit(EV_STATE)
                        sync(ctx)
                    } else if (allowMediaFallback && mediaFallbackToken != myToken) {
                        // 自解码 / 直出失败（机型、编码、输出格式不兼容）→ 回退系统解码。
                        // 每轮 prepare 只回退一次：两条通道都失败时会互相踢皮球，
                        // 无限循环比"没声音"更难收场。
                        mediaFallbackToken = myToken
                        emit(
                            EV_ERROR,
                            App.ctx.getString(
                                if (exclusive) R.string.player_direct_failed_fallback
                                else R.string.player_self_decode_failed_fallback,
                                msg
                            )
                        )
                        playUrlMedia(ctx, url, play, myToken, pos)
                    } else {
                        emit(EV_ERROR, App.ctx.getString(R.string.player_play_failed, msg))
                        emit(EV_STATE)
                        sync(ctx)
                    }
                }
            }
        )
        pcm = eng
        pendingSeek = -1
        eng.start(play)
        emit(EV_STATE)
        sync(ctx)
    }

    private fun playUrlMedia(
        ctx: Context,
        url: String,
        play: Boolean = true,
        myToken: Int = token,
        startAtHint: Int = -1
    ) {
        val headers = headers()
        mpReady = false
        // 先用局部变量构建：任何一步抛异常都能把占用的 MediaPlayer 释放掉，
        // 否则 setDataSource 失败（链接过期/网络断开）会安静地漏一个 native 播放器
        val m = MediaPlayer()
        try {
            m.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            m.setWakeMode(ctx, PowerManager.PARTIAL_WAKE_LOCK)
            // 缓存命中就播本地文件：写入只发生在自解码（FLAC）那条路，
            // 但**读取要对所有路径生效**——不然切回 MediaPlayer 就白缓存了，
            // 而且本地文件不受直链过期 / 服务器抖动影响，比网络 URL 更稳。
            val ck = current()?.let { if (it.id > 0 && !it.isLocal) AudioCache.key(it.id, Prefs.quality) else null }
            val cached = AudioCache.hit(ck)
            if (cached != null) {
                if (ck != protectedKey) {
                    AudioCache.protect(ck)
                    AudioCache.unprotect(protectedKey)
                    protectedKey = ck
                }
                m.setDataSource(cached.absolutePath)
                BugLog.log("player", "media from cache ${cached.name}")
            } else {
                m.setDataSource(ctx, Uri.parse(url), headers)
            }
            m.setOnPreparedListener {
                // 直出失败回退到 MediaPlayer 时，startPcm() 已经把 pendingSeek 清成了 -1，
                // 断点位置只存在于 startAtHint 里。不认它就会从 0:00 重新开始。
                val ps = if (pendingSeek > 0) pendingSeek else startAtHint
                pendingSeek = -1
                frozenPos = -1
                mpReady = true
                gate.reset(ps.coerceAtLeast(0))
                if (ps > 0) {
                    try {
                        it.seekTo(ps)
                        seekTarget = ps
                        seekAt = SystemClock.uptimeMillis()
                    } catch (t: Throwable) {
                        seekTarget = -1
                    }
                } else {
                    seekTarget = -1
                }
                if (play) {
                    try { it.start() } catch (t: Throwable) { }
                    // 真的出声了才把之前的坏结论收回来：2.5 秒后位置还在往前走，
                    // 说明这台设备对这类音源是好的（换 ROM / 系统更新后能自愈）
                    ui?.postDelayed({
                        if (myToken != token || mp !== it) return@postDelayed
                        val now = try { it.currentPosition } catch (t2: Throwable) { 0 }
                        if (now > ps.coerceAtLeast(0) + 500) clearMediaUnusable(curLossless)
                    }, 2500L)
                } else {
                    frozenPos = if (ps > 0) ps else 0
                }
                clearFailAt()
                emit(EV_STATE)
                sync(ctx)
            }
            // 单曲循环交给 MediaPlayer 自己处理，才能无缝
            m.isLooping = (mode == 2)
            m.setOnCompletionListener { onTrackFinished(ctx) }
            m.setOnErrorListener { p, what, extra ->
                // 错误发生后这个实例不可再用，先释放
                BugLog.log("player", "media fail what=$what extra=$extra")
                try { p.reset(); p.release() } catch (t: Throwable) { }
                if (mp === p) {
                    mp = null
                    mpReady = false
                }
                if (myToken != token) return@setOnErrorListener true
                val restartAt = when {
                    pendingSeek > 0 -> pendingSeek
                    frozenPos > 0 -> frozenPos
                    startAtHint > 0 -> startAtHint
                    else -> 0
                }
                pendingSeek = -1
                // 冷启动第一次 prepare 经常 60ms 内就报 -38（NuPlayer 的 generic error）：
                // 这更像首播竞态，而不是"这台设备解不了这种码流"。先原样重建一次，
                // 成了就当没发生过；每轮 prepare 只重试这一次，避免失败时绕不出来。
                if (mediaRetriedToken != myToken && isRetryableMediaError(what)) {
                    mediaRetriedToken = myToken
                    BugLog.log("player", "media retry once from $restartAt")
                    playUrlMedia(ctx, url, play, myToken, restartAt)
                    return@setOnErrorListener true
                }
                noteFailAt(restartAt)
                // 网络类错误（-1004 IO / -110 超时 / -1007）只影响这一首，
                // 不能据此把"这台设备解不了这类音源"永久写进 Prefs；
                // 否则一次弱网就会让以后所有歌都绕开 MediaPlayer。
                if (isNetworkMediaError(extra)) {
                    BugLog.log("player", "media network error extra=$extra, fallback without blacklist")
                    fallbackToSharedPcm(ctx, url, myToken, play, restartAt)
                    return@setOnErrorListener true
                }
                // 到了这里才是"这台设备对这类音源确实不行"：记下来（按类别），
                // 换 MediaCodec 解码继续用共享 AudioTrack 输出，用户不需要做任何操作
                markMediaUnusable(curLossless)
                fallbackToSharedPcm(ctx, url, myToken, play, restartAt)
                true
            }
            mp = m
            m.prepareAsync()
            emit(EV_STATE)
            sync(ctx)
            // 有些 ROM 的 MediaPlayer 会既不回调 prepared、也不报错：
            // 超时还没就绪（或已"播放"但进度不动）就换共享 PCM，避免永远没声音。
            // 2.5 秒而不是 8 秒：这扇门是给"第一次踩坑"兜底的，8 秒的干等看起来
            // 就是"点了没反应"，用户会以为这首歌坏了。
            ui?.postDelayed({
                if (myToken != token || mp !== m) return@postDelayed
                val pos = try { m.currentPosition } catch (t: Throwable) { 0 }
                if (mpReady && !playing) return@postDelayed
                if (!mpReady || (playing && pos <= startAtHint.coerceAtLeast(0))) {
                    BugLog.log("player", "media watchdog: ready=$mpReady playing=$playing pos=$pos")
                    // 既不回调 prepared 也不报错：同样算"这台设备对这类音源不行"
                    noteFailAt(startAtHint.coerceAtLeast(0))
                    // 超时也可能只是弱网/缓冲慢，不能据此永久拉黑 MediaPlayer；
                    // 这一首回退共享 PCM，下一首仍给它机会。
                    BugLog.log("player", "media watchdog timeout, fallback without blacklist")
                    fallbackToSharedPcm(ctx, url, myToken, play, startAtHint.coerceAtLeast(0))
                }
            }, 2500L)
        } catch (t: Throwable) {
            try { m.release() } catch (e: Throwable) { }
            if (mp === m) mp = null
            BugLog.log("player", "media setup fail: ${t.message}")
            if (myToken != token) return
            // 连 setDataSource/prepare 都起不来：同样切到共享 PCM 通道
            fallbackToSharedPcm(ctx, url, myToken, play, startAtHint.coerceAtLeast(0))
        }
    }

    /**
     * 哪些 MediaPlayer 错误值得"原样再试一次"。
     *
     * -38 是 NuPlayer 抛上来的 generic error（-ENOSYS），冷启动第一次 prepare 最常
     * 见——往往只是首播竞态。100（server died）是媒体服务真的崩了，重建也没用，
     * 所以不在列表里。
     */
    private fun isRetryableMediaError(what: Int): Boolean = when (what) {
        -38, -1004, -1007, -110, 1, 0 -> true
        else -> false
    }

    /** MediaPlayer 的 extra 里与网络/超时相关的错误码，不应写成设备能力结论 */
    private fun isNetworkMediaError(extra: Int): Boolean =
        extra == -1004 || extra == -1007 || extra == -110

    /**
     * MediaPlayer 不可用时切换到 MediaCodec + AudioTrack（共享输出）。
     *
     * 只做一次：PcmEngine 的 onFail 不允许再回 MediaPlayer，避免两条通道互相踢皮球。
     */
    private fun fallbackToSharedPcm(
        ctx: Context,
        url: String,
        myToken: Int,
        play: Boolean,
        at: Int
    ) {
        if (myToken != token) return
        val old = mp
        mp = null
        mpReady = false
        try { old?.release() } catch (t: Throwable) { }
        pcm?.release()
        pcm = null
        outputInfo = null
        exclusiveActive = false
        uacActive = false
        pendingSeek = -1
        BugLog.log("player", "fallback shared pcm at $at")
        startPcm(
            ctx, url, myToken, play, at.coerceAtLeast(0),
            exclusive = false, allowMediaFallback = false
        )
    }
}
