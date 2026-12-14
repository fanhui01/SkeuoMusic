package com.skeuo.music.util

import org.junit.Assert.assertEquals
import org.junit.Test

/** 专辑艺术家只取主艺人：feat 曲目不能被拆成另一张专辑 */
class ArtistsTest {

    @Test
    fun dropsFeaturedArtists() {
        assertEquals("陈奕迅", Artists.primary("陈奕迅 feat. 王菲"))
        assertEquals("陈奕迅", Artists.primary("陈奕迅 featuring 王菲"))
        assertEquals("A", Artists.primary("A ft. B"))
        assertEquals("A", Artists.primary("A ft B"))
        assertEquals("A", Artists.primary("A Feat. B"))
    }

    @Test
    fun dropsCoArtists() {
        assertEquals("A", Artists.primary("A/B"))
        assertEquals("A", Artists.primary("A & B"))
        assertEquals("A", Artists.primary("A、B"))
        assertEquals("A", Artists.primary("A, B"))
        assertEquals("A", Artists.primary("A，B"))
    }

    @Test
    fun keepsSingleArtist() {
        assertEquals("周杰伦", Artists.primary("周杰伦"))
        assertEquals("周杰伦", Artists.primary("  周杰伦  "))
        assertEquals("", Artists.primary(""))
        assertEquals("", Artists.primary("   "))
    }
}
