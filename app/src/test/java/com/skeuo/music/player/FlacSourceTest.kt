package com.skeuo.music.player

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket

/**
 * FLAC 网络源：HTTP 拉流 + Range seek。
 *
 * 起一个本地 HTTP 服务（支持 Range），验证：
 *  · 探测与逐帧解码；
 *  · seekToSample 落到指定样本后，第一个有效样本与参考 PCM 完全一致。
 */
class FlacSourceTest {

    private lateinit var server: MiniHttp
    private lateinit var flac: ByteArray
    private lateinit var raw: ByteArray
    private var port = 0

    @Before
    fun setup() {
        val loader = javaClass.classLoader!!
        flac = loader.getResourceAsStream("flac/t24_96_stereo.flac")!!.readBytes()
        raw = loader.getResourceAsStream("flac/t24_96_stereo.raw")!!.readBytes()

        server = MiniHttp(flac)
        port = server.port
    }

    @After
    fun tearDown() {
        server.close()
    }

    private fun open(): FlacSource =
        FlacSource.open("http://127.0.0.1:$port/a.flac", emptyMap()) ?: error("打不开")

    /** 参考 PCM 里第 [sample] 个样本（每声道）的 [ch] 声道值，换算回 24bit */
    private fun ref(sample: Long, ch: Int): Int {
        val i = (sample.toInt() * 2 + ch) * 4
        val v = (raw[i].toInt() and 0xFF) or
            ((raw[i + 1].toInt() and 0xFF) shl 8) or
            ((raw[i + 2].toInt() and 0xFF) shl 16) or
            ((raw[i + 3].toInt() and 0xFF) shl 24)
        return v shr 8
    }

    @Test
    fun probesAndDecodesOverHttp() {
        val src = open()
        try {
            assertEquals(96_000, src.info.sampleRate)
            assertEquals(2, src.info.channels)
            assertEquals(24, src.info.bitsPerSample)
            assertEquals(192_000L, src.info.totalSamples)

            val buf = IntArray(src.info.maxBlockSize * src.info.channels)
            var pos = 0L
            repeat(3) {
                val n = src.nextFrame(buf)
                assertTrue("帧应能解出来", n > 0)
                // 首帧第一个样本要与参考一致
                if (pos == 0L) assertEquals(ref(0, 0), buf[0])
                pos += n
            }
        } finally {
            src.close()
        }
    }

    @Test
    fun seekLandsOnExactSample() {
        val src = open()
        try {
            val target = 96_000L // 1.0 秒
            src.seekToSample(target)
            val buf = IntArray(src.info.maxBlockSize * src.info.channels)
            val n = src.nextFrame(buf)
            assertTrue("seek 后应能继续解", n > 0)
            val from = src.frameOffset
            assertEquals("seek 后左声道首样本", ref(target, 0), buf[from * 2])
            assertEquals("seek 后右声道首样本", ref(target, 1), buf[from * 2 + 1])
        } finally {
            src.close()
        }
    }

    @Test
    fun repeatedSeekStaysConsistent() {
        val src = open()
        try {
            val buf = IntArray(src.info.maxBlockSize * src.info.channels)
            for (t in listOf(48_000L, 144_000L, 12_000L)) {
                src.seekToSample(t)
                val n = src.nextFrame(buf)
                assertTrue(n > 0)
                assertEquals("seek 到 $t 后左声道", ref(t, 0), buf[src.frameOffset * 2])
            }
        } finally {
            src.close()
        }
    }

    /**
     * 带 SEEKTABLE 的本地文件：offset 是相对第一帧的，必须加上 metadata 长度。
     * 这个样本故意在音频前塞了 SEEKTABLE，只有 offset 算对才能落到目标样本。
     */
    @Test
    fun seekTableOffsetIsAudioRelative() {
        val loader = javaClass.classLoader!!
        val bytes = loader.getResourceAsStream("flac/t16_44_seek.flac")!!.readBytes()
        val pcm = loader.getResourceAsStream("flac/t16_44_stereo.raw")!!.readBytes()
        val srv = MiniHttp(bytes)
        try {
            val src = FlacSource.open("http://127.0.0.1:${srv.port}/seek.flac", emptyMap())
                ?: error("打不开带 seektable 的样本")
            try {
                assertTrue("样本应带 SEEKTABLE", src.info.seekTable.isNotEmpty())
                val target = 46_080L + 123
                src.seekToSample(target)
                val buf = IntArray(src.info.maxBlockSize * src.info.channels)
                val n = src.nextFrame(buf)
                assertTrue("seek 后应能解出帧", n > 0)
                val from = src.frameOffset
                assertEquals("seektable seek 左声道", ref16(pcm, target, 0), buf[from * 2])
                assertEquals("seektable seek 右声道", ref16(pcm, target, 1), buf[from * 2 + 1])
            } finally {
                src.close()
            }
        } finally {
            srv.close()
        }
    }

    /** 16bit 参考 PCM：s32le，左对齐 16bit */
    private fun ref16(raw: ByteArray, sample: Long, ch: Int): Int {
        val i = (sample.toInt() * 2 + ch) * 4
        val v = (raw[i].toInt() and 0xFF) or
            ((raw[i + 1].toInt() and 0xFF) shl 8) or
            ((raw[i + 2].toInt() and 0xFF) shl 16) or
            ((raw[i + 3].toInt() and 0xFF) shl 24)
        return v shr 16
    }
}

/**
 * 极简 HTTP 服务（只支持 GET + 单段 Range）。
 *
 * Android 的编译 classpath 里没有 com.sun.net.httpserver，这里用裸 Socket 顶替，
 * 够 FlacSource 做「Range 生效 / 不生效」两条路径的验证。
 */
internal class MiniHttp(private val data: ByteArray) : AutoCloseable {

    private val socket = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
    private var running = true

    val port: Int get() = socket.localPort

    private val worker = Thread {
        while (running) {
            try {
                socket.accept().use { s ->
                    val input = s.getInputStream()
                    val out = s.getOutputStream()
                    val head = StringBuilder()
                    while (head.length < 8192) {
                        val c = input.read()
                        if (c < 0) break
                        head.append(c.toChar())
                        if (head.endsWith("\r\n\r\n")) break
                    }
                    val start = Regex("(?i)range:\\s*bytes=(\\d+)-")
                        .find(head.toString())?.groupValues?.get(1)?.toIntOrNull() ?: 0
                    val body = if (start in 1 until data.size) data.copyOfRange(start, data.size) else data
                    val header = if (start > 0) {
                        "HTTP/1.1 206 Partial Content\r\nContent-Length: ${body.size}\r\n" +
                            "Content-Range: bytes $start-${data.size - 1}/${data.size}\r\n" +
                            "Accept-Ranges: bytes\r\nConnection: close\r\n\r\n"
                    } else {
                        "HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\n" +
                            "Accept-Ranges: bytes\r\nConnection: close\r\n\r\n"
                    }
                    out.write(header.toByteArray())
                    out.write(body)
                    out.flush()
                }
            } catch (t: Throwable) {
                if (!running) break
            }
        }
    }

    init {
        worker.isDaemon = true
        worker.start()
    }

    override fun close() {
        running = false
        try { socket.close() } catch (t: Throwable) { }
    }
}
