package com.skeuo.music.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.util.zip.GZIPOutputStream
import kotlin.concurrent.thread

/**
 * HTTP 层的错误语义：非 2xx 要带回状态码、gzip 要解开、空体不能崩。
 * 这些路径以前完全没有测试，改错一个字节就会让整页空白。
 */
class HttpTest {

    private fun withServer(
        status: String,
        extraHeaders: String,
        body: ByteArray,
        block: (String) -> Unit
    ) {
        val ss = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
        val t = thread(isDaemon = true) {
            while (!ss.isClosed) {
                try {
                    ss.accept().use { s ->
                        val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.ISO_8859_1))
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        val out = s.getOutputStream()
                        val head = "HTTP/1.1 $status\r\n" +
                            "Content-Length: ${body.size}\r\n" +
                            "Connection: close\r\n" +
                            extraHeaders + "\r\n"
                        out.write(head.toByteArray(Charsets.ISO_8859_1))
                        out.write(body)
                        out.flush()
                    }
                } catch (e: Exception) {
                    break
                }
            }
        }
        try {
            block("http://127.0.0.1:${ss.localPort}/")
        } finally {
            ss.close()
            t.join(1000)
        }
    }

    @Test
    fun keepsStatusAndBodyForErrors() {
        withServer("500 Internal Server Error", "", "boom".toByteArray()) { url ->
            val r = Http.req(url)
            assertEquals(500, r.code)
            assertEquals("boom", String(r.body))
        }
    }

    @Test
    fun decodesGzip() {
        val raw = "hello gzip".toByteArray()
        val bos = ByteArrayOutputStream()
        GZIPOutputStream(bos).use { it.write(raw) }
        withServer("200 OK", "Content-Encoding: gzip\r\n", bos.toByteArray()) { url ->
            val r = Http.req(url)
            assertEquals(200, r.code)
            assertEquals("hello gzip", String(r.body))
        }
    }

    @Test
    fun emptyBodyIsNotAnError() {
        withServer("204 No Content", "", ByteArray(0)) { url ->
            val r = Http.req(url)
            assertEquals(204, r.code)
            assertTrue(r.body.isEmpty())
        }
    }

    @Test
    fun getThrowsOnNon2xx() {
        withServer("404 Not Found", "", "nope".toByteArray()) { url ->
            assertThrows(IllegalStateException::class.java) { Http.get(url) }
        }
    }
}
