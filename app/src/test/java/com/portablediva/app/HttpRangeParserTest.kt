package com.portablediva.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HttpRangeParserTest {

    @Test
    fun parsesExplicitRange() {
        val r = HttpRangeParser.parse("bytes=100-249", 1000)
        assertEquals(ByteRange(100, 249), r)
        assertEquals(150L, r?.length)
    }

    @Test
    fun parsesOpenEndedRange() {
        val r = HttpRangeParser.parse("bytes=500-", 1000)
        assertEquals(ByteRange(500, 999), r)
    }

    @Test
    fun parsesSuffixRange() {
        val r = HttpRangeParser.parse("bytes=-500", 1000)
        assertEquals(ByteRange(500, 999), r)
    }

    @Test
    fun clampsOversizedSuffixRangeToFileStart() {
        val r = HttpRangeParser.parse("bytes=-5000", 1000)
        assertEquals(ByteRange(0, 999), r)
    }

    @Test
    fun rejectsInvalidRanges() {
        assertNull(HttpRangeParser.parse("bytes=1000-1200", 1000))
        assertNull(HttpRangeParser.parse("bytes=300-100", 1000))
        assertNull(HttpRangeParser.parse("bytes=-0", 1000))
        assertNull(HttpRangeParser.parse("items=0-10", 1000))
    }

    @Test
    fun reportsMultiRangeAsUnsupported() {
        val res = HttpRangeParser.parseResult("bytes=100-200,300-400", 1000)
        assertEquals(RangeParseResult.MultiRangeUnsupported, res)
        assertNull(HttpRangeParser.parse("bytes=100-200,300-400", 1000))
    }
}
