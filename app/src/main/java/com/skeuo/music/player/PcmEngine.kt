package com.skeuo.music.player

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.content.Context
import android.media.MediaFormat
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.skeuo.music.App
import com.skeuo.music.R
import com.skeuo.music.util.BugLog
import com.skeuo.music.util.Prefs
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bit-perfect 直出通道：MediaCodec 解码 → 独占输出。
 *
 * 输出优先级：
 *  1. **AAudio MMAP 独占流**（SHARING_MODE_EXCLUSIVE + LOW_LATENCY）：
 *     绕过 AudioFlinger 混音器，不被系统重采样（SRC），可指定 USB 设备
 *  2. AudioTrack（原生采样率 + setPreferredDevice）：设备不支持独占时的退路
 *
 * 解码与输出都在独立线程；任何一步失败都会回调 [onFail]，由上层回退 MediaPlayer。
 *
 * 关于格式：解码器可能输出 16bit / float / **24bit packed** / 32bit / 8bit，
 * 而输出流只接受 I16 或 FLOAT。这里统一先转成归一化浮点，再写目标格式，
 * 否则 24bit 数据被当成 16bit 播放会变成极强的白噪声。
 */
class PcmEngine(
    private val url: String,
    private val headers: Map<String, String>,
    private val startAtMs: Int,
    private val usb: AudioDeviceInfo?,
    /** 是否尝试独占（UAC → AAudio → AudioTrack） */
    private val exclusive: Boolean,
    /** UAC 直出工厂；返回 null 表示不可用，继续走 AAudio/AudioTrack */
    private val usbOpener: ((Int, Int, Boolean) -> UsbDac.Sink?)? = null,
    /** 单曲循环：播到结尾原地重来（无缝） */
    private val loopProvider: () -> Boolean,
    /** 输出规格：采样率 / 声道 / 位深 / PCM 编码 / 是否真独占 / 是否走 UAC */
    private val onReady: (Int, Int, Int, Int, Boolean, Boolean) -> Unit,
    private val onDone: () -> Unit,
    private val onFail: (String) -> Unit,
    /** 上层已经知道这条流是 FLAC（接口下发的 type）；为真时省掉"先探一次"的额外请求 */
    private val flacHint: Boolean = false,
    /** 无缝接上下一首：参数是新歌 id。输出不重建，上层据此更新队列/歌词/通知 */
    private val onSwitch: (Long) -> Unit = {},
    /**
     * 落盘缓存 key（songId + 音质档，见 [AudioCache.key]）。
     * null = 不缓存（例如本地已下载的歌、或用户关了缓存）。
     */
    private val cacheKey: String? = null
) {

    private companion object {
        /** 软暂停窗口：这段时间内恢复不重建任何东西 */
        const val SOFT_PAUSE_MS = 1500L

        /**
         * 复用一个主线程 Handler：每条回调都 new 一个会产生多余对象。
         * 纯 JVM 单测里没有 Looper，取不到就退化为直接执行。
         */
        val MAIN: Handler? by lazy {
            try {
                Looper.getMainLooper()?.let { Handler(it) }
            } catch (t: Throwable) {
                null
            }
        }

        fun postMain(block: () -> Unit) {
            val h = MAIN
            if (h != null) h.post(block) else block()
        }

        /** 新引擎接管独占输出前最多等旧引擎收尾这么久，避免无限死等 */
        const val TEARDOWN_WAIT_MS = 600L

        /**
         * 串行收尾线程：join 旧解码线程 → closeSink。
         * 单线程 FIFO 保证同一时刻只有一处收尾动输出句柄，等最新任务完成即等完之前全部任务。
         */
        private val teardownExec: ExecutorService by lazy {
            Executors.newSingleThreadExecutor { r ->
                Thread(r, "pcm-teardown").apply { isDaemon = true }
            }
        }

        private val teardownLock = Any()

        /** 最近一次提交的收尾任务完成信号；null = 当前没有进行中的收尾 */
        @Volatile private var pendingClose: CountDownLatch? = null

        /**
         * 把「等旧解码线程退出 + 关旧 sink」提交到 pcm-teardown 后台串行执行。
         *
         * 旧线程超过新引擎的等待窗口仍活着时，这里继续 join 到它真正退出后才 close
         * （安全优先，不跨线程 close），不设超时。
         */
        private fun submitTeardown(oldThread: Thread?, close: () -> Unit) {
            val latch = CountDownLatch(1)
            synchronized(teardownLock) {
                pendingClose = latch
                try {
                    teardownExec.execute {
                        try {
                            if (oldThread != null && oldThread !== Thread.currentThread()) {
                                while (oldThread.isAlive) {
                                    try {
                                        oldThread.join()
                                    } catch (e: InterruptedException) {
                                        // teardown 线程不被中断：安全优先，等到旧线程真的退出
                                    }
                                }
                            }
                            close()
                        } catch (t: Throwable) {
                            try { BugLog.log("pcm", "teardown fail: ${t.message}") } catch (x: Throwable) { }
                        } finally {
                            latch.countDown()
                            synchronized(teardownLock) {
                                if (pendingClose === latch) pendingClose = null
                            }
                        }
                    }
                } catch (t: Throwable) {
                    // executor 拒绝（极少见）：别让等待方一直卡着
                    latch.countDown()
                    if (pendingClose === latch) pendingClose = null
                }
            }
        }
    }

    @Volatile private var released = false
    @Volatile private var playing = false
    @Volatile private var pendingSeek = -1
    @Volatile private var finishing = false

    /* ---------------- 输出看门狗 ---------------- */

    /** 上次看到"已播帧数"变化的时刻（0 = 还没采样） */
    private var lastFramesSeen = -1L
    private var lastFramesAt = 0L
    private var lastWatchAt = 0L
    private var nudgedAt = 0L

    /** 输出端缓冲帧数（仅 AudioTrack 能精确拿到；0 = 未知） */
    @Volatile var bufferFrames: Int = 0
        private set

    /** 暂停时冻结的位置（-1 = 未冻结），防止输出端继续消费导致进度乱跳 */
    @Volatile private var frozenMs = -1

    /**
     * 软暂停窗口的截止时刻（0 = 不在窗口内）。
     *
     * 点暂停之后，输出端点、唤醒锁、静音占位流**先都留着**：真实使用里
     * "暂停一下马上又点播放"极其常见，每次重建这些要几十到上百毫秒，
     * 听感上就是"点播放先卡一下"。窗口内恢复只切一次原生 paused 标志，几乎零延迟；
     * 超过窗口说明是真暂停了，再统一释放，不拿待机功耗换手感。
     */
    @Volatile private var softPausedUntil = 0L

    /** 窗口到点后真正收尾：放锁 + 停占位流 */
    private val hardStop = Runnable {
        if (playing) return@Runnable
        softPausedUntil = 0L
        releaseWake()
        stopKeep()
    }

    /** 只关自己开的占位流，别误伤正在用的新引擎 */
    private fun stopKeep() {
        if (!keepMine) return
        keepMine = false
        KeepAlive.stop()
    }

    private fun startKeep() {
        keepMine = true
        KeepAlive.start()
    }

    /* ---- 擦洗（真实唱机：手按住唱片，针还在槽里蹭）---- */
    @Volatile private var scrubbing = false
    @Volatile private var scrubMs = 0
    @Volatile private var scrubDegPerSec = 0f

    /** 擦洗用的"走带"解码器：真正解出这首歌，按手转的速度正放/倒放 */
    private var jog: JogReader? = null
    @Volatile private var jogRate = 0f
    private var jogFailed = false
    private var jogS16 = ShortArray(0)
    private var jogBytes = ByteArray(0)

    /** 解码器打不开时的兜底：合成表面噪声，总比静音强 */
    private val synth = CrackleSynth()
    private var scratchS16 = ShortArray(0)
    private var scratchBytes = ByteArray(0)

    private var extractor: MediaExtractor? = null
    private var codec: MediaCodec? = null
    @Volatile private var track: AudioTrack? = null
    @Volatile private var aa = 0L
    @Volatile private var aaExclusive = false
    /** AAudio 句柄的"读进度 / 关闭"互斥：界面线程读位置时，解码线程可能正在关流 */
    private val aaLock = Any()
    @Volatile private var thread: Thread? = null
    /** 每个引擎一生只提交一次收尾任务（release / loop finally / 重复调用都不会重复提交） */
    private val teardownScheduled = AtomicBoolean(false)

    /* ---- 源（解码器输出）----
     * 这几个由解码线程写、界面线程（positionMs / positionKnown / duration）读，
     * 必须 @Volatile：不加的话主线程可能长期拿着旧值（sampleRate 一直是 0 →
     * positionKnown 恒 false → 进度条与歌词卡死），headAtBase 还是 64 位，
     * 非原子读在 32 位进程上会撕裂出荒谬位置。 */
    @Volatile private var sampleRate = 0
    private var srcCh = 2
    private var srcEnc = AudioFormat.ENCODING_PCM_16BIT
    private var srcBytes = 2
    private var srcBits = 16

    /* ---- 目标（输出流实际格式）---- */
    private var outCh = 2
    private var outEnc = PcmFormat.ENC_16
    private var outBytes = 2
    private var outFrame = 4

    /** UAC 真独占会话 */
    @Volatile private var usbSink: UsbDac.Sink? = null

    /**
     * 静音占位流是不是**本引擎**开的。
     *
     * [KeepAlive] 是全局单例，但 [hardStop] 是每条引擎自己的延迟任务：
     * 旧引擎的 hardStop 到点时，新引擎可能已经在用同一条占位流了，
     * 无条件 stop() 会把新引擎的后台豁免一起关掉（回到后台又断流）。
     */
    private var keepMine = false

    /**
     * 播放期间持有 CPU 唤醒锁。
     *
     * 日志里出现过锁屏/切后台后 3.5 秒内只完成 60 个 URB（正常 250/秒）的断流，
     * 断流本身会让自校准误判、进而 6.5 倍速狂放。这里尽量不让 CPU 深度休眠，
     * 从源头减少这种断流（原生层同时会对 fd 下发 FORBID_SUSPEND）。
     */
    private var wake: PowerManager.WakeLock? = null

    private var srcBuf = ByteArray(0)
    private var convBuf = ByteArray(0)

    /** 是否真的拿到了独占 */
    val exclusiveActive: Boolean get() = aa != 0L && aaExclusive

    @Volatile
    var durationMs: Int = 0
        private set

    /** 当前播放位置（毫秒） */
    val positionMs: Int
        get() {
            // 擦洗中：位置完全由手指决定，不能让输出端计数带着走
            if (scrubbing) return clampMs(scrubMs)
            if (!playing) {
                val f = frozenMs
                if (f >= 0) return clampMs(f)
            }
            if (sampleRate <= 0) return clampMs(baseMs)
            val frames = (playedFrames() - headAtBase).coerceAtLeast(0)
            return clampMs(baseMs + (frames * 1000L / sampleRate).toInt())
        }

    /**
     * 位置是否已经可信。
     *
     * 解码线程打开网络流、读到格式之前 [sampleRate] 还是 0，这时上报的位置是 0。
     * 上层必须知道"这个 0 是不知道"，否则刚切换输出时会把界面骗回 00:00。
     */
    val positionKnown: Boolean get() = sampleRate > 0 && !released

    private fun clampMs(ms: Int): Int {
        val v = if (ms < 0) 0 else ms
        val d = durationMs
        return if (d > 0 && v > d) d else v
    }

    /** 调试日志用：位置到底来自哪个计数、输出端消费了多少帧 */
    fun debugStats(): String {
        val sink = usbSink
        val src = when (srcEnc) {
            PcmFormat.ENC_FLOAT -> "f32"
            PcmFormat.ENC_24 -> "s24"
            PcmFormat.ENC_32 -> "s32"
            else -> "s16"
        }
        val out = when (outEnc) {
            PcmFormat.ENC_FLOAT -> "f32"
            PcmFormat.ENC_24 -> "s24"
            PcmFormat.ENC_32 -> "s32"
            else -> "s16"
        }
        return buildString(256) {
            append("pcm{pos=").append(positionMs)
            append(" rate=").append(sampleRate)
            append(" src=").append(src).append('/').append(srcCh).append("ch")
            append(" out=").append(out).append('/').append(outCh).append("ch")
            append(" base=").append(baseMs)
            append(" head0=").append(headAtBase)
            append(" head=").append(playedFrames())
            append(" written=").append(framesWritten)
            append(" playing=").append(if (playing) 1 else 0)
            append(" frozen=").append(frozenMs)
            append(" dur=").append(durationMs)
            if (sink != null) append(" usb[").append(sink.stats).append(']')
            else if (aa != 0L) append(" aa=1")
            else append(" track=").append(track != null)
            append('}')
        }
    }

    @Volatile private var baseMs = 0
    @Volatile private var headAtBase = 0L
    private var framesWritten = 0L

    val isPlaying: Boolean get() = playing

    /** 排障用：CPU 唤醒锁是否真的拿到（后台不断流的前提之一） */
    val wakeHeld: Boolean
        get() = try { wake?.isHeld == true } catch (t: Throwable) { false }

    /**
     * 提前备好的下一首。
     *
     * 只存"已经解析好的直链"，真正打开是在上一首最后一个样本写完之后——
     * 提前打开会白占一个 HTTP 连接，太晚打开又会出现空隙。
     */
    class NextTrack(
        val url: String,
        val headers: Map<String, String>,
        val songId: Long,
        val flac: Boolean,
        /** 预取时刻：直链有有效期，放太久就不能再用了 */
        val at: Long = SystemClock.elapsedRealtime()
    )

    @Volatile
    private var armed: NextTrack? = null

    /** 由上层在直链预取成功后调用；传 null 撤销。同一首重复设置直接忽略 */
    fun armNext(t: NextTrack?) {
        if (t != null && armed?.songId == t.songId) return
        armed = t
    }

    /**
     * 启动解码线程。
     *
     * [autoplay] 必须由调用方传入：暂停中切歌时若先以 playing=true 启动，
     * 输出一打开就会先漏出几十毫秒下一首，主线程的 onReady 才来得及暂停。
     */
    fun start(autoplay: Boolean = true) {
        if (thread != null) return
        playing = autoplay
        acquireWake()
        thread = Thread({ loop() }, "pcm-direct").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    /**
     * 播放期间持有 CPU 唤醒锁。
     *
     * 日志里出现过锁屏/切后台后 3.5 秒内只完成 60 个 URB（正常 250/秒）的断流，
     * 断流本身会让自校准误判、进而 6.5 倍速狂放。这里尽量不让 CPU 深度休眠，
     * 从源头减少这种断流（原生层同时会对 fd 下发 FORBID_SUSPEND）。
     *
     * 不加超时是刻意的：一手歌可能播十几分钟，超时到点松锁会直接断音；
     * 生命周期上由 pause()/release() 严格释放，不存在"忘记放"的路径。
     */
    @SuppressLint("WakelockTimeout")
    private fun acquireWake() {
        try {
            if (wake == null) {
                val pm = App.ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
                wake = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "skeuo:pcm")
                wake?.setReferenceCounted(false)
            }
            if (wake?.isHeld != true) wake?.acquire()
        } catch (t: Throwable) {
            // 没有 WAKE_LOCK 权限或机型限制：忽略，播放照常
        }
    }

    private fun releaseWake() {
        try {
            if (wake?.isHeld == true) wake?.release()
        } catch (t: Throwable) { }
        wake = null
    }

    /** 暂停/恢复后重置输出看门狗，避免拿暂停前的旧时间戳误判"3 秒无进展"再补一次 pause/resume */
    private fun resetWatchdog() {
        lastFramesSeen = -1L
        lastFramesAt = 0L
        lastWatchAt = 0L
        nudgedAt = 0L
    }

    /**
     * 恢复 AAudio 流。
     *
     * requestPause 是异步状态迁移：刚 pause 完立刻点播放时流可能还在 PAUSING，
     * 此时 requestStart 会返回 INVALID_STATE。忽略返回值会让首下点击"没声"，
     * 必须再点一次才真正启动。这里失败后短暂补重启一次，成功即止。
     */
    private fun startAa(h: Long) {
        val r = try { AaOut.start(h) } catch (t: Throwable) { -1 }
        if (r == 0) return
        BugLog.log("aa", "requestStart=$r, retry in 60ms")
        MAIN?.postDelayed({
            if (!playing || released || aa != h) return@postDelayed
            val r2 = try { AaOut.start(h) } catch (t: Throwable) { -1 }
            if (r2 != 0) BugLog.log("aa", "requestStart retry=$r2")
        }, 60L)
    }

    fun play() {
        if (released) return
        scrubbing = false
        frozenMs = -1
        playing = true
        resetWatchdog()
        val hot = softPausedUntil > SystemClock.uptimeMillis()
        softPausedUntil = 0L
        MAIN?.removeCallbacks(hardStop)
        // 软暂停窗口内唤醒锁还握着，不必重取；真暂停过才需要重新拿
        if (!hot) acquireWake()
        val sink = usbSink
        if (sink != null) {
            // 先恢复 UAC 输出，再补后台占位流：声音立刻恢复，不排在 AudioTrack 构建后面
            try { sink.resume() } catch (t: Throwable) { }
            startKeep()
            return
        }
        val h = aa
        if (h != 0L) {
            startAa(h)
            return
        }
        val t = track
        if (t != null) {
            try { t.play() } catch (e: Throwable) { }
            return
        }
        // 输出还在初始化（首次起播 / 切独占重建中）：解码线程建好输出后会按 playing
        // 开始喂数据。这里绝不能误判成"输出已释放"并把引擎拆掉，否则用户第一下点播放
        // 会被吞掉，要点第二次重建引擎才能出声。
        val th = thread
        if (th != null && th.isAlive) return
        // 解码线程已经不在了：继续置 playing=true 只会让界面显示"正在播放"却没有声音
        playing = false
        postMain { if (!released) onFail(App.ctx.getString(R.string.player_pcm_output_released)) }
    }

    fun pause() {
        // 先拍快照再停：暂停后输出端可能还会吃掉几帧（UAC 会继续喂静音），
        // 但界面位置必须停在用户按下的那一刻
        if (playing) {
            // 输出还没 ready 时 positionMs 是 -1。直接把 -1 写进 frozenMs 等于"没冻结"，
            // 恢复时位置会按输出帧数重新推算，听起来就是跳了几十毫秒。
            val p = positionMs
            if (p >= 0) frozenMs = p
        }
        playing = false
        resetWatchdog()
        // 输出端立刻静音。UAC 的原生层在 paused 状态下会把每个 URB 填零，
        // 既不产生 underrun 噪音，也不会占额外带宽。
        if (usbSink != null) {
            try { usbSink?.pause() } catch (t: Throwable) { }
        } else if (aa != 0L) {
            try { AaOut.pause(aa) } catch (t: Throwable) { }
        } else {
            try { track?.pause() } catch (t: Throwable) { }
        }
        // 端点之外的收尾（放锁 / 停占位流）推迟到窗口结束，见 softPausedUntil
        softPausedUntil = SystemClock.uptimeMillis() + SOFT_PAUSE_MS
        MAIN?.removeCallbacks(hardStop)
        MAIN?.postDelayed(hardStop, SOFT_PAUSE_MS)
    }

    fun seekTo(ms: Int) {
        val v = ms.coerceAtLeast(0)
        pendingSeek = v
        if (!playing) frozenMs = v
    }

    /* ---------------- 擦洗 ---------------- */

    /**
     * 进入擦洗：音乐不再解码，但**输出链路保持运行**，改喂实时合成的爆豆声。
     *
     * 这样做的好处是擦洗音从同一条通道出去——UAC 独占、AAudio 独占时照样能听到，
     * 而且是用 DAC 自己的时钟/格式播的，不会另开一条流去抢设备。
     *
     * 注意不能调用 [pause]：那会把 UAC 的 URB 停掉、环形缓冲写不进去。
     */
    fun beginScrub(atMs: Int) {
        if (released) return
        val v = atMs.coerceAtLeast(0)
        scrubMs = v
        scrubDegPerSec = 0f
        frozenMs = v
        synth.reset()
        jogRate = 0f
        jogFailed = false
        scrubbing = true
        playing = false
        // 擦洗期间输出链路必须继续跑，CPU 也不能睡；顺手取消软暂停的收尾
        softPausedUntil = 0L
        MAIN?.removeCallbacks(hardStop)
        acquireWake()
        // 手在转盘上：输出链路必须继续跑，否则环形缓冲写不进去、擦洗音出不来
        if (usbSink != null) startKeep()
        usbSink?.let { try { it.resume() } catch (t: Throwable) { } }
        if (usbSink == null && aa != 0L) {
            try { AaOut.start(aa) } catch (t: Throwable) { }
        }
        if (usbSink == null && aa == 0L) {
            try { track?.play() } catch (t: Throwable) { }
        }
    }

    fun scrubTo(ms: Int, degPerSec: Float) {
        if (!scrubbing) return
        scrubMs = ms.coerceAtLeast(0)
        scrubDegPerSec = degPerSec
        jogRate = JogRate.of(degPerSec)
        frozenMs = scrubMs
    }

    /** 结束擦洗：从 [ms] 继续（[resume] = 松手后应恢复播放） */
    fun endScrub(ms: Int, resume: Boolean) {
        val v = ms.coerceAtLeast(0)
        scrubbing = false
        scrubDegPerSec = 0f
        jogRate = 0f
        synth.reset()
        pendingSeek = v
        frozenMs = v
        if (resume) {
            playing = true
            acquireWake()
            if (usbSink != null) {
                startKeep()
                try { usbSink?.resume() } catch (t: Throwable) { }
                return
            }
            if (aa != 0L) {
                startAa(aa)
            } else {
                try { track?.play() } catch (t: Throwable) { }
            }
        } else {
            pause()
        }
    }

    fun release() {
        released = true
        playing = false
        scrubbing = false
        frozenMs = -1
        softPausedUntil = 0L
        MAIN?.removeCallbacks(hardStop)
        releaseWake()
        // 先打断可能正阻塞在 nativeWrite 里的解码线程（最长 200ms）；
        // abort 必须先于 teardown / closeSink 执行。
        try { usbSink?.abort() } catch (t: Throwable) { }
        val th = thread
        try { th?.interrupt() } catch (t: Throwable) { }
        stopKeep()
        // join 旧解码线程 + closeSink 全部交给 pcm-teardown 后台收尾，调用线程立刻返回。
        // 同一引擎重复 release（或 loop finally 先提交过）只会有一个 teardown 任务。
        scheduleTeardown(th)
    }

    /** 提交本引擎唯一的一次收尾；CAS 保证重复调用 / hardStop / loop finally 不会多提 */
    private fun scheduleTeardown(oldThread: Thread?) {
        if (!teardownScheduled.compareAndSet(false, true)) return
        submitTeardown(oldThread) { closeSink() }
    }

    /**
     * 新引擎在后台解码线程上打开 UAC / AAudio 之前，等上一个引擎的收尾完成
     * （旧解码线程退出 + 旧 sink 关闭），最多 [TEARDOWN_WAIT_MS]。
     * 超时也继续尝试打开，由 UsbDac 失败回退兜底；UI 线程与收尾线程自身绝不等待。
     */
    private fun awaitPendingClose() {
        // 自己已被 release：pendingClose 可能正是自己的收尾（它又在等本线程退出），别自等
        if (released) return
        val cur = Thread.currentThread()
        if (cur.name == "pcm-teardown") return
        val main = try { Looper.getMainLooper()?.thread } catch (t: Throwable) { null }
        if (main === cur) return
        val latch = pendingClose ?: return
        try {
            latch.await(TEARDOWN_WAIT_MS, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            cur.interrupt()
        }
    }

    private fun closeSink() {
        usbSink?.let { try { it.close() } catch (t: Throwable) { } }
        usbSink = null
        synchronized(aaLock) {
            val h = aa
            aa = 0L
            if (h != 0L) try { AaOut.close(h) } catch (t: Throwable) { }
        }
        try { track?.pause() } catch (t: Throwable) { }
        try { track?.flush() } catch (t: Throwable) { }
        try { track?.release() } catch (t: Throwable) { }
        track = null
    }

    private fun playedFrames(): Long {
        usbSink?.let { return try { it.framesPlayed } catch (t: Throwable) { 0L } }
        synchronized(aaLock) {
            val h = aa
            if (h != 0L) return try { AaOut.framesRead(h) } catch (t: Throwable) { 0L }
        }
        return try { (track?.playbackHeadPosition ?: 0).toLong() } catch (t: Throwable) { 0L }
    }

    /* ---------------- FLAC 自解 ---------------- */

    /**
     * FLAC 专用解码循环。
     *
     * 与 MediaCodec 那条路的区别只有两点：样本来自 [FlacSource]（整数、保持原位深），
     * 不经过解码器的缓冲；播放位置仍然用输出端已播帧数来推，所以进度条 / seek 逻辑通用。
     */
    private fun decodeFlac(first: FlacSource) {
        // 源、流信息、缓冲区都要能换：Gapless 就是在同一个输出上把输入换掉
        var src = first
        var inf = src.info
        sampleRate = inf.sampleRate
        srcCh = inf.channels
        srcBits = inf.bitsPerSample
        srcEnc = PcmFormat.encForBits(srcBits)
        durationMs = if (inf.totalSamples > 0)
            (inf.totalSamples * 1000L / inf.sampleRate).toInt() else 0
        baseMs = startAtMs
        ensureOutputFlac(inf.sampleRate, inf.channels, inf.bitsPerSample)

        val ch = inf.channels
        var frameBuf = IntArray(inf.maxBlockSize * ch)
        var outBuf = ByteArray(inf.maxBlockSize * outCh * 4 + 64)
        // 断流重连次数：连续失败三次才认输，成功读到一帧就清零
        var netRetries = 0
        headAtBase = playedFrames()
        framesWritten = 0

        if (startAtMs > 0) {
            try {
                src.seekToSample(startAtMs.toLong() * inf.sampleRate / 1000L)
            } catch (t: Throwable) {
                BugLog.log("flac", "start seek fail: ${t.message}")
            }
        }

        // 无论正常播完、gapless 后停止、网络失败返回，都必须关掉当前源：
        // 旧代码只在 gapless 换源时关旧源，停止/失败路径会漏 HTTP 连接和 .part。
        try {
        while (!released) {
            watchOutput()
            // 擦洗：与 MediaCodec 那条循环一致，喂走带解码器而不是原流。
            // 以前 FLAC 分支漏了这段，直出/独占下擦洗整段是静音。
            if (!scrubbing && jog != null) {
                jog?.close()
                jog = null
            }
            if (scrubbing) {
                jogStep()
                continue
            }
            if (pendingSeek >= 0) {
                val ms = pendingSeek.coerceAtLeast(0)
                pendingSeek = -1
                try {
                    src.seekToSample(ms.toLong() * inf.sampleRate / 1000L)
                    // 必须清掉输出端已缓冲的旧音频：UAC 环形缓冲有 600ms，
                    // 不 flush 的话 seek 后还会先播半秒“seek 前”的声音。
                    val us = usbSink
                    if (us != null) {
                        try { us.pause(); us.flush() } catch (t: Throwable) { }
                        headAtBase = try { us.framesPlayed } catch (t: Throwable) { 0L }
                        if (playing) try { us.resume() } catch (t: Throwable) { }
                    } else if (aa != 0L) {
                        try { AaOut.pause(aa); AaOut.flush(aa) } catch (t: Throwable) { }
                        headAtBase = try { AaOut.framesRead(aa) } catch (t: Throwable) { 0L }
                        if (playing) try { AaOut.start(aa) } catch (t: Throwable) { }
                    } else {
                        track?.let { t ->
                            try { t.pause(); t.flush() } catch (e: Throwable) { }
                            headAtBase = 0
                            if (playing) try { t.play() } catch (e: Throwable) { }
                        }
                    }
                    baseMs = ms
                    framesWritten = 0
                    frozenMs = -1
                    BugLog.log("flac", "seek -> $ms ms")
                } catch (t: Throwable) {
                    BugLog.log("flac", "seek fail: ${t.message}")
                }
                continue
            }
            if (!playing) {
                Thread.sleep(10)
                continue
            }

            val n = try { src.nextFrame(frameBuf) } catch (t: Throwable) { -1 }
            if (n > 0) netRetries = 0
            if (n < 0) {
                // 读失败和"读完了"必须分开处理：
                // 前者是网络断了，把预取到的下一首接上来就是"没播完就切歌"；
                // 只有 readError 为 null 才是真的到了文件末尾。
                val io = src.readError
                if (io != null) {
                    src.discardCache()
                    val at = src.decodedSamples
                    if (netRetries < 3 && src.reopen(at)) {
                        netRetries++
                        BugLog.log("flac", "read ${io.javaClass.simpleName}, resume at sample $at (#$netRetries)")
                        continue
                    }
                    val stopAt = positionMs
                    playing = false
                    frozenMs = stopAt.coerceAtLeast(0)
                    BugLog.log("flac", "read failed after $netRetries retries at sample $at")
                    postMain { if (!released) onFail(App.ctx.getString(R.string.player_pcm_net_interrupted)) }
                    return
                }
                // 解码提前结束（坏帧/截断）不是“播完”：STREAMINFO 里有总样本数，
                // 对不上就停在断点，别当成正常结束去切下一首。
                if (inf.totalSamples > 0 &&
                    src.decodedSamples < inf.totalSamples - inf.maxBlockSize
                ) {
                    // 缓存文件本身可能被写坏（服务端谎报长度 / 存储异常）：判死，
                    // 下次从头重下，而不是每次都在同一个位置截断
                    src.discardCache()
                    val stopAt = positionMs
                    playing = false
                    frozenMs = stopAt.coerceAtLeast(0)
                    BugLog.log("flac", "truncated at ${src.decodedSamples}/${inf.totalSamples}")
                    postMain { if (!released) onFail(App.ctx.getString(R.string.player_pcm_file_incomplete)) }
                    return
                }
                // 单曲循环优先：原地回到开头，不换源
                if (loopProvider()) {
                    val back = try { src.seekToSample(0); true } catch (t: Throwable) { false }
                    if (back) {
                        baseMs = 0
                        headAtBase = playedFrames()
                        framesWritten = 0
                        continue
                    }
                }
                // Gapless：上一首最后一个样本已经写进输出，此刻换输入即可。
                // 只有采样率与声道数完全一致才敢换——否则输出端得重新协商，
                // 那就不是无缝了，交给上层重建引擎反而更稳。
                val nx = takeArmed()
                if (nx != null && nx.flac) {
                    val s2 = try {
                        FlacSource.open(nx.url, nx.headers, AudioCache.key(nx.songId, Prefs.quality))
                    } catch (t: Throwable) { null }
                    if (s2 != null && s2.info.sampleRate == sampleRate &&
                        s2.info.channels == srcCh && s2.info.bitsPerSample == inf.bitsPerSample
                    ) {
                        try { src.close() } catch (t: Throwable) { }
                        src = s2
                        inf = s2.info
                        srcBits = inf.bitsPerSample
                        srcEnc = PcmFormat.encForBits(srcBits)
                        durationMs = if (inf.totalSamples > 0)
                            (inf.totalSamples * 1000L / inf.sampleRate).toInt() else 0
                        val need = inf.maxBlockSize * inf.channels
                        if (frameBuf.size < need) {
                            frameBuf = IntArray(need)
                            outBuf = ByteArray(need * outCh * 4 + 64)
                        }
                        baseMs = 0
                        headAtBase = playedFrames()
                        framesWritten = 0
                        frozenMs = -1
                        BugLog.log("gapless", "switch ${nx.songId} @${inf.sampleRate}Hz")
                        val id = nx.songId
                        postMain { onSwitch(id) }
                        continue
                    }
                    // 格式对不上：把流关掉，让上层走常规 prepare（会有一次正常间隙）
                    try { s2?.close() } catch (t: Throwable) { }
                    BugLog.log("gapless", "format mismatch, fallback rebuild")
                }
                break
            }

            val from = src.frameOffset
            if (n > from) {
                val len = PcmFormat.packSamples(
                    frameBuf, from, n - from, ch, inf.bitsPerSample, outCh, outEnc, outBuf, outGain()
                )
                if (len > 0) writeOut(outBuf, len)
            }
        }
        } finally {
            try { src.close() } catch (t: Throwable) { }
        }
        if (!released) drainAndFinish()
    }

    /**
     * 内置解码循环（当前仅 ALAC）。
     *
     * MediaExtractor 负责把 m4a 解封装成 audio/alac 帧，magic cookie（csd-0）
     * 交给 Apple ALACDecoder 初始化；之后逐帧读、逐帧解成 float PCM，写进与
     * FLAC/系统解码共用的输出通道。seek 通过 extractor 重定位 + 丢弃输出端旧音频。
     */
    private fun decodeBuiltin(ex: MediaExtractor, fmt: MediaFormat, mime: String, startAt: Int) {
        // ALAC 的 magic cookie 在 csd-0；不同 ROM 下 key 名可能是 csd-0 或 "csd0"
        var cookie: ByteArray? = null
        for (key in arrayOf("csd-0", "csd0")) {
            val bb = try { fmt.getByteBuffer(key) } catch (t: Throwable) { null }
            if (bb != null) {
                val tmp = ByteArray(bb.remaining())
                bb.duplicate().get(tmp)
                cookie = tmp
                break
            }
        }
        if (cookie == null || cookie.isEmpty())
            return fail(BuiltinDecoder.FAIL_TAG + App.ctx.getString(R.string.player_alac_missing_magic_cookie))

        val h = BuiltinDecoder.openAlac(cookie)
        if (h == 0L) return fail(BuiltinDecoder.FAIL_TAG + App.ctx.getString(R.string.player_alac_init_failed))

        try {
            val rate = BuiltinDecoder.sampleRate(h)
            val ch = BuiltinDecoder.channels(h)
            val bits = BuiltinDecoder.bitsPerSample(h)
            if (rate <= 0 || ch <= 0)
                return fail(BuiltinDecoder.FAIL_TAG + App.ctx.getString(R.string.player_alac_invalid_spec, rate, ch))

            sampleRate = rate
            srcCh = ch
            srcBits = bits
            srcEnc = PcmFormat.ENC_FLOAT // native 输出交错 float
            durationMs = if (fmt.containsKey(MediaFormat.KEY_DURATION))
                (fmt.getLong(MediaFormat.KEY_DURATION) / 1000L).toInt()
            else BuiltinDecoder.totalSamples(h).let { if (it > 0) (it * 1000 / rate).toInt() else 0 }
            baseMs = startAt.coerceAtLeast(0)
            ensureOutputFlac(rate, ch, bits)

            // 每帧 float 缓冲：ALAC 帧长（采样/声道）* 声道
            val maxFrame = 4096
            val floatBuf = FloatArray(maxFrame * ch)
            val frameBytes = ByteArray(maxFrame * ch * 4 + 64) // MP4 里一帧 alac 的压缩数据
            val byteBuf = java.nio.ByteBuffer.wrap(frameBytes)

            if (startAt > 0) {
                try {
                    ex.seekTo(startAt * 1000L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    baseMs = (ex.sampleTime.coerceAtLeast(0) / 1000L).toInt()
                } catch (t: Throwable) { }
            }
            headAtBase = playedFrames()
            framesWritten = 0
            BugLog.log("pcm", "builtin ALAC $rate Hz ${ch}ch ${bits}bit dur=$durationMs")

            while (!released) {
                watchOutput()
                if (!scrubbing && jog != null) { jog?.close(); jog = null }
                if (scrubbing) { jogStep(); continue }

                val seek = pendingSeek
                if (seek >= 0) {
                    pendingSeek = -1
                    try {
                        ex.seekTo(seek * 1000L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                        baseMs = (ex.sampleTime.coerceAtLeast(0) / 1000L).toInt()
                        val us = usbSink
                        if (us != null) { us.pause(); us.flush(); headAtBase = us.framesPlayed; if (playing) us.resume() }
                        else if (aa != 0L) { AaOut.pause(aa); AaOut.flush(aa); headAtBase = AaOut.framesRead(aa); if (playing) AaOut.start(aa) }
                        else track?.let { t -> t.pause(); t.flush(); headAtBase = 0; if (playing) t.play() }
                        framesWritten = 0
                    } catch (t: Throwable) { }
                    continue
                }
                if (!playing) { Thread.sleep(10); continue }

                byteBuf.clear()
                val n = try { ex.readSampleData(byteBuf, 0) } catch (t: Throwable) { -1 }
                if (n < 0) {
                    // 读完：单曲循环则回到开头
                    if (loopProvider()) {
                        try { ex.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC) } catch (t: Throwable) { break }
                        ex.advance()
                        baseMs = 0
                        headAtBase = playedFrames()
                        framesWritten = 0
                        continue
                    }
                    break
                }
                // MP4 里的 ALAC 帧前面带 4 字节大端长度前缀，去掉后才是裸帧
                var off = 0
                var len = n
                if (n >= 4) {
                    val l = ((frameBytes[0].toInt() and 0xFF) shl 24) or
                        ((frameBytes[1].toInt() and 0xFF) shl 16) or
                        ((frameBytes[2].toInt() and 0xFF) shl 8) or
                        (frameBytes[3].toInt() and 0xFF)
                    if (l > 0 && l <= n - 4) { off = 4; len = l }
                }
                val got = BuiltinDecoder.decodeAlacFrame(h, frameBytes.copyOfRange(off, off + len), len, floatBuf)
                ex.advance()
                if (got <= 0) continue
                val floats = got * ch
                val bytes = floats * 4
                if (floatBytes.size < bytes) floatBytes = ByteArray(bytes)
                val fb = java.nio.ByteBuffer.wrap(floatBytes)
                fb.order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer().put(floatBuf, 0, floats)
                writeConverted(floatBytes, bytes, PcmFormat.ENC_FLOAT, ch)
            }
            if (!released) drainAndFinish()
        } finally {
            BuiltinDecoder.close(h)
        }
    }

    /** 内置解码 float→byte 的中转缓冲 */
    private var floatBytes = ByteArray(0)

    /**
     * 输出看门狗。
     *
     * 解码线程一直在写，但输出端"已播帧数"三秒不动，基本只有一种可能：
     * UAC 端点被系统挂起了（后台冻结 / 驱动休眠）。此时只弹提示没有意义，
     * 这里轻推一下端点——pause/resume 会重新触发 URB 提交，多数情况下电流声一过就恢复。
     *
     * 刻意不在这里重建输出：重建要重新协商采样率，可能把好不容易拿到的独占弄丢；
     * 真到那一步交给上层（Player 的 onFail / 用户重新切歌）更可控。
     */
    private fun watchOutput() {
        if (!playing || released) return
        val now = SystemClock.uptimeMillis()
        if (now - lastWatchAt < 500L) return
        lastWatchAt = now

        val f = playedFrames()
        if (f != lastFramesSeen) {
            lastFramesSeen = f
            lastFramesAt = now
            return
        }
        if (lastFramesAt == 0L) {
            lastFramesAt = now
            return
        }
        if (now - lastFramesAt < 3000L) return
        if (now - nudgedAt < 10_000L) return
        nudgedAt = now
        BugLog.log("watchdog", "output stalled ${now - lastFramesAt}ms, nudge")
        try {
            usbSink?.pause()
            Thread.sleep(8)
            usbSink?.resume()
        } catch (t: Throwable) {
            BugLog.log("watchdog", "nudge failed: ${t.message}")
        }
    }

    /** 取出提前备好的下一首；放太久（直链会过期）就当没有 */
    private fun takeArmed(): NextTrack? {
        val n = armed ?: return null
        armed = null
        if (SystemClock.elapsedRealtime() - n.at > 8 * 60_000L) {
            BugLog.log("gapless", "armed expired, drop")
            return null
        }
        return n
    }

    /**
     * 为 mp3/aac 换源：重建解码器，但**输出流不动**。
     *
     * 和 FLAC 那条路不同，这里没法做到"零间隙"——MediaCodec 必须重开，
     * 但重开只需几十毫秒（不解码器重建输出、不重新协商 USB 采样率），
     * 比原来"整条链路重建 + 重新请求"的 200~500ms 好一个量级。
     *
     * 返回 null 表示换不了（格式不一致 / 打开失败），由上层走常规 prepare。
     */
    /**
     * 本地 content:// 必须用 Context + Uri 重载，字符串重载只能吃路径 / http。
     * 纯本地模式扫出来的文件都是 SAF 的 document Uri，两处解封装都走这里。
     */
    private fun MediaExtractor.setSource(url: String, headers: Map<String, String>) {
        if (url.startsWith("content:", true)) {
            setDataSource(com.skeuo.music.App.ctx, android.net.Uri.parse(url), headers)
        } else {
            setDataSource(url, headers)
        }
    }

    private fun switchMediaSource(nx: NextTrack): Pair<MediaExtractor, MediaCodec>? {
        var e: MediaExtractor? = null
        var d: MediaCodec? = null
        return try {
            e = MediaExtractor()
            e.setSource(nx.url, nx.headers)
            var idx = -1
            var f: MediaFormat? = null
            for (i in 0 until e.trackCount) {
                val m = e.getTrackFormat(i)
                val mime = m.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) { idx = i; f = m; break }
            }
            if (idx < 0 || f == null) {
                e.release()
                return null
            }
            e.selectTrack(idx)
            val sr = if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) f.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44100
            val chn = if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) f.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
            // 采样率/声道必须与当前输出一致，否则输出端要重协商，"无缝"无从谈起
            if (sr != sampleRate || chn != srcCh) {
                BugLog.log("gapless", "mime format mismatch $sr/$chn vs $sampleRate/$srcCh")
                e.release()
                return null
            }
            val mime = f.getString(MediaFormat.KEY_MIME) ?: run {
                e.release()
                return null
            }
            d = MediaCodec.createDecoderByType(mime)
            try {
                try {
                    f.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_FLOAT)
                    d.configure(f, null, null, 0)
                } catch (t: Throwable) {
                    try {
                        f.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                    } catch (x: Throwable) {
                    }
                    d.configure(f, null, null, 0)
                }
                d.start()
            } catch (t: Throwable) {
                BugLog.log("gapless", "codec reopen failed: ${t.message}")
                try { d.release() } catch (x: Throwable) { }
                e.release()
                return null
            }
            durationMs = if (f.containsKey(MediaFormat.KEY_DURATION))
                (f.getLong(MediaFormat.KEY_DURATION) / 1000L).toInt() else 0
            e to d
        } catch (t: Throwable) {
            BugLog.log("gapless", "switch fail: ${t.message}")
            try { d?.release() } catch (x: Throwable) { }
            try { e?.release() } catch (x: Throwable) { }
            null
        }
    }

    /** FLAC 的输出通道：位深能对上就直接用（源 24bit + UAC 的 S24_3 = 零转换） */
    private fun ensureOutputFlac(sr: Int, ch: Int, bits: Int) {
        // FLAC 支持 1~8 声道，直出时按源声道数走：5.1 源不再被压成前两声道
        outCh = ch.coerceIn(1, 8)
        val preferHigh = bits > 16
        // 接管同一块声卡前先等旧引擎收尾（只在后台解码线程等，最多 600ms）
        if (exclusive && (usbOpener != null || AaOut.available)) awaitPendingClose()

        if (exclusive && usbOpener != null) {
            val sink = try { usbOpener(sr, outCh, preferHigh) } catch (t: Throwable) { null }
            if (sink != null) {
                usbSink = sink
                outCh = sink.channels.coerceIn(1, 8)
                outEnc = sink.enc
                outBytes = PcmFormat.bytesOf(outEnc)
                outFrame = outCh * outBytes
                try { sink.start() } catch (t: Throwable) { }
                // UAC 直出时系统里没有任何活跃音频流，进后台会被冻结：
                // 由引擎自己持有占位流（keepMine），hardStop 才能把它收掉
                if (playing) startKeep()
                BugLog.log("flac", "output=UAC $sr Hz ${outCh}ch ${outBytes * 8}bit src=$bits")
                postReady(true, true)
                return
            }
            BugLog.log("flac", "UAC unavailable, fallback")
        }

        if (exclusive && AaOut.available) {
            // AAudio 只有 I16 / F32：24bit 源走 float 才不丢精度
            val h = openExclusive(sr, outCh, preferFloat = preferHigh)
            if (h != 0L) {
                aa = h
                outEnc = if (AaOut.isFloat(h) == 1) PcmFormat.ENC_FLOAT else PcmFormat.ENC_16
                outBytes = PcmFormat.bytesOf(outEnc)
                val realCh = try { AaOut.channels(h) } catch (t: Throwable) { outCh }
                outCh = realCh.coerceIn(1, 8)
                outFrame = outCh * outBytes
                aaExclusive = true
                try { AaOut.start(h) } catch (t: Throwable) { }
                BugLog.log("flac", "output=AAudio $sr Hz ${outCh}ch ${outBytes * 8}bit src=$bits")
                postReady(true)
                return
            }
            BugLog.log("flac", "AAudio unavailable, fallback")
        }

        BugLog.log("flac", "output=AudioTrack $sr Hz ${outCh}ch float=$preferHigh")
        openTrack(sr, outCh, preferHigh)
    }

    /* ---------------- 解码循环 ---------------- */

    private fun loop() {
        var ex: MediaExtractor? = null
        var c: MediaCodec? = null
        try {
            // FLAC 自己解：平台解码器默认吐 16bit，24bit 音源在解码这一步就被砍掉低 8 位，
            // 后面 UAC 开再高也只是补零。这里绕开 MediaCodec，样本保持原位深。
            val looksFlac = flacHint || url.substringBefore('?').endsWith(".flac", true)
            val flac = if (looksFlac) FlacSource.open(url, headers, cacheKey) else null
            if (flac != null) {
                try {
                    decodeFlac(flac)
                } finally {
                    flac.close()
                }
                return
            }

            ex = MediaExtractor()
            ex.setSource(url, headers)
            var idx = -1
            var fmt: MediaFormat? = null
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) { idx = i; fmt = f; break }
            }
            if (idx < 0 || fmt == null) return fail(App.ctx.getString(R.string.player_no_audio_track))
            ex.selectTrack(idx)
            extractor = ex

            durationMs = if (fmt.containsKey(MediaFormat.KEY_DURATION))
                (fmt.getLong(MediaFormat.KEY_DURATION) / 1000L).toInt() else 0
            sampleRate = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE))
                fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44100
            srcCh = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT))
                fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
            BugLog.log("pcm", "track dur=$durationMs rate=$sampleRate ch=$srcCh mime=" +
                (fmt.getString(MediaFormat.KEY_MIME) ?: "?"))

            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: return fail(App.ctx.getString(R.string.player_unknown_codec))

            // 内置解码器优先（当前仅 ALAC）。
            //
            // 不能再靠 createDecoderByType 是否抛异常来判断系统能不能解：
            // 部分 ROM（实测魅族 20 / Android 16）注册了 audio/alac，创建成功且
            // configure 也成功，但 codec 是坏的——start 之后立刻进入 Released，
            // 第一次 queueInputBuffer 就抛 IllegalStateException，MediaPlayer 同样 -38。
            // 这类 mime 一律直接走内置解码器（Apple ALACDecoder，已验证），
            // 彻底绕开损坏的系统实现。只影响 audio/alac，mp3/aac/flac 的成熟路径不动。
            if (BuiltinDecoder.available && BuiltinDecoder.supportsMime(mime)) {
                BugLog.log("pcm", "builtin preferred for $mime (skip system codec)")
                decodeBuiltin(ex, fmt, mime, startAtMs)
                return
            }

            c = try {
                MediaCodec.createDecoderByType(mime)
            } catch (t: Throwable) {
                null
            }
            if (c == null) return fail(App.ctx.getString(R.string.player_no_decoder, mime))
            codec = c
            // 关键：向解码器要**浮点 PCM**。
            //
            // 平台解码器（尤其 FLAC）默认吐 16bit：24bit 音源在这里就被砍掉低 8 位，
            // 后面 UAC 就算开成 S24_3 / S32，也只是把 16bit 补零抬回去，救不回来。
            // 这正是设置页里"重采样 24 bit → 16 bit"的来源。
            //
            // 不认这个键的解码器会在 configure 抛异常，退回去按默认（16bit）配一次，
            // 最坏等于原行为，不会因为这一行放不出声。
            try {
                fmt.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_FLOAT)
                c.configure(fmt, null, null, 0)
                BugLog.log("pcm", "decoder asked for float pcm")
            } catch (t: Throwable) {
                BugLog.log("pcm", "float pcm rejected (${t.message}), fallback 16bit")
                try {
                    fmt.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                } catch (e: Throwable) { }
                c.configure(fmt, null, null, 0)
            }
            c.start()

            if (startAtMs > 0) {
                ex.seekTo(startAtMs * 1000L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                baseMs = (ex.sampleTime.coerceAtLeast(0) / 1000L).toInt()
            }

            decodeLoop(ex, c)
        } catch (t: Throwable) {
            if (!released) fail(t.message ?: App.ctx.getString(R.string.player_decode_failed))
        } finally {
            try { c?.stop() } catch (t: Throwable) { }
            try { c?.release() } catch (t: Throwable) { }
            try { ex?.release() } catch (t: Throwable) { }
            if (codec === c) codec = null
            if (extractor === ex) extractor = null
            jog?.close()
            jog = null
            // 统一由 pcm-teardown 在确认旧解码线程已退出后 closeSink；
            // 自然播完 / 异常退出也提交收尾，release 已提交过则不会重复。
            scheduleTeardown(thread)
        }
    }

    private fun decodeLoop(ex: MediaExtractor, c: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false
        var ready = false

        while (!released) {
            watchOutput()
            // 每轮重新取一次：换源时 ex/c 会被替换，靠局部 val 才能拿到新对象
            val ext = extractor ?: break
            val dec = codec ?: break
            // 擦洗结束：走带解码器由解码线程自己关（跨线程 release 会崩）
            if (!scrubbing && jog != null) {
                jog?.close()
                jog = null
            }
            // 擦洗中：喂真实音乐的走带声，不解码原流、不改位置
            if (scrubbing) {
                jogStep()
                continue
            }

            val seek = pendingSeek
            if (seek >= 0) {
                pendingSeek = -1
                try {
                    ext.seekTo(seek * 1000L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    dec.flush()
                    baseMs = (ext.sampleTime.coerceAtLeast(0) / 1000L).toInt()
                    BugLog.log("pcm", "seek -> $seek (sync base=$baseMs paused=${!playing})")
                    val us = usbSink
                    if (us != null) {
                        try {
                            us.pause()
                            us.flush()
                            headAtBase = us.framesPlayed
                            if (playing) us.resume()
                        } catch (t: Throwable) { }
                    } else if (aa != 0L) {
                        AaOut.pause(aa)
                        AaOut.flush(aa)
                        headAtBase = AaOut.framesRead(aa)
                        if (playing) AaOut.start(aa)
                    } else {
                        track?.let { t ->
                            t.pause()
                            t.flush()
                            headAtBase = 0
                            if (playing) t.play()
                        }
                    }
                    framesWritten = 0
                    inputDone = false
                    outputDone = false
                    finishing = false
                } catch (t: Throwable) {
                    // 忽略单次 seek 失败
                }
            }

            // 暂停时不喂数据，别把缓冲塞满。空转间隔取 10ms：
            // 恢复播放时最多多等一个间隔，40ms 会被听成"先顿一下"。
            if (!playing && !released) {
                Thread.sleep(10)
                continue
            }

            if (!inputDone) {
                val inIdx = dec.dequeueInputBuffer(10_000)
                if (inIdx >= 0) {
                    val buf = dec.getInputBuffer(inIdx)
                    val size = if (buf == null) -1 else ext.readSampleData(buf, 0)
                    if (size < 0) {
                        dec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        val pts = ext.sampleTime
                        dec.queueInputBuffer(inIdx, 0, size, pts, 0)
                        ext.advance()
                    }
                }
            }

            val outIdx = dec.dequeueOutputBuffer(info, 10_000)
            when {
                outIdx >= 0 -> {
                    if (info.size > 0) {
                        if (!ready) {
                            ready = true
                            ensureOutput(dec.outputFormat)
                        }
                        val buf = dec.getOutputBuffer(outIdx)
                        if (buf != null && (track != null || aa != 0L || usbSink != null)) {
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            writePcm(buf, info.size)
                        }
                    }
                    dec.releaseOutputBuffer(outIdx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                }
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (!ready) {
                        ready = true
                        ensureOutput(dec.outputFormat)
                    } else if (!sameFormat(dec.outputFormat)) {
                        // 解码器中途换了格式（少见但存在）：必须重建输出，否则字节被错位解读
                        val nowMs = positionMs
                        closeSink()
                        framesWritten = 0
                        headAtBase = 0
                        baseMs = nowMs
                        ensureOutput(dec.outputFormat)
                    }
                }
            }

            if (outputDone) {
                if (loopProvider() && rewind(ext, dec)) {
                    // 单曲循环：原地回到开头，不重新请求直链，几乎没有间隙
                    inputDone = false
                    outputDone = false
                    baseMs = 0
                    headAtBase = playedFrames()
                    framesWritten = 0
                    finishing = false
                    continue
                }
                // mp3/aac 的无缝：重建解码器，输出流保持不动
                val nx = takeArmed()
                if (nx != null && !nx.flac) {
                    val sw = switchMediaSource(nx)
                    if (sw != null) {
                        try { dec.stop() } catch (t: Throwable) { }
                        try { dec.release() } catch (t: Throwable) { }
                        try { ext.release() } catch (t: Throwable) { }
                        // 只更新字段：循环头每轮从字段取，局部 ex/c 已完成使命
                        extractor = sw.first
                        codec = sw.second
                        inputDone = false
                        outputDone = false
                        finishing = false
                        baseMs = 0
                        headAtBase = playedFrames()
                        framesWritten = 0
                        frozenMs = -1
                        BugLog.log("gapless", "mime switch ${nx.songId}")
                        val id = nx.songId
                        postMain { onSwitch(id) }
                        continue
                    }
                }
                break
            }
        }

        if (!released) drainAndFinish()
    }

    /**
     * 回到开头。网络流的 seekTo 可能失败（尤其是在线 FLAC），
     * 所以这里校验一下 sampleTime；失败就让上层走 replay（重开 extractor）。
     */
    private fun rewind(ex: MediaExtractor, c: MediaCodec): Boolean {
        return try {
            ex.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            c.flush()
            val t = ex.sampleTime
            t in 0L..2_000_000L
        } catch (t: Throwable) {
            false
        }
    }

    /** 输出格式是否仍与当前一致（采样率 / 声道 / PCM 编码都要比） */
    private fun sameFormat(fmt: MediaFormat): Boolean {
        val sr = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else sampleRate
        val ch = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else srcCh
        var enc = AudioFormat.ENCODING_PCM_16BIT
        if (fmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
            try { enc = fmt.getInteger(MediaFormat.KEY_PCM_ENCODING) } catch (t: Throwable) { }
        }
        return sr == sampleRate && ch == srcCh && PcmFormat.normalize(enc) == srcEnc
    }

    /** 先试 AAudio 独占，拿不到独占就退 AudioTrack */
    private fun ensureOutput(fmt: MediaFormat) {
        if (track != null || aa != 0L) return
        val sr = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else sampleRate
        val ch = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else srcCh
        var enc = AudioFormat.ENCODING_PCM_16BIT
        if (fmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
            try { enc = fmt.getInteger(MediaFormat.KEY_PCM_ENCODING) } catch (t: Throwable) { }
        }
        srcEnc = PcmFormat.normalize(enc)
        srcBytes = PcmFormat.bytesOf(srcEnc)
        srcBits = PcmFormat.bitsOf(srcEnc)
        srcCh = ch
        sampleRate = sr

        // 高于 16bit 的源优先高精度输出，避免精度被截断（也避开 24bit packed 无法直送的问题）
        val preferHigh = srcEnc == AudioFormat.ENCODING_PCM_FLOAT || srcBits > 16
        val preferFloat = preferHigh
        outCh = ch.coerceIn(1, 2)
        // 接管同一块声卡 / AAudio 前先等旧引擎收尾（只在后台解码线程等，最多 600ms）
        if (exclusive && (usbOpener != null || AaOut.available)) awaitPendingClose()

        // ① UAC 真独占（接管 USB 接口，绕开系统音频栈）
        if (exclusive && usbOpener != null) {
            val sink = try { usbOpener(sr, outCh, preferHigh) } catch (t: Throwable) { null }
            if (sink != null) {
                usbSink = sink
                outCh = sink.channels.coerceIn(1, 8)
                outEnc = sink.enc
                outBytes = PcmFormat.bytesOf(outEnc)
                outFrame = outCh * outBytes
                try { sink.start() } catch (t: Throwable) { }
                // UAC 直出时系统里没有任何活跃音频流，进后台会被冻结：
                // 由引擎自己持有占位流（keepMine），hardStop 才能把它收掉
                if (playing) startKeep()
                BugLog.log("pcm", "output=UAC $sr Hz ${outCh}ch ${outBytes * 8}bit")
                postReady(true, true)
                return
            }
            BugLog.log("pcm", "UAC unavailable, fallback")
        }

        // ② AAudio 独占
        if (exclusive && AaOut.available) {
            val h = openExclusive(sr, outCh, preferFloat)
            if (h != 0L) {
                aa = h
                outEnc = if (AaOut.isFloat(h) == 1) PcmFormat.ENC_FLOAT else PcmFormat.ENC_16
                outBytes = PcmFormat.bytesOf(outEnc)
                val realCh = try { AaOut.channels(h) } catch (t: Throwable) { outCh }
                outCh = realCh.coerceIn(1, 8)
                outFrame = outCh * outBytes
                aaExclusive = true
                try { AaOut.start(h) } catch (t: Throwable) { }
                BugLog.log("pcm", "output=AAudio $sr Hz ${outCh}ch ${outBytes * 8}bit")
                postReady(true)
                return
            }
            BugLog.log("pcm", "AAudio exclusive unavailable, fallback")
        }

        // ---- AudioTrack 退路 ----
        Log.i("SkeuoPcm", "exclusive unavailable: sr=$sr ch=$outCh float=$preferFloat usb=${usb?.id ?: -1}")
        BugLog.log("pcm", "output=AudioTrack $sr Hz ${outCh}ch float=$preferFloat")
        openTrack(sr, outCh, preferFloat)
    }

    /** 声道数 → AudioTrack 掩码；没有标准布局的声道数返回 0（由调用方下混） */
    private fun trackMask(ch: Int): Int = when (ch) {
        1 -> AudioFormat.CHANNEL_OUT_MONO
        2 -> AudioFormat.CHANNEL_OUT_STEREO
        4 -> AudioFormat.CHANNEL_OUT_QUAD
        6 -> AudioFormat.CHANNEL_OUT_5POINT1
        8 -> AudioFormat.CHANNEL_OUT_7POINT1_SURROUND
        else -> 0
    }

    private fun openTrack(sr: Int, chIn: Int, preferFloat: Boolean) {
        var ch = chIn
        var isFloat = preferFloat
        var enc = if (isFloat) AudioFormat.ENCODING_PCM_FLOAT else AudioFormat.ENCODING_PCM_16BIT
        var mask = trackMask(ch)
        // 3/5/7 声道没有对应的标准输出布局，先按立体声下混，避免"声道数 6 + 掩码立体声"错位
        if (mask == 0) {
            ch = 2
            mask = AudioFormat.CHANNEL_OUT_STEREO
        }
        var minBuf = try { AudioTrack.getMinBufferSize(sr, mask, enc) } catch (t: Throwable) { -1 }
        if (minBuf <= 0 && isFloat) {
            // 个别机型不认 float，退回 16bit
            isFloat = false
            enc = AudioFormat.ENCODING_PCM_16BIT
            minBuf = try { AudioTrack.getMinBufferSize(sr, mask, enc) } catch (t: Throwable) { -1 }
        }
        if (minBuf <= 0) {
            // 声道也不认（比如单声道），最后退回立体声 16bit
            mask = AudioFormat.CHANNEL_OUT_STEREO
            ch = 2
            enc = AudioFormat.ENCODING_PCM_16BIT
            isFloat = false
            minBuf = try { AudioTrack.getMinBufferSize(sr, mask, enc) } catch (t: Throwable) { 4096 }
        }
        val bufSize = (minBuf.coerceAtLeast(4096) * 4)
        // 帧数 = 字节数 / (声道 × 每样本字节)
        bufferFrames = (bufSize / (ch * if (isFloat) 4 else 2)).coerceAtLeast(0)

        var t = buildTrack(sr, ch, mask, enc, bufSize)
        if (t == null || t.state != AudioTrack.STATE_INITIALIZED) {
            // 建都建不起来：退回立体声 16bit 再试一次
            try { t?.release() } catch (e: Throwable) { }
            mask = AudioFormat.CHANNEL_OUT_STEREO
            ch = 2
            enc = AudioFormat.ENCODING_PCM_16BIT
            isFloat = false
            t = buildTrack(sr, ch, mask, enc, bufSize.coerceAtLeast(4096 * 4))
        }
        outCh = ch
        outEnc = if (isFloat) PcmFormat.ENC_FLOAT else PcmFormat.ENC_16
        outBytes = PcmFormat.bytesOf(outEnc)
        outFrame = outCh * outBytes
        track = t
        t?.play()
        // float 能建 ≠ 能写。见 probeWritable 的说明：写不进去就当场降级，
        // 别等到解码线程里才发现（那时候这一帧已经丢了，只会报"输出中断"）。
        if (t != null && isFloat && !probeWritable(t, outFrame)) {
            BugLog.log("pcm", "float track not writable -> downgrade to 16bit")
            try { t.release() } catch (e: Throwable) { }
            enc = AudioFormat.ENCODING_PCM_16BIT
            isFloat = false
            outEnc = PcmFormat.ENC_16
            outBytes = PcmFormat.bytesOf(outEnc)
            outFrame = outCh * outBytes
            bufferFrames = (bufSize / (outCh * outBytes)).coerceAtLeast(0)
            t = buildTrack(sr, outCh, mask, enc, bufSize)
            track = t
            t?.play()
        }
        // 到这里还拿不到 track 就没必要往下走了：writeOut 里 `track ?: return`
        // 会让它安静地"播完"一整首无声的歌。抛出去让上层回退。
        if (t == null) error(App.ctx.getString(R.string.player_audiotrack_create_failed))
        postReady(false)
    }

    private fun buildTrack(sr: Int, ch: Int, mask: Int, enc: Int, bufSize: Int): AudioTrack? {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(enc)
            .setSampleRate(sr)
            .setChannelMask(mask)
            .build()
        return try {
            AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufSize.coerceAtLeast(4096))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
                .apply { if (usb != null) try { setPreferredDevice(usb) } catch (e: Throwable) { } }
        } catch (t: Throwable) {
            BugLog.log("pcm", "track build fail: ${t.message}")
            null
        }
    }

    /**
     * 这块 track 到底写不写得进去。
     *
     * 有些 ROM（日志里那台魅族 / Android 16 就是）对 ENCODING_PCM_FLOAT 的态度是
     * **"建得起来、写不进去"**：`getMinBufferSize` 给正常值、`Builder.build()` 不抛、
     * `getState()` 也是 INITIALIZED，只有 `write()` 无条件返回负值。
     * 于是 24bit 的 FLAC 一上来就 `written=0` 直接报"输出中断"，重试多少次都一样。
     *
     * 所以这里在正式写音频之前先写一撮静音探一下：写不进去就当场降级到 16bit。
     * 探的那 16 帧（0.36ms @44.1k）在最开头，既听不见也不影响任何计数。
     */
    private fun probeWritable(t: AudioTrack, frameBytes: Int): Boolean {
        if (frameBytes <= 0) return false
        return try {
            val probe = ByteArray(frameBytes * 16)
            val n = t.write(probe, 0, probe.size, AudioTrack.WRITE_NON_BLOCKING)
            n >= 0
        } catch (e: Throwable) {
            false
        }
    }

    /**
     * 尽量拿到真独占。
     *
     * AAudio 的独占（MMAP）只存在于 LOW_LATENCY 性能模式下，且要求采样率与设备当前一致；
     * 所以这里按「float→I16」「指定 USB→默认设备」逐个尝试，只有回读 sharing == EXCLUSIVE
     * 且设备/采样率都对得上才采用，否则关掉继续试，最后交给 AudioTrack。
     */
    private fun openExclusive(sr: Int, chIn: Int, preferFloat: Boolean): Long {
        data class Cfg(val isFloat: Boolean, val dev: Int, val ch: Int)

        // 单声道设备在 MMAP 独占下常常不被接受，再试一次立体声
        val chList = if (chIn == 1) intArrayOf(1, 2) else intArrayOf(chIn)

        val cfgs = ArrayList<Cfg>(8)
        if (usb != null) {
            for (c in chList) {
                cfgs.add(Cfg(preferFloat, usb.id, c))
                if (preferFloat) cfgs.add(Cfg(false, usb.id, c))
            }
        }
        for (c in chList) {
            cfgs.add(Cfg(preferFloat, 0, c))
            if (preferFloat) cfgs.add(Cfg(false, 0, c))
        }

        for (cfg in cfgs) {
            val h = try { AaOut.open(cfg.dev, sr, cfg.ch, cfg.isFloat, 0) } catch (t: Throwable) { 0L }
            if (h == 0L) continue
            val share = try { AaOut.sharing(h) } catch (t: Throwable) { -1 }
            val rate = try { AaOut.sampleRate(h) } catch (t: Throwable) { 0 }
            val dev = try { AaOut.deviceId(h) } catch (t: Throwable) { 0 }
            // 采样率被改 → 音调会变，不能用
            val rateOk = rate == sr
            // 指定了 USB 却落到别的设备 → 不是我们要的独占
            val devOk = usb == null || cfg.dev == 0 || dev == 0 || dev == usb.id
            if (share == 0 && rateOk && devOk) return h
            try { AaOut.close(h) } catch (t: Throwable) { }
        }
        return 0L
    }

    private fun postReady(ex: Boolean, uac: Boolean = false) {
        // 报**输出链路**的位深（DAC 实际收到的），不是音源位深：
        // 设置页要和 sourceInfo 对比才能看出有没有降位；音源规格另有 sourceInfo。
        val bits = outBytes * 8
        val rate = sampleRate
        val chn = outCh
        val enc = if (outEnc == PcmFormat.ENC_FLOAT) AudioFormat.ENCODING_PCM_FLOAT
        else AudioFormat.ENCODING_PCM_16BIT
        postMain { onReady(rate, chn, bits, enc, ex, uac) }
    }

    /* ---------------- 格式转换 ---------------- */

    private fun writePcm(buf: ByteBuffer, size: Int) {
        if (srcBuf.size < size) srcBuf = ByteArray(size)
        buf.get(srcBuf, 0, size)
        writeConverted(srcBuf, size, srcEnc, srcCh)
    }

    /**
     * 当前该用的软件增益。
     *
     * **只有 UAC 直出才需要**：那条通道绕开了 AudioFlinger，系统音量对它完全不起作用，
     * 只能自己衰减 PCM。AAudio / AudioTrack / MediaPlayer 都还在系统音频栈里，
     * 音量交给系统（同时再叠一层软件衰减会让两边互相打架，音量条拉不满）。
     *
     * 每次转换都重新读 [Prefs.usbVolume]，所以拖音量条**即时生效**，不用重建输出。
     */
    // 只在档位真的变了的时候重算 pow，别每个 buffer 都算一遍
    private var gainPermille = -1
    private var gainCache = 1f

    private fun outGain(): Float {
        if (usbSink == null) return 1f
        val v = Prefs.usbVolume
        if (v != gainPermille) {
            gainPermille = v
            gainCache = PcmFormat.gainOf(v)
        }
        return gainCache
    }

    /** 任意源格式 → 当前输出格式 → 送出（擦洗音也走这条路） */
    private fun writeConverted(src: ByteArray, size: Int, inEnc: Int, inCh: Int) {
        val need = PcmFormat.convertedSize(size, inEnc, inCh, outEnc, outCh)
        if (need <= 0) return
        if (convBuf.size < need) convBuf = ByteArray(need)
        val len = PcmFormat.convert(src, size, inEnc, inCh, outEnc, outCh, convBuf, outGain())
        if (len <= 0) return
        writeOut(convBuf, len)
    }

    /**
     * 擦洗：把真实音乐按走带速度放出来。
     *
     * 第一次调用时才去开解码器（这段要连网、探测格式，几百毫秒），所以绝不能放在
     * 手势回调里做——这里已经是解码线程。
     */
    private fun jogStep() {
        val sr = if (sampleRate > 0) sampleRate else 44100
        if (usbSink == null && aa == 0L && track == null) {
            // 输出还没建好：等它，别急着开第二条连接
            Thread.sleep(8)
            return
        }
        if (jog == null && !jogFailed) {
            val r = JogReader(url, headers, sr, scrubMs)
            if (r.prepare()) {
                jog = r
            } else {
                r.close()
                jogFailed = true
                BugLog.log("pcm", "擦洗解码器打不开，退回表面噪声")
            }
        }
        if (jogFailed) {
            pumpCrackle(sr)
            return
        }
        val r = jog ?: return

        val frames = (sr / 100).coerceIn(64, 2048)          // 10ms
        if (jogS16.size < frames * 2) jogS16 = ShortArray(frames * 2)
        r.render(jogS16, frames, jogRate)

        val bytes = frames * 4
        if (jogBytes.size < bytes) jogBytes = ByteArray(bytes)
        var i = 0
        while (i < frames) {
            val l = jogS16[i * 2].toInt()
            val rr = jogS16[i * 2 + 1].toInt()
            jogBytes[i * 4] = (l and 0xFF).toByte()
            jogBytes[i * 4 + 1] = ((l shr 8) and 0xFF).toByte()
            jogBytes[i * 4 + 2] = (rr and 0xFF).toByte()
            jogBytes[i * 4 + 3] = ((rr shr 8) and 0xFF).toByte()
            i++
        }
        writeConverted(jogBytes, bytes, PcmFormat.ENC_16, 2)
    }

    /** 走带器打不开时的兜底：合成一小段表面噪声 */
    private fun pumpCrackle(sr: Int) {
        val frames = (sr / 100).coerceIn(64, 2048)
        if (scratchS16.size < frames) scratchS16 = ShortArray(frames)
        synth.render(scratchS16, frames, scrubDegPerSec, sr)
        val bytes = frames * 2
        if (scratchBytes.size < bytes) scratchBytes = ByteArray(bytes)
        var i = 0
        while (i < frames) {
            val v = scratchS16[i].toInt()
            scratchBytes[i * 2] = (v and 0xFF).toByte()
            scratchBytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
            i++
        }
        writeConverted(scratchBytes, bytes, PcmFormat.ENC_16, 1)
    }

    private fun writeOut(buf: ByteArray, len: Int) {
        var off = 0
        val sink = usbSink
        if (sink != null) {
            var errors = 0
            var zeroSince = 0L
            while (off < len && !released) {
                if (!playing && !scrubbing) { zeroSince = 0L; Thread.sleep(10); continue }
                val n = try { sink.write(buf, off, len - off) } catch (e: Throwable) { -1 }
                if (n < 0) {
                    // 连续失败说明 USB 链路断了：抛出去让上层回退 MediaPlayer，别静音装死
                    if (++errors > 6) error(App.ctx.getString(R.string.player_usb_output_interrupted))
                    zeroSince = 0L
                    Thread.sleep(5)
                    continue
                }
                if (n == 0) {
                    zeroSince = stallSince(zeroSince)
                    Thread.sleep(2)
                    continue
                }
                zeroSince = 0L
                errors = 0
                off += n
                framesWritten += (n / outFrame).toLong()
            }
            return
        }
        if (aa != 0L) {
            var zeroSince = 0L
            while (off < len && !released) {
                // 暂停时别丢数据：等恢复后继续写（写超时会返回 0）
                if (!playing && !scrubbing) { zeroSince = 0L; Thread.sleep(10); continue }
                val n = try { AaOut.write(aa, buf, off, len - off) } catch (e: Throwable) { -1 }
                // 写入失败（设备被拔、流被系统回收）必须往上抛，让 Player 回退 MediaPlayer，
                // 否则会安静地播完一整首"无声"的歌。
                // 但如果此刻正好被暂停，超时是预期行为，等恢复后继续。
                if (n < 0) {
                    if (!playing) { zeroSince = 0L; Thread.sleep(10); continue }
                    error(App.ctx.getString(R.string.player_aaudio_output_interrupted))
                }
                if (n == 0) {
                    zeroSince = stallSince(zeroSince)
                    Thread.sleep(2)
                    continue
                }
                zeroSince = 0L
                off += n
                framesWritten += (n / outFrame).toLong()
            }
            return
        }
        val t = track ?: return
        var zeroSince = 0L
        while (off < len && !released) {
            if (!playing && !scrubbing) { zeroSince = 0L; Thread.sleep(10); continue }
            val n = try { t.write(buf, off, len - off) } catch (e: Throwable) { -1 }
            if (n < 0) {
                if (!playing) { zeroSince = 0L; Thread.sleep(10); continue }
                error(App.ctx.getString(R.string.player_audiotrack_output_interrupted))
            }
            if (n == 0) {
                zeroSince = stallSince(zeroSince)
                Thread.sleep(2)
                continue
            }
            zeroSince = 0L
            off += n
            framesWritten += (n / outFrame).toLong()
        }
    }

    /**
     * 输出端"活着但一个字节都不收"的看门狗。
     *
     * v5.8 的现场是 AudioTrack 建得起来、getState=INITIALIZED，write() 却永远
     * 返回 0：旧循环会无限 2ms 重试，进度冻结、onFail 永不触发，用户看到的是
     * "播放键亮着但没声音"。超过 3 秒没有进展就抛出去，让上层走回退链。
     */
    private fun stallSince(since: Long): Long {
        val now = SystemClock.uptimeMillis()
        if (since == 0L) return now
        if (now - since > 3000L) error(App.ctx.getString(R.string.player_output_stalled))
        return since
    }

    /** 等缓冲区播完再通知下一首，避免尾音被切 */
    private fun drainAndFinish() {
        if (track != null || aa != 0L || usbSink != null) {
            var guard = 0
            while (!released) {
                if (!playing) { Thread.sleep(40); continue }
                if (playedFrames() - headAtBase >= framesWritten - 2) break
                Thread.sleep(25)
                guard++
                if (guard > 1200) break   // 约 30 秒仍没播完：认为异常，收尾
            }
        }
        if (released || finishing) return
        finishing = true
        postMain { if (!released) onDone() }
    }

    private fun fail(msg: String) {
        // release 之后的写失败是预期行为（切歌/停止），不要回调上层触发"回退"
        if (released) return
        postMain { if (!released) onFail(msg) }
    }
}
