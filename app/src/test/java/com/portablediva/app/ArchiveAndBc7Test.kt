package com.portablediva.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ArchiveAndBc7Test {

    @Test
    fun detectsZip7zRar4Rar5AndFarc() {
        val zip = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0, 0, 0, 0)
        val sevenZ = byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C, 0, 0)
        val rar4 = byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x00, 0)
        val rar5 = byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x01, 0)
        val farc = "FArC\u0000\u0000\u0000\u0000".toByteArray(Charsets.US_ASCII)
        val junk = byteArrayOf(0x00, 0x01, 0x02, 0x03)

        assertEquals(ArchiveReader.Kind.ZIP, ArchiveReader.detectKind(zip, zip.size))
        assertEquals(ArchiveReader.Kind.SEVEN_Z, ArchiveReader.detectKind(sevenZ, sevenZ.size))
        assertEquals(ArchiveReader.Kind.RAR, ArchiveReader.detectKind(rar4, rar4.size))
        assertEquals(ArchiveReader.Kind.RAR, ArchiveReader.detectKind(rar5, rar5.size))
        assertEquals(ArchiveReader.Kind.FARC, ArchiveReader.detectKind(farc, farc.size))
        assertEquals(ArchiveReader.Kind.UNKNOWN, ArchiveReader.detectKind(junk, junk.size))
    }

    @Test
    fun bc7DecoderProducesValidPixelsForMode6Block() {
        val block = ByteArray(16)
        block[0] = 0x40
        for (i in 1 until 16) block[i] = 0xFF.toByte()
        val px = Bc7Decoder.decode(block, 0, 4, 4)
        assertEquals(16, px.size)
        assertTrue(px.all { (it ushr 24) == 0xFF })
    }
}
