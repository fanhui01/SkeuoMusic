package com.skeuo.music.ui

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import com.skeuo.music.BuildConfig
import com.skeuo.music.util.BugLog
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** 日志面板的外观预览（仅测试期，输出到 /tmp/skeuo-preview/ui） */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w360dp-h640dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LogPanelPreviewTest {

    @Test
    fun render() {
        // 日志面板只在 debug 版存在；release 单测不重复生成预览
        if (!BuildConfig.DEBUG) return
        val act = Robolectric.buildActivity(Activity::class.java).setup().get()
        BugLog.log("app", "==== 开始记录 ====")
        BugLog.log("app", "设备 Xiaomi 14 / Android 15 (SDK 35) / arm64-v8a")
        BugLog.log("player", "prepare id=186855 q=1 startAt=-1 bf=true")
        BugLog.log("usb", "desc uac2=false clock=0 ac=1 speed=480 alts=6")
        BugLog.log("usb", "pick alt=1 ep=0x01 epMax=180 intv=1 hs=true pktMs=0.125 spp=5.513 npkts=32 bps=2")
        BugLog.log("usb", "ready DAC 44100Hz 16bit hs=true speed=480 interval=1 epMax=180")
        BugLog.log("pcm", "output=UAC 44100 Hz 2ch 16bit")
        BugLog.log("state", "playing=1 pos=12340 dur=269000 backend=UAC q=1 bf=1 ex=1 uac=1 out=44.1kHz/16bit mode=0")
        BugLog.log("state", "pcm{pos=12340 rate=44100 src=s16/2ch out=s16/2ch base=0 head0=0 head=544000 written=545000 playing=1 frozen=-1 dur=269000 usb[frames=544000 sil=0 rate=44100 spp=5.513 npkts=32 paused=0 cal=1/1 hz=44100 under=0 urbs=4200 err=0 used=52920 cap=26460]}")
        BugLog.log("mark", "==== 用户打点 ====")
        BugLog.log("player", "pause(pcm) pos=12400")
        BugLog.log("state", "playing=0 pos=12400 dur=269000 backend=UAC q=1 bf=1 ex=1 uac=1 out=44.1kHz/16bit mode=0")
        BugLog.log("state", "pcm{pos=12400 rate=44100 src=s16/2ch out=s16/2ch base=0 head0=0 head=546800 written=545000 playing=0 frozen=12400 dur=269000 usb[frames=546800 sil=2800 rate=44100 spp=5.513 npkts=32 paused=1 cal=1/1 hz=44100 under=0 urbs=4220 err=0 used=52000 cap=26460]}")

        val panel = LogPanel(act).apply { open() }
        act.setContentView(panel)

        val w = 1080
        val h = 1920
        panel.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)
        )
        panel.layout(0, 0, w, h)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        panel.draw(Canvas(bmp))

        val dir = File("/tmp/skeuo-preview/ui")
        if (!dir.exists()) dir.mkdirs()
        File(dir, "16_日志面板.png").outputStream().use {
            bmp.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }
}
