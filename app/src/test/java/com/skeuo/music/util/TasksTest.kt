package com.skeuo.music.util

import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Tasks/Job 线程调度回归：
 * - submit 正常结果切回主线程 ok；
 * - 超时回调 fail(TimeoutException)，之后 work 完成不再回调 ok；
 * - Job.cancel 后 ok/fail 均不再回调。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TasksTest {

    /** 反复 idle 主线程直到 latch 归零或超时，避免固定长 sleep */
    private fun awaitMain(latch: CountDownLatch, timeoutMs: Long = 5000L): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (latch.count > 0L && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (latch.count > 0L) Thread.sleep(5)
        }
        shadowOf(Looper.getMainLooper()).idle()
        return latch.count == 0L
    }

    /** 留一小段观察窗并持续 idle，用于确认没有多余回调被投递到主线程 */
    private fun settleMain(rounds: Int = 20) {
        repeat(rounds) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun submit_normal_completion_invokes_ok_on_main_and_not_fail() {
        val started = CountDownLatch(1)
        val ok = CountDownLatch(1)
        val result = AtomicReference<String>()
        val callbackOnMain = AtomicBoolean(false)
        val failCount = AtomicInteger()

        val job = Tasks.submit(
            timeoutMs = 5000L,
            work = {
                started.countDown()
                "token-42"
            },
            ok = { value ->
                callbackOnMain.set(Looper.myLooper() == Looper.getMainLooper())
                result.set(value)
                ok.countDown()
            },
            fail = { failCount.incrementAndGet() }
        )

        assertTrue("后台 work 应开始执行", started.await(5, TimeUnit.SECONDS))
        assertTrue("ok 回调应到达主线程", awaitMain(ok))
        assertEquals("token-42", result.get())
        assertTrue("ok 必须在主线程回调", callbackOnMain.get())
        assertEquals("正常完成不应触发 fail", 0, failCount.get())
        assertFalse("正常完成不应标记 cancelled", job.isCancelled)

        settleMain()
        assertEquals("之后不应再触发 fail", 0, failCount.get())
    }

    @Test
    fun submit_work_exception_invokes_fail_not_ok() {
        val started = CountDownLatch(1)
        val failed = CountDownLatch(1)
        val error = AtomicReference<Throwable?>()
        val okCount = AtomicInteger()

        val job = Tasks.submit<String>(
            timeoutMs = 5000L,
            work = {
                started.countDown()
                throw IllegalStateException("boom")
            },
            ok = { okCount.incrementAndGet() },
            fail = { t ->
                error.set(t)
                failed.countDown()
            }
        )

        assertTrue("后台 work 应开始执行", started.await(5, TimeUnit.SECONDS))
        assertTrue("fail 回调应到达主线程", awaitMain(failed))
        assertTrue("异常类型应保留", error.get() is IllegalStateException)
        assertEquals("boom", error.get()?.message)
        assertEquals("抛异常时不应回调 ok", 0, okCount.get())
        assertFalse("异常路径未调用 cancel，不应标记 cancelled", job.isCancelled)
    }

    @Test
    fun timeout_invokes_fail_with_timeout_exception_and_late_ok_is_ignored() {
        val release = CountDownLatch(1)
        val started = CountDownLatch(1)
        val workFinished = CountDownLatch(1)
        val failed = CountDownLatch(1)
        val error = AtomicReference<Throwable?>()
        val okCount = AtomicInteger()
        val failCount = AtomicInteger()

        val job = Tasks.submit(
            timeoutMs = 80L,
            work = {
                started.countDown()
                try {
                    release.await(5, TimeUnit.SECONDS)
                    "late-result"
                } finally {
                    workFinished.countDown()
                }
            },
            ok = { okCount.incrementAndGet() },
            fail = { t ->
                error.set(t)
                failCount.incrementAndGet()
                failed.countDown()
            }
        )

        assertTrue("后台 work 应开始执行", started.await(5, TimeUnit.SECONDS))
        assertTrue("超时应回调 fail", awaitMain(failed))
        assertNotNull(error.get())
        assertTrue("超时异常应为 TimeoutException", error.get() is TimeoutException)
        assertEquals(1, failCount.get())
        assertEquals("超时前未完成，不应回调 ok", 0, okCount.get())
        assertTrue("超时后 Job 应标记 cancelled", job.isCancelled)

        // 放行原 work，之后它完成也不能再回调 ok
        release.countDown()
        assertTrue("work 应能结束", workFinished.await(5, TimeUnit.SECONDS))
        settleMain()
        assertEquals("超时后 work 完成不得再回调 ok", 0, okCount.get())
        assertEquals("fail 最多回调一次", 1, failCount.get())
    }

    @Test
    fun cancel_suppresses_ok_callback() {
        val release = CountDownLatch(1)
        val started = CountDownLatch(1)
        val workFinished = CountDownLatch(1)
        val okCount = AtomicInteger()
        val failCount = AtomicInteger()

        val job = Tasks.submit(
            timeoutMs = 0L,
            work = {
                started.countDown()
                try {
                    release.await(5, TimeUnit.SECONDS)
                    "done"
                } finally {
                    workFinished.countDown()
                }
            },
            ok = { okCount.incrementAndGet() },
            fail = { failCount.incrementAndGet() }
        )

        assertTrue("后台 work 应开始执行", started.await(5, TimeUnit.SECONDS))
        job.cancel()
        assertTrue(job.isCancelled)
        release.countDown()
        assertTrue("work 应能结束", workFinished.await(5, TimeUnit.SECONDS))

        settleMain()
        assertEquals("cancel 后不应回调 ok", 0, okCount.get())
        assertEquals("cancel 后不应回调 fail", 0, failCount.get())
    }

    @Test
    fun cancel_suppresses_fail_callback_when_work_throws() {
        val release = CountDownLatch(1)
        val started = CountDownLatch(1)
        val workFinished = CountDownLatch(1)
        val okCount = AtomicInteger()
        val failCount = AtomicInteger()

        val job = Tasks.submit<String>(
            timeoutMs = 0L,
            work = {
                started.countDown()
                try {
                    release.await(5, TimeUnit.SECONDS)
                    throw IllegalStateException("should be swallowed")
                } finally {
                    workFinished.countDown()
                }
            },
            ok = { okCount.incrementAndGet() },
            fail = { failCount.incrementAndGet() }
        )

        assertTrue("后台 work 应开始执行", started.await(5, TimeUnit.SECONDS))
        job.cancel()
        assertTrue(job.isCancelled)
        release.countDown()
        assertTrue("work 应能结束", workFinished.await(5, TimeUnit.SECONDS))

        settleMain()
        assertEquals("cancel 后不应回调 ok", 0, okCount.get())
        assertEquals("cancel 后 work 抛异常也不应回调 fail", 0, failCount.get())
    }
}
