package com.skeuo.music.api

import com.skeuo.music.util.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 红心接口的 CSRF 回归测试。
 *
 * 历史故障：二维码登录只下发 MUSIC_U，不下发 __csrf，而点赞请求把
 * csrf_token 写死成空串，服务端一律返回 301「需要登录」——
 * 表现为歌单能正常浏览，但点红心必然失败。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LikeCsrfTest {

    @Before
    fun reset() {
        Prefs.cookie = ""
        val f = Api::class.java.getDeclaredField("csrfCache")
        f.isAccessible = true
        f.set(Api, "")
    }

    @Test
    fun mergeKeepsLoginAndNewCsrf() {
        Prefs.cookie = "MUSIC_U=abc123; NMTID=xyz"
        val merged = Prefs.mergeCookies(listOf("__csrf=deadbeefdeadbeef"))
        assertTrue("登录态必须保留", merged.contains("MUSIC_U=abc123"))
        assertTrue("新 __csrf 必须写入", merged.contains("__csrf=deadbeefdeadbeef"))
        assertTrue("已知 cookie 不应被丢掉", merged.contains("NMTID=xyz"))
    }

    @Test
    fun mergeDoesNotDropExistingCsrf() {
        Prefs.cookie = "MUSIC_U=abc123; __csrf=keepme"
        val merged = Prefs.mergeCookies(listOf("MUSIC_U=abc123"))
        assertTrue("已有 __csrf 不能被丢掉", merged.contains("__csrf=keepme"))
    }

    @Test
    fun csrfIsStableAndPersisted() {
        Prefs.cookie = "MUSIC_U=abc123"
        val first = csrfOf()
        assertTrue("缺失时必须生成非空 csrf", first.isNotEmpty())
        assertEquals("长度应为 16", 16, first.length)
        assertEquals("同一登录态下必须稳定", first, csrfOf())
        assertTrue("必须写回 Cookie", Prefs.cookie.contains("__csrf=$first"))
        assertTrue("写回时不能丢掉 MUSIC_U", Prefs.cookie.contains("MUSIC_U=abc123"))
    }

    /** csrf() 是内部实现，这里通过反射调用，避免为测试放宽可见性 */
    private fun csrfOf(): String {
        val m = Api::class.java.getDeclaredMethod("csrf")
        m.isAccessible = true
        return m.invoke(Api) as String
    }
}
