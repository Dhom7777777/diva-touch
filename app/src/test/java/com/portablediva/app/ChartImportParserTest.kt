package com.portablediva.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChartImportParserTest {

    @Test
    fun matchesExpectedPvDscNames() {
        assertEquals("easy", ChartScanner.matchPvDscDifficulty("pv_401_easy.dsc"))
        assertEquals("normal", ChartScanner.matchPvDscDifficulty("pv_401_normal.dsc"))
        assertEquals("hard", ChartScanner.matchPvDscDifficulty("pv_401_hard.dsc"))
        assertEquals("extreme", ChartScanner.matchPvDscDifficulty("pv_401_extreme.dsc"))
        assertEquals("extra_extreme", ChartScanner.matchPvDscDifficulty("pv_401_extreme_1.dsc"))
        assertNull(ChartScanner.matchPvDscDifficulty("random_chart.dsc"))
        assertNull(ChartScanner.matchPvDscDifficulty("pv_401_extreme_2.dsc"))
    }

    @Test
    fun parsesStarsTxtAndSongNameTxt() {
        val stars = ChartScanner.parseStarsText("easy=3.5\nnormal=5\nhard=6.5\nextreme=9\n")
        assertEquals(3.5, stars["easy"] ?: 0.0, 0.001)
        assertEquals(5.0, stars["normal"] ?: 0.0, 0.001)
        assertEquals(6.5, stars["hard"] ?: 0.0, 0.001)
        assertEquals(9.0, stars["extreme"] ?: 0.0, 0.001)
        assertEquals("Universe", ChartScanner.parseSongName("\nUniverse\n"))
    }

    @Test
    fun ignoresNonFiniteStarValues() {
        val stars = ChartScanner.parseStarsText("easy=NaN\nnormal=Infinity\nhard=7.5\n")
        assertNull(stars["easy"])
        assertNull(stars["normal"])
        assertEquals(7.5, stars["hard"] ?: 0.0, 0.001)
    }

    @Test
    fun computesDeterministicSha256SongIds() {
        val id1 = ChartScanner.computeSongId(0, "My_Song")
        val id2 = ChartScanner.computeSongId(0, "my_song")
        val id3 = ChartScanner.computeSongId(0, "Other_Song")
        val id4 = ChartScanner.computeSongId(1, "My_Song")
        assertEquals(id1, id2)
        assertNotEquals(id1, id3)
        assertNotEquals(id1, id4)
        assertTrue(id1.matches(Regex("^imp_0_[0-9a-f]{32}$")))
    }

    @Test
    fun preservesPeriodsInFolderFallbackTitles() {
        assertEquals("Mr.Music", ChartScanner.guessTitleFromFolderName("Mr.Music"))
        assertEquals("Dr.Funk Beat", ChartScanner.guessTitleFromFolderName("pv_102_Dr.Funk_Beat"))
    }
}
