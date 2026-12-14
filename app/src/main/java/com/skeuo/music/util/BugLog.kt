package com.skeuo.music.util

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.skeuo.music.App
import com.skeuo.music.BuildConfig
import com.skeuo.music.R
import com.skeuo.music.player.KeepAlive
import com.skeuo.music.player.Player
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * 内置排障日志（仅 debug 版启用）。
 *
 * 手机用户拿不到 adb logcat，所以这里自己维护一份环形缓冲：
 *  · 关键事件（选流 / 输出通道 / seek / 暂停 / 校准）实时写入；
 *  · 录制期间每 500ms 采样一次播放位置与输出计数，专门抓"进度条跑飞、暂停不停"；
 *  · 日志写到 App 私有外部目录（不需要存储权限），并支持复制、分享、另存到任意目录。
 *
 * 释放版里 [log] 直接返回，不会有任何额外开销。
 */
object BugLog {

    private const val MAX_LINES = 6000
    private val lock = Any()
    private val ring = ArrayDeque<String>(MAX_LINES)
    private val fmt = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue() = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    }

    @Volatile
    var recording: Boolean = false
        private set

    private var file: File? = null
    private var out: BufferedWriter? = null
    private var linesWritten = 0
    private var lastFlush = 0L
    private var startedAt = 0L
    private var handler: Handler? = null

    /**
     * 采样跑在独立线程，而不是主线程 Handler：
     * 后台被冻结/限权时主线程会跟 USB 传输一起停摆，那样断流期间一条日志都采不到，
     * 只能靠空白反推。独立线程（配合原生线程仍在跑）能尽量把现场采下来。
     */
    private val samplerThread: HandlerThread by lazy {
        HandlerThread("skeuo-log").apply { start() }
    }

    private val sampler = object : Runnable {
        override fun run() {
            if (!recording) return
            try {
                log("state", snapshot())
            } catch (t: Throwable) {
                // 采样失败不能影响播放
            }
            handler?.postDelayed(this, 500L)
        }
    }

    val isDebugBuild: Boolean get() = BuildConfig.DEBUG

    /* ---------------- 写入 ---------------- */

    fun log(tag: String, msg: String) {
        if (!BuildConfig.DEBUG && !recording) return
        // 日志是排障工具，绝不能因为自身异常打断播放线程：
        // 时间格式化曾用共享 SimpleDateFormat，网络/解码/USB 并发时会抛
        // ArrayIndexOutOfBounds，异常会沿着解码线程冒泡。
        try {
            val line = buildString(96) {
                append(fmt.get()!!.format(Date()))
                append(' ')
                append('[').append(tag).append(']')
                append(' ')
                append(if (msg.length > 2000) msg.take(2000) + "…" else msg)
            }
            synchronized(lock) {
                if (ring.size >= MAX_LINES) ring.removeFirst()
                ring.addLast(line)
                val w = out ?: return
                try {
                    w.write(line)
                    w.newLine()
                    linesWritten++
                    val now = SystemClock.uptimeMillis()
                    if (now - lastFlush > 900L || linesWritten % 40 == 0) {
                        w.flush()
                        lastFlush = now
                    }
                } catch (t: Throwable) {
                    // 磁盘写满等异常：继续保留内存日志
                }
            }
        } catch (t: Throwable) {
            // 日志本身永不抛
        }
    }

    /** 用户打点：立刻记录一次完整状态，方便对比"正常/异常"两段 */
    fun mark() {
        log("mark", "==== 用户打点 ====")
        log("state", snapshot())
    }

    /* ---------------- 录制 ---------------- */

    fun start(ctx: Context): File? {
        if (recording) stop()
        synchronized(lock) { ring.clear() }
        val dir = try {
            ctx.getExternalFilesDir("logs") ?: File(ctx.filesDir, "logs")
        } catch (t: Throwable) {
            File(ctx.filesDir, "logs")
        }
        if (!dir.exists()) dir.mkdirs()
        // 日志文件也要有上限：每次录制新建一个文件，长期排障会堆到几十 MB。
        // 只保留最近约 8MB，旧的先删。
        try {
            val logs = dir.listFiles { f -> f.isFile && f.name.endsWith(".log") }
                ?.sortedBy { it.lastModified() } ?: emptyList()
            var total = logs.sumOf { it.length() }
            for (f in logs) {
                if (total <= 8L * 1024 * 1024) break
                val len = f.length()
                if (f.delete()) total -= len
            }
        } catch (t: Throwable) {
        }
        val name = "skeuo-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".log"
        val f = File(dir, name)
        return try {
            val w = BufferedWriter(OutputStreamWriter(FileOutputStream(f, true), "UTF-8"))
            synchronized(lock) {
                out = w
                file = f
                linesWritten = 0
                lastFlush = 0L
            }
            recording = true
            startedAt = System.currentTimeMillis()
            log("app", "==== 开始记录 ====")
            log("app", "设备 ${Build.MANUFACTURER} ${Build.MODEL} / Android ${Build.VERSION.RELEASE} " +
                "(SDK ${Build.VERSION.SDK_INT}) / ${Build.SUPPORTED_ABIS.joinToString()}")
            log("app", "版本 ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) " +
                "debug=${BuildConfig.DEBUG}")
            handler = Handler(samplerThread.looper).also { it.postDelayed(sampler, 250L) }
            f
        } catch (t: Throwable) {
            out = null
            file = null
            recording = false
            null
        }
    }

    fun stop() {
        if (!recording) return
        log("app", "==== 停止记录（${(System.currentTimeMillis() - startedAt) / 1000} 秒）====")
        recording = false
        handler?.removeCallbacks(sampler)
        handler = null
        synchronized(lock) {
            try { out?.flush() } catch (t: Throwable) { }
            try { out?.close() } catch (t: Throwable) { }
            out = null
        }
    }

    fun clear() {
        synchronized(lock) { ring.clear() }
        log("app", "==== 日志已清空 ====")
    }

    fun currentFile(): File? = file

    fun path(): String = try { file?.absolutePath ?: "" } catch (t: Throwable) { "" }

    /* ---------------- 导出 ---------------- */

    fun full(): String = synchronized(lock) { ring.joinToString("\n") }

    fun tail(n: Int): String = synchronized(lock) {
        if (ring.size <= n) ring.joinToString("\n")
        else ring.toList().subList(ring.size - n, ring.size).joinToString("\n")
    }

    fun lineCount(): Int = synchronized(lock) { ring.size }

    fun copy(ctx: Context): Int {
        // Binder/剪贴板对大文本有限制；只带最近 4000 行，足够定位问题
        val text = tail(4000)
        return try {
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("skeuo-log", text))
            text.length
        } catch (t: Throwable) {
            -1
        }
    }

    fun share(ctx: Context) {
        val text = tail(4000)
        val i = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, ctx.getString(R.string.util_buglog_share_subject))
            putExtra(Intent.EXTRA_TEXT, text)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            ctx.startActivity(
                Intent.createChooser(i, ctx.getString(R.string.util_buglog_share_title))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (t: Throwable) {
            Log.w("SkeuoBug", "share failed: ${t.message}")
        }
    }

    /** 系统文件选择器另存（不需要存储权限） */
    fun saveAs(activity: Activity) {
        val name = "skeuo-log-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".txt"
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "text/plain"
            putExtra(Intent.EXTRA_TITLE, name)
        }
        try {
            activity.startActivityForResult(i, REQ_SAVE)
        } catch (t: Throwable) {
            Log.w("SkeuoBug", "saveAs failed: ${t.message}")
        }
    }

    const val REQ_SAVE = 0x5E10

    fun writeTo(ctx: Context, uri: Uri): Boolean = try {
        ctx.contentResolver.openOutputStream(uri, "wt")?.use { os ->
            os.write(full().toByteArray(Charsets.UTF_8))
            os.flush()
        }
        true
    } catch (t: Throwable) {
        false
    }

    /* ---------------- 状态快照 ---------------- */

    private fun isScreenOn(): Boolean = try {
        val pm = App.ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        pm?.isInteractive != false
    } catch (t: Throwable) {
        true
    }

    /** true = 仍在被电池优化（国产 ROM 会据此冻结后台进程） */
    fun isBatteryRestricted(): Boolean = try {
        val pm = App.ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        pm != null && !pm.isIgnoringBatteryOptimizations(App.ctx.packageName)
    } catch (t: Throwable) {
        false
    }

    /** 一行紧凑的运行时状态，重点覆盖"位置来源"与"输出通道计数" */
    fun snapshot(): String {
        val sb = StringBuilder(512)
        sb.append("playing=").append(if (Player.playing) 1 else 0)
        // 后台断流排查三件套：是否前台 / 屏幕亮灭 / 是否加入电池优化白名单
        sb.append(" fg=").append(if (App.foreground) 1 else 0)
        sb.append(" screen=").append(if (isScreenOn()) 1 else 0)
        sb.append(" opt=").append(if (isBatteryRestricted()) 0 else 1)
        sb.append(" keep=").append(if (KeepAlive.active) 1 else 0)
        // 音量 / 系统是否认为有音乐在播 / 当前输出设备类型：
        // "MediaPlayer 在播但没声"时，这三项能区分音量、路由与播放器状态
        try {
            val am = App.ctx.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
            if (am != null) {
                sb.append(" vol=").append(am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC))
                sb.append('/').append(am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC))
                sb.append(" musicOn=").append(if (am.isMusicActive) 1 else 0)
                val types = am.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS)
                    .joinToString(",") { it.type.toString() }
                sb.append(" dev=").append(types)
            }
        } catch (t: Throwable) { }
        sb.append(" pos=").append(Player.position)
        sb.append(" dur=").append(Player.duration)
        sb.append(" backend=").append(Player.backendName)
        sb.append(" q=").append(Prefs.quality)
        sb.append(" bf=").append(if (Player.bitPerfect) 1 else 0)
        sb.append(" ex=").append(if (Player.exclusiveActive) 1 else 0)
        sb.append(" uac=").append(if (Player.uacActive) 1 else 0)
        val oi = Player.outputInfo
        if (oi != null) sb.append(" out=").append(oi.rateText).append('/').append(oi.bitsText)
        sb.append(" mode=").append(Player.mode)
        val st = Player.stream
        if (st != null) sb.append(" stream=").append(st.type).append('@').append(st.br)
        sb.append(" song=").append(Player.current()?.id ?: -1)
        sb.append(" | ").append(Player.debugStats())
        return sb.toString()
    }
}
