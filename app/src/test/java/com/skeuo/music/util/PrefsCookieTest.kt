package com.skeuo.music.util

import android.app.Application
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Base64

/**
 * 会话 Cookie 存储回归：明文兼容 / 加密可用时往返、saveSession 四字段一致、
 * logout 清空登录态及旧 csrf 键、mergeCookies 合并与删除。
 *
 * AndroidKeyStore 在 Robolectric 下通常不可用，CookieCipher 会回退明文；
 * 因此只断言读回语义正确，密文相关断言仅在 CookieCipher.isEncrypted 为真时执行。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PrefsCookieTest {

    private lateinit var sp: SharedPreferences
    private var saved: Map<String, Any?> = emptyMap()

    @Before
    fun setUp() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        sp = app.getSharedPreferences("skeuo", 0)
        saved = sp.all.entries.associate { it.key to it.value }
        sp.edit().clear().commit()
        Prefs.cookie = ""
    }

    @After
    fun tearDown() {
        val e = sp.edit().clear()
        for ((k, v) in saved) {
            when (v) {
                is String -> e.putString(k, v)
                is Long -> e.putLong(k, v)
                is Int -> e.putInt(k, v)
                is Boolean -> e.putBoolean(k, v)
                is Float -> e.putFloat(k, v)
                is Set<*> -> {
                    @Suppress("UNCHECKED_CAST")
                    e.putStringSet(k, v as Set<String>)
                }
            }
        }
        e.commit()
    }

    private fun parseCookie(cookie: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (part in cookie.split(";")) {
            val idx = part.indexOf('=')
            if (idx <= 0) continue
            out[part.substring(0, idx).trim()] = part.substring(idx + 1).trim()
        }
        return out
    }

    private fun assertStoredCookieMatches(rawPlain: String) {
        val stored = sp.getString("cookie", "") ?: ""
        if (CookieCipher.isEncrypted(stored)) {
            assertNotEquals("加密落盘时不应保存明文", rawPlain, stored)
            assertEquals("密文应能解回原值", rawPlain, CookieCipher.decrypt(stored))
        } else {
            assertEquals("明文回退时应原样保存", rawPlain, stored)
        }
    }

    @Test
    fun cookie_set_readback_and_logged_flag() {
        val cookie = "MUSIC_U=abc; __csrf=xyz"
        Prefs.cookie = cookie
        assertEquals(cookie, Prefs.cookie)
        assertTrue(Prefs.logged)
        assertStoredCookieMatches(cookie)

        Prefs.cookie = ""
        assertEquals("", Prefs.cookie)
        assertFalse(Prefs.logged)
    }

    @Test
    fun saveSession_persists_uid_nick_avatar_and_cookie() {
        val cookie = "MUSIC_U=session-token; __csrf=csrf-token"
        val avatar = "https://p1.music.126.net/avatar.jpg"
        Prefs.saveSession(cookie, 123456789L, "小明", avatar)

        assertEquals(cookie, Prefs.cookie)
        assertTrue(Prefs.logged)
        assertEquals(123456789L, Prefs.uid)
        assertEquals("小明", Prefs.nickname)
        assertEquals(avatar, Prefs.avatar)
        assertStoredCookieMatches(cookie)
    }

    @Test
    fun logout_clears_session_and_legacy_csrf_keys() {
        Prefs.saveSession("MUSIC_U=abc; __csrf=xyz", 42L, "nick", "avatar")
        Prefs.vipType = 1
        sp.edit()
            .putString("csrf", "a")
            .putString("csrf_token", "b")
            .putString("csrf_cache", "c")
            .putString("__csrf", "d")
            .putString("unrelated", "keep")
            .commit()

        Prefs.logout()

        assertEquals("", Prefs.cookie)
        assertFalse(Prefs.logged)
        assertEquals(0L, Prefs.uid)
        assertEquals("", Prefs.nickname)
        assertEquals("", Prefs.avatar)
        assertEquals(0, Prefs.vipType)
        for (k in listOf("csrf", "csrf_token", "csrf_cache", "__csrf")) {
            assertFalse("logout 应移除旧 csrf 键 $k", sp.contains(k))
        }
        assertEquals("不相关键应保留", "keep", sp.getString("unrelated", ""))
    }

    @Test
    fun mergeCookies_merges_new_values_and_keeps_existing_allowed_fields() {
        Prefs.cookie = "MUSIC_U=old; __csrf=old-csrf; NMTID=keep; os=android"
        val merged = Prefs.mergeCookies(
            listOf(
                "MUSIC_U=new; Path=/; HttpOnly",
                "__csrf=new-csrf; Max-Age=3600",
                "IGNORED=1; Path=/",
                "MUSIC_A=music-a"
            )
        )

        val map = parseCookie(merged)
        assertEquals("new", map["MUSIC_U"])
        assertEquals("new-csrf", map["__csrf"])
        assertEquals("music-a", map["MUSIC_A"])
        assertEquals("旧 NMTID 应保留", "keep", map["NMTID"])
        assertEquals("旧 os 应保留", "android", map["os"])
        assertNull("非白名单字段不应写入", map["IGNORED"])
        assertEquals(merged, Prefs.cookie)
        assertTrue(Prefs.logged)
    }

    @Test
    fun mergeCookies_empty_value_removes_old_field_and_keeps_rest() {
        Prefs.cookie = "MUSIC_U=old; __csrf=old-csrf; NMTID=keep"
        val merged = Prefs.mergeCookies(listOf("__csrf=; Max-Age=0; Path=/"))

        val map = parseCookie(merged)
        assertNull("空值 Set-Cookie 应删除旧字段", map["__csrf"])
        assertFalse(merged.contains("__csrf"))
        assertEquals("old", map["MUSIC_U"])
        assertEquals("keep", map["NMTID"])
        assertEquals(merged, Prefs.cookie)

        val cleared = Prefs.mergeCookies(listOf("MUSIC_U=; Max-Age=0", "NMTID=; Max-Age=0"))
        assertEquals("清空全部登录字段后应为空串", "", cleared)
        assertEquals("", Prefs.cookie)
        assertFalse(Prefs.logged)
    }

    @Test
    fun corrupted_ciphertext_in_prefs_is_treated_as_logged_out() {
        val bad = CookieCipher.PREFIX + "!!!not-valid-base64"
        sp.edit().putString("cookie", bad).commit()

        assertEquals("损坏密文不能当明文返回，也不应崩溃", "", Prefs.cookie)
        assertFalse(Prefs.logged)
    }

    @Test
    fun cookieCipher_round_trip_if_encrypted_or_plaintext_fallback() {
        val plain = "MUSIC_U=abc; __csrf=xyz"
        val encrypted = CookieCipher.encrypt(plain)
        if (CookieCipher.isEncrypted(encrypted)) {
            assertNotEquals(plain, encrypted)
            assertEquals(plain, CookieCipher.decrypt(encrypted))
            assertEquals(plain, CookieCipher.decryptOrNull(encrypted))
        } else {
            assertEquals("Keystore 不可用时应回退明文", plain, encrypted)
            assertEquals(plain, CookieCipher.decrypt(encrypted))
        }
        assertEquals("", CookieCipher.encrypt(""))
        assertFalse(CookieCipher.isEncrypted(plain))
    }

    @Test
    fun cookieCipher_malformed_ciphertext_returns_null_or_original() {
        val bad = CookieCipher.PREFIX + "!!!not-base64"
        assertTrue(CookieCipher.isEncrypted(bad))
        assertNull(CookieCipher.decryptOrNull(bad))
        assertEquals(bad, CookieCipher.decrypt(bad))

        val truncated = CookieCipher.PREFIX + Base64.getEncoder().encodeToString(ByteArray(8))
        assertNull(CookieCipher.decryptOrNull(truncated))
        assertEquals(truncated, CookieCipher.decrypt(truncated))
    }
}
