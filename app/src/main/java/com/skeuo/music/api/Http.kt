package com.skeuo.music.api

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream
import com.skeuo.music.util.BugLog

/**
 * 裸 HttpURLConnection 封装，不引入 OkHttp。WEAPI 请求与 CDN 下载共用。
 */
object Http {

    const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    class Resp(val code: Int, val body: ByteArray, val headers: Map<String, List<String>>)

    fun req(
        url: String,
        post: Boolean = false,
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
        range: String? = null,
        follow: Boolean = true
    ): Resp {
        // 移动网络下首包超时是常态，一次失败就报错会让整页变空。
        // GET 幂等，直接重试一次（退避 250ms）；POST 可能改变状态，不自动重试。
        val tries = if (post) 1 else 2
        var last: Throwable? = null
        for (i in 0 until tries) {
            try {
                return attempt(url, post, headers, body, range, follow)
            } catch (t: Throwable) {
                last = t
                if (i + 1 < tries) {
                    try { Thread.sleep(250L) } catch (x: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
            }
        }
        throw last ?: IllegalStateException("请求失败")
    }

    private fun attempt(
        url: String,
        post: Boolean,
        headers: Map<String, String>,
        body: ByteArray?,
        range: String?,
        follow: Boolean
    ): Resp {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 12000
            // 大文件（flac 直链）首字节可能要等一会儿，读超时给足
            readTimeout = 20000
            instanceFollowRedirects = follow
            doInput = true
            setRequestProperty("User-Agent", UA)
            setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9")
            if (range != null) setRequestProperty("Range", range)
            for ((k, v) in headers) setRequestProperty(k, v)
            if (post) {
                requestMethod = "POST"
                doOutput = true
                if (!headers.containsKey("Content-Type"))
                    setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                body?.let { outputStream.use { os -> os.write(it) } }
            }
        }
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val bytes = stream?.use { readAll(it, conn.getHeaderField("Content-Encoding")) } ?: ByteArray(0)
            Resp(code, bytes, conn.headerFields ?: emptyMap())
        } finally {
            conn.disconnect()
        }
    }

    /**
     * 流式下载到文件。
     *
     * 和 [get] 的区别是不把整首歌读进内存——一首 24bit/96k 的无损动辄几十兆，
     * 先攒成 ByteArray 再写盘会直接把堆顶爆。边下边写，顺便报进度。
     *
     * @param append 为 true 且 [out] 已存在、长度 > 0 时带 `Range: bytes=<existing>-` 续传：
     *   服务端返回 206 就追加写入，返回 200（忽略 Range）就截断重下；只接受 200/206。
     *   `onProgress` 的 `done` 在续传时包含已有字节数，`total` 是完整文件长度（未知时为 0）。
     * @param keepPartial 传输失败/长度不符时是否保留 [out] 里的半截数据供调用方重试续传。
     *   默认 false：与旧行为一致，截断即删除；[append] 续传的调用方传 true 并在最终失败/取消时自行清理。
     *   无论该参数为何值，取消都会删除 [out]。
     */
    fun download(
        url: String,
        headers: Map<String, String>,
        out: java.io.File,
        onProgress: (done: Long, total: Long) -> Unit = { _, _ -> },
        cancelled: () -> Boolean = { false },
        append: Boolean = false,
        keepPartial: Boolean = false
    ): Boolean {
        var conn: HttpURLConnection? = null
        val existing = if (append && out.exists()) out.length().coerceAtLeast(0L) else 0L
        if (cancelled()) {
            try { out.delete() } catch (x: Throwable) { }
            return false
        }
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000
                readTimeout = 30000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", UA)
                if (existing > 0) setRequestProperty("Range", "bytes=$existing-")
                for ((k, v) in headers) setRequestProperty(k, v)
            }
            val code = conn.responseCode
            // 没带 Range 时只接受 200；带了 Range 才接受 206（续传）或 200（服务端忽略 Range）。
            if (code != 200 && code != 206) return false
            if (code == 206 && existing <= 0) return false
            val resume = code == 206
            val base = if (resume) existing else 0L
            val contentLength = try { conn.contentLengthLong } catch (t: Throwable) { -1L }
            // 206 的 Content-Length 只是剩余部分，完整长度要加上已有字节数
            val total = if (contentLength > 0) base + contentLength else 0L
            if (cancelled()) {
                try { out.delete() } catch (x: Throwable) { }
                return false
            }
            out.parentFile?.mkdirs()
            var written = 0L
            var cancelRequested = false
            conn.inputStream.use { input ->
                // 206 追加；200 或首次下载截断重写
                java.io.FileOutputStream(out, resume).use { os ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (cancelled()) { cancelRequested = true; break }
                        val n = input.read(buf)
                        if (n <= 0) break
                        if (cancelled()) { cancelRequested = true; break }
                        os.write(buf, 0, n)
                        written += n
                        onProgress(base + written, total)
                    }
                    if (!cancelRequested && cancelled()) cancelRequested = true
                    if (!cancelRequested) {
                        os.flush()
                        try { os.fd.sync() } catch (x: Throwable) { }
                    }
                }
            }
            if (cancelRequested || cancelled()) {
                try { out.delete() } catch (x: Throwable) { }
                return false
            }
            // 服务端提前 EOF 或谎报长度时，截断文件长度也会 >0；必须和 Content-Length 对账，
            // 否则半首 FLAC 会被当成下载成功入库，播到一半才失败。
            val finalLen = out.length()
            if (total > 0 && finalLen != total) {
                BugLog.log("http", "download truncated $finalLen/$total")
                if (!keepPartial) try { out.delete() } catch (x: Throwable) { }
                return false
            }
            if (finalLen <= 0) {
                try { out.delete() } catch (x: Throwable) { }
                return false
            }
            true
        } catch (t: Throwable) {
            val wasCancelled = try { cancelled() } catch (x: Throwable) { true }
            if (wasCancelled) {
                try { out.delete() } catch (x: Throwable) { }
            } else {
                BugLog.log("http", "download failed: ${t.javaClass.simpleName} ${t.message}")
                if (!keepPartial) try { out.delete() } catch (x: Throwable) { }
            }
            false
        } finally {
            try { conn?.disconnect() } catch (t: Throwable) { }
        }
    }

    /** 简单 GET，返回结果体；非 2xx 抛异常 */
    fun get(url: String, headers: Map<String, String> = emptyMap()): ByteArray {
        val r = req(url, false, headers)
        if (r.code !in 200..299) throw IllegalStateException("HTTP ${r.code}")
        return r.body
    }

    private fun readAll(input: java.io.InputStream, encoding: String?): ByteArray {
        val src = if (encoding.equals("gzip", true)) GZIPInputStream(input) else input
        val out = ByteArrayOutputStream(maxOf(1024, src.available()))
        val buf = ByteArray(8192)
        while (true) {
            val n = src.read(buf)
            if (n <= 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }
}
