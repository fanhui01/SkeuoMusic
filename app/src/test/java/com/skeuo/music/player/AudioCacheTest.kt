package com.skeuo.music.player

import com.skeuo.music.player.AudioCache.Entry
import com.skeuo.music.util.Prefs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 缓存三个参数的裁决规则。
 *
 * 这组测试存在的理由很具体：**天数、容量、在用保护会同时命中同一首歌**，
 * 若没有确定的优先级，两套淘汰逻辑会互相"复活"对方的删除动作
 * （比如按时间判它过期、按容量又算它占地方，删两遍 / 算两遍）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AudioCacheTest {

    private val day = 24L * 60L * 60L * 1000L
    private val now = 1_600_000_000_000L

    @Before
    fun setUp() {
        Prefs.cacheEnabled = true
        Prefs.cacheDays = 7
        Prefs.cacheMaxMb = 4096
        AudioCache.clearAll()
    }

    @After
    fun tearDown() {
        AudioCache.clearAll()
    }

    private fun e(key: String, mb: Long, ageDays: Long, pinned: Boolean = false) =
        Entry(key, mb * 1024 * 1024, now - ageDays * day, pinned)

    // ------------------------------------------------------------ 单参数

    /** 天数 = 0 是"不按时间淘汰"，**不是**关闭缓存：老文件必须留着 */
    @Test
    fun daysZeroNeverExpires() {
        val entries = listOf(e("a", 10, 999), e("b", 10, 400))
        val out = AudioCache.planEvict(entries, now, days = 0, maxBytes = 4096L * 1024 * 1024)
        assertTrue("天数不限时不该删任何文件: $out", out.isEmpty())
    }

    /** 容量 = 0 是"不限容量"：再大也不删 */
    @Test
    fun capacityZeroNeverEvicts() {
        val entries = listOf(e("a", 5000, 0), e("b", 5000, 0))
        val out = AudioCache.planEvict(entries, now, days = 7, maxBytes = 0)
        assertTrue("容量不限时不该删任何文件: $out", out.isEmpty())
    }

    @Test
    fun expiresOnlyWhatIsOlderThanDays() {
        val entries = listOf(e("old", 10, 8), e("fresh", 10, 6))
        val out = AudioCache.planEvict(entries, now, days = 7, maxBytes = 4096L * 1024 * 1024)
        assertEquals(listOf("old"), out)
    }

    @Test
    fun capacityEvictsOldestFirst() {
        // 3 首各 100MB，上限 250MB → 只能留 2 首，删最久没听的 a
        val entries = listOf(e("a", 100, 3), e("b", 100, 2), e("c", 100, 1))
        val out = AudioCache.planEvict(entries, now, days = 0, maxBytes = 250L * 1024 * 1024)
        assertEquals(listOf("a"), out)
    }

    // ------------------------------------------------------------ 多参数冲突

    /**
     * 同时"过期"和"超容量"：过期项先被剔除，容量按**剔除后的剩余量**算，
     * 所以不需要为了腾地方再删别人，也不能把同一个 key 算两遍。
     */
    @Test
    fun expiredFilesAreNotCountedAgainstCapacityTwice() {
        // 过期那首 100MB、未过期两首共 200MB，上限 250MB
        val entries = listOf(e("expired", 100, 30), e("x", 100, 1), e("y", 100, 1))
        val out = AudioCache.planEvict(entries, now, days = 7, maxBytes = 250L * 1024 * 1024)
        assertEquals("只该删过期的那首", listOf("expired"), out)
        assertEquals("不能重复计数", out.distinct().size, out.size)
    }

    /** 保护优先：既过期又超容量，正在播的那首也不能删 */
    @Test
    fun pinnedSurvivesBothRules() {
        val entries = listOf(
            e("playing", 300, 99, pinned = true),   // 又老又大，但正在播
            e("other", 100, 1)
        )
        val out = AudioCache.planEvict(entries, now, days = 7, maxBytes = 200L * 1024 * 1024)
        assertFalse("受保护的不许删", out.contains("playing"))
        assertEquals(listOf("other"), out)
    }

    /** 保护项自己就超上限：允许超限，不为凑数字删正在播的 */
    @Test
    fun pinnedAloneOverLimitKeepsFile() {
        val entries = listOf(e("playing", 900, 0, pinned = true))
        val out = AudioCache.planEvict(entries, now, days = 7, maxBytes = 100L * 1024 * 1024)
        assertTrue("宁可超限也不删: $out", out.isEmpty())
    }

    /** 三个条件同时命中不同文件：互相不干扰，各删各的 */
    @Test
    fun allThreeConditionsAtOnce() {
        val entries = listOf(
            e("playing", 200, 99, pinned = true),  // 保护 + 过期 → 留
            e("stale", 100, 20),                   // 过期 → 删
            e("big1", 100, 3),                     // 容量 → 删（最久没听）
            e("big2", 100, 2)                      // 容量 → 留（够用了）
        )
        // 上限 250MB：剔除 stale 后剩 400MB（playing 200 + big1 100 + big2 100）。
        // 按最久没听先删 big1 → 300MB 仍超 → 再删 big2 → 200MB（全是受保护的 playing），停。
        val out = AudioCache.planEvict(entries, now, days = 7, maxBytes = 250L * 1024 * 1024)
        assertEquals(listOf("stale", "big1", "big2"), out)
    }

    // ------------------------------------------------------------ 落盘原子性

    /** 写满预期长度才提交；半截文件必须消失，绝不能出现在命中里 */
    @Test
    fun teeCommitsOnlyWhenComplete() {
        val k = AudioCache.key(99001, 2)
        val tee = AudioCache.tee(k, 10)!!
        tee.write(ByteArray(4) { 1 })
        tee.write(ByteArray(6) { 2 })
        tee.close()

        val f = AudioCache.hit(k)
        assertNotNull("写满应提交并命中", f)
        assertEquals(10L, f!!.length())
        assertFalse("不应留下 .part", AudioCache.partOf(k).exists())
    }

    @Test
    fun teeDropsShortFile() {
        val k = AudioCache.key(99002, 2)
        val tee = AudioCache.tee(k, 10)!!
        tee.write(ByteArray(4) { 1 })
        tee.close()

        assertNull("没写满不能命中", AudioCache.hit(k))
        assertFalse("不能留 .flac", AudioCache.fileOf(k).exists())
        assertFalse("不能留 .part", AudioCache.partOf(k).exists())
    }

    /** 拿到不完整长度（-1，分块传输）时直接不缓存，不制造半截文件 */
    @Test
    fun teeRejectsUnknownLength() {
        assertNull(AudioCache.tee(AudioCache.key(99003, 1), -1))
        assertNull(AudioCache.tee(AudioCache.key(99003, 1), 0))
    }

    /** 关掉总开关后：不写、不命中 */
    @Test
    fun disabledCacheNeitherWritesNorHits() {
        Prefs.cacheEnabled = false
        assertNull(AudioCache.tee(AudioCache.key(99004, 1), 100))
        assertNull(AudioCache.hit(AudioCache.key(99004, 1)))
    }

    /** .part 永远不参与命中（进程被杀留下的残骸） */
    @Test
    fun partFileIsNeverAHit() {
        val k = AudioCache.key(99005, 3)
        AudioCache.partOf(k).writeBytes(ByteArray(64))
        assertNull(AudioCache.hit(k))
        AudioCache.partOf(k).delete()
    }

    /** 不同音质档位必须是不同文件，否则会拿 320k 当 24bit 播 */
    @Test
    fun qualityIsPartOfKey() {
        assertTrue(AudioCache.key(1, 1) != AudioCache.key(1, 3))
    }

    /** 清理时保留正在播的那首 */
    @Test
    fun clearAllKeepsPinned() {
        val playing = AudioCache.key(99006, 2)
        val other = AudioCache.key(99007, 2)
        AudioCache.fileOf(playing).writeBytes(ByteArray(8))
        AudioCache.fileOf(other).writeBytes(ByteArray(8))
        AudioCache.protect(playing)
        try {
            val n = AudioCache.clearAll()
            assertEquals(1, n)
            assertTrue("正在播的不能被清掉", AudioCache.fileOf(playing).exists())
            assertFalse(AudioCache.fileOf(other).exists())
        } finally {
            AudioCache.unprotect(playing)
        }
    }
}
