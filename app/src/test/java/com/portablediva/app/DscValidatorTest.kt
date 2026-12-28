package com.portablediva.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class DscValidatorTest {

    private fun words(vararg ints: Int): ByteArray {
        val buf = ByteBuffer.allocate(ints.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (v in ints) buf.putInt(v)
        return buf.array()
    }

    @Test
    fun acceptsArcadeFtAndMegaMixSignatures() {
        val validHeaders = intArrayOf(
            0x13122519,
            0x14050921,
            0x15021718,
            0x15122517,
            0x16030121,
            0x16030221
        )
        for (sig in validHeaders) {
            val data = words(sig, 1, 50000, 6, 0, 120000, 120000, 0, 120000, 500, 1, 32)
            assertTrue("Expected Arcade/FT/MM+ signature 0x${sig.toString(16)} to be accepted", DscValidator.isValidFtBytes(data))
        }
    }

    @Test
    fun acceptsNewClassicsAndFCharts() {
        val ncTypes = intArrayOf(0, 26, 27, 28, 29, 30, 31, 32, 33, 34, 35, 36, 37, 40)
        for (t in ncTypes) {
            val ftData = words(0x16030221, 1, 50000, 6, t, 120000, 120000, 0, 120000, 500, 1, 32)
            assertTrue("Expected FT+NC target type $t to be accepted", DscValidator.isValidFtBytes(ftData))
            val fData = words(0x12020220, 1, 50000, 6, t, -1, -1, 168000, 180000, -10000, -2, 300000, 500, 1200, 3, 32)
            assertTrue("Expected New Classics 0x12020220 target type $t to be accepted", DscValidator.isValidFtBytes(fData))
        }
    }

    @Test
    fun rejectsPvscAndPspSignatures() {
        val rejected = intArrayOf(
            0x00000001,
            0x10011502,
            0x11062015,
            0x43535650,
            0x50565343
        )
        for (sig in rejected) {
            assertFalse(
                "Expected signature 0x${sig.toString(16)} to be rejected",
                DscValidator.isValidFtBytes(words(sig, 1, 50000, 6, 0, 120000, 120000, 0, 120000, 500, 1, 32))
            )
        }
    }

    @Test
    fun rejectsUnalignedOrTooSmallFiles() {
        assertFalse(DscValidator.isValidFtBytes(byteArrayOf(1, 2, 3)))
        assertFalse(DscValidator.isValidFtBytes(byteArrayOf(1, 2, 3, 4, 5)))
    }
}
