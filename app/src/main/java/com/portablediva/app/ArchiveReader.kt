package com.portablediva.app

import android.content.Context
import android.net.Uri
import net.sf.sevenzipjbinding.ExtractAskMode
import net.sf.sevenzipjbinding.ExtractOperationResult
import net.sf.sevenzipjbinding.IArchiveExtractCallback
import net.sf.sevenzipjbinding.IInArchive
import net.sf.sevenzipjbinding.ISequentialOutStream
import net.sf.sevenzipjbinding.PropID
import net.sf.sevenzipjbinding.SevenZip
import net.sf.sevenzipjbinding.SevenZipException
import net.sf.sevenzipjbinding.impl.RandomAccessFileInStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.zip.ZipFile

object ArchiveReader {

    data class Entry(
        val index: Int,
        val path: String,
        val size: Long,
        val isFolder: Boolean
    )

    enum class Kind { ZIP, SEVEN_Z, RAR, FARC, UNKNOWN }

    fun detectKind(head: ByteArray, n: Int): Kind {
        if (n < 4) return Kind.UNKNOWN
        val b0 = head[0].toInt() and 0xFF
        val b1 = head[1].toInt() and 0xFF
        val b2 = head[2].toInt() and 0xFF
        val b3 = head[3].toInt() and 0xFF
        if (b0 == 0x50 && b1 == 0x4B &&
            ((b2 == 0x03 && b3 == 0x04) || (b2 == 0x05 && b3 == 0x06) || (b2 == 0x07 && b3 == 0x08))
        ) return Kind.ZIP
        if (n >= 6 && b0 == 0x37 && b1 == 0x7A && b2 == 0xBC && b3 == 0xAF &&
            (head[4].toInt() and 0xFF) == 0x27 && (head[5].toInt() and 0xFF) == 0x1C
        ) return Kind.SEVEN_Z
        if (b0 == 0x52 && b1 == 0x61 && b2 == 0x72 && b3 == 0x21) return Kind.RAR
        val magic = String(head, 0, 4, Charsets.US_ASCII)
        if (magic == "FArc" || magic == "FArC" || magic == "FARC") return Kind.FARC
        return Kind.UNKNOWN
    }

    fun detectKind(file: File): Kind {
        return try {
            val head = ByteArray(8)
            val n = FileInputStream(file).use { it.read(head) }
            detectKind(head, n)
        } catch (_: Exception) {
            Kind.UNKNOWN
        }
    }

    fun materializeUriToTemp(context: Context, uri: Uri, ext: String): File {
        if (uri.scheme == "file") {
            val f = File(uri.path ?: "")
            if (f.isFile) return f
        }
        val dir = File(context.cacheDir, "arc_stage").apply { mkdirs() }
        val tmp = File(dir, "in_${System.nanoTime()}.$ext")
        val ins = context.contentResolver.openInputStream(uri)
            ?: throw IOException("Could not open selected archive")
        ins.use { input ->
            FileOutputStream(tmp).use { output ->
                val buf = ByteArray(256 * 1024)
                while (true) {
                    val r = input.read(buf)
                    if (r <= 0) break
                    output.write(buf, 0, r)
                }
            }
        }
        return tmp
    }

    private fun <T> withSevenZip(file: File, block: (IInArchive) -> T): T {
        val raf = RandomAccessFile(file, "r")
        var inStream: RandomAccessFileInStream? = null
        var archive: IInArchive? = null
        try {
            inStream = RandomAccessFileInStream(raf)
            archive = SevenZip.openInArchive(null, inStream)
            return block(archive)
        } catch (e: SevenZipException) {
            throw IOException("Couldn't read archive: ${e.message ?: "unsupported or damaged file"}", e)
        } finally {
            try { archive?.close() } catch (_: Exception) {}
            try { inStream?.close() } catch (_: Exception) {}
            try { raf.close() } catch (_: Exception) {}
        }
    }

    fun listEntries(file: File): List<Entry> {
        return when (detectKind(file)) {
            Kind.ZIP -> {
                ZipFile(file).use { zf ->
                    val out = ArrayList<Entry>()
                    var i = 0
                    val en = zf.entries()
                    while (en.hasMoreElements()) {
                        val ze = en.nextElement()
                        out.add(Entry(i++, ze.name.replace('\\', '/'), ze.size.coerceAtLeast(0L), ze.isDirectory))
                    }
                    out
                }
            }
            Kind.SEVEN_Z, Kind.RAR -> withSevenZip(file) { arc ->
                val count = arc.numberOfItems
                val out = ArrayList<Entry>(count)
                for (i in 0 until count) {
                    val path = (arc.getProperty(i, PropID.PATH) as? String)?.replace('\\', '/') ?: continue
                    val isFolder = (arc.getProperty(i, PropID.IS_FOLDER) as? Boolean) == true
                    val size = (arc.getProperty(i, PropID.SIZE) as? Long) ?: 0L
                    out.add(Entry(i, path, size.coerceAtLeast(0L), isFolder))
                }
                out
            }
            else -> throw IOException("Unsupported archive format")
        }
    }

    fun extractToBytes(
        file: File,
        indices: Collection<Int>,
        maxBytesPerEntry: Long = 32L * 1024 * 1024
    ): Map<Int, ByteArray> {
        if (indices.isEmpty()) return emptyMap()
        val wanted = indices.distinct().sorted()
        val kind = detectKind(file)
        if (kind == Kind.ZIP) {
            val wantedSet = wanted.toHashSet()
            val out = HashMap<Int, ByteArray>(wanted.size)
            ZipFile(file).use { zf ->
                var i = 0
                val en = zf.entries()
                while (en.hasMoreElements()) {
                    val ze = en.nextElement()
                    val idx = i++
                    if (idx in wantedSet && !ze.isDirectory) {
                        zf.getInputStream(ze).use { ins ->
                            val baos = ByteArrayOutputStream()
                            val buf = ByteArray(65536)
                            var total = 0L
                            var exceeded = false
                            while (true) {
                                val r = ins.read(buf)
                                if (r <= 0) break
                                total += r
                                if (total > maxBytesPerEntry) { exceeded = true; break }
                                baos.write(buf, 0, r)
                            }
                            if (!exceeded) out[idx] = baos.toByteArray()
                        }
                    }
                }
            }
            return out
        }

        val out = HashMap<Int, ByteArray>(wanted.size)
        withSevenZip(file) { arc ->
            val idxArr = wanted.toIntArray()
            var curIdx = -1
            var curBaos: ByteArrayOutputStream? = null
            var curOverflow = false
            arc.extract(idxArr, false, object : IArchiveExtractCallback {
                override fun setTotal(total: Long) {}
                override fun setCompleted(complete: Long) {}
                override fun getStream(index: Int, extractAskMode: ExtractAskMode): ISequentialOutStream? {
                    if (extractAskMode != ExtractAskMode.EXTRACT) return null
                    curIdx = index
                    curOverflow = false
                    curBaos = ByteArrayOutputStream()
                    return ISequentialOutStream { data ->
                        val b = curBaos
                        if (b != null && !curOverflow) {
                            if (b.size().toLong() + data.size > maxBytesPerEntry) {
                                curOverflow = true
                                curBaos = null
                            } else {
                                b.write(data)
                            }
                        }
                        data.size
                    }
                }
                override fun prepareOperation(extractAskMode: ExtractAskMode) {}
                override fun setOperationResult(extractOperationResult: ExtractOperationResult) {
                    val b = curBaos
                    if (extractOperationResult == ExtractOperationResult.OK && b != null && !curOverflow && curIdx >= 0) {
                        out[curIdx] = b.toByteArray()
                    }
                    curBaos = null
                    curIdx = -1
                }
            })
        }
        return out
    }

    fun extractStreamed(
        file: File,
        indices: Collection<Int>,
        tempDir: File,
        onEntry: (index: Int, input: InputStream) -> Unit
    ) {
        if (indices.isEmpty()) return
        val wanted = indices.distinct().sorted()
        val kind = detectKind(file)
        if (kind == Kind.ZIP) {
            val wantedSet = wanted.toHashSet()
            ZipFile(file).use { zf ->
                var i = 0
                val en = zf.entries()
                while (en.hasMoreElements()) {
                    val ze = en.nextElement()
                    val idx = i++
                    if (idx in wantedSet && !ze.isDirectory) {
                        zf.getInputStream(ze).use { ins -> onEntry(idx, ins) }
                    }
                }
            }
            return
        }

        if (!tempDir.exists()) tempDir.mkdirs()
        val spillThreshold = 8 * 1024 * 1024
        withSevenZip(file) { arc ->
            val idxArr = wanted.toIntArray()
            var curIdx = -1
            var memBuf: ByteArrayOutputStream? = null
            var spillFile: File? = null
            var spillOut: FileOutputStream? = null
            var callbackError: Throwable? = null

            fun cleanupCurrent() {
                try { spillOut?.close() } catch (_: Exception) {}
                spillOut = null
                try { spillFile?.delete() } catch (_: Exception) {}
                spillFile = null
                memBuf = null
            }

            try {
                arc.extract(idxArr, false, object : IArchiveExtractCallback {
                    override fun setTotal(total: Long) {}
                    override fun setCompleted(complete: Long) {}
                    override fun getStream(index: Int, extractAskMode: ExtractAskMode): ISequentialOutStream? {
                        if (extractAskMode != ExtractAskMode.EXTRACT || callbackError != null) return null
                        cleanupCurrent()
                        curIdx = index
                        memBuf = ByteArrayOutputStream()
                        return ISequentialOutStream { data ->
                            if (callbackError != null) return@ISequentialOutStream data.size
                            try {
                                val fo = spillOut
                                if (fo != null) {
                                    fo.write(data)
                                } else {
                                    val mb = memBuf!!
                                    if (mb.size() + data.size > spillThreshold) {
                                        val sf = File(tempDir, "arc_e_${index}_${System.nanoTime()}.tmp")
                                        val fos = FileOutputStream(sf)
                                        fos.write(mb.toByteArray())
                                        fos.write(data)
                                        spillFile = sf
                                        spillOut = fos
                                        memBuf = null
                                    } else {
                                        mb.write(data)
                                    }
                                }
                            } catch (t: Throwable) {
                                callbackError = t
                            }
                            data.size
                        }
                    }

                    override fun prepareOperation(extractAskMode: ExtractAskMode) {}
                    override fun setOperationResult(extractOperationResult: ExtractOperationResult) {
                        val idx = curIdx
                        try { spillOut?.close() } catch (_: Exception) {}
                        spillOut = null
                        if (callbackError == null && extractOperationResult == ExtractOperationResult.OK && idx >= 0) {
                            try {
                                val sf = spillFile
                                val mb = memBuf
                                if (sf != null && sf.isFile) {
                                    FileInputStream(sf).use { ins -> onEntry(idx, ins) }
                                } else if (mb != null) {
                                    ByteArrayInputStream(mb.toByteArray()).use { ins -> onEntry(idx, ins) }
                                }
                            } catch (t: Throwable) {
                                callbackError = t
                            }
                        }
                        cleanupCurrent()
                        curIdx = -1
                    }
                })
            } finally {
                cleanupCurrent()
            }
            callbackError?.let { throw it }
        }
    }
}
