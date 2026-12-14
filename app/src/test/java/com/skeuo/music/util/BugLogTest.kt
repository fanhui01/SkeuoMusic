package com.skeuo.music.util

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 日志是排障工具，自身不能成为崩溃源。
 *
 * 旧实现用共享 SimpleDateFormat，网络/解码/USB 多线程同时 log 时会抛
 * ArrayIndexOutOfBounds；这里用 8 线程并发压一遍。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BugLogTest {

    @Before
    fun startRecording() {
        // release 变体 BuildConfig.DEBUG=false，只有 recording=true 才会写环形缓冲
        BugLog.start(ApplicationProvider.getApplicationContext<Application>())
    }

    @After
    fun stopRecording() {
        BugLog.stop()
    }

    @Test
    fun concurrentLogsDoNotThrowAndKeepTimestampsParseable() {
        BugLog.clear()
        val threads = 8
        val perThread = 200
        val pool = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        repeat(threads) { t ->
            pool.execute {
                try {
                    start.await()
                    repeat(perThread) { i -> BugLog.log("test", "t=$t i=$i 中文日志") }
                } finally {
                    done.countDown()
                }
            }
        }
        start.countDown()
        assertTrue("8 线程日志应在 10 秒内完成", done.await(10, TimeUnit.SECONDS))
        pool.shutdownNow()

        val text = BugLog.full()
        assertTrue("日志不应为空", text.isNotEmpty())
        val lines = text.lines().filter { it.contains("[test]") }
        assertTrue("日志行数应接近写入数（环形缓冲上限内）", lines.size >= 1000)
        // 每行都以 MM-dd HH:mm:ss.SSS 开头；并发下不能出现半截时间戳
        val ts = Regex("""^\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3} \[test]""")
        assertTrue("并发日志时间戳必须完整可解析", lines.all { ts.containsMatchIn(it) })
    }
}
