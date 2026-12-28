package com.portablediva.app

import android.content.Context
import android.util.Log
import java.io.ByteArrayInputStream
import java.io.FileInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.InflaterInputStream
import kotlin.math.min

class PakStore(private val context: Context, private val assetPath: String = "data/core.pak") {

    data class Entry(
        val id: String,
        val mime: String,
        val compressed: Boolean,
        val offset: Long,
        val storedLength: Long,
        val origLength: Long
    )

    private val entries = HashMap<String, Entry>()

    init {
        loadIndex()
    }

    private fun loadIndex() {
        try {
            val archiveSize = context.assets.openFd(assetPath).use { it.length }
            if (archiveSize < 12L) return

            context.assets.open(assetPath).use { raw ->
                val hdr = readExact(raw, 12)
                if (hdr[0] != 'P'.code.toByte() || hdr[1] != 'D'.code.toByte() ||
                    hdr[2] != 'V'.code.toByte() || hdr[3] != 'K'.code.toByte()
                ) return
                val hbuf = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
                val count = hbuf.getInt(8)
                if (count < 0 || count > MAX_ENTRY_COUNT) {
                    Log.w("PortableDIVA", "Invalid pak entry count: $count")
                    return
                }
                var headerBytesRead = 12L
                val parsed = ArrayList<Entry>(count)
                for (i in 0 until count) {
                    val idLen = readShortLE(raw)
                    val id = String(readExact(raw, idLen), Charsets.UTF_8)
                    val mimeLen = readShortLE(raw)
                    val mime = String(readExact(raw, mimeLen), Charsets.UTF_8)
                    val meta = ByteBuffer.wrap(readExact(raw, 25)).order(ByteOrder.LITTLE_ENDIAN)
                    headerBytesRead += 2L + idLen + 2L + mimeLen + 25L

                    val flags = meta.get(0).toInt() and 0xFF
                    val offset = meta.getLong(1)
                    val storedLen = meta.getLong(9)
                    val origLen = meta.getLong(17)
                    parsed.add(Entry(id, mime, (flags and 1) != 0, offset, storedLen, origLen))
                }
                for (entry in parsed) {
                    if (entry.id.isEmpty() || entry.mime.isEmpty() ||
                        entry.offset < headerBytesRead ||
                        entry.storedLength < 0L ||
                        entry.origLength < 0L ||
                        entry.offset > archiveSize ||
                        entry.storedLength > archiveSize - entry.offset
                    ) {
                        Log.w("PortableDIVA", "Skipping out-of-bounds pak entry ${entry.id}")
                        continue
                    }
                    entries[entry.id] = entry
                }
            }
        } catch (e: Exception) {
            Log.e("PortableDIVA", "Failed to index pak", e)
        }
    }

    fun getEntry(id: String): Entry? = entries[id]

    fun openStream(entry: Entry, rangeStart: Long = 0L, rangeLen: Long = entry.origLength): InputStream? {
        return try {
            val safeStart = rangeStart.coerceIn(0L, entry.origLength)
            val safeLen = rangeLen.coerceIn(0L, entry.origLength - safeStart)
            val afd = context.assets.openFd(assetPath)
            val fis = FileInputStream(afd.fileDescriptor)
            if (entry.compressed) {
                fis.channel.position(afd.startOffset + entry.offset)
                val bounded = BoundedCloseStream(fis, entry.storedLength) { afd.close() }
                val unmasked = XorInputStream(bounded, 0L)
                val inflated = InflaterInputStream(unmasked).use { it.readBytes() }
                val start = safeStart.toInt().coerceIn(0, inflated.size)
                val len = safeLen.toInt().coerceIn(0, inflated.size - start)
                ByteArrayInputStream(inflated, start, len)
            } else {
                fis.channel.position(afd.startOffset + entry.offset + safeStart)
                val bounded = BoundedCloseStream(fis, safeLen) { afd.close() }
                XorInputStream(bounded, safeStart)
            }
        } catch (e: Exception) {
            Log.w("PortableDIVA", "Failed opening pak entry ${entry.id}", e)
            null
        }
    }

    private fun readShortLE(ins: InputStream): Int {
        val b = readExact(ins, 2)
        return (b[0].toInt() and 0xFF) or ((b[1].toInt() and 0xFF) shl 8)
    }

    private fun readExact(ins: InputStream, n: Int): ByteArray {
        val out = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = ins.read(out, off, n - off)
            if (r < 0) throw IllegalStateException("Unexpected EOF")
            off += r
        }
        return out
    }

    private class BoundedCloseStream(
        private val inner: InputStream,
        private var remaining: Long,
        private val onClose: () -> Unit
    ) : InputStream() {
        override fun read(): Int {
            if (remaining <= 0L) return -1
            val b = inner.read()
            if (b >= 0) remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (remaining <= 0L) return -1
            val n = inner.read(b, off, min(len.toLong(), remaining).toInt())
            if (n > 0) remaining -= n
            return n
        }

        override fun close() {
            try { inner.close() } finally { onClose() }
        }
    }

    private class XorInputStream(
        private val inner: InputStream,
        private var pos: Long
    ) : InputStream() {
        override fun read(): Int {
            val b = inner.read()
            if (b < 0) return -1
            val out = b xor (KEY[(pos % KEY.size).toInt()].toInt() and 0xFF)
            pos++
            return out
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            val n = inner.read(b, off, len)
            if (n <= 0) return n
            for (i in 0 until n) {
                val k = KEY[((pos + i) % KEY.size).toInt()].toInt() and 0xFF
                b[off + i] = ((b[off + i].toInt() and 0xFF) xor k).toByte()
            }
            pos += n
            return n
        }

        override fun close() = inner.close()
    }

    companion object {
        private const val MAX_ENTRY_COUNT = 10_000
        private val KEY = byteArrayOf(
            0x5A, 0xA7.toByte(), 0x3C, 0x91.toByte(), 0xE4.toByte(), 0x28, 0x6F, 0xD3.toByte(),
            0x19, 0x8B.toByte(), 0x4E, 0xC2.toByte(), 0x77, 0xF5.toByte(), 0x0D, 0xB6.toByte()
        )
    }
}
