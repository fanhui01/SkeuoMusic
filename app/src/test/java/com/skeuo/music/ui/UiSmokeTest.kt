package com.skeuo.music.ui

import android.graphics.Canvas
import android.graphics.Color
import android.os.Build
import android.util.SparseArray
import android.widget.LinearLayout
import androidx.test.core.app.ApplicationProvider
import com.skeuo.music.App
import com.skeuo.music.api.Comment
import com.skeuo.music.api.Song
import com.skeuo.music.player.Player
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Config

/**
 * 在 JVM 上把界面真正构建并绘制一遍的冒烟测试：
 * 覆盖 Activity 启动、四个页面构建、拟物控件绘制、列表行绑定。
 * 仅测试期依赖，不进 APK。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UiSmokeTest {

    @Before
    fun setup() {
        App.ctx
    }

    private fun sample(): List<Song> = listOf(
        Song(1L, "晴天", "周杰伦", "叶惠美", "", 269000),
        Song(2L, "稻香", "周杰伦", "魔杰座", "", 223000)
    )

    @Test
    fun activityAndPagesBuild() {
        val act = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        assertTrue(act.window.decorView is android.view.ViewGroup)
        for (i in 0..3) {
            act.show(i)
            val page = act.page(i)
            page.measure(360 * 3, 640 * 3)
            page.layout(0, 0, 360 * 3, 640 * 3)
            val c = Canvas(android.graphics.Bitmap.createBitmap(360, 640, android.graphics.Bitmap.Config.ARGB_8888))
            page.draw(c)
        }
    }

    @Test
    fun widgetsDraw() {
        val ctx: android.content.Context = ApplicationProvider.getApplicationContext()
        val views = listOf(
            SkeuButton(ctx).apply { text = "登录"; icon = Icons.COMMENT; primary = true },
            HiResBadge(ctx),
            TurntableView(ctx),
            LcdView(ctx).apply { title = "晴天"; artist = "周杰伦"; position = 83_000L; total = 269_000L; track = 3; playing = true },
            LyricsView(ctx).apply {
                lines = listOf(
                    com.skeuo.music.util.Lrc.Line(0L, "故事的小黄花"),
                    com.skeuo.music.util.Lrc.Line(3000L, "从出生那年就飘着"),
                    com.skeuo.music.util.Lrc.Line(6000L, "童年的荡秋千")
                )
                timeProvider = { 4000L }
            },
            NavBarView(ctx, 24).apply { title = "唱片机"; rightIcon = Icons.BACK }
        )
        val bmp = android.graphics.Bitmap.createBitmap(300, 300, android.graphics.Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        views.forEach { v ->
            v.measure(300, 300)
            v.layout(0, 0, 300, 300)
            v.draw(c)
        }
        // 以前是 `… || true`，断言恒真：控件画空、画崩都照样绿，这个冒烟测试等于没有。
        // 改成"整张画布上至少有一个不透明像素"，绘制回归才真的拦得住。
        var painted = 0
        for (x in 0 until bmp.width) {
            for (y in 0 until bmp.height) {
                if (bmp.getPixel(x, y) != Color.TRANSPARENT) painted++
            }
        }
        assertTrue("这五个控件一个像素都没画出来", painted > 0)
    }

    @Test
    fun listRowsBind() {
        val ctx: android.content.Context = ApplicationProvider.getApplicationContext()
        val songs = sample()
        val row = SongRow(ctx)
        row.bind(songs[0], 0, true)
        row.bind(songs[1], 1, false)
        val cmt = CommentRow(ctx)
        cmt.bind(Comment(9L, "听众", "", "好听", System.currentTimeMillis(), 42))
        val bmp = android.graphics.Bitmap.createBitmap(320, 120, android.graphics.Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        listOf(row, cmt).forEach {
            it.measure(320, 120)
            it.layout(0, 0, 320, 120)
            it.draw(c)
        }
    }

    @Test
    fun playerQueueState() {
        Player.setQueue(sample())
        assertTrue(Player.queue.size == 2)
        assertTrue(Player.current()?.id == 1L)   // 入队后默认指向第一首
        Player.seek(1000)
        assertTrue(Player.position >= 0)
        Player.stop(ApplicationProvider.getApplicationContext())
        assertTrue(Player.current() == null)
    }
}
