package com.portablediva.app

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.ByteBuffer

object UsmVideo {

    private class NonClosingInputStream(inner: InputStream) : FilterInputStream(inner) {
        override fun close() {
        }
    }

    private fun le16(b: ByteArray, p: Int): Int =
        (b[p].toInt() and 0xFF) or ((b[p + 1].toInt() and 0xFF) shl 8)

    private fun le32(b: ByteArray, p: Int): Long =
        (0..3).fold(0L) { v, i -> v or ((b[p + i].toLong() and 0xFF) shl (i * 8)) }

    private fun le64(b: ByteArray, p: Int): Long =
        (0..7).fold(0L) { v, i -> v or ((b[p + i].toLong() and 0xFF) shl (i * 8)) }

    private fun skipFully(input: DataInputStream, length: Long) {
        require(length >= 0) { "Invalid USM skip length" }
        var left = length
        while (left > 0) {
            val skipped = input.skipBytes(left.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            if (skipped <= 0) {
                if (input.read() < 0) throw EOFException("Truncated USM stream")
                left--
            } else {
                left -= skipped
            }
        }
    }

    private fun extractIvf(source: InputStream, output: File) {
        val input = DataInputStream(BufferedInputStream(NonClosingInputStream(source), 256 * 1024))
        output.outputStream().buffered(256 * 1024).use { ivf ->
            val header = ByteArray(32)
            val buffer = ByteArray(256 * 1024)
            var first = true
            while (true) {
                try {
                    input.readFully(header)
                } catch (_: EOFException) {
                    break
                }
                val magic = String(header, 0, 4, Charsets.US_ASCII)
                if (first) require(magic == "CRID") { "Unrecognized USM header" }
                first = false
                val size = ByteBuffer.wrap(header, 4, 4).int.toLong() and 0xFFFFFFFFL
                val offset = ((header[8].toInt() and 0xFF) shl 8) or (header[9].toInt() and 0xFF)
                val padding = ((header[10].toInt() and 0xFF) shl 8) or (header[11].toInt() and 0xFF)
                val flags = ((header[14].toInt() and 0xFF) shl 8) or (header[15].toInt() and 0xFF)
                val payload = size - offset - padding
                require(size in 24..(64L * 1024 * 1024) && offset >= 24 && payload >= 0) {
                    "Corrupted USM block"
                }
                skipFully(input, (offset - 24).toLong())
                if (magic == "@SFV" && (flags and 3) == 0 && header[12].toInt() == 0) {
                    var left = payload
                    while (left > 0) {
                        val n = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                        if (n < 0) throw EOFException("Truncated USM video stream")
                        ivf.write(buffer, 0, n)
                        left -= n
                    }
                } else {
                    skipFully(input, payload)
                }
                skipFully(input, padding.toLong())
            }
        }
        check(output.length() > 44) { "USM contains no video track" }
    }

    private fun muxIvfToWebm(ivf: File, output: File) {
        DataInputStream(BufferedInputStream(ivf.inputStream(), 256 * 1024)).use { input ->
            val header = ByteArray(32)
            input.readFully(header)
            val sig = String(header, 0, 4, Charsets.US_ASCII)
            val fourcc = String(header, 8, 4, Charsets.US_ASCII)
            require(sig == "DKIF") { "Unsupported USM container (expected IVF)" }
            val mime = when (fourcc) {
                "VP90" -> MediaFormat.MIMETYPE_VIDEO_VP9
                "VP80" -> MediaFormat.MIMETYPE_VIDEO_VP8
                else -> throw IllegalArgumentException("Unsupported USM codec: $fourcc")
            }
            val width = le16(header, 12)
            val height = le16(header, 14)
            val rate = le32(header, 16)
            val scale = le32(header, 20)
            require(width in 1..8192 && height in 1..8192 && rate > 0 && scale > 0) {
                "Invalid IVF video parameters"
            }
            val format = MediaFormat.createVideoFormat(mime, width, height)
            val muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM)
            var started = false
            try {
                val track = muxer.addTrack(format)
                muxer.start()
                started = true
                var frame = ByteArray(256 * 1024)
                var frameBuf = ByteBuffer.wrap(frame)
                val frameHeader = ByteArray(12)
                val info = MediaCodec.BufferInfo()
                var count = 0
                while (true) {
                    try {
                        input.readFully(frameHeader)
                    } catch (_: EOFException) {
                        break
                    }
                    val size = le32(frameHeader, 0)
                    require(size in 1..(16L * 1024 * 1024)) { "Invalid IVF frame size" }
                    val sizeInt = size.toInt()
                    if (frame.size < sizeInt) {
                        frame = ByteArray(sizeInt)
                        frameBuf = ByteBuffer.wrap(frame)
                    }
                    input.readFully(frame, 0, sizeInt)
                    val timestamp = le64(frameHeader, 4)
                    val b0 = frame[0].toInt() and 0xFF
                    val isKey = if (fourcc == "VP90") {
                        val profile = ((b0 ushr 5) and 1) or (((b0 ushr 4) and 1) shl 1)
                        if (profile == 3) {
                            (b0 and 0x04) == 0 && (b0 and 0x02) == 0
                        } else {
                            (b0 and 0x08) == 0 && (b0 and 0x04) == 0
                        }
                    } else {
                        (b0 and 0x01) == 0
                    }
                    info.set(
                        0,
                        sizeInt,
                        timestamp * scale * 1_000_000L / rate,
                        if (isKey) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    )
                    frameBuf.position(0)
                    frameBuf.limit(sizeInt)
                    muxer.writeSampleData(track, frameBuf, info)
                    count++
                }
                check(count > 0) { "USM has no video frames" }
            } finally {
                if (started) {
                    try { muxer.stop() } catch (_: Exception) {}
                }
                try { muxer.release() } catch (_: Exception) {}
            }
        }
    }

    fun convertStreamToWebm(source: InputStream, destination: File): Boolean {
        destination.parentFile?.mkdirs()
        val ivf = File(destination.parentFile, destination.name + ".ivf.tmp")
        val partial = File(destination.parentFile, destination.name + ".webm.tmp")
        return try {
            extractIvf(source, ivf)
            muxIvfToWebm(ivf, partial)
            if (destination.exists()) destination.delete()
            partial.renameTo(destination)
        } finally {
            try { ivf.delete() } catch (_: Exception) {}
            try { partial.delete() } catch (_: Exception) {}
        }
    }
}
