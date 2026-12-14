package com.skeuo.music.util

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.skeuo.music.App
import com.skeuo.music.R
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.math.roundToInt

/* ---------- 尺寸换算 ---------- */

fun Context.dp(v: Float): Int = (v * resources.displayMetrics.density).roundToInt()
fun Context.sp(v: Float): Float = v * resources.displayMetrics.scaledDensity

/**
 * 无 Context 时的换算（使用 Application 上下文）。
 *
 * 这里不做全局密度缓存：多屏/折叠屏与 Robolectric 的不同 qualifier 都会
 * 让 density 变化，缓存反而会画错尺寸；Resources 的取值本身只是一次字段读取。
 */
fun dp(v: Float): Int = (v * App.ctx.resources.displayMetrics.density).roundToInt()
fun sp(v: Float): Float = v * App.ctx.resources.displayMetrics.scaledDensity

/* ---------- 线程调度：不引入协程，纯 JDK 线程池 + Handler ---------- */

object Tasks {
    /** 一次提交的句柄：取消后不再回调 ok/fail；超时也会被标记为 cancelled */
    class Job {
        @Volatile
        var cancelled: Boolean = false

        private val lock = Any()
        private var settled = false

        fun cancel() {
            synchronized(lock) {
                cancelled = true
                settled = true
            }
        }

        val isCancelled: Boolean get() = cancelled

        /** 正常结果/异常回调的唯一抢占权；已取消或已结算返回 false */
        internal fun claim(): Boolean = synchronized(lock) {
            if (cancelled || settled) {
                false
            } else {
                settled = true
                true
            }
        }

        /** 超时抢占：仅当尚未被取消/结算时成功，并同步标记 cancelled */
        internal fun claimTimeout(): Boolean = synchronized(lock) {
            if (cancelled || settled) {
                false
            } else {
                cancelled = true
                settled = true
                true
            }
        }
    }

    private fun daemon(name: String) = ThreadFactory { r ->
        Thread(r, name).apply { isDaemon = true }
    }

    // 4 个线程时，歌词三通道 + 封面 + 列表很容易把池占满，起播取直链排在最后。
    // 6 个足够覆盖前台请求，又不至于让弱网下的并发请求失控。
    // 全部用 daemon 线程，避免后台任务拖住 JVM / 测试进程退出。
    private val pool = Executors.newFixedThreadPool(6, daemon("skeuo-task"))
    private val timer: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor(daemon("skeuo-task-timeout"))
    private val main = Handler(Looper.getMainLooper())

    /** 尚未回调/结束的任务，供 cancelAll 使用 */
    private val active: MutableSet<Job> = ConcurrentHashMap.newKeySet()

    fun main(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    fun io(block: () -> Unit) {
        pool.execute(block)
    }

    /**
     * 在后台池执行 [work]，结果/异常切回主线程回调。
     *
     * - [timeoutMs] > 0 时由单线程 daemon 定时器计时；到时任务若仍未结算，标记
     *   `cancelled` 并在主线程回调 `fail(TimeoutException("任务超时"))`，之后 work 的结果丢弃。
     * - 调用 [Job.cancel] 后 ok/fail 都不再回调（即使回调已在主线程排队）。
     * - 正常完成与超时通过 [Job] 内部锁二选一，保证 ok/fail 最多回调一次。
     */
    fun <T> submit(
        timeoutMs: Long = 0L,
        work: () -> T,
        ok: (T) -> Unit,
        fail: ((Throwable) -> Unit)? = null
    ): Job {
        val job = Job()
        active.add(job)
        val timeoutTask: ScheduledFuture<*>? = if (timeoutMs > 0L) {
            timer.schedule({
                if (job.claimTimeout()) {
                    active.remove(job)
                    main.post { fail?.invoke(TimeoutException(App.ctx.getString(R.string.util_task_timeout))) }
                }
            }, timeoutMs, TimeUnit.MILLISECONDS)
        } else {
            null
        }
        try {
            pool.execute {
                try {
                    if (job.cancelled) {
                        active.remove(job)
                        return@execute
                    }
                    val r = work()
                    if (job.claim()) {
                        main.post {
                            try {
                                if (!job.cancelled) ok(r)
                            } finally {
                                active.remove(job)
                            }
                        }
                    } else {
                        active.remove(job)
                    }
                } catch (t: Throwable) {
                    if (job.claim()) {
                        main.post {
                            try {
                                if (!job.cancelled) fail?.invoke(t)
                            } finally {
                                active.remove(job)
                            }
                        }
                    } else {
                        active.remove(job)
                    }
                } finally {
                    timeoutTask?.cancel(false)
                }
            }
        } catch (t: Throwable) {
            // 池拒绝等极端情况：不让任务悬挂，也不让异常冒到调用方
            timeoutTask?.cancel(false)
            if (job.claim()) {
                active.remove(job)
                main.post { if (!job.cancelled) fail?.invoke(t) }
            } else {
                active.remove(job)
            }
        }
        return job
    }

    /** 取消当前所有在途任务：之后它们的 ok/fail 均不再回调 */
    fun cancelAll() {
        val snapshot = active.toList()
        active.clear()
        for (job in snapshot) job.cancel()
    }

    fun <T> then(work: () -> T, ok: (T) -> Unit, fail: ((Throwable) -> Unit)? = null) {
        submit(timeoutMs = 0L, work = work, ok = ok, fail = fail)
    }
}

fun toast(msg: String) {
    Tasks.main { Toast.makeText(App.ctx, msg, Toast.LENGTH_SHORT).show() }
}

/* ---------- 小工具 ---------- */

fun md5(text: String): String {
    val d = MessageDigest.getInstance("MD5").digest(text.toByteArray())
    val sb = StringBuilder(d.size * 2)
    for (b in d) {
        val v = b.toInt() and 0xFF
        sb.append(HEX[v ushr 4]).append(HEX[v and 0xF])
    }
    return sb.toString()
}

private val HEX = charArrayOf('0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'a', 'b', 'c', 'd', 'e', 'f')

fun mmss(ms: Long): String {
    // 播放页每 250ms 调用一次：手写拼接比 String.format 少两次临时对象
    val total = (ms / 1000).coerceAtLeast(0)
    val m = total / 60
    val sec = total % 60
    return buildString(5) {
        if (m < 10) append('0')
        append(m)
        append(':')
        if (sec < 10) append('0')
        append(sec)
    }
}

/** 评论时间：今天显示时分，昨天显示“昨天”，更早显示日期 */
fun humanTime(ms: Long): String {
    if (ms <= 0) return ""
    val now = Calendar.getInstance()
    val c = Calendar.getInstance().apply { timeInMillis = ms }
    val sameDay = now.get(Calendar.YEAR) == c.get(Calendar.YEAR) && now.get(Calendar.DAY_OF_YEAR) == c.get(Calendar.DAY_OF_YEAR)
    if (sameDay) return SimpleDateFormat("HH:mm", Locale.CHINA).format(c.time)
    now.add(Calendar.DAY_OF_YEAR, -1)
    val y = now.get(Calendar.YEAR) == c.get(Calendar.YEAR) && now.get(Calendar.DAY_OF_YEAR) == c.get(Calendar.DAY_OF_YEAR)
    if (y) return App.ctx.getString(R.string.util_yesterday_time, SimpleDateFormat("HH:mm", Locale.CHINA).format(c.time))
    val fmt = if (now.get(Calendar.YEAR) == c.get(Calendar.YEAR)) "MM-dd" else "yyyy-MM-dd"
    return SimpleDateFormat(fmt, Locale.CHINA).format(c.time)
}

/** 网易云图片 CDN 支持 param=WyH 缩略，省流量省内存 */
fun pic(url: String?, size: Int): String {
    if (url.isNullOrEmpty()) return ""
    // 纯本地模式：封面是缓存目录里的绝对路径，不能拼 CDN 参数，否则路径就坏了
    if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return url
    return if (url.contains("?")) "$url&param=${size}y$size" else "$url?param=${size}y$size"
}

fun clamp(v: Float, lo: Float, hi: Float): Float = if (v < lo) lo else if (v > hi) hi else v
