package com.portablediva.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class DscValidatorFTailTest {
    private fun chart(targets: Int, tailWords: IntArray): ByteArray {
        val words = ArrayList<Int>()
        words.add(0x12020220)
        for (i in 0 until targets) {
            words.add(1); words.add(100000 + i * 50000)
            words.add(6); repeat(11) { words.add(if (it == 0) 1 else 0) }
        }
        for (w in tailWords) words.add(w)
        val bb = ByteBuffer.allocate(words.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (w in words) bb.putInt(w)
        return bb.array()
    }

    @Test
    fun acceptsFChartWithLeftoverTail() {
        assertEquals(null, DscValidator.validateError(chart(20, intArrayOf(0x5A3C1E77, 0x7FFF0001))))
    }

    @Test
    fun acceptsCleanFChart() {
        assertEquals(null, DscValidator.validateError(chart(20, intArrayOf(0))))
    }

    private fun timeChart(junkWords: Int): ByteArray {
        val words = ArrayList<Int>()
        words.add(0x12020220)
        for (i in 0 until 20) { words.add(1); words.add(100000 + i * 50000) }
        repeat(junkWords) { words.add(0x5A3C1E77) }
        val bb = ByteBuffer.allocate(words.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (w in words) bb.putInt(w)
        return bb.array()
    }

    @Test
    fun toleratesShortTail() {
        assertEquals(null, DscValidator.validateError(timeChart(2)))
    }

    @Test
    fun rejectsLongJunk() {
        assertNotNull(DscValidator.validateError(timeChart(10)))
    }
}
