package com.portablediva.app

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.EOFException
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

object ZipDump {

    data class Entry(val name: String, val docId: String, val size: Long)

    fun list(context: Context, zip: Uri): List<Entry> {
        val pfd = context.contentResolver.openFileDescriptor(zip, "r") ?: throw IOException("can't open zip")
        pfd.use {
            FileInputStream(pfd.fileDescriptor).channel.use { ch ->
                val (cdOffset, cdSize, count) = findCentralDirectory(ch)
                val cd = readAt(ch, cdOffset, cdSize.toInt())
                val out = ArrayList<Entry>(count.toInt())
                var p = 0
                while (p + 46 <= cd.limit()) {
                    if (cd.getInt(p) != 0x02014b50) break
                    val method = cd.getShort(p + 10).toInt() and 0xFFFF
                    var csize = cd.getInt(p + 20).toLong() and 0xFFFFFFFFL
                    var usize = cd.getInt(p + 24).toLong() and 0xFFFFFFFFL
                    val nameLen = cd.getShort(p + 28).toInt() and 0xFFFF
                    val extraLen = cd.getShort(p + 30).toInt() and 0xFFFF
                    val commentLen = cd.getShort(p + 32).toInt() and 0xFFFF
                    var offset = cd.getInt(p + 42).toLong() and 0xFFFFFFFFL
                    val nameBytes = ByteArray(nameLen).also { cd.position(p + 46); cd.get(it) }
                    var e = p + 46 + nameLen
                    val extraEnd = e + extraLen
                    while (e + 4 <= extraEnd) {
                        val id = cd.getShort(e).toInt() and 0xFFFF
                        val len = cd.getShort(e + 2).toInt() and 0xFFFF
                        if (id == 0x0001) {
                            var q = e + 4
                            if (usize == 0xFFFFFFFFL) { usize = cd.getLong(q); q += 8 }
                            if (csize == 0xFFFFFFFFL) { csize = cd.getLong(q); q += 8 }
                            if (offset == 0xFFFFFFFFL) { offset = cd.getLong(q) }
                        }
                        e += 4 + len
                    }
                    val name = String(nameBytes, Charsets.UTF_8).replace('\\', '/')
                    if (!name.endsWith("/") && (method == 0 || method == 8))
                        out.add(Entry(name, "zip:$offset:$csize:$method", usize))
                    p = extraEnd + commentLen
                }
                return out
            }
        }
    }

    fun openEntry(context: Context, zip: Uri, docId: String): InputStream? {
        val parts = docId.split(':')
        if (parts.size != 4 || parts[0] != "zip") return null
        val headerOffset = parts[1].toLong()
        val csize = parts[2].toLong()
        val method = parts[3].toInt()
        val pfd = context.contentResolver.openFileDescriptor(zip, "r") ?: return null
        try {
            val ch = FileInputStream(pfd.fileDescriptor).channel
            val lh = readAt(ch, headerOffset, 30)
            if (lh.getInt(0) != 0x04034b50) throw IOException("bad zip entry header")
            val dataStart = headerOffset + 30 + (lh.getShort(26).toInt() and 0xFFFF) + (lh.getShort(28).toInt() and 0xFFFF)
            val raw = ChannelSlice(ch, dataStart, csize, pfd)
            return if (method == 8) InflaterInputStream(raw, Inflater(true), 64 * 1024) else raw
        } catch (e: Exception) {
            pfd.close()
            throw e
        }
    }

    private fun findCentralDirectory(ch: FileChannel): Triple<Long, Long, Long> {
        val size = ch.size()
        val tailLen = minOf(size, 65_557L).toInt()
        val tail = readAt(ch, size - tailLen, tailLen)
        var eocd = -1
        for (i in tailLen - 22 downTo 0) if (tail.getInt(i) == 0x06054b50) { eocd = i; break }
        if (eocd < 0) throw IOException("not a zip (no end record)")
        var count = (tail.getShort(eocd + 10).toInt() and 0xFFFF).toLong()
        var cdSize = tail.getInt(eocd + 12).toLong() and 0xFFFFFFFFL
        var cdOffset = tail.getInt(eocd + 16).toLong() and 0xFFFFFFFFL
        val loc = eocd - 20
        if (loc >= 0 && tail.getInt(loc) == 0x07064b50) {
            val z64 = readAt(ch, tail.getLong(loc + 8), 56)
            if (z64.getInt(0) == 0x06064b50) {
                count = z64.getLong(32)
                cdSize = z64.getLong(40)
                cdOffset = z64.getLong(48)
            }
        }
        if (cdSize > Int.MAX_VALUE) throw IOException("zip directory too big")
        return Triple(cdOffset, cdSize, count)
    }

    private fun readAt(ch: FileChannel, pos: Long, len: Int): ByteBuffer {
        val buf = ByteBuffer.allocate(len).order(ByteOrder.LITTLE_ENDIAN)
        var at = pos
        while (buf.hasRemaining()) {
            val n = ch.read(buf, at)
            if (n < 0) throw EOFException()
            at += n
        }
        buf.flip()
        return buf
    }

    private class ChannelSlice(
        private val ch: FileChannel,
        private var pos: Long,
        private var left: Long,
        private val pfd: ParcelFileDescriptor
    ) : InputStream() {
        private val one = ByteArray(1)

        override fun read(): Int = if (read(one, 0, 1) == 1) one[0].toInt() and 0xFF else -1

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left <= 0) return -1
            val want = minOf(len.toLong(), left).toInt()
            val n = ch.read(ByteBuffer.wrap(b, off, want), pos)
            if (n <= 0) return -1
            pos += n
            left -= n
            return n
        }

        override fun available(): Int = minOf(left, Int.MAX_VALUE.toLong()).toInt()

        override fun close() {
            try { ch.close() } finally { pfd.close() }
        }
    }
}
