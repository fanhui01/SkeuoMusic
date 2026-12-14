package com.skeuo.music

import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.content.res.Configuration
import com.skeuo.music.util.BugLog

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        ctx = applicationContext
        // 旧版本可能只落了 bitPerfect / usbExclusive 其中一个，先归一化再让 Player 读
        com.skeuo.music.util.Prefs.normalizeExclusive()
        // 恢复上次播放状态：必须在 Prefs 归一化之后（Player 初始化会读独占/直出开关），
        // 失败只记日志，不影响冷启动首帧。
        try {
            com.skeuo.music.player.Player.restore(applicationContext)
        } catch (t: Throwable) {
            BugLog.log("app", "Player.restore fail: ${t.message}")
        }
        // 主题跟随系统：进程起来先同步一次系统夜间模式，Skin.mode 才能正确映射
        com.skeuo.music.ui.Skin.onSystemNightChanged(
            (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
        )
        // 纯本地模式的曲库索引：后台线程读磁盘 JSON，不阻塞首帧；
        // 载入完成（或失败）后由 LocalLibrary 在主线程通知 MainActivity 刷新已建页面。
        com.skeuo.music.util.LocalLibrary.loadAsync()

        // 缓存清扫必须在后台：目录里可能躺着上百个文件，逐个 stat/delete 放在
        // onCreate 的同步路径上会直接拖慢首帧。这里也不等它——清扫失败不影响播放。
        Thread({
            try {
                com.skeuo.music.player.AudioCache.sweep()
            } catch (t: Throwable) {
                // 清扫只是维护动作，任何异常都不该影响启动
            }
            // 清理下载索引里的陈旧条目（文件已被用户/系统删除等）；失败同样不影响启动
            try {
                com.skeuo.music.util.Download.cleanupStale()
            } catch (t: Throwable) {
            }
            // 老缓存没有配套的歌词文件，补一小批（12 首，静默，不占播放状态）。
            // 纯本地模式下不发任何网络请求，歌词只来自同目录 .lrc。
            if (!com.skeuo.music.util.Prefs.localMode) {
                try {
                    com.skeuo.music.player.LyricStore.prefetch(
                        com.skeuo.music.player.AudioCache.cachedSongIds()
                    )
                } catch (t: Throwable) {
                }
            }
        }, "cache-sweep").apply { isDaemon = true; start() }

        // 内置排障日志：崩溃栈也写进环形缓冲，用户可在 LOG 面板里直接复制
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                BugLog.log("crash", "线程 ${t.name} 未捕获异常: ${e.javaClass.name}: ${e.message}")
                e.stackTrace.take(48).forEach { BugLog.log("crash", "    at $it") }
                BugLog.stop()
            } catch (x: Throwable) {
                // 日志本身不能掩盖原始崩溃
            }
            prev?.uncaughtException(t, e)
        }
    }

    /** 内存吃紧时先让图片缓存吐出来：封面是唯一能"随时重建"的大块内存 */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        com.skeuo.music.util.Images.trimMemory(level)
    }

    override fun onLowMemory() {
        super.onLowMemory()
        com.skeuo.music.util.Images.trimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
    }

    companion object {
        /** Application 上下文：进程级单例，不会泄漏 Activity（lint 对静态 Context 一律警告） */
        @SuppressLint("StaticFieldLeak")
        @JvmStatic
        lateinit var ctx: Context
            private set

        /** 是否处于前台（排障日志用：后台断流时一眼能看出） */
        @Volatile
        @JvmStatic
        var foreground: Boolean = false
    }
}
