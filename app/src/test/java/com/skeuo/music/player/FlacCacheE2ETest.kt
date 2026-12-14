package com.skeuo.music.player

import com.skeuo.music.util.Prefs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 缓存端到端：真 HTTP + 真 FLAC + 真目录（Robolectric 提供 cacheDir）。
 *
 * 单测里验 `Tee` 只证明"写满会改名的逻辑对"，证明不了**接进 FlacSource 之后
 * 字节到底有没有落盘**——中间隔着 tee 是否被创建、Content-Length 是否拿得到、
 * 流关闭时是否被 abort。这里用本机 HTTP 服务把整条链跑一遍。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class FlacCacheE2ETest {

    private lateinit var flac: ByteArray
    private var server: MiniHttp? = null
    private var port = 0

    @Before
    fun setUp() {
        flac = javaClass.classLoader!!.getResourceAsStream("flac/t16_44_stereo.flac")!!.readBytes()
        Prefs.cacheEnabled = true
        Prefs.cacheDays = 7
        Prefs.cacheMaxMb = 4096
        AudioCache.clearAll()
        start()
    }

    @After
    fun tearDown() {
        server?.close()
        server = null
        AudioCache.clearAll()
    }

    private fun start() {
        val s = MiniHttp(flac)
        server = s
        port = s.port
    }

    private fun url() = "http://127.0.0.1:$port/a.flac"

    private fun drain(src: FlacSource): Long {
        val buf = IntArray(8192 * 2)
        var total = 0L
        while (true) {
            val n = src.nextFrame(buf)
            if (n < 0) break
            total += n
        }
        return total
    }

    @Test
    fun networkStreamIsWrittenToCache() {
        val key = AudioCache.key(88011, 2)
        val src = FlacSource.open(url(), emptyMap(), key) ?: error("打不开")
        val n = drain(src)
        src.close()

        assertTrue("至少解出一些样本", n > 0)
        val f = AudioCache.hit(key)
        assertNotNull("播完应留下完整缓存文件", f)
        assertEquals("缓存长度应与下载长度一致", flac.size.toLong(), f!!.length())
    }

    /** 缓存命中后不再走网络：把服务停掉还能打开，说明读的是本地文件 */
    @Test
    fun cachedFileIsReadWithoutNetwork() {
        val key = AudioCache.key(88012, 2)
        FlacSource.open(url(), emptyMap(), key)?.use { drain(it) }
        assertNotNull(AudioCache.hit(key))

        server?.close()
        server = null

        val src = FlacSource.open(url(), emptyMap(), key)
        assertNotNull("断网后应能命中缓存", src)
        assertEquals(44_100, src!!.info.sampleRate)
        src.close()
    }

    /** seek 到中段也走本地：不依赖服务器支持 Range（服务停掉等于完全不支持） */
    @Test
    fun seekOnCachedFileUsesLocalBytes() {
        val key = AudioCache.key(88013, 2)
        FlacSource.open(url(), emptyMap(), key)?.use { drain(it) }

        server?.close()
        server = null

        val src = FlacSource.open(url(), emptyMap(), key) ?: error("应命中缓存")
        try {
            src.seekToSample(44_100L)
            assertEquals(44_100L, src.decodedSamples)
        } finally {
            src.close()
        }
    }
}
