package com.skeuo.music.util

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import com.skeuo.music.App
import com.skeuo.music.api.Http
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors

/**
 * 极简图片加载器：内存 LRU + 磁盘缓存 + 线程池。
 * 不引入 Glide / Coil，避免任何第三方依赖。
 */
object Images {

    private const val DISK_MAX = 24L * 1024 * 1024

    /**
     * 内存缓存按堆的 1/8 取（下限 4MB、上限 24MB）。
     *
     * 原来写死 4MB，在 1080p 屏上一屏封面就能把它挤爆，滚动时反复解码同一批图，
     * 列表越长越容易掉帧。按堆比例给既照顾低端机，也让中高端机的滚动真正跟手。
     */
    private val mem = object : LruCache<String, Bitmap>(memBudgetBytes()) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    private fun memBudgetBytes(): Int {
        val kb = try { Runtime.getRuntime().maxMemory() / 1024 } catch (t: Throwable) { 128 * 1024 }
        // sizeOf 返回的是字节数，容量必须同单位
        return ((kb / 8).coerceIn(4L * 1024, 24L * 1024) * 1024).toInt()
    }

    /** 系统内存吃紧时主动让出位图，避免在后台被整进程杀掉 */
    fun trimMemory(level: Int) {
        try {
            if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) mem.evictAll()
        } catch (t: Throwable) {
        }
    }
    private val pool = Executors.newFixedThreadPool(3)
    private val main = Handler(Looper.getMainLooper())
    private val running = HashMap<String, MutableList<(Bitmap?) -> Unit>>()

    private fun dir(): File = File(App.ctx.cacheDir, "img").apply { if (!exists()) mkdirs() }

    fun clearDisk() {
        dir().listFiles()?.forEach { it.delete() }
    }

    /** 异步取图，回调在主线程；失败返回 null */
    operator fun get(url: String?, size: Int, cb: (Bitmap?) -> Unit) {
        if (url.isNullOrEmpty()) {
            cb(null)
            return
        }
        val key = md5(url) + "_" + size
        mem.get(key)?.let { cb(it); return }
        synchronized(running) {
            val waiters = running[key]
            if (waiters != null) {
                // 同一张图正在下载：排队等结果，不能直接丢弃回调
                waiters.add(cb)
                return
            }
            running[key] = mutableListOf(cb)
        }
        pool.execute {
            var bmp: Bitmap? = null
            try {
                // 纯本地模式的封面是磁盘绝对路径，不走 Http.get
                bmp = disk(key, size) ?: if (isLocalPath(url)) {
                    decode(File(url), size)
                } else {
                    download(url, size, key)
                }
                if (bmp != null) mem.put(key, bmp)
            } catch (t: Throwable) {
                bmp = null
            }
            val waiters = synchronized(running) { running.remove(key) }
            main.post { waiters?.forEach { it(bmp) } }
        }
    }

    /** 绑定到 ImageView，自动处理复用错位 */
    fun into(view: ImageView, url: String?, size: Int) {
        view.tag = url
        get(url, size) { bmp ->
            if (view.tag == url) {
                if (bmp != null) view.setImageBitmap(bmp) else view.setImageDrawable(null)
            }
        }
    }

    private fun disk(key: String, size: Int): Bitmap? {
        val f = File(dir(), key)
        if (!f.exists()) return null
        // 命中刷新 mtime，避免常看封面被磁盘 LRU 误淘汰
        try { f.setLastModified(System.currentTimeMillis()) } catch (t: Throwable) { }
        // 按请求尺寸采样解码：列表缩略图不需要把整张 1080p 封面读进内存
        return decode(f, size)
    }

    private fun download(url: String, size: Int, key: String): Bitmap? {
        val bytes = Http.get(url)
        // 服务端异常时可能返回巨大 HTML；超过 8MB 的"图片"直接放弃，别把堆顶爆
        if (bytes.isEmpty() || bytes.size > 8 * 1024 * 1024) return null
        val tmp = File(dir(), key + ".tmp")
        val f = File(dir(), key)
        try {
            FileOutputStream(tmp).use { it.write(bytes) }
            if (!tmp.renameTo(f)) {
                tmp.delete()
                return null
            }
        } catch (t: Throwable) {
            tmp.delete()
            return null
        }
        trim()
        val bmp = decode(f, size)
        // 坏图（CDN 返回 200 但内容不是图片）不能留在磁盘上，
        // 否则以后每次都会命中这张"永远解不出来"的缓存
        if (bmp == null) f.delete()
        return bmp
    }

    private fun isLocalPath(url: String?): Boolean =
        url != null && !url.startsWith("http://", true) && !url.startsWith("https://", true)

    private fun decode(f: File, target: Int): Bitmap? {
        val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }
        if (target > 0) {
            opts.inJustDecodeBounds = true
            BitmapFactory.decodeFile(f.path, opts)
            opts.inJustDecodeBounds = false
            val w = opts.outWidth
            opts.inSampleSize = 1
            while (w / opts.inSampleSize > target * 2) opts.inSampleSize *= 2
        }
        // decodeFile 在文件损坏时返回 null（平台类型），这里必须显式允许空，
        // 否则 Kotlin 的返回值空检查会抛异常，坏图还会一直留在缓存里
        return BitmapFactory.decodeFile(f.path, opts)
    }

    private fun trim() {
        val d = dir()
        var total = 0L
        val files = d.listFiles()?.toMutableList() ?: return
        files.forEach { total += it.length() }
        if (total <= DISK_MAX) return
        files.sortBy { it.lastModified() }
        var i = 0
        while (total > DISK_MAX && i < files.size) {
            val len = files[i].length()
            if (files[i].delete()) total -= len
            i++
        }
    }
}
