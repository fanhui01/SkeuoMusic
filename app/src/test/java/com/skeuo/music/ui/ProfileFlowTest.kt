package com.skeuo.music.ui

import android.view.View
import android.view.ViewGroup
import android.widget.ListView
import com.skeuo.music.api.Playlist
import com.skeuo.music.util.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 「我的」页：歌单列表 → 详情 → 返回 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w360dp-h800dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ProfileFlowTest {

    private fun find(root: View): ListView? {
        if (root is ListView) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) find(root.getChildAt(i))?.let { return it }
        }
        return null
    }

    @Test
    fun openPlaylistShowsDetailAndBack() {
        Prefs.cookie = "MUSIC_U=test; __csrf=test"
        Prefs.uid = 123456L
        Prefs.nickname = "测试用户"

        val act = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        act.show(3)
        val page = act.page(3)
        val lv = find(page) ?: error("歌单列表不存在")
        (lv.adapter as PlaylistAdapter).submit(
            listOf(Playlist(1L, "我喜欢的音乐", "", 10, 5), Playlist(2L, "测试歌单", "", 3, 0))
        )
        page.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY)
        )
        page.layout(0, 0, 1080, 1600)
        val first = lv.getChildAt(0) ?: error("列表未布局")
        first.performClick()   // 行自身绑定了点击事件

        // 进入详情后，标题条左上角出现返回箭头（右上角留给页面动作）
        val nav = findAny(act.window.decorView, NavBarView::class.java) as? NavBarView
        assertEquals("歌单详情应在左上角显示返回箭头", Icons.BACK, nav?.leftIcon)

        // 返回键回到歌单列表
        assertTrue("返回键应被详情页消费", (page as SkeuoPage).onBack())

        Prefs.logout()
    }

    private fun findAny(root: View, cls: Class<out View>): View? {
        if (cls.isInstance(root)) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findAny(root.getChildAt(i), cls)?.let { return it }
            }
        }
        return null
    }
}
