package com.portablediva.app

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.StatFs
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPInputStream
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import java.util.zip.ZipInputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class ModZipImporter(private val context: Context) {

    data class ImportResult(
        val success: Boolean,
        val importedCount: Int,
        val songTitles: List<String>,
        val message: String
    )

    private data class NcSongSpec(
        val consoleDiffs: MutableMap<String, DiffEntry> = LinkedHashMap(),
        val arcadeDiffs: MutableMap<String, DiffEntry> = LinkedHashMap()
    )

    private data class DiffEntry(
        val diffKey: String,
        var scriptPath: String = "",
        var stars: Double = 8.0
    )

    private data class AltSongEntry(
        val index: Int,
        val audioPath: String,
        val vocalName: String
    )

    private data class PvSongDef(
        val pvId: String,
        val pvNum: Int,
        val modRootPrefix: String,
        var nameEn: String = "",
        var nameJp: String = "",
        var audioPath: String = "",
        var moviePath: String = "",
        var musicAuthor: String = "",
        var musicAuthorEn: String = "",
        var lyricsAuthor: String = "",
        var illustrator: String = "",
        var previewStart: Double = -1.0,
        var previewDuration: Double = -1.0,
        val altSongs: MutableList<AltSongEntry> = ArrayList(),
        val diffs: MutableMap<String, DiffEntry> = LinkedHashMap()
    )

    private enum class ActionKind {
        DSC, DSC_NC, AUDIO, VIDEO, USM_VIDEO, SPR_FARC, LOOSE_JACKET, LOOSE_BG, LOOSE_LOGO
    }

    private data class PlannedSong(
        val key: String,
        val folderName: String,
        val songDir: File,
        val title: String,
        val artist: String,
        val previewStart: Double,
        val previewDuration: Double,
        val stars: MutableMap<String, Double>,
        val originalNames: MutableMap<String, String> = LinkedHashMap(),
        val writtenDscs: MutableMap<String, File> = LinkedHashMap(),
        val ncDscs: MutableMap<String, File> = LinkedHashMap(),
        val ncStars: MutableMap<String, Double> = LinkedHashMap(),
        val ncDbDeclared: MutableSet<String> = HashSet(),
        val ncDbHasArcade: MutableSet<String> = HashSet(),
        var hasAudio: Boolean = false,
        var hasSprArtwork: Boolean = false,
        var hasJacket: Boolean = false,
        var hasBg: Boolean = false,
        var hasLogo: Boolean = false
    )

    private data class PlannedAction(
        val song: PlannedSong,
        val kind: ActionKind,
        val diffKey: String = "",
        val originalFileName: String = ""
    )

    private val farcClassicKey = "project_diva.bin".toByteArray(Charsets.US_ASCII)
    private val farcModernKey = byteArrayOf(
        0x13, 0x72, 0xD5.toByte(), 0x7B, 0x6E, 0x9E.toByte(), 0x31, 0xEB.toByte(),
        0xA2.toByte(), 0x39, 0xB8.toByte(), 0x3C, 0x15, 0x57, 0xC6.toByte(), 0xBB.toByte()
    )

    companion object {
        private const val REGISTRY_FILE = "imported-mods.json"
        private const val MIN_FREE_BYTES = 20L * 1024L * 1024L
        private const val OUT_OF_SPACE_MSG = "no free storage space available!"

        fun cleanupStaleCache(context: Context) {
            try {
                context.cacheDir?.listFiles()?.forEach { f ->
                    if (f.name.startsWith("mod_import_")) {
                        try { f.deleteRecursively() } catch (_: Exception) {}
                    }
                }
            } catch (_: Exception) {}
        }

        private fun isOutOfSpaceError(t: Throwable?): Boolean {
            var cur = t
            while (cur != null) {
                val msg = (cur.message ?: "").lowercase(Locale.ROOT)
                if (msg.contains("enospc") ||
                    msg.contains("no space left") ||
                    msg.contains("disk full") ||
                    msg.contains("not enough space") ||
                    msg.contains("storage full")
                ) {
                    return true
                }
                cur = cur.cause
            }
            return false
        }

        private fun hasEnoughFreeSpace(dir: File, minBytes: Long = MIN_FREE_BYTES): Boolean {
            return try {
                if (!dir.exists()) dir.mkdirs()
                val stat = StatFs(dir.absolutePath)
                stat.availableBytes >= minBytes
            } catch (_: Exception) {
                true
            }
        }
    }


    fun getImportedModPacksJson(destRoot: File): String {
        val regFile = File(destRoot, REGISTRY_FILE)
        val out = JSONArray()
        if (!regFile.isFile) return out.toString()
        return try {
            val root = JSONObject(regFile.readText(Charsets.UTF_8))
            val packs = root.optJSONArray("packs") ?: JSONArray()
            val cleaned = JSONArray()
            var changed = false
            for (i in 0 until packs.length()) {
                val p = packs.optJSONObject(i) ?: continue
                val folders = p.optJSONArray("folders") ?: JSONArray()
                val alive = JSONArray()
                for (j in 0 until folders.length()) {
                    val fn = folders.optString(j, "")
                    if (fn.isNotEmpty() && File(destRoot, fn).isDirectory) {
                        alive.put(fn)
                    } else {
                        changed = true
                    }
                }
                if (alive.length() > 0) {
                    p.put("folders", alive)
                    p.put("songCount", alive.length())
                    cleaned.put(p)
                    out.put(p)
                } else {
                    changed = true
                }
            }
            if (changed) {
                saveRegistry(regFile, cleaned)
            }
            out.toString()
        } catch (_: Exception) {
            "[]"
        }
    }

    fun deleteImportedModPack(destRoot: File, packId: String): Boolean {
        val regFile = File(destRoot, REGISTRY_FILE)
        if (!regFile.isFile) return false
        return try {
            val root = JSONObject(regFile.readText(Charsets.UTF_8))
            val packs = root.optJSONArray("packs") ?: return false
            val kept = JSONArray()
            var deletedAny = false
            for (i in 0 until packs.length()) {
                val p = packs.optJSONObject(i) ?: continue
                val id = p.optString("id", "")
                val zipName = p.optString("zipName", "")
                if (id.equals(packId, ignoreCase = true) || zipName.equals(packId, ignoreCase = true)) {
                    val folders = p.optJSONArray("folders") ?: JSONArray()
                    for (j in 0 until folders.length()) {
                        val fn = folders.optString(j, "")
                        if (fn.isNotEmpty() && !fn.contains('/') && !fn.contains('\\') && fn != "." && fn != "..") {
                            try { File(destRoot, fn).deleteRecursively() } catch (_: Exception) {}
                        }
                    }
                    deletedAny = true
                } else {
                    kept.put(p)
                }
            }
            saveRegistry(regFile, kept)
            deletedAny
        } catch (_: Exception) {
            false
        }
    }

    fun registerExternalPack(destRoot: File, name: String, folders: List<String>) = registerModPack(destRoot, name, folders)
    fun removeExternalPack(destRoot: File, name: String) = removePreviousFoldersForPack(destRoot, name)

    private fun registerModPack(destRoot: File, zipName: String, folders: List<String>) {
        val regFile = File(destRoot, REGISTRY_FILE)
        val packs = JSONArray()
        if (regFile.isFile) {
            try {
                val existing = JSONObject(regFile.readText(Charsets.UTF_8)).optJSONArray("packs")
                if (existing != null) {
                    for (i in 0 until existing.length()) {
                        val p = existing.optJSONObject(i) ?: continue
                        val existingName = p.optString("zipName", "")
                        if (!existingName.equals(zipName, ignoreCase = true)) {
                            packs.put(p)
                        }
                    }
                }
            } catch (_: Exception) {}
        }
        val folderArr = JSONArray()
        for (f in folders) folderArr.put(f)
        val entry = JSONObject().apply {
            put("id", zipName)
            put("zipName", zipName)
            put("importedAt", System.currentTimeMillis())
            put("songCount", folders.size)
            put("folders", folderArr)
        }
        packs.put(entry)
        saveRegistry(regFile, packs)
    }

    private fun saveRegistry(regFile: File, packs: JSONArray) {
        try {
            val obj = JSONObject().put("packs", packs)
            regFile.writeText(obj.toString(2), Charsets.UTF_8)
        } catch (_: Exception) {}
    }

    private fun removePreviousFoldersForPack(destRoot: File, zipName: String) {
        val regFile = File(destRoot, REGISTRY_FILE)
        if (!regFile.isFile) return
        try {
            val packs = JSONObject(regFile.readText(Charsets.UTF_8)).optJSONArray("packs") ?: return
            for (i in 0 until packs.length()) {
                val p = packs.optJSONObject(i) ?: continue
                if (p.optString("zipName", "").equals(zipName, ignoreCase = true)) {
                    val folders = p.optJSONArray("folders") ?: continue
                    for (j in 0 until folders.length()) {
                        val fn = folders.optString(j, "")
                        if (fn.isNotEmpty() && !fn.contains('/') && !fn.contains('\\') && fn != "." && fn != "..") {
                            try { File(destRoot, fn).deleteRecursively() } catch (_: Exception) {}
                        }
                    }
                }
            }
        } catch (_: Exception) {}
    }


    private enum class DetectedArchive { ZIP, FARC, SEVEN_Z, RAR, INVALID }

    private fun openUriInputStream(uri: Uri): InputStream? {
        if (uri.scheme == "file") {
            val f = File(uri.path ?: return null)
            return if (f.isFile) java.io.FileInputStream(f) else null
        }
        return openUriInputStream(uri)
    }

    private fun openUriFileDescriptor(uri: Uri): android.os.ParcelFileDescriptor? {
        if (uri.scheme == "file") {
            val f = File(uri.path ?: return null)
            return if (f.isFile) android.os.ParcelFileDescriptor.open(f, android.os.ParcelFileDescriptor.MODE_READ_ONLY) else null
        }
        return openUriFileDescriptor(uri)
    }

    private fun detectArchiveType(uri: Uri): DetectedArchive {
        return try {
            val head = ByteArray(8)
            val n = openUriInputStream(uri)?.use { it.read(head) } ?: return DetectedArchive.INVALID
            if (n < 4) return DetectedArchive.INVALID
            val b0 = head[0].toInt() and 0xFF
            val b1 = head[1].toInt() and 0xFF
            val b2 = head[2].toInt() and 0xFF
            val b3 = head[3].toInt() and 0xFF
            if (b0 == 0x50 && b1 == 0x4B &&
                ((b2 == 0x03 && b3 == 0x04) || (b2 == 0x05 && b3 == 0x06) || (b2 == 0x07 && b3 == 0x08))
            ) {
                return DetectedArchive.ZIP
            }
            if (n >= 6 && b0 == 0x37 && b1 == 0x7A && b2 == 0xBC && b3 == 0xAF &&
                (head[4].toInt() and 0xFF) == 0x27 && (head[5].toInt() and 0xFF) == 0x1C
            ) {
                return DetectedArchive.SEVEN_Z
            }
            if (b0 == 0x52 && b1 == 0x61 && b2 == 0x72 && b3 == 0x21) {
                return DetectedArchive.RAR
            }
            val magic = String(head, 0, 4, Charsets.US_ASCII)
            if (magic == "FArc" || magic == "FArC" || magic == "FARC") {
                return DetectedArchive.FARC
            }
            DetectedArchive.INVALID
        } catch (_: Exception) {
            DetectedArchive.INVALID
        }
    }

    fun importFromUri(
        uri: Uri,
        displayName: String,
        destRoot: File,
        onProgress: (String) -> Unit
    ): ImportResult {
        val cleanZipName = displayName.substringAfterLast('/').substringAfterLast('\\').ifBlank { "mod_pack.zip" }

        val archiveType = detectArchiveType(uri)
        when (archiveType) {
            DetectedArchive.INVALID ->
                return ImportResult(false, 0, emptyList(), "Not a valid .zip, .7z, or .rar archive!")
            DetectedArchive.ZIP, DetectedArchive.SEVEN_Z, DetectedArchive.RAR, DetectedArchive.FARC -> {}
        }

        if (!destRoot.exists()) destRoot.mkdirs()
        if (!hasEnoughFreeSpace(destRoot)) {
            return ImportResult(false, 0, emptyList(), OUT_OF_SPACE_MSG)
        }

        val createdDirs = mutableListOf<File>()
        try {
            if (archiveType == DetectedArchive.FARC) {
                return importSingleFarc(uri, cleanZipName, destRoot, createdDirs, onProgress)
            }
            return importStreamingZip(uri, cleanZipName, destRoot, createdDirs, onProgress, archiveType)
        } catch (e: Throwable) {
            for (d in createdDirs) {
                try { d.deleteRecursively() } catch (_: Exception) {}
            }
            Log.w("DivaTouch", "Mod zip import failed", e)
            if (isOutOfSpaceError(e) || !hasEnoughFreeSpace(destRoot, 4L * 1024L * 1024L)) {
                return ImportResult(false, 0, emptyList(), OUT_OF_SPACE_MSG)
            }
            return ImportResult(false, 0, emptyList(), e.message ?: "Failed to import mod .zip")
        }
    }


    private fun importFDemoDump(
        uri: Uri,
        reader: SeekableZipReader?,
        entryByNorm: Map<String, SeekableZipEntry>,
        allPaths: List<String>,
        pvDbText: String,
        root: String,
        zipName: String,
        destRoot: File,
        createdDirs: MutableList<File>,
        onProgress: (String) -> Unit
    ): ImportResult {
        val rootLower = root.lowercase(Locale.ROOT)
        val relByLower = LinkedHashMap<String, String>()
        for (p in allPaths) {
            if (p.lowercase(Locale.ROOT).startsWith(rootLower)) {
                val rel = p.substring(root.length)
                if (rel.isNotEmpty()) relByLower[rel.lowercase(Locale.ROOT)] = rel
            }
        }
        val pvs = FDemoRules.parseFDemoPvs(pvDbText, relByLower.keys)
        if (pvs.isEmpty()) {
            return ImportResult(false, 0, emptyList(), "This looks like a Project DIVA F dump, but no song with a 3D PV was found in it.")
        }
        if (!hasEnoughFreeSpace(destRoot, 300L * 1024L * 1024L)) {
            return ImportResult(false, 0, emptyList(), OUT_OF_SPACE_MSG)
        }

        val targets = LinkedHashMap<String, MutableList<File>>()
        fun want(rel: String, out: File) { targets.getOrPut(root + rel) { ArrayList() }.add(out) }

        val f3dDir = File(context.getExternalFilesDir(null) ?: destRoot.parentFile ?: destRoot, "f3d")
        if (f3dDir.exists()) f3dDir.deleteRecursively()
        val romDir = File(f3dDir, "rom")
        romDir.mkdirs()
        createdDirs.add(f3dDir)
        val romCanon = romDir.canonicalPath + File.separator
        val ownerByRel = LinkedHashMap<String, Int>()
        for ((lower, rel) in relByLower) {
            val owner = FDemoRules.fDemoFileOwner(lower, pvs) ?: continue
            val out = File(romDir, rel)
            if (!out.canonicalPath.startsWith(romCanon)) continue
            ownerByRel[rel] = owner
            want(rel, out)
        }

        removePreviousFoldersForPack(destRoot, zipName)
        val used = HashSet<String>()
        destRoot.list()?.forEach { used.add(it.lowercase(Locale.ROOT)) }
        data class SongPlan(val pv: FDemoRules.FDemoPv, val folderName: String, val dir: File, val charts: List<File>, val song: File)
        val songs = ArrayList<SongPlan>()
        for (pv in pvs) {
            val n3 = pv.id.toString().padStart(3, '0')
            val songRel = relByLower["sound/song/pv_$n3.ogg"] ?: continue
            val chartRels = listOf("easy", "normal", "hard", "extreme").mapNotNull { d ->
                (relByLower["script/pv$n3/pv_${n3}_$d.dsc"] ?: relByLower["script/pv_${n3}_$d.dsc"])?.let { Pair(d, it) }
            }.filter { (d, _) -> pv.levels.isEmpty() || pv.levels.containsKey(d) }
            if (chartRels.isEmpty()) continue
            val folderName = allocateFolderName(sanitizeFolderName("F ${pv.title}"), used)
            val dir = File(destRoot, folderName)
            if (dir.exists()) dir.deleteRecursively()
            dir.mkdirs()
            createdDirs.add(dir)
            val charts = chartRels.map { (d, rel) -> File(dir, "pv_${n3}_$d.dsc").also { want(rel, it) } }
            val song = File(dir, "song.ogg").also { want(songRel, it) }
            songs.add(SongPlan(pv, folderName, dir, charts, song))
        }
        if (songs.isEmpty()) {
            return ImportResult(false, 0, emptyList(), "No playable songs were found in this Project DIVA F dump.")
        }

        val total = targets.size
        var done = 0
        fun copyTo(ins: InputStream, outs: List<File>) {
            val first = outs.first()
            first.parentFile?.mkdirs()
            FileOutputStream(first).use { os -> ins.copyTo(os, 256 * 1024) }
            for (o in outs.drop(1)) { o.parentFile?.mkdirs(); first.copyTo(o, overwrite = true) }
            done++
            if (done % 5 == 0 || done == total) onProgress("Copying Project DIVA F files ($done/$total)...")
        }
        if (reader != null) {
            for ((zipPath, outs) in targets) {
                val entry = entryByNorm[zipPath] ?: continue
                reader.openStream(entry).use { copyTo(it, outs) }
            }
        } else {
            onProgress("Reading the F dump (this can take a minute)...")
            val raw = openUriInputStream(uri)
                ?: return ImportResult(false, 0, emptyList(), "Could not open selected file")
            raw.use { rawIn ->
                ZipInputStream(BufferedInputStream(rawIn, 256 * 1024)).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null && done < total) {
                        if (!entry.isDirectory) {
                            val norm = normalizeZipPath(entry.name)
                            val outs = norm?.let { targets[it] }
                            if (outs != null) copyTo(zis, outs)
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
            }
        }

        val sharedFiles = JSONArray()
        val perPv = LinkedHashMap<Int, JSONArray>()
        for (pv in pvs) perPv[pv.id] = JSONArray()
        for ((rel, owner) in ownerByRel) {
            if (!File(romDir, rel).isFile) continue
            if (owner == 0) sharedFiles.put(rel) else perPv[owner]?.put(rel)
        }
        val pvObj = JSONObject()
        for ((id, arr) in perPv) pvObj.put(id.toString(), arr)
        File(f3dDir, "manifest.json").writeText(JSONObject().apply {
            put("source", zipName)
            put("shared", sharedFiles)
            put("pv", pvObj)
        }.toString(1), Charsets.UTF_8)

        val titles = ArrayList<String>()
        val folders = ArrayList<String>()
        for (sp in songs) {
            if (!sp.song.isFile || sp.charts.none { it.isFile }) {
                sp.dir.deleteRecursively()
                continue
            }
            onProgress("Mixing audio for \"${sp.pv.title}\"...")
            try {
                OggQuadMixer.convertIfQuadOgg(sp.song)
            } catch (e: Exception) {
                Log.w("DivaTouch", "F song pre-mix failed for ${sp.song}", e)
            }
            File(sp.dir, "song-name.txt").writeText(sp.pv.title, Charsets.UTF_8)
            val stars = StringBuilder()
            for ((d, lv) in sp.pv.levels) {
                stars.append(d).append('=').append(if (lv % 1.0 == 0.0) lv.toInt().toString() else String.format(Locale.US, "%.1f", lv)).append('\n')
            }
            File(sp.dir, "stars.txt").writeText(stars.toString(), Charsets.UTF_8)
            File(sp.dir, "song-meta.json").writeText(JSONObject().apply {
                put("artist", sp.pv.artist.ifBlank { "Project DIVA F" })
                put("modPack", zipName)
                put("pv3d", sp.pv.id)
            }.toString(2), Charsets.UTF_8)
            titles.add(sp.pv.title)
            folders.add(sp.folderName)
        }
        if (folders.isEmpty()) {
            return ImportResult(false, 0, emptyList(), "No playable songs were found in this Project DIVA F dump.")
        }
        registerModPack(destRoot, zipName, folders)
        createdDirs.clear()
        return ImportResult(true, folders.size, titles, "Imported ${folders.size} Project DIVA F songs with 3D PVs")
    }


    private fun importStreamingZip(
        uri: Uri,
        zipName: String,
        destRoot: File,
        createdDirs: MutableList<File>,
        onProgress: (String) -> Unit,
        archiveType: DetectedArchive = DetectedArchive.ZIP
    ): ImportResult {
        val is7zOrRar = archiveType == DetectedArchive.SEVEN_Z || archiveType == DetectedArchive.RAR
        val extLabel = when (archiveType) {
            DetectedArchive.SEVEN_Z -> ".7z"
            DetectedArchive.RAR -> ".rar"
            else -> ".zip"
        }
        onProgress("Scanning mod $extLabel...")

        var pfd = if (!is7zOrRar) try { openUriFileDescriptor(uri) } catch (_: Exception) { null } else null
        var fastZip: SeekableZipReader? = null
        if (pfd != null) {
            fastZip = try {
                SeekableZipReader.open(pfd)
            } catch (_: Exception) {
                null
            }
            if (fastZip == null) {
                try { pfd.close() } catch (_: Exception) {}
                pfd = null
            }
        }

        var stagedArcFile: File? = null
        var stagedArcIsTemp = false
        if (is7zOrRar) {
            val ext = if (archiveType == DetectedArchive.SEVEN_Z) "7z" else "rar"
            stagedArcFile = ArchiveReader.materializeUriToTemp(context, uri, ext)
            stagedArcIsTemp = uri.scheme != "file"
        }

        try {
        val allPaths = ArrayList<String>()
        val zipEntryByNorm = HashMap<String, SeekableZipEntry>()
        val arcIndexByNorm = HashMap<String, Int>()
        val pvDbTexts = LinkedHashMap<String, String>()
        val ncDbTexts = LinkedHashMap<String, String>()
        val sprDbBytes = LinkedHashMap<String, ByteArray>()
        val looseTextMeta = LinkedHashMap<String, String>()

        if (is7zOrRar && stagedArcFile != null) {
            val entries = ArchiveReader.listEntries(stagedArcFile)
            val metaIndices = ArrayList<Int>()
            val normByIdx = HashMap<Int, String>()
            for (entry in entries) {
                if (entry.isFolder) continue
                val norm = normalizeZipPath(entry.path) ?: continue
                allPaths.add(norm)
                arcIndexByNorm[norm] = entry.index
                normByIdx[entry.index] = norm
                val base = norm.substringAfterLast('/').lowercase(Locale.ROOT)
                if (isPvDbFileName(base) || isNcDbFileName(base) ||
                    base == "spr_db.bin" || base.endsWith("_spr_db.bin") ||
                    base == "song-name.txt" || base == "song_name.txt" || base == "stars.txt"
                ) {
                    metaIndices.add(entry.index)
                }
            }
            if (metaIndices.isNotEmpty()) {
                val extracted = ArchiveReader.extractToBytes(stagedArcFile, metaIndices, 16L * 1024 * 1024)
                for ((idx, bytes) in extracted) {
                    val norm = normByIdx[idx] ?: continue
                    val base = norm.substringAfterLast('/').lowercase(Locale.ROOT)
                    when {
                        isPvDbFileName(base) -> pvDbTexts[norm] = bytes.toString(Charsets.UTF_8)
                        isNcDbFileName(base) -> ncDbTexts[norm] = bytes.toString(Charsets.UTF_8)
                        base == "spr_db.bin" || base.endsWith("_spr_db.bin") -> sprDbBytes[norm] = bytes
                        base == "song-name.txt" || base == "song_name.txt" || base == "stars.txt" ->
                            looseTextMeta[norm] = bytes.toString(Charsets.UTF_8)
                    }
                }
            }
        } else if (fastZip != null) {
            for (entry in fastZip.entries) {
                if (entry.isDirectory) continue
                val norm = normalizeZipPath(entry.name) ?: continue
                allPaths.add(norm)
                zipEntryByNorm[norm] = entry
                val base = norm.substringAfterLast('/').lowercase(Locale.ROOT)
                if (isPvDbFileName(base)) {
                    fastZip.openStream(entry).use { ins ->
                        val bytes = readStreamBounded(ins, 16 * 1024 * 1024)
                        if (bytes != null) pvDbTexts[norm] = bytes.toString(Charsets.UTF_8)
                    }
                } else if (isNcDbFileName(base)) {
                    fastZip.openStream(entry).use { ins ->
                        val bytes = readStreamBounded(ins, 4 * 1024 * 1024)
                        if (bytes != null) ncDbTexts[norm] = bytes.toString(Charsets.UTF_8)
                    }
                } else if (base == "spr_db.bin" || base.endsWith("_spr_db.bin")) {
                    fastZip.openStream(entry).use { ins ->
                        val bytes = readStreamBounded(ins, 4 * 1024 * 1024)
                        if (bytes != null) sprDbBytes[norm] = bytes
                    }
                } else if (base == "song-name.txt" || base == "song_name.txt" || base == "stars.txt") {
                    fastZip.openStream(entry).use { ins ->
                        val bytes = readStreamBounded(ins, 64 * 1024)
                        if (bytes != null) looseTextMeta[norm] = bytes.toString(Charsets.UTF_8)
                    }
                }
            }
        } else {
            val pass1Stream = openUriInputStream(uri)
                ?: return ImportResult(false, 0, emptyList(), "Could not open selected file")

            pass1Stream.use { rawIn ->
                ZipInputStream(BufferedInputStream(rawIn, 64 * 1024)).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        if (!entry.isDirectory) {
                            val norm = normalizeZipPath(entry.name)
                            if (norm != null) {
                                allPaths.add(norm)
                                val base = norm.substringAfterLast('/').lowercase(Locale.ROOT)
                                if (isPvDbFileName(base)) {
                                    val bytes = readStreamBounded(zis, 16 * 1024 * 1024)
                                    if (bytes != null) pvDbTexts[norm] = bytes.toString(Charsets.UTF_8)
                                } else if (isNcDbFileName(base)) {
                                    val bytes = readStreamBounded(zis, 4 * 1024 * 1024)
                                    if (bytes != null) ncDbTexts[norm] = bytes.toString(Charsets.UTF_8)
                                } else if (base == "spr_db.bin" || base.endsWith("_spr_db.bin")) {
                                    val bytes = readStreamBounded(zis, 4 * 1024 * 1024)
                                    if (bytes != null) sprDbBytes[norm] = bytes
                                } else if (base == "song-name.txt" || base == "song_name.txt" || base == "stars.txt") {
                                    val bytes = readStreamBounded(zis, 64 * 1024)
                                    if (bytes != null) looseTextMeta[norm] = bytes.toString(Charsets.UTF_8)
                                }
                            }
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
            }
        }

        if (allPaths.isEmpty()) {
            return ImportResult(false, 0, emptyList(), "The selected .zip archive is empty")
        }

        FDemoRules.findFDemoRoot(allPaths, pvDbTexts)?.let { fRoot ->
            val pvDbKey = pvDbTexts.keys.first { it.equals(fRoot + "pv_db.txt", ignoreCase = true) }
            return importFDemoDump(uri, fastZip, zipEntryByNorm, allPaths, pvDbTexts.getValue(pvDbKey), fRoot, zipName, destRoot, createdDirs, onProgress)
        }

        val sprDbNameMap = HashMap<String, MutableMap<Int, String>>()
        for ((_, bytes) in sprDbBytes) {
            parseSprDbInto(bytes, sprDbNameMap)
        }

        val pathByLower = HashMap<String, String>(allPaths.size * 2)
        val pathsByBase = HashMap<String, MutableList<String>>()
        for (p in allPaths) {
            val low = p.lowercase(Locale.ROOT)
            pathByLower.putIfAbsent(low, p)
            val base = low.substringAfterLast('/')
            pathsByBase.getOrPut(base) { ArrayList() }.add(p)
        }

        removePreviousFoldersForPack(destRoot, zipName)

        val plannedSongs = ArrayList<PlannedSong>()
        val actionMap = HashMap<String, MutableList<PlannedAction>>()

        if (pvDbTexts.isNotEmpty()) {
            val dbsByFolder = LinkedHashMap<String, MutableList<Pair<String, String>>>()
            for ((path, txt) in pvDbTexts) {
                val folder = path.substringBeforeLast('/', "")
                dbsByFolder.getOrPut(folder) { ArrayList() }.add(path to txt)
            }

            val allDefs = ArrayList<PvSongDef>()
            for ((folder, list) in dbsByFolder) {
                list.sortBy { it.first.lowercase(Locale.ROOT) }
                val merged = StringBuilder()
                for ((_, txt) in list) {
                    merged.append(txt).append('\n')
                }
                val modRootPrefix = computeModRootPrefix(folder)
                allDefs.addAll(parsePvDb(merged.toString(), modRootPrefix))
            }

            val ncDbByKey = HashMap<String, NcSongSpec>()
            val ncDbByPvNum = HashMap<Int, NcSongSpec>()
            for ((ncPath, ncTxt) in ncDbTexts) {
                val ncFolder = ncPath.substringBeforeLast('/', "")
                val ncRoot = computeModRootPrefix(ncFolder)
                val parsedNc = parseNcDbToml(ncTxt)
                for ((pvNum, spec) in parsedNc) {
                    val key = "${ncRoot.lowercase(Locale.ROOT)}|$pvNum"
                    val bucket = ncDbByKey.getOrPut(key) { NcSongSpec() }
                    bucket.consoleDiffs.putAll(spec.consoleDiffs)
                    bucket.arcadeDiffs.putAll(spec.arcadeDiffs)
                    val fb = ncDbByPvNum.getOrPut(pvNum) { NcSongSpec() }
                    fb.consoleDiffs.putAll(spec.consoleDiffs)
                    fb.arcadeDiffs.putAll(spec.arcadeDiffs)
                }
            }

            val usedFolders = HashSet<String>()
            for (def in allDefs) {
                val title = def.nameEn.ifBlank { def.nameJp }.ifBlank { def.pvId }
                val artist = buildArtistString(def)
                val baseFolder = sanitizeFolderName("${def.pvId}_$title")
                val folderName = allocateFolderName(baseFolder, usedFolders)
                val songDir = File(destRoot, folderName)

                val starsMap = LinkedHashMap<String, Double>()
                for ((dk, de) in def.diffs) starsMap[dk] = de.stars

                val ps = PlannedSong(
                    key = def.pvId,
                    folderName = folderName,
                    songDir = songDir,
                    title = title,
                    artist = artist,
                    previewStart = def.previewStart,
                    previewDuration = def.previewDuration,
                    stars = starsMap
                )

                var plannedAnyDsc = false
                val plannedNcDiffs = HashSet<String>()

                val ncKey = "${def.modRootPrefix.lowercase(Locale.ROOT)}|${def.pvNum}"
                val ncSpec = ncDbByKey[ncKey] ?: ncDbByPvNum[def.pvNum]
                if (ncSpec != null) {
                    for ((dk, ncDe) in ncSpec.consoleDiffs) {
                        ps.ncDbDeclared.add(dk)
                        val ncPath = resolveZipRelPath(def.modRootPrefix, ncDe.scriptPath, pathByLower, pathsByBase)
                        if (ncPath != null) {
                            actionMap.getOrPut(ncPath) { ArrayList() }.add(
                                PlannedAction(ps, ActionKind.DSC_NC, dk, ncPath.substringAfterLast('/'))
                            )
                            ps.ncStars[dk] = ncDe.stars
                            plannedNcDiffs.add(dk)
                            plannedAnyDsc = true
                        }
                    }
                    for ((dk, arcDe) in ncSpec.arcadeDiffs) {
                        ps.ncDbDeclared.add(dk)
                        ps.ncDbHasArcade.add(dk)
                        val arcPath = resolveZipRelPath(def.modRootPrefix, arcDe.scriptPath, pathByLower, pathsByBase)
                        if (arcPath != null) {
                            actionMap.getOrPut(arcPath) { ArrayList() }.add(
                                PlannedAction(ps, ActionKind.DSC, dk, arcPath.substringAfterLast('/'))
                            )
                            ps.stars[dk] = arcDe.stars
                            plannedAnyDsc = true
                        }
                    }
                }

                for ((dk, de) in def.diffs) {
                    val dscPath = resolveZipRelPath(def.modRootPrefix, de.scriptPath, pathByLower, pathsByBase)
                    if (dscPath != null) {
                        actionMap.getOrPut(dscPath) { ArrayList() }.add(
                            PlannedAction(ps, ActionKind.DSC, dk, dscPath.substringAfterLast('/'))
                        )
                        plannedAnyDsc = true
                    }
                    if (!plannedNcDiffs.contains(dk)) {
                        val dscBase = de.scriptPath.replace('\\', '/').substringAfterLast('/')
                        if (dscBase.isNotEmpty()) {
                            val ncStem = if (dscBase.lowercase(Locale.ROOT).endsWith(".dsc")) {
                                dscBase.substring(0, dscBase.length - 4) + "_nc.dsc"
                            } else {
                                "${dscBase}_nc.dsc"
                            }
                            val ncPath = resolveZipRelPath(def.modRootPrefix, "rom/script_nc/$dscBase", pathByLower, pathsByBase)
                                ?: resolveZipRelPath(def.modRootPrefix, "rom/script_nc/$ncStem", pathByLower, pathsByBase)
                            if (ncPath != null && ncPath != dscPath) {
                                actionMap.getOrPut(ncPath) { ArrayList() }.add(
                                    PlannedAction(ps, ActionKind.DSC_NC, dk, ncPath.substringAfterLast('/'))
                                )
                                plannedNcDiffs.add(dk)
                                plannedAnyDsc = true
                            }
                        }
                    }
                }
                if (!plannedAnyDsc) continue

                val audioPath = selectBestAudioPath(def, pathByLower, pathsByBase)
                if (audioPath != null) {
                    actionMap.getOrPut(audioPath) { ArrayList() }.add(
                        PlannedAction(ps, ActionKind.AUDIO, "", audioPath.substringAfterLast('/'))
                    )
                }

                val videoPath = selectBestVideoPath(def, pathByLower, pathsByBase)
                if (videoPath != null) {
                    val vLow = videoPath.lowercase(Locale.ROOT)
                    val kind = if (vLow.endsWith(".usm")) ActionKind.USM_VIDEO else ActionKind.VIDEO
                    actionMap.getOrPut(videoPath) { ArrayList() }.add(
                        PlannedAction(ps, kind, "", videoPath.substringAfterLast('/'))
                    )
                }

                val sprFarcPath = findSprSelFarcPath(def.modRootPrefix, def.pvNum, pathByLower, pathsByBase)
                if (sprFarcPath != null) {
                    actionMap.getOrPut(sprFarcPath) { ArrayList() }.add(
                        PlannedAction(ps, ActionKind.SPR_FARC, "", sprFarcPath.substringAfterLast('/'))
                    )
                }

                plannedSongs.add(ps)
            }
        }

        if (plannedSongs.isEmpty()) {
            planSimplePack(zipName, destRoot, allPaths, looseTextMeta, plannedSongs, actionMap)
        }

        if (plannedSongs.isEmpty() || actionMap.isEmpty()) {
            return ImportResult(false, 0, emptyList(), "No playable charts found in .zip")
        }

        for (ps in plannedSongs) {
            if (ps.songDir.exists()) {
                try { ps.songDir.deleteRecursively() } catch (_: Exception) {}
            }
            ps.songDir.mkdirs()
            createdDirs.add(ps.songDir)
        }

        onProgress("Importing ${plannedSongs.size} song(s)...")
        val totalActions = actionMap.size
        val doneActions = AtomicInteger(0)
        val submitQuadMix: (File, List<File>) -> Unit = { primaryOgg, copies ->
            for (ogg in listOf(primaryOgg) + copies) markLiveMix(ogg)
        }

        if (fastZip != null) {
            val orderedJobs = actionMap.entries
                .mapNotNull { (norm, actions) -> zipEntryByNorm[norm]?.let { ze -> Triple(norm, actions, ze) } }
                .sortedBy { it.third.localHeaderOffset }
            val workerCount = minOf(4, orderedJobs.size, Runtime.getRuntime().availableProcessors().coerceAtLeast(2))
            if (workerCount <= 1) {
                val buf = ByteArray(131072)
                for ((norm, actions, ze) in orderedJobs) {
                    val d = doneActions.incrementAndGet()
                    if (d == 1 || d % 4 == 0 || d == totalActions) {
                        onProgress("Importing files ($d/$totalActions)...")
                    }
                    fastZip.openStream(ze).use { ins ->
                        processEntryStreamActions(ins, norm, actions, sprDbNameMap, buf, destRoot, submitQuadMix)
                    }
                }
            } else {
                val pool = Executors.newFixedThreadPool(workerCount)
                val firstError = AtomicReference<Throwable?>(null)
                val nextIdx = AtomicInteger(0)
                try {
                    val futures = (0 until workerCount).map {
                        pool.submit {
                            val localBuf = ByteArray(131072)
                            while (firstError.get() == null) {
                                val idx = nextIdx.getAndIncrement()
                                if (idx >= orderedJobs.size) break
                                val (norm, actions, ze) = orderedJobs[idx]
                                try {
                                    fastZip.openStream(ze).use { ins ->
                                        processEntryStreamActions(ins, norm, actions, sprDbNameMap, localBuf, destRoot, submitQuadMix)
                                    }
                                    val d = doneActions.incrementAndGet()
                                    if (d == 1 || d % 3 == 0 || d == totalActions) {
                                        onProgress("Importing files ($d/$totalActions)...")
                                    }
                                } catch (t: Throwable) {
                                    firstError.compareAndSet(null, t)
                                    break
                                }
                            }
                        }
                    }
                    for (f in futures) {
                        try { f.get() } catch (t: Throwable) { firstError.compareAndSet(null, t) }
                    }
                } finally {
                    pool.shutdownNow()
                }
                firstError.get()?.let { throw it }
            }
        } else if (is7zOrRar && stagedArcFile != null) {
            val buf = ByteArray(131072)
            val idxToNorm = HashMap<Int, String>()
            for (norm in actionMap.keys) {
                val idx = arcIndexByNorm[norm] ?: continue
                idxToNorm[idx] = norm
            }
            val tmpDir = File(context.cacheDir, "arc_tmp")
            ArchiveReader.extractStreamed(stagedArcFile, idxToNorm.keys, tmpDir) { idx, ins ->
                val norm = idxToNorm[idx] ?: return@extractStreamed
                val actions = actionMap[norm] ?: return@extractStreamed
                if (actions.isNotEmpty()) {
                    val d = doneActions.incrementAndGet()
                    if (d == 1 || d % 4 == 0 || d == totalActions) {
                        onProgress("Importing files ($d/$totalActions)...")
                    }
                    processEntryStreamActions(ins, norm, actions, sprDbNameMap, buf, destRoot, submitQuadMix)
                }
            }
        } else {
            val buf = ByteArray(131072)
            val pass2Stream = openUriInputStream(uri)
                ?: return ImportResult(false, 0, emptyList(), "Could not reopen selected file")

            pass2Stream.use { rawIn ->
                ZipInputStream(BufferedInputStream(rawIn, 64 * 1024)).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        if (!entry.isDirectory) {
                            val norm = normalizeZipPath(entry.name)
                            val actions = if (norm != null) actionMap[norm] else null
                            if (actions != null && actions.isNotEmpty()) {
                                val d = doneActions.incrementAndGet()
                                if (d == 1 || d % 4 == 0 || d == totalActions) {
                                    onProgress("Importing files ($d/$totalActions)...")
                                }
                                processEntryStreamActions(zis, norm!!, actions, sprDbNameMap, buf, destRoot, submitQuadMix)
                            }
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
            }
        }

        val importedTitles = ArrayList<String>()
        val importedFolders = ArrayList<String>()

        val finalUsedFolders = HashSet<String>(plannedSongs.map { it.folderName })
        for (ps in plannedSongs) {
            val validPrimaryAll = LinkedHashMap<String, File>()
            val genuineFtDscs = LinkedHashMap<String, File>()
            for ((dk, f) in ps.writtenDscs) {
                if (f.isFile && DscValidator.isValidFtChart(f)) {
                    validPrimaryAll[dk] = f
                    if (DscValidator.isGenuineArcadeFtChart(f)) {
                        genuineFtDscs[dk] = f
                    }
                } else {
                    try { f.delete() } catch (_: Exception) {}
                }
            }

            val validNcDscs = LinkedHashMap<String, File>()
            for ((dk, ncFile) in ps.ncDscs) {
                if (ncFile.isFile && DscValidator.isValidFtChart(ncFile)) {
                    validNcDscs[dk] = ncFile
                } else {
                    try { ncFile.delete() } catch (_: Exception) {}
                }
            }

            for ((dk, ncFile) in validNcDscs) {
                val ftFile = genuineFtDscs[dk]
                if (ftFile != null && ftFile.length() == ncFile.length()) {
                    try {
                        if (ftFile.readBytes().contentEquals(ncFile.readBytes())) {
                            genuineFtDscs.remove(dk)
                        }
                    } catch (_: Exception) {}
                }
            }
            val hasOverlappingBoth = validNcDscs.keys.any { genuineFtDscs.containsKey(it) }
            val primaryValidDscs = LinkedHashMap<String, File>()
            var createSeparateNcSong = false

            if (validNcDscs.isNotEmpty() && !hasOverlappingBoth) {
                for ((dk, f) in validPrimaryAll) {
                    if (genuineFtDscs.containsKey(dk)) {
                        primaryValidDscs[dk] = f
                    } else {
                        try { f.delete() } catch (_: Exception) {}
                    }
                }
                for ((dk, ncFile) in validNcDscs) {
                    val finalFile = File(ps.songDir, "pv_${dk}.dsc")
                    if (finalFile.exists()) try { finalFile.delete() } catch (_: Exception) {}
                    if (ncFile.renameTo(finalFile)) {
                        primaryValidDscs[dk] = finalFile
                    } else {
                        primaryValidDscs[dk] = ncFile
                    }
                    ps.ncStars[dk]?.let { ps.stars[dk] = it }
                }
            } else if (hasOverlappingBoth) {
                for ((dk, f) in validPrimaryAll) {
                    if (genuineFtDscs.containsKey(dk)) {
                        primaryValidDscs[dk] = f
                    } else {
                        try { f.delete() } catch (_: Exception) {}
                    }
                }
                createSeparateNcSong = true
            } else {
                primaryValidDscs.putAll(validPrimaryAll)
            }

            if (primaryValidDscs.isEmpty() && !createSeparateNcSong) {
                try { ps.songDir.deleteRecursively() } catch (_: Exception) {}
                continue
            }

            fun writeSongMetadata(targetDir: File, titleStr: String, diffs: Map<String, File>, starsSrc: Map<String, Double>) {
                File(targetDir, "song-name.txt").writeText(titleStr, Charsets.UTF_8)
                val starsSb = StringBuilder()
                for (dk in diffs.keys) {
                    val lv = starsSrc[dk] ?: 8.0
                    val lvStr = if (lv % 1.0 == 0.0) lv.toInt().toString() else String.format(Locale.US, "%.1f", lv)
                    starsSb.append(dk).append('=').append(lvStr).append('\n')
                }
                File(targetDir, "stars.txt").writeText(starsSb.toString(), Charsets.UTF_8)
                val metaObj = JSONObject().apply {
                    put("artist", ps.artist.ifBlank { "Imported Chart" })
                    if (ps.previewStart >= 0.0) put("previewStart", ps.previewStart)
                    if (ps.previewDuration >= 4.0) put("previewDuration", ps.previewDuration)
                    put("modPack", zipName)
                }
                File(targetDir, "song-meta.json").writeText(metaObj.toString(2), Charsets.UTF_8)
                val fnObj = JSONObject()
                for ((k, v) in ps.originalNames) fnObj.put(k, v)
                File(targetDir, "filenames.json").writeText(fnObj.toString(2), Charsets.UTF_8)
            }

            if (createSeparateNcSong) {
                val ncFolderName = allocateFolderName("${ps.folderName}_nc", finalUsedFolders)
                val ncDir = File(destRoot, ncFolderName)
                if (ncDir.exists()) try { ncDir.deleteRecursively() } catch (_: Exception) {}
                ncDir.mkdirs()
                createdDirs.add(ncDir)

                val skipNames = setOf("song-name.txt", "song_name.txt", "stars.txt", "song-meta.json", "filenames.json", "console.txt")
                ps.songDir.listFiles()?.forEach { srcF ->
                    if (!srcF.isFile) return@forEach
                    val ln = srcF.name.lowercase(Locale.ROOT)
                    if (ln.endsWith(".dsc") || ln in skipNames) return@forEach
                    try { srcF.copyTo(File(ncDir, srcF.name), overwrite = true) } catch (_: Exception) {}
                }
                val ncFinalDiffs = LinkedHashMap<String, File>()
                val ncStarsMerged = LinkedHashMap<String, Double>(ps.stars)
                ncStarsMerged.putAll(ps.ncStars)
                for ((dk, ncFile) in validNcDscs) {
                    val dstF = File(ncDir, "pv_${dk}.dsc")
                    if (ncFile.renameTo(dstF)) {
                        ncFinalDiffs[dk] = dstF
                    } else {
                        try {
                            ncFile.copyTo(dstF, overwrite = true)
                            ncFile.delete()
                            ncFinalDiffs[dk] = dstF
                        } catch (_: Exception) {}
                    }
                }
                if (ncFinalDiffs.isNotEmpty()) {
                    val ncTitle = "${ps.title} [NC]"
                    writeSongMetadata(ncDir, ncTitle, ncFinalDiffs, ncStarsMerged)
                    try { File(ncDir, "console.txt").writeText(ncFinalDiffs.values.joinToString("\n") { it.name }) } catch (_: Exception) {}
                    importedTitles.add(ncTitle)
                    importedFolders.add(ncFolderName)
                } else {
                    try { ncDir.deleteRecursively() } catch (_: Exception) {}
                }
            }

            if (primaryValidDscs.isNotEmpty()) {
                writeSongMetadata(ps.songDir, ps.title, primaryValidDscs, ps.stars)
                val ncNames = validNcDscs.keys.filter { primaryValidDscs.containsKey(it) && !genuineFtDscs.containsKey(it) }
                    .mapNotNull { primaryValidDscs[it]?.name }
                try {
                    val cf = File(ps.songDir, "console.txt")
                    if (ncNames.isNotEmpty() && !createSeparateNcSong) cf.writeText(ncNames.joinToString("\n")) else if (cf.exists()) cf.delete()
                } catch (_: Exception) {}
                importedTitles.add(ps.title)
                importedFolders.add(ps.folderName)
            } else {
                try { ps.songDir.deleteRecursively() } catch (_: Exception) {}
            }
        }

        if (importedFolders.isEmpty()) {
            return ImportResult(false, 0, emptyList(), "No valid Future Tone / MegaMix+ charts found in .zip")
        }

        registerModPack(destRoot, zipName, importedFolders)
        val msg = if (importedTitles.size == 1) {
            "Imported \"${importedTitles[0]}\""
        } else {
            "Imported ${importedTitles.size} songs from $zipName!"
        }
        return ImportResult(true, importedTitles.size, importedTitles, msg)
        } finally {
            try { fastZip?.close() } catch (_: Exception) {}
            try { pfd?.close() } catch (_: Exception) {}
            if (stagedArcIsTemp) {
                try { stagedArcFile?.delete() } catch (_: Exception) {}
            }
        }
    }

    private fun processEntryStreamActions(
        zis: InputStream,
        entryPath: String,
        actions: List<PlannedAction>,
        sprDbNameMap: Map<String, Map<Int, String>>,
        buf: ByteArray,
        destRoot: File,
        submitQuadMix: (File, List<File>) -> Unit
    ) {
        if (actions.any { it.kind == ActionKind.SPR_FARC }) {
            val farcBytes = readStreamBounded(zis, 32 * 1024 * 1024) ?: return
            for (act in actions) {
                if (act.kind == ActionKind.SPR_FARC) {
                    try {
                        val extracted = extractSprSelSprites(farcBytes, act.song.songDir, act.originalFileName, sprDbNameMap)
                        synchronized(act.song) {
                            if (extracted.isNotEmpty()) act.song.hasSprArtwork = true
                            if (extracted.contains("jacket")) {
                                act.song.hasJacket = true
                                act.song.originalNames["jacket"] = act.originalFileName
                            }
                            if (extracted.contains("song_bg")) act.song.hasBg = true
                            if (extracted.contains("song_logo")) act.song.hasLogo = true
                        }
                    } catch (e: IOException) {
                        if (isOutOfSpaceError(e)) throw e
                    } catch (_: Exception) {}
                }
            }
            return
        }


        var firstWrittenFile: File? = null
        val sharedCopies = ArrayList<File>()
        var isAudioOgg = false
        for ((idx, act) in actions.withIndex()) {
            val outFile = targetFileForAction(act) ?: continue
            if (idx == 0) {
                if (!hasEnoughFreeSpace(destRoot, 4L * 1024L * 1024L)) {
                    throw IOException("ENOSPC: no space left on device")
                }
                FileOutputStream(outFile).use { fos ->
                    while (true) {
                        val r = zis.read(buf)
                        if (r <= 0) break
                        fos.write(buf, 0, r)
                    }
                }
                firstWrittenFile = outFile
                if (act.kind == ActionKind.AUDIO && outFile.name.endsWith(".ogg", ignoreCase = true)) {
                    isAudioOgg = true
                }
            } else if (firstWrittenFile != null && firstWrittenFile.isFile) {
                firstWrittenFile.copyTo(outFile, overwrite = true)
                if (isAudioOgg) sharedCopies.add(outFile)
            }
            recordWrittenAction(act, outFile)
        }
        if (isAudioOgg && firstWrittenFile != null && OggQuadMixer.isQuadOgg(firstWrittenFile)) {
            submitQuadMix(firstWrittenFile, sharedCopies)
        }
    }

    private fun markLiveMix(ogg: File) {
        try { File(ogg.parentFile, "song.livemix").writeText("mm", Charsets.UTF_8) } catch (_: Exception) {}
    }

    private fun targetFileForAction(act: PlannedAction): File? {
        val ext = act.originalFileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return when (act.kind) {
            ActionKind.DSC -> File(act.song.songDir, "pv_${act.diffKey}.dsc")
            ActionKind.DSC_NC -> File(act.song.songDir, "_nc_${act.diffKey}.dsc")
            ActionKind.AUDIO -> File(act.song.songDir, "song.${ext.ifBlank { "ogg" }}")
            ActionKind.VIDEO -> File(act.song.songDir, "pv.${ext.ifBlank { "mp4" }}")
            ActionKind.USM_VIDEO -> File(act.song.songDir, "pv.usm")
            ActionKind.LOOSE_JACKET -> if (!act.song.hasJacket) File(act.song.songDir, "jacket.${ext.ifBlank { "png" }}") else null
            ActionKind.LOOSE_BG -> if (!act.song.hasBg) File(act.song.songDir, "song_bg.${ext.ifBlank { "jpg" }}") else null
            ActionKind.LOOSE_LOGO -> if (!act.song.hasLogo) File(act.song.songDir, "song_logo.${ext.ifBlank { "png" }}") else null
            ActionKind.SPR_FARC -> null
        }
    }

    private fun recordWrittenAction(act: PlannedAction, outFile: File) {
        synchronized(act.song) {
        when (act.kind) {
            ActionKind.DSC -> {
                act.song.writtenDscs[act.diffKey] = outFile
                act.song.originalNames["dsc_${act.diffKey}"] = act.originalFileName
            }
            ActionKind.DSC_NC -> {
                act.song.ncDscs[act.diffKey] = outFile
                if (!act.song.originalNames.containsKey("dsc_${act.diffKey}")) {
                    act.song.originalNames["dsc_${act.diffKey}"] = act.originalFileName
                }
            }
            ActionKind.AUDIO -> {
                act.song.hasAudio = true
                act.song.originalNames["audio"] = act.originalFileName
            }
            ActionKind.VIDEO, ActionKind.USM_VIDEO -> {
                act.song.originalNames["pv"] = act.originalFileName
            }
            ActionKind.LOOSE_JACKET -> {
                act.song.hasJacket = true
                act.song.originalNames["jacket"] = act.originalFileName
            }
            ActionKind.LOOSE_BG -> act.song.hasBg = true
            ActionKind.LOOSE_LOGO -> act.song.hasLogo = true
            ActionKind.SPR_FARC -> {}
        }
        }
    }


    private fun importSingleFarc(
        uri: Uri,
        farcName: String,
        destRoot: File,
        createdDirs: MutableList<File>,
        onProgress: (String) -> Unit
    ): ImportResult {
        onProgress("Unpacking .farc archive...")
        val bytes = openUriInputStream(uri)?.use { it.readBytes() }
            ?: return ImportResult(false, 0, emptyList(), "Could not read selected .farc file")
        val entries = unpackFarc(bytes)
        if (entries.isEmpty()) {
            return ImportResult(false, 0, emptyList(), "Unsupported or empty .farc archive")
        }
        val title = farcName.substringBeforeLast('.').replace('_', ' ').trim().ifBlank { "Imported Mod" }
        val folderName = sanitizeFolderName(title)
        removePreviousFoldersForPack(destRoot, farcName)
        val songDir = File(destRoot, folderName)
        if (songDir.exists()) songDir.deleteRecursively()
        songDir.mkdirs()
        createdDirs.add(songDir)

        val validDscs = LinkedHashMap<String, File>()
        val origNames = LinkedHashMap<String, String>()
        for ((ename, edata) in entries) {
            val safe = ename.replace('\\', '/').substringAfterLast('/')
            val low = safe.lowercase(Locale.ROOT)
            if (low.endsWith(".dsc")) {
                val dk = ChartScanner.detectDifficultyFromFileName(safe)
                val outF = File(songDir, "pv_${dk}.dsc")
                outF.writeBytes(edata)
                if (DscValidator.isValidFtChart(outF)) {
                    validDscs[dk] = outF
                    origNames["dsc_$dk"] = safe
                } else {
                    outF.delete()
                }
            } else if (isAudioExt(low) && !isInstrumentalName(low)) {
                val ext = low.substringAfterLast('.')
                val outAudio = File(songDir, "song.$ext")
                outAudio.writeBytes(edata)
                if (ext == "ogg" && OggQuadMixer.isQuadOgg(outAudio)) markLiveMix(outAudio)
                origNames["audio"] = safe
            }
        }
        if (validDscs.isEmpty()) {
            songDir.deleteRecursively()
            return ImportResult(false, 0, emptyList(), "No playable charts found in .farc")
        }
        File(songDir, "song-name.txt").writeText(title, Charsets.UTF_8)
        val starsSb = StringBuilder()
        for (dk in validDscs.keys) starsSb.append(dk).append("=8\n")
        File(songDir, "stars.txt").writeText(starsSb.toString(), Charsets.UTF_8)
        val fnObj = JSONObject()
        for ((k, v) in origNames) fnObj.put(k, v)
        File(songDir, "filenames.json").writeText(fnObj.toString(2), Charsets.UTF_8)
        registerModPack(destRoot, farcName, listOf(folderName))
        return ImportResult(true, 1, listOf(title), "Imported \"$title\"")
    }


    private fun planSimplePack(
        zipName: String,
        destRoot: File,
        allPaths: List<String>,
        looseTextMeta: Map<String, String>,
        plannedSongs: MutableList<PlannedSong>,
        actionMap: MutableMap<String, MutableList<PlannedAction>>
    ) {
        val dscPaths = allPaths.filter { it.lowercase(Locale.ROOT).endsWith(".dsc") }
        if (dscPaths.isEmpty()) return

        val title = looseTextMeta.entries
            .firstOrNull { it.key.substringAfterLast('/').lowercase(Locale.ROOT).let { n -> n == "song-name.txt" || n == "song_name.txt" } }
            ?.value?.lineSequence()?.map { it.removePrefix("\uFEFF").trim() }?.firstOrNull { it.isNotEmpty() }
            ?: zipName.substringBeforeLast('.').replace('_', ' ').trim().ifBlank { "Imported Mod" }

        val starsMap = LinkedHashMap<String, Double>()
        val starsText = looseTextMeta.entries
            .firstOrNull { it.key.substringAfterLast('/').lowercase(Locale.ROOT) == "stars.txt" }
            ?.value
        if (starsText != null) {
            for (line in starsText.lineSequence()) {
                val eq = line.indexOf('=')
                if (eq > 0) {
                    val k = line.substring(0, eq).trim().lowercase(Locale.ROOT)
                    val v = line.substring(eq + 1).trim().toDoubleOrNull()
                    if (v != null) starsMap[k] = v
                }
            }
        }

        val folderName = sanitizeFolderName(title)
        val ps = PlannedSong(
            key = folderName,
            folderName = folderName,
            songDir = File(destRoot, folderName),
            title = title,
            artist = "Imported Chart",
            previewStart = -1.0,
            previewDuration = -1.0,
            stars = starsMap
        )

        val assignedDiffs = HashSet<String>()
        for (dp in dscPaths) {
            val base = dp.substringAfterLast('/')
            val dk = ChartScanner.detectDifficultyFromFileName(base)
            if (assignedDiffs.add(dk)) {
                actionMap.getOrPut(dp) { ArrayList() }.add(PlannedAction(ps, ActionKind.DSC, dk, base))
                if (!ps.stars.containsKey(dk)) ps.stars[dk] = 8.0
            }
        }

        val audioCandidates = allPaths.filter { isAudioExt(it.lowercase(Locale.ROOT)) }
        val bestAudio = pickBestAudioCandidate(audioCandidates)
        if (bestAudio != null) {
            actionMap.getOrPut(bestAudio) { ArrayList() }.add(
                PlannedAction(ps, ActionKind.AUDIO, "", bestAudio.substringAfterLast('/'))
            )
        }

        val bestVideo = allPaths.firstOrNull { isVideoExt(it.lowercase(Locale.ROOT)) }
            ?: allPaths.firstOrNull { it.lowercase(Locale.ROOT).endsWith(".usm") }
        if (bestVideo != null) {
            val kind = if (bestVideo.lowercase(Locale.ROOT).endsWith(".usm")) ActionKind.USM_VIDEO else ActionKind.VIDEO
            actionMap.getOrPut(bestVideo) { ArrayList() }.add(
                PlannedAction(ps, kind, "", bestVideo.substringAfterLast('/'))
            )
        }

        val sprFarc = allPaths.firstOrNull {
            val b = it.substringAfterLast('/').lowercase(Locale.ROOT)
            b.startsWith("spr_sel_pv") && b.endsWith(".farc")
        }
        if (sprFarc != null) {
            actionMap.getOrPut(sprFarc) { ArrayList() }.add(
                PlannedAction(ps, ActionKind.SPR_FARC, "", sprFarc.substringAfterLast('/'))
            )
        } else {
            val imgs = allPaths.filter { isImageExt(it.lowercase(Locale.ROOT)) }
            val bg = imgs.firstOrNull { it.substringAfterLast('/').lowercase(Locale.ROOT).contains("song_bg") }
            val logo = imgs.firstOrNull { it.substringAfterLast('/').lowercase(Locale.ROOT).contains("logo") }
            val jk = imgs.firstOrNull { it.substringAfterLast('/').lowercase(Locale.ROOT).let { b -> b.contains("jacket") || b.contains("_jk") } }
                ?: imgs.firstOrNull { it != bg && it != logo }
            if (jk != null) actionMap.getOrPut(jk) { ArrayList() }.add(PlannedAction(ps, ActionKind.LOOSE_JACKET, "", jk.substringAfterLast('/')))
            if (bg != null) actionMap.getOrPut(bg) { ArrayList() }.add(PlannedAction(ps, ActionKind.LOOSE_BG, "", bg.substringAfterLast('/')))
            if (logo != null) actionMap.getOrPut(logo) { ArrayList() }.add(PlannedAction(ps, ActionKind.LOOSE_LOGO, "", logo.substringAfterLast('/')))
        }

        plannedSongs.add(ps)
    }


    private fun parsePvDb(text: String, modRootPrefix: String): List<PvSongDef> {
        val map = LinkedHashMap<String, PvSongDef>()
        val diffRe = Regex("""^difficulty\.(easy|normal|hard|extreme|encore)\.(\d+)\.(.+)$""")
        val altRe = Regex("""^another_song\.(\d+)\.(.+)$""")
        val rawDiffs = HashMap<String, MutableMap<String, MutableMap<String, String>>>()
        val rawAlts = HashMap<String, MutableMap<Int, MutableMap<String, String>>>()

        for (rawLine in text.removePrefix("\uFEFF").lineSequence()) {
            val line = rawLine.removePrefix("\uFEFF").trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val eq = line.indexOf('=')
            if (eq <= 0) continue
            val key = line.substring(0, eq).trim()
            val value = line.substring(eq + 1).trim()
            val dot = key.indexOf('.')
            if (dot <= 3 || !key.startsWith("pv_")) continue
            val pvId = key.substring(0, dot)
            val pvNum = pvId.substring(3).toIntOrNull() ?: continue
            val rest = key.substring(dot + 1)

            val def = map.getOrPut(pvId) { PvSongDef(pvId, pvNum, modRootPrefix) }
            when (rest) {
                "song_name" -> if (value.isNotEmpty()) def.nameJp = value
                "song_name_en" -> if (value.isNotEmpty()) def.nameEn = value
                "song_file_name" -> if (value.isNotEmpty()) def.audioPath = value
                "movie_file_name" -> if (value.isNotEmpty()) def.moviePath = value
                "songinfo.music" -> if (value.isNotEmpty()) def.musicAuthor = value
                "songinfo_en.music" -> if (value.isNotEmpty()) def.musicAuthorEn = value
                "songinfo.lyrics" -> if (value.isNotEmpty()) def.lyricsAuthor = value
                "songinfo.illustrator" -> if (value.isNotEmpty()) def.illustrator = value
                "sabi.start_time" -> {
                    val v = value.toDoubleOrNull()
                    if (v != null && v >= 0.0) def.previewStart = v
                }
                "sabi.play_time" -> {
                    val v = value.toDoubleOrNull()
                    if (v != null && v in 4.0..120.0) def.previewDuration = v
                }
                else -> {
                    val dm = diffRe.matchEntire(rest)
                    if (dm != null) {
                        val dName = dm.groupValues[1]
                        val dIdx = dm.groupValues[2]
                        val prop = dm.groupValues[3]
                        val slotKey = "$dName:$dIdx"
                        rawDiffs.getOrPut(pvId) { LinkedHashMap() }
                            .getOrPut(slotKey) { HashMap() }[prop] = value
                    } else {
                        val am = altRe.matchEntire(rest)
                        if (am != null) {
                            val aIdx = am.groupValues[1].toIntOrNull()
                            if (aIdx != null && aIdx in 0..63) {
                                rawAlts.getOrPut(pvId) { LinkedHashMap() }
                                    .getOrPut(aIdx) { HashMap() }[am.groupValues[2]] = value
                            }
                        }
                    }
                }
            }
        }

        for ((pvId, slots) in rawDiffs) {
            val def = map[pvId] ?: continue
            for ((slotKey, props) in slots) {
                val baseDiff = slotKey.substringBefore(':')
                val slotIdx = slotKey.substringAfter(':', "0")
                val edition = props["edition"] ?: slotIdx
                val diffKey = when {
                    baseDiff == "extreme" && edition == "1" -> "extra_extreme"
                    baseDiff == "encore" -> "extra_extreme"
                    else -> baseDiff
                }
                val script = props["script_file_name"] ?: ""
                val stars = parsePvLevel(props["level"]) ?: 8.0
                if (script.isNotBlank()) {
                    def.diffs[diffKey] = DiffEntry(diffKey, script, stars)
                }
            }
        }

        for ((pvId, alts) in rawAlts) {
            val def = map[pvId] ?: continue
            for ((idx, props) in alts.toSortedMap()) {
                val audio = props["song_file_name"] ?: ""
                if (audio.isNotBlank()) {
                    val vName = props["vocal_disp_name_en"]?.ifBlank { null }
                        ?: props["vocal_disp_name"] ?: ""
                    def.altSongs.add(AltSongEntry(idx, audio, vName))
                }
            }
        }

        return map.values.toList()
    }

    private fun buildArtistString(def: PvSongDef): String {
        val m = def.musicAuthorEn.ifBlank { def.musicAuthor }.trim()
        if (m.isNotEmpty()) return m
        val l = def.lyricsAuthor.trim()
        if (l.isNotEmpty()) return l
        return "Imported Chart"
    }

    private fun parsePvLevel(lv: String?): Double? {
        if (lv.isNullOrBlank()) return null
        val m = Regex("""PV_LV_(\d+)_(\d+)""").find(lv) ?: return null
        val whole = m.groupValues[1].toIntOrNull() ?: return null
        val frac = m.groupValues[2].toIntOrNull() ?: 0
        return whole + (frac / 10.0)
    }

    private fun selectBestAudioPath(
        def: PvSongDef,
        pathByLower: Map<String, String>,
        pathsByBase: Map<String, List<String>>
    ): String? {
        val primary = resolveZipRelPath(def.modRootPrefix, def.audioPath, pathByLower, pathsByBase)
        val resolvedAlts = def.altSongs.mapNotNull { alt ->
            val p = resolveZipRelPath(def.modRootPrefix, alt.audioPath, pathByLower, pathsByBase)
            if (p != null) alt to p else null
        }

        val primaryIsInst = primary != null && isInstrumentalName(primary.substringAfterLast('/').lowercase(Locale.ROOT))
        if (primary == null || primaryIsInst) {
            val vocalAlt = resolvedAlts.firstOrNull { (alt, p) ->
                !isInstrumentalName(p.substringAfterLast('/').lowercase(Locale.ROOT)) &&
                    !isInstrumentalName(alt.vocalName.lowercase(Locale.ROOT))
            }
            if (vocalAlt != null) return vocalAlt.second
        }
        if (primary != null) return primary
        if (resolvedAlts.isNotEmpty()) return resolvedAlts[0].second

        for (stem in pvIdVariants(def.pvNum)) {
            for (ext in arrayOf("ogg", "mp3", "wav", "m4a", "flac")) {
                val cand = resolveZipRelPath(def.modRootPrefix, "rom/sound/song/pv_$stem.$ext", pathByLower, pathsByBase)
                if (cand != null) return cand
            }
        }
        return null
    }

    private fun selectBestVideoPath(
        def: PvSongDef,
        pathByLower: Map<String, String>,
        pathsByBase: Map<String, List<String>>
    ): String? {
        if (def.moviePath.isNotBlank()) {
            val direct = resolveZipRelPath(def.modRootPrefix, def.moviePath, pathByLower, pathsByBase)
            if (direct != null) return direct
            val noExt = def.moviePath.substringBeforeLast('.')
            for (ext in arrayOf("mp4", "webm", "m4v", "usm")) {
                val alt = resolveZipRelPath(def.modRootPrefix, "$noExt.$ext", pathByLower, pathsByBase)
                if (alt != null) return alt
            }
        }
        for (stem in pvIdVariants(def.pvNum)) {
            for (ext in arrayOf("mp4", "webm", "usm")) {
                val cand = resolveZipRelPath(def.modRootPrefix, "rom/movie/pv_$stem.$ext", pathByLower, pathsByBase)
                if (cand != null) return cand
            }
        }
        return null
    }

    private fun findSprSelFarcPath(
        modRootPrefix: String,
        pvNum: Int,
        pathByLower: Map<String, String>,
        pathsByBase: Map<String, List<String>>
    ): String? {
        for (stem in pvIdVariants(pvNum)) {
            val fname = "spr_sel_pv$stem.farc"
            val p1 = resolveZipRelPath(modRootPrefix, "rom/2d/$fname", pathByLower, pathsByBase)
            if (p1 != null) return p1
            val p2 = resolveZipRelPath(modRootPrefix, "2d/$fname", pathByLower, pathsByBase)
            if (p2 != null) return p2
        }
        return null
    }

    private fun pvIdVariants(pvNum: Int): List<String> {
        val list = LinkedHashSet<String>()
        list.add(String.format(Locale.US, "%03d", pvNum))
        list.add(String.format(Locale.US, "%04d", pvNum))
        list.add(pvNum.toString())
        return list.toList()
    }

    private fun resolveZipRelPath(
        modRootPrefix: String,
        rawRel: String,
        pathByLower: Map<String, String>,
        pathsByBase: Map<String, List<String>>
    ): String? {
        if (rawRel.isBlank()) return null
        val normRel = rawRel.replace('\\', '/').trimStart('/')
        val lowRel = normRel.lowercase(Locale.ROOT)
        val noRomRel = if (lowRel.startsWith("rom/")) lowRel.substring(4) else lowRel
        val pfxLow = modRootPrefix.lowercase(Locale.ROOT)

        val candidates = listOf(
            pfxLow + lowRel,
            pfxLow + "rom/" + noRomRel,
            pfxLow + noRomRel,
            lowRel,
            "rom/" + noRomRel,
            noRomRel
        )
        for (c in candidates) {
            val hit = pathByLower[c]
            if (hit != null) return hit
        }

        val base = lowRel.substringAfterLast('/')
        val matches = pathsByBase[base] ?: return null
        if (matches.size == 1) return matches[0]

        val suffix = "/" + noRomRel
        return matches.firstOrNull {
            val ml = it.lowercase(Locale.ROOT)
            (pfxLow.isEmpty() || ml.startsWith(pfxLow)) && (ml.endsWith(suffix) || ml == noRomRel)
        } ?: matches.firstOrNull {
            pfxLow.isNotEmpty() && it.lowercase(Locale.ROOT).startsWith(pfxLow)
        } ?: matches.firstOrNull {
            it.lowercase(Locale.ROOT).endsWith(suffix)
        } ?: matches.firstOrNull()
    }

    private fun computeModRootPrefix(pvDbFolder: String): String {
        if (pvDbFolder.isEmpty()) return ""
        val lastSeg = pvDbFolder.substringAfterLast('/')
        return if (lastSeg.equals("rom", ignoreCase = true)) {
            val parent = pvDbFolder.substringBeforeLast('/', "")
            if (parent.isEmpty()) "" else "$parent/"
        } else {
            "$pvDbFolder/"
        }
    }

    private fun normalizeZipPath(raw: String): String? {
        val norm = raw.replace('\\', '/').trimStart('/')
        if (norm.isEmpty() || norm.contains("..")) return null
        val low = norm.lowercase(Locale.ROOT)
        if (low.startsWith("__macosx/") || low.contains("/__macosx/")) return null
        val base = norm.substringAfterLast('/')
        if (base.isEmpty() || base.startsWith(".")) return null
        return norm
    }

    private fun isPvDbFileName(baseLower: String): Boolean =
        baseLower == "pv_db.txt" || baseLower.endsWith("_pv_db.txt")

    private fun isNcDbFileName(baseLower: String): Boolean =
        baseLower == "nc_db.toml" || baseLower.endsWith("_nc_db.toml")

    private fun parseNcDbToml(text: String): Map<Int, NcSongSpec> {
        val out = LinkedHashMap<Int, NcSongSpec>()
        var currentPvId = -1
        var currentDiffKey: String? = null
        var currentScript: String? = null
        var currentStars = 8.0
        var currentStyle: String? = null
        var currentScoreMode: String? = null

        fun flushEntry() {
            val dk = currentDiffKey
            val sc = currentScript
            if (currentPvId >= 0 && dk != null && !sc.isNullOrBlank()) {
                val spec = out.getOrPut(currentPvId) { NcSongSpec() }
                val styleUp = (currentStyle ?: "").uppercase(Locale.ROOT)
                val modeUp = (currentScoreMode ?: "").uppercase(Locale.ROOT)
                val isArcade = styleUp == "ARCADE" || (styleUp.isEmpty() && (modeUp == "ARCADE" || modeUp == "FT" || modeUp == "FUTURE_TONE"))
                if (isArcade) {
                    spec.arcadeDiffs[dk] = DiffEntry(dk, sc, currentStars)
                } else {
                    spec.consoleDiffs[dk] = DiffEntry(dk, sc, currentStars)
                }
            }
            currentScript = null
            currentStars = 8.0
            currentStyle = null
            currentScoreMode = null
        }

        val diffSectionRe = Regex("""^\[\[songs\.(easy|normal|hard|extreme|encore|ex_extreme|extra_extreme)\]\]$""", RegexOption.IGNORE_CASE)
        val songHeaderRe = Regex("""^\[\[songs\]\]$""", RegexOption.IGNORE_CASE)
        val kvRe = Regex("""^([A-Za-z0-9_]+)\s*=\s*(.+)$""")
        val lvRe = Regex("""PV_LV_(\d+)_(\d+)""")

        val cleanText = text.removePrefix("\uFEFF")
        for (rawLine in cleanText.lineSequence()) {
            val line = rawLine.substringBefore('#').trim()
            if (line.isEmpty()) continue
            if (songHeaderRe.matches(line)) {
                flushEntry()
                currentPvId = -1
                currentDiffKey = null
                continue
            }
            val dm = diffSectionRe.matchEntire(line)
            if (dm != null) {
                flushEntry()
                val rawDiff = dm.groupValues[1].lowercase(Locale.ROOT)
                currentDiffKey = if (rawDiff == "encore" || rawDiff == "extra_extreme") "ex_extreme" else rawDiff
                continue
            }
            if (line.startsWith("[")) {
                flushEntry()
                currentDiffKey = null
                continue
            }
            val kvm = kvRe.matchEntire(line) ?: continue
            val k = kvm.groupValues[1].lowercase(Locale.ROOT)
            var v = kvm.groupValues[2].trim()
            if ((v.startsWith("\"") && v.endsWith("\"")) || (v.startsWith("'") && v.endsWith("'"))) {
                v = v.substring(1, v.length - 1)
            }
            if (currentDiffKey == null) {
                if (k == "id") {
                    currentPvId = v.toIntOrNull() ?: -1
                }
            } else {
                when (k) {
                    "script_file_name" -> currentScript = v
                    "style" -> currentStyle = v
                    "score_mode" -> currentScoreMode = v
                    "level" -> {
                        val lm = lvRe.find(v)
                        if (lm != null) {
                            val whole = lm.groupValues[1].toIntOrNull() ?: 8
                            val frac = lm.groupValues[2].toIntOrNull() ?: 0
                            currentStars = whole + (if (frac >= 5) 0.5 else 0.0)
                        } else {
                            v.toDoubleOrNull()?.let { currentStars = it }
                        }
                    }
                }
            }
        }
        flushEntry()
        return out
    }

    private fun isAudioExt(low: String): Boolean =
        low.endsWith(".ogg") || low.endsWith(".mp3") || low.endsWith(".wav") ||
            low.endsWith(".m4a") || low.endsWith(".flac") || low.endsWith(".opus")

    private fun isVideoExt(low: String): Boolean =
        low.endsWith(".mp4") || low.endsWith(".webm") || low.endsWith(".m4v")

    private fun isImageExt(low: String): Boolean =
        low.endsWith(".png") || low.endsWith(".jpg") || low.endsWith(".jpeg") || low.endsWith(".webp")

    private fun isInstrumentalName(low: String): Boolean =
        low.contains("_inst") || low.contains("offvocal") || low.contains("off_vocal") ||
            low.contains("karaoke") || low.contains("instrumental") || low.contains("no_vocal")

    private fun pickBestAudioCandidate(candidates: List<String>): String? {
        if (candidates.isEmpty()) return null
        val nonSfx = candidates.filterNot {
            val l = it.lowercase(Locale.ROOT)
            l.contains("/se/") || l.contains("button") || l.contains("slide") || l.contains("sfx")
        }.ifEmpty { candidates }
        val vocal = nonSfx.firstOrNull { !isInstrumentalName(it.substringAfterLast('/').lowercase(Locale.ROOT)) }
        return vocal ?: nonSfx.first()
    }

    private fun readStreamBounded(input: InputStream, maxBytes: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16384)
        var total = 0
        while (true) {
            val r = input.read(buf)
            if (r <= 0) break
            total += r
            if (total > maxBytes) return null
            out.write(buf, 0, r)
        }
        return out.toByteArray()
    }

    private fun sanitizeFolderName(raw: String): String {
        val cleaned = raw.replace(Regex("[^a-zA-Z0-9._-]+"), "_")
            .replace(Regex("_+"), "_")
            .trim('_', '.', ' ')
            .take(64)
        return if (cleaned.isNotEmpty()) cleaned else "mod_song"
    }

    private fun allocateFolderName(base: String, used: MutableSet<String>): String {
        if (used.add(base.lowercase(Locale.ROOT))) return base
        var n = 2
        while (true) {
            val cand = "${base}_$n"
            if (used.add(cand.lowercase(Locale.ROOT))) return cand
            n++
        }
    }


    internal fun unpackFarc(data: ByteArray): Map<String, ByteArray> {
        if (data.size < 16) return emptyMap()
        val sig = String(data, 0, 4, Charsets.US_ASCII)
        val bb = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
        val headerSize = bb.getInt(4)
        if (headerSize <= 0 || 8 + headerSize > data.size) return emptyMap()

        val out = LinkedHashMap<String, ByteArray>()
        when (sig) {
            "FArc", "FArC" -> {
                val compressed = (sig == "FArC")
                var pos = 12
                val end = minOf(data.size, 8 + headerSize)
                while (pos < end) {
                    if (data[pos] == 0.toByte()) break
                    val nul = indexOfZero(data, pos, end)
                    if (nul < 0) break
                    val name = String(data, pos, nul - pos, Charsets.UTF_8)
                    pos = nul + 1
                    if (compressed) {
                        if (pos + 12 > end) break
                        val off = bb.getInt(pos)
                        val csz = bb.getInt(pos + 4)
                        pos += 12
                        if (off >= 0 && csz > 0 && off + csz <= data.size) {
                            try { out[name] = gunzip(data, off, csz) } catch (_: Exception) {}
                        }
                    } else {
                        if (pos + 8 > end) break
                        val off = bb.getInt(pos)
                        val sz = bb.getInt(pos + 4)
                        pos += 8
                        if (off >= 0 && sz > 0 && off + sz <= data.size) {
                            out[name] = data.copyOfRange(off, off + sz)
                        }
                    }
                }
            }
            "FARC" -> {
                val flags = bb.getInt(8)
                val isCompressed = (flags and 2) != 0
                val isEncrypted = (flags and 4) != 0
                if (data.size < 24) return emptyMap()

                val peek0 = bb.getInt(16)
                val peek1 = bb.getInt(20)
                val isModern = (peek1 != 0)
                val encryptedEntries = isEncrypted && isModern && (peek0.toLong() and 0xFFFFFFFFL) >= 0x1000L

                val headerBytes: ByteArray
                var pos: Int
                var entryCount = -1

                if (encryptedEntries) {
                    if (data.size < 32) return emptyMap()
                    val iv = data.copyOfRange(16, 32)
                    val paddedHeaderSize = ((headerSize + 15) and 15.inv()).coerceAtMost(data.size - 32)
                    val encLen = (paddedHeaderSize / 16) * 16
                    if (encLen <= 0) return emptyMap()
                    headerBytes = decryptAesCbc(data, 32, encLen, farcModernKey, iv)
                    if (headerBytes.size < 16) return emptyMap()
                    val hbb = ByteBuffer.wrap(headerBytes).order(ByteOrder.BIG_ENDIAN)
                    entryCount = hbb.getInt(8)
                    pos = 16
                } else {
                    val hdrStart = 20
                    val hdrEnd = minOf(data.size, 8 + headerSize)
                    if (hdrEnd <= hdrStart) return emptyMap()
                    headerBytes = data.copyOfRange(hdrStart, hdrEnd)
                    val hbb = ByteBuffer.wrap(headerBytes).order(ByteOrder.BIG_ENDIAN)
                    if (isModern) {
                        if (headerBytes.size < 12) return emptyMap()
                        entryCount = hbb.getInt(4)
                        pos = 12
                    } else {
                        pos = 8
                    }
                }

                val hbb = ByteBuffer.wrap(headerBytes).order(ByteOrder.BIG_ENDIAN)
                val recordFieldBytes = if (isModern) 16 else 12
                var parsedCount = 0
                while (pos < headerBytes.size) {
                    if (entryCount >= 0 && parsedCount >= entryCount) break
                    if (headerBytes[pos] == 0.toByte()) break
                    val nul = indexOfZero(headerBytes, pos, headerBytes.size)
                    if (nul < 0 || nul == pos) break
                    val name = String(headerBytes, pos, nul - pos, Charsets.UTF_8)
                    pos = nul + 1
                    if (pos + recordFieldBytes > headerBytes.size) break
                    val off = hbb.getInt(pos)
                    val csz = hbb.getInt(pos + 4)
                    val usz = hbb.getInt(pos + 8)
                    val eFlags = if (isModern) hbb.getInt(pos + 12) else flags
                    pos += recordFieldBytes
                    parsedCount++

                    if (off <= 0 || off >= data.size) continue
                    val entryEncrypted = isEncrypted || ((eFlags and 4) != 0)
                    val entryCompressed = isCompressed || ((eFlags and 2) != 0)
                    val rawLen = if (csz > 0) csz else usz
                    if (rawLen <= 0) continue

                    var entryBytes: ByteArray
                    if (entryEncrypted) {
                        val padded = ((rawLen + 15) and 15.inv()) + (if (encryptedEntries) 16 else 0)
                        val avail = minOf(padded, data.size - off)
                        val encLen = (avail / 16) * 16
                        if (encLen <= 0) continue
                        entryBytes = if (encryptedEntries) {
                            if (encLen <= 16) continue
                            val eIv = data.copyOfRange(off, off + 16)
                            decryptAesCbc(data, off + 16, encLen - 16, farcModernKey, eIv)
                        } else {
                            decryptAesEcb(data, off, encLen, farcClassicKey)
                        }
                    } else {
                        val endOff = minOf(data.size, off + rawLen)
                        entryBytes = data.copyOfRange(off, endOff)
                    }

                    if (entryCompressed) {
                        if (entryBytes.size >= 2 && entryBytes[0] == 0x1f.toByte() && entryBytes[1] == 0x8b.toByte()) {
                            try {
                                entryBytes = gunzip(entryBytes, 0, entryBytes.size)
                            } catch (_: Exception) {}
                        }
                    }
                    if (usz > 0 && entryBytes.size > usz) {
                        entryBytes = entryBytes.copyOf(usz)
                    }
                    out[name] = entryBytes
                }
            }
        }
        return out
    }

    private fun decryptAesCbc(data: ByteArray, offset: Int, length: Int, key: ByteArray, iv: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(data, offset, length)
    }

    private fun decryptAesEcb(data: ByteArray, offset: Int, length: Int, key: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
        return cipher.doFinal(data, offset, length)
    }

    private fun gunzip(data: ByteArray, offset: Int, length: Int): ByteArray {
        GZIPInputStream(ByteArrayInputStream(data, offset, length)).use { gis ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16384)
            while (true) {
                val r = gis.read(buf)
                if (r <= 0) break
                out.write(buf, 0, r)
            }
            return out.toByteArray()
        }
    }

    private fun indexOfZero(arr: ByteArray, start: Int, end: Int): Int {
        for (i in start until end) {
            if (arr[i] == 0.toByte()) return i
        }
        return -1
    }


    internal fun parseSprDbInto(bytes: ByteArray, outMap: MutableMap<String, MutableMap<Int, String>>) {
        if (bytes.size < 16) return
        try {
            var baseOff = 0
            val sig = String(bytes, 0, 4, Charsets.US_ASCII)
            if (sig == "SPDB") {
                val hdrBb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                val hdrSize = hdrBb.getInt(8)
                if (hdrSize in 16..256 && hdrSize + 16 <= bytes.size) {
                    baseOff = hdrSize
                } else {
                    return
                }
            }
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val setCount = bb.getInt(baseOff)
            val setOff = bb.getInt(baseOff + 4) + baseOff
            val sprCount = bb.getInt(baseOff + 8)
            val sprOff = bb.getInt(baseOff + 12) + baseOff
            if (setCount <= 0 || setCount > 10000 || sprCount <= 0 || sprCount > 200000) return
            if (setOff < baseOff || setOff + setCount * 16 > bytes.size) return
            if (sprOff < baseOff || sprOff + sprCount * 12 > bytes.size) return

            val setFiles = ArrayList<String>(setCount)
            for (i in 0 until setCount) {
                val p = setOff + i * 16
                val fnPtr = bb.getInt(p + 8) + baseOff
                val fn = readCString(bytes, fnPtr).lowercase(Locale.ROOT)
                setFiles.add(fn)
            }

            for (i in 0 until sprCount) {
                val p = sprOff + i * 12
                val namePtr = bb.getInt(p + 4) + baseOff
                val packed = bb.getInt(p + 8)
                val sprIndex = packed and 0xFFFF
                val upper = (packed ushr 16) and 0xFFFF
                val setIndex = upper and 0x0FFF
                val isTex = (upper and 0x1000) != 0
                if (isTex || setIndex !in setFiles.indices) continue
                val setFile = setFiles[setIndex]
                if (setFile.isEmpty()) continue
                val sprName = readCString(bytes, namePtr)
                if (sprName.isNotEmpty()) {
                    outMap.getOrPut(setFile) { HashMap() }[sprIndex] = sprName
                }
            }
        } catch (_: Exception) {}
    }

    private fun readCString(bytes: ByteArray, offset: Int): String {
        if (offset < 0 || offset >= bytes.size) return ""
        val nul = indexOfZero(bytes, offset, bytes.size)
        if (nul <= offset) return ""
        return String(bytes, offset, nul - offset, Charsets.UTF_8)
    }


    private fun extractSprSelSprites(
        farcBytes: ByteArray,
        destDir: File,
        farcFileName: String,
        sprDbNameMap: Map<String, Map<Int, String>>
    ): Set<String> {
        val result = HashSet<String>()
        val entries = unpackFarc(farcBytes)
        val binEntry = entries.entries.firstOrNull { it.key.endsWith(".bin", ignoreCase = true) } ?: return result
        val blob = binEntry.value
        if (blob.size < 32) return result

        val bb = ByteBuffer.wrap(blob).order(ByteOrder.LITTLE_ENDIAN)
        val txpOff = bb.getInt(4)
        val sprCnt = bb.getInt(12)
        val sprOff = bb.getInt(16)
        val sprNameOff = bb.getInt(24)
        if (txpOff <= 0 || txpOff + 16 >= blob.size || sprCnt <= 0 || sprCnt > 256) return result

        val binKey = binEntry.key.substringAfterLast('/').lowercase(Locale.ROOT)
        val farcStemBin = farcFileName.substringAfterLast('/').substringBeforeLast('.').lowercase(Locale.ROOT) + ".bin"
        val dbNames = sprDbNameMap[binKey] ?: sprDbNameMap[farcStemBin]

        val texCache = HashMap<Int, Bitmap?>()
        fun getTexture(texIdx: Int): Bitmap? {
            if (texCache.containsKey(texIdx)) return texCache[texIdx]
            val bmp = decodeTxpTexture(blob, bb, txpOff, texIdx)
            texCache[texIdx] = bmp
            return bmp
        }

        try {
            for (i in 0 until sprCnt) {
                val namePtr = bb.getInt(sprNameOff + i * 4)
                val nul = indexOfZero(blob, namePtr, blob.size)
                val embeddedName = if (nul > namePtr) String(blob, namePtr, nul - namePtr, Charsets.UTF_8) else ""
                val dbName = dbNames?.get(i) ?: ""
                val sname = (dbName.ifBlank { embeddedName }).uppercase(Locale.ROOT)

                val targetKey = when {
                    sname.contains("SONG_JK") || sname.contains("_JK") -> "jacket"
                    sname.contains("SONG_BG") -> "song_bg"
                    sname.contains("SONG_LOGO") || sname.contains("LOGO") -> "song_logo"
                    else -> null
                } ?: continue
                if (result.contains(targetKey)) continue

                val entryOff = sprOff + i * 0x28
                if (entryOff + 0x28 > blob.size) continue
                val texIdx = bb.getInt(entryOff)
                val px = Math.round(bb.getFloat(entryOff + 24))
                val py = Math.round(bb.getFloat(entryOff + 28))
                val pw = Math.round(bb.getFloat(entryOff + 32))
                val ph = Math.round(bb.getFloat(entryOff + 36))
                if (pw <= 4 || ph <= 4) continue

                val sheet = getTexture(texIdx) ?: continue
                val cx = px.coerceIn(0, sheet.width - 1)
                val cy = py.coerceIn(0, sheet.height - 1)
                val cw = pw.coerceAtMost(sheet.width - cx)
                val ch = ph.coerceAtMost(sheet.height - cy)
                if (cw <= 4 || ch <= 4) continue

                val cropped = Bitmap.createBitmap(sheet, cx, cy, cw, ch)
                try {
                    if (targetKey == "song_bg") {
                        FileOutputStream(File(destDir, "song_bg.jpg")).use { fos ->
                            cropped.compress(Bitmap.CompressFormat.JPEG, 88, fos)
                        }
                    } else {
                        @Suppress("DEPRECATION")
                        FileOutputStream(File(destDir, "$targetKey.webp")).use { fos ->
                            cropped.compress(Bitmap.CompressFormat.WEBP, 90, fos)
                        }
                    }
                    result.add(targetKey)
                } finally {
                    cropped.recycle()
                }
            }
        } finally {
            for (bmp in texCache.values) {
                try { bmp?.recycle() } catch (_: Exception) {}
            }
        }
        return result
    }

    internal fun decodeTxpTexture(blob: ByteArray, bb: ByteBuffer, txpOff: Int, texIdx: Int): Bitmap? {
        val tcnt = bb.getInt(txpOff + 4)
        if (texIdx < 0 || texIdx >= tcnt) return null
        val subOff = txpOff + bb.getInt(txpOff + 12 + texIdx * 4)
        if (subOff + 16 >= blob.size) return null
        val mip0Off = subOff + bb.getInt(subOff + 12)
        if (mip0Off + 24 >= blob.size) return null

        val w = bb.getInt(mip0Off + 4)
        val h = bb.getInt(mip0Off + 8)
        val fmt = bb.getInt(mip0Off + 12)
        val dsize = bb.getInt(mip0Off + 20)
        val pixOff = mip0Off + 24
        if (w <= 0 || h <= 0 || w > 8192 || h > 8192 || pixOff + dsize > blob.size) return null

        val argb = when (fmt) {
            11 -> {
                if (bb.getInt(subOff + 4) < 2) return null
                val mip1Off = subOff + bb.getInt(subOff + 16)
                val w2 = bb.getInt(mip1Off + 4); val h2 = bb.getInt(mip1Off + 8)
                if (w2 <= 0 || h2 <= 0 || mip1Off + 24 + ((w2 + 3) / 4) * ((h2 + 3) / 4) * 16 > blob.size) return null
                val ya = decodeBc5(blob, pixOff, w, h)
                val cc = decodeBc5(blob, mip1Off + 24, w2, h2)
                val out = IntArray(w * h)
                for (y in 0 until h) {
                    val y2 = (y * h2 / h).coerceAtMost(h2 - 1)
                    for (x in 0 until w) {
                        val i = y * w + x
                        val j = y2 * w2 + (x * w2 / w).coerceAtMost(w2 - 1)
                        val lum = (ya[i] shr 8 and 255) / 255f
                        val al = ya[i] and 255
                        val cb = (cc[j] shr 8 and 255) / 255f * 1.003922f - 0.503929f
                        val cr = (cc[j] and 255) / 255f * 1.003922f - 0.503929f
                        val r = ((lum + 1.5748f * cr) * 255f).toInt().coerceIn(0, 255)
                        val g = ((lum - 0.1873f * cb - 0.4681f * cr) * 255f).toInt().coerceIn(0, 255)
                        val b = ((lum + 1.8556f * cb) * 255f).toInt().coerceIn(0, 255)
                        out[i] = (al shl 24) or (r shl 16) or (g shl 8) or b
                    }
                }
                out
            }
            0 -> decodeA8(blob, pixOff, w, h)
            1 -> decodeRgb8(blob, pixOff, w, h)
            2 -> decodeRgba8(blob, pixOff, w, h)
            3 -> decodeRgb565(blob, pixOff, w, h)
            4 -> decodeRgba4444(blob, pixOff, w, h)
            5 -> decodeRgba5551(blob, pixOff, w, h)
            6 -> decodeDxt1(blob, pixOff, w, h)
            7, 8 -> decodeDxt3(blob, pixOff, w, h)
            9 -> decodeDxt5(blob, pixOff, w, h)
            10 -> decodeBc4(blob, pixOff, w, h)
            12 -> decodeL8(blob, pixOff, w, h)
            13 -> decodeLa8(blob, pixOff, w, h)
            15 -> Bc7Decoder.decode(blob, pixOff, w, h)
            else -> return null
        }
        val flipped = IntArray(w * h)
        for (y in 0 until h) {
            System.arraycopy(argb, (h - 1 - y) * w, flipped, y * w, w)
        }
        return Bitmap.createBitmap(flipped, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun decodeA8(data: ByteArray, off: Int, w: Int, h: Int): IntArray {
        val out = IntArray(w * h)
        var p = off
        for (i in out.indices) {
            if (p >= data.size) break
            val a = data[p++].toInt() and 0xFF
            out[i] = (a shl 24) or 0xFFFFFF
        }
        return out
    }

    private fun decodeL8(data: ByteArray, off: Int, w: Int, h: Int): IntArray {
        val out = IntArray(w * h)
        var p = off
        for (i in out.indices) {
            if (p >= data.size) break
            val l = data[p++].toInt() and 0xFF
            out[i] = (0xFF shl 24) or (l shl 16) or (l shl 8) or l
        }
        return out
    }

    private fun decodeLa8(data: ByteArray, off: Int, w: Int, h: Int): IntArray {
        val out = IntArray(w * h)
        var p = off
        for (i in out.indices) {
            if (p + 1 >= data.size) break
            val l = data[p++].toInt() and 0xFF
            val a = data[p++].toInt() and 0xFF
            out[i] = (a shl 24) or (l shl 16) or (l shl 8) or l
        }
        return out
    }

    private fun decodeRgb565(data: ByteArray, off: Int, w: Int, h: Int): IntArray {
        val out = IntArray(w * h)
        var p = off
        for (i in out.indices) {
            if (p + 1 >= data.size) break
            val v = (data[p].toInt() and 0xFF) or ((data[p + 1].toInt() and 0xFF) shl 8)
            p += 2
            val r = ((v ushr 11) and 0x1F) * 255 / 31
            val g = ((v ushr 5) and 0x3F) * 255 / 63
            val b = (v and 0x1F) * 255 / 31
            out[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return out
    }

    private fun decodeRgba4444(data: ByteArray, off: Int, w: Int, h: Int): IntArray {
        val out = IntArray(w * h)
        var p = off
        for (i in out.indices) {
            if (p + 1 >= data.size) break
            val v = (data[p].toInt() and 0xFF) or ((data[p + 1].toInt() and 0xFF) shl 8)
            p += 2
            val a = ((v ushr 12) and 0xF) * 17
            val r = ((v ushr 8) and 0xF) * 17
            val g = ((v ushr 4) and 0xF) * 17
            val b = (v and 0xF) * 17
            out[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
        }
        return out
    }

    private fun decodeRgba5551(data: ByteArray, off: Int, w: Int, h: Int): IntArray {
        val out = IntArray(w * h)
        var p = off
        for (i in out.indices) {
            if (p + 1 >= data.size) break
            val v = (data[p].toInt() and 0xFF) or ((data[p + 1].toInt() and 0xFF) shl 8)
            p += 2
            val a = if ((v and 0x8000) != 0) 255 else 0
            val r = ((v ushr 10) and 0x1F) * 255 / 31
            val g = ((v ushr 5) and 0x1F) * 255 / 31
            val b = (v and 0x1F) * 255 / 31
            out[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
        }
        return out
    }

    private fun decodeBc4(data: ByteArray, off: Int, w: Int, h: Int): IntArray {
        val out = IntArray(w * h)
        val pal = IntArray(8)
        val bw = (w + 3) / 4
        val bh = (h + 3) / 4
        var p = off
        for (by in 0 until bh) {
            for (bx in 0 until bw) {
                if (p + 8 > data.size) break
                val c0 = data[p].toInt() and 0xFF
                val c1 = data[p + 1].toInt() and 0xFF
                pal[0] = c0; pal[1] = c1
                if (c0 > c1) {
                    for (k in 1..6) pal[k + 1] = ((7 - k) * c0 + k * c1 + 3) / 7
                } else {
                    for (k in 1..4) pal[k + 1] = ((5 - k) * c0 + k * c1 + 2) / 5
                    pal[6] = 0; pal[7] = 255
                }
                var bits = 0L
                for (k in 0 until 6) bits = bits or ((data[p + 2 + k].toLong() and 0xFFL) shl (k * 8))
                p += 8
                for (py in 0 until 4) {
                    val oy = by * 4 + py
                    if (oy >= h) continue
                    for (px in 0 until 4) {
                        val ox = bx * 4 + px
                        if (ox >= w) continue
                        val v = pal[((bits ushr ((py * 4 + px) * 3)) and 7L).toInt()]
                        out[oy * w + ox] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
                    }
                }
            }
        }
        return out
    }

    private fun decodeBc5(data: ByteArray, off: Int, w: Int, h: Int): IntArray {
        val out = IntArray(w * h)
        val pal = IntArray(8)
        fun block(o: Int, shift: Int, bx: Int, by: Int) {
            val a0 = data[o].toInt() and 255; val a1 = data[o + 1].toInt() and 255
            pal[0] = a0; pal[1] = a1
            if (a0 > a1) for (i in 1..6) pal[i + 1] = (a0 * (7 - i) + a1 * i) / 7
            else { for (i in 1..4) pal[i + 1] = (a0 * (5 - i) + a1 * i) / 5; pal[6] = 0; pal[7] = 255 }
            var bits = 0L
            for (k in 0 until 6) bits = bits or ((data[o + 2 + k].toLong() and 255L) shl (8 * k))
            for (k in 0 until 16) {
                val x = bx + (k and 3); val y = by + (k shr 2)
                if (x < w && y < h) out[y * w + x] = out[y * w + x] or (pal[((bits shr (3 * k)) and 7L).toInt()] shl shift)
            }
        }
        var o = off
        var by = 0
        while (by < h) {
            var bx = 0
            while (bx < w) { block(o, 8, bx, by); block(o + 8, 0, bx, by); o += 16; bx += 4 }
            by += 4
        }
        return out
    }

    private fun decodeRgba8(data: ByteArray, off: Int, w: Int, h: Int): IntArray {
        val out = IntArray(w * h)
        var p = off
        for (i in out.indices) {
            val r = data[p].toInt() and 0xFF
            val g = data[p + 1].toInt() and 0xFF
            val b = data[p + 2].toInt() and 0xFF
            val a = data[p + 3].toInt() and 0xFF
            out[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
            p += 4
        }
        return out
    }

    private fun decodeRgb8(data: ByteArray, off: Int, w: Int, h: Int): IntArray {
        val out = IntArray(w * h)
        var p = off
        for (i in out.indices) {
            val r = data[p].toInt() and 0xFF
            val g = data[p + 1].toInt() and 0xFF
            val b = data[p + 2].toInt() and 0xFF
            out[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            p += 3
        }
        return out
    }

    private fun rgb565ToRgb(c: Int): IntArray {
        val r = ((c ushr 11) and 31) * 255 / 31
        val g = ((c ushr 5) and 63) * 255 / 63
        val b = (c and 31) * 255 / 31
        return intArrayOf(r, g, b)
    }

    private fun decodeDxt1(data: ByteArray, off: Int, w: Int, h: Int): IntArray {
        val out = IntArray(w * h)
        var p = off
        val pal = IntArray(4)
        for (by in 0 until h step 4) {
            for (bx in 0 until w step 4) {
                val c0 = (data[p].toInt() and 0xFF) or ((data[p + 1].toInt() and 0xFF) shl 8)
                val c1 = (data[p + 2].toInt() and 0xFF) or ((data[p + 3].toInt() and 0xFF) shl 8)
                val bits = (data[p + 4].toInt() and 0xFF) or
                    ((data[p + 5].toInt() and 0xFF) shl 8) or
                    ((data[p + 6].toInt() and 0xFF) shl 16) or
                    ((data[p + 7].toInt() and 0xFF) shl 24)
                p += 8
                val rgb0 = rgb565ToRgb(c0)
                val rgb1 = rgb565ToRgb(c1)
                pal[0] = (0xFF shl 24) or (rgb0[0] shl 16) or (rgb0[1] shl 8) or rgb0[2]
                pal[1] = (0xFF shl 24) or (rgb1[0] shl 16) or (rgb1[1] shl 8) or rgb1[2]
                if (c0 > c1) {
                    pal[2] = (0xFF shl 24) or (((2 * rgb0[0] + rgb1[0]) / 3) shl 16) or (((2 * rgb0[1] + rgb1[1]) / 3) shl 8) or ((2 * rgb0[2] + rgb1[2]) / 3)
                    pal[3] = (0xFF shl 24) or (((rgb0[0] + 2 * rgb1[0]) / 3) shl 16) or (((rgb0[1] + 2 * rgb1[1]) / 3) shl 8) or ((rgb0[2] + 2 * rgb1[2]) / 3)
                } else {
                    pal[2] = (0xFF shl 24) or (((rgb0[0] + rgb1[0]) / 2) shl 16) or (((rgb0[1] + rgb1[1]) / 2) shl 8) or ((rgb0[2] + rgb1[2]) / 2)
                    pal[3] = 0
                }
                for (py in 0 until 4) {
                    val y = by + py
                    if (y >= h) continue
                    for (px in 0 until 4) {
                        val x = bx + px
                        if (x >= w) continue
                        val ci = (bits ushr (2 * (py * 4 + px))) and 3
                        out[y * w + x] = pal[ci]
                    }
                }
            }
        }
        return out
    }

    private fun decodeDxt3(data: ByteArray, off: Int, w: Int, h: Int): IntArray {
        val out = IntArray(w * h)
        var p = off
        val palR = IntArray(4)
        val palG = IntArray(4)
        val palB = IntArray(4)
        for (by in 0 until h step 4) {
            for (bx in 0 until w step 4) {
                val aOff = p
                p += 8
                val c0 = (data[p].toInt() and 0xFF) or ((data[p + 1].toInt() and 0xFF) shl 8)
                val c1 = (data[p + 2].toInt() and 0xFF) or ((data[p + 3].toInt() and 0xFF) shl 8)
                val bits = (data[p + 4].toInt() and 0xFF) or
                    ((data[p + 5].toInt() and 0xFF) shl 8) or
                    ((data[p + 6].toInt() and 0xFF) shl 16) or
                    ((data[p + 7].toInt() and 0xFF) shl 24)
                p += 8
                val rgb0 = rgb565ToRgb(c0)
                val rgb1 = rgb565ToRgb(c1)
                palR[0] = rgb0[0]; palG[0] = rgb0[1]; palB[0] = rgb0[2]
                palR[1] = rgb1[0]; palG[1] = rgb1[1]; palB[1] = rgb1[2]
                palR[2] = (2 * rgb0[0] + rgb1[0]) / 3; palG[2] = (2 * rgb0[1] + rgb1[1]) / 3; palB[2] = (2 * rgb0[2] + rgb1[2]) / 3
                palR[3] = (rgb0[0] + 2 * rgb1[0]) / 3; palG[3] = (rgb0[1] + 2 * rgb1[1]) / 3; palB[3] = (rgb0[2] + 2 * rgb1[2]) / 3
                for (py in 0 until 4) {
                    val y = by + py
                    if (y >= h) continue
                    for (px in 0 until 4) {
                        val x = bx + px
                        if (x >= w) continue
                        val idx = py * 4 + px
                        val aByte = data[aOff + (idx ushr 1)].toInt() and 0xFF
                        val a4 = if ((idx and 1) == 0) (aByte and 0x0F) else (aByte ushr 4)
                        val a = a4 * 17
                        val ci = (bits ushr (2 * idx)) and 3
                        out[y * w + x] = (a shl 24) or (palR[ci] shl 16) or (palG[ci] shl 8) or palB[ci]
                    }
                }
            }
        }
        return out
    }

    private fun decodeDxt5(data: ByteArray, off: Int, w: Int, h: Int): IntArray {
        val out = IntArray(w * h)
        var p = off
        val alphas = IntArray(8)
        val palR = IntArray(4)
        val palG = IntArray(4)
        val palB = IntArray(4)
        for (by in 0 until h step 4) {
            for (bx in 0 until w step 4) {
                val a0 = data[p].toInt() and 0xFF
                val a1 = data[p + 1].toInt() and 0xFF
                var abits = 0L
                for (k in 0 until 6) {
                    abits = abits or ((data[p + 2 + k].toLong() and 0xFFL) shl (8 * k))
                }
                p += 8
                alphas[0] = a0
                alphas[1] = a1
                if (a0 > a1) {
                    for (i in 1..6) alphas[i + 1] = ((7 - i) * a0 + i * a1) / 7
                } else {
                    for (i in 1..4) alphas[i + 1] = ((5 - i) * a0 + i * a1) / 5
                    alphas[6] = 0
                    alphas[7] = 255
                }
                val c0 = (data[p].toInt() and 0xFF) or ((data[p + 1].toInt() and 0xFF) shl 8)
                val c1 = (data[p + 2].toInt() and 0xFF) or ((data[p + 3].toInt() and 0xFF) shl 8)
                val bits = (data[p + 4].toInt() and 0xFF) or
                    ((data[p + 5].toInt() and 0xFF) shl 8) or
                    ((data[p + 6].toInt() and 0xFF) shl 16) or
                    ((data[p + 7].toInt() and 0xFF) shl 24)
                p += 8
                val rgb0 = rgb565ToRgb(c0)
                val rgb1 = rgb565ToRgb(c1)
                palR[0] = rgb0[0]; palG[0] = rgb0[1]; palB[0] = rgb0[2]
                palR[1] = rgb1[0]; palG[1] = rgb1[1]; palB[1] = rgb1[2]
                palR[2] = (2 * rgb0[0] + rgb1[0]) / 3; palG[2] = (2 * rgb0[1] + rgb1[1]) / 3; palB[2] = (2 * rgb0[2] + rgb1[2]) / 3
                palR[3] = (rgb0[0] + 2 * rgb1[0]) / 3; palG[3] = (rgb0[1] + 2 * rgb1[1]) / 3; palB[3] = (rgb0[2] + 2 * rgb1[2]) / 3
                for (py in 0 until 4) {
                    val y = by + py
                    if (y >= h) continue
                    for (px in 0 until 4) {
                        val x = bx + px
                        if (x >= w) continue
                        val idx = py * 4 + px
                        val ci = (bits ushr (2 * idx)) and 3
                        val ai = ((abits ushr (3 * idx)) and 7L).toInt()
                        out[y * w + x] = (alphas[ai] shl 24) or (palR[ci] shl 16) or (palG[ci] shl 8) or palB[ci]
                    }
                }
            }
        }
        return out
    }
}

private data class SeekableZipEntry(
    val name: String,
    val method: Int,
    val compressedSize: Long,
    val uncompressedSize: Long,
    val localHeaderOffset: Long,
    val isDirectory: Boolean
)

private class SeekableZipReader private constructor(
    private val fis: FileInputStream,
    private val channel: FileChannel,
    val entries: List<SeekableZipEntry>
) : java.io.Closeable {

    fun openStream(entry: SeekableZipEntry): InputStream {
        val lfh = readBytesAt(channel, entry.localHeaderOffset, 30)
        val bb = ByteBuffer.wrap(lfh).order(ByteOrder.LITTLE_ENDIAN)
        if (bb.getInt(0) != 0x04034B50) {
            throw IOException("Invalid ZIP local file header for ${entry.name}")
        }
        val nameLen = bb.getShort(26).toInt() and 0xFFFF
        val extraLen = bb.getShort(28).toInt() and 0xFFFF
        val dataOffset = entry.localHeaderOffset + 30L + nameLen + extraLen
        val raw = PositionalChannelInputStream(channel, dataOffset, entry.compressedSize)
        return when (entry.method) {
            0 -> raw
            8 -> {
                val inf = Inflater(true)
                object : InflaterInputStream(raw, inf, 65536) {
                    private var closed = false
                    override fun close() {
                        if (!closed) {
                            closed = true
                            try { super.close() } finally { inf.end() }
                        }
                    }
                }
            }
            else -> {
                raw.close()
                throw IOException("Unsupported ZIP compression method ${entry.method} for ${entry.name}")
            }
        }
    }

    override fun close() {
        try { channel.close() } catch (_: Exception) {}
        try { fis.close() } catch (_: Exception) {}
    }

    private class PositionalChannelInputStream(
        private val ch: FileChannel,
        startOffset: Long,
        totalBytes: Long
    ) : InputStream() {
        private var filePos = startOffset
        private var remaining = totalBytes
        private val buf = ByteArray(131072)
        private val byteBuf = ByteBuffer.wrap(buf)
        private var bufPos = 0
        private var bufLim = 0

        private fun refill(): Boolean {
            if (remaining <= 0L) return false
            val toRead = minOf(buf.size.toLong(), remaining).toInt()
            byteBuf.clear()
            byteBuf.limit(toRead)
            val n = ch.read(byteBuf, filePos)
            if (n <= 0) {
                remaining = 0L
                return false
            }
            filePos += n
            remaining -= n
            bufPos = 0
            bufLim = n
            return true
        }

        override fun read(): Int {
            if (bufPos >= bufLim && !refill()) return -1
            return buf[bufPos++].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len <= 0) return 0
            if (bufPos >= bufLim && !refill()) return -1
            val n = minOf(len, bufLim - bufPos)
            System.arraycopy(buf, bufPos, b, off, n)
            bufPos += n
            return n
        }
    }

    companion object {
        private fun readBytesAt(ch: FileChannel, offset: Long, len: Int): ByteArray {
            val out = ByteArray(len)
            val bb = ByteBuffer.wrap(out)
            var pos = offset
            while (bb.hasRemaining()) {
                val n = ch.read(bb, pos)
                if (n <= 0) throw IOException("Unexpected EOF reading ZIP at $pos")
                pos += n
            }
            return out
        }

        fun open(pfd: android.os.ParcelFileDescriptor): SeekableZipReader? {
            val fis = FileInputStream(pfd.fileDescriptor)
            val ch = fis.channel
            return try {
                val fileSize = ch.size()
                if (fileSize < 22L) {
                    fis.close()
                    return null
                }
                val tailLen = minOf(fileSize, 65557L).toInt()
                val tailStart = fileSize - tailLen
                val tail = readBytesAt(ch, tailStart, tailLen)
                var eocdRel = -1
                for (i in (tailLen - 22) downTo 0) {
                    if (tail[i] == 0x50.toByte() && tail[i + 1] == 0x4B.toByte() &&
                        tail[i + 2] == 0x05.toByte() && tail[i + 3] == 0x06.toByte()
                    ) {
                        val commentLen = (tail[i + 20].toInt() and 0xFF) or ((tail[i + 21].toInt() and 0xFF) shl 8)
                        if (i + 22 + commentLen == tailLen) {
                            eocdRel = i
                            break
                        }
                    }
                }
                if (eocdRel < 0) {
                    fis.close()
                    return null
                }
                val eocdBb = ByteBuffer.wrap(tail, eocdRel, 22).order(ByteOrder.LITTLE_ENDIAN)
                var cdCount = (eocdBb.getShort(10).toInt() and 0xFFFF).toLong()
                var cdSize = eocdBb.getInt(12).toLong() and 0xFFFFFFFFL
                var cdOffset = eocdBb.getInt(16).toLong() and 0xFFFFFFFFL

                val eocdAbs = tailStart + eocdRel
                if (eocdAbs >= 20L) {
                    val loc = readBytesAt(ch, eocdAbs - 20L, 20)
                    val lbb = ByteBuffer.wrap(loc).order(ByteOrder.LITTLE_ENDIAN)
                    if (lbb.getInt(0) == 0x07064B50) {
                        val z64Off = lbb.getLong(8)
                        if (z64Off in 0L until (fileSize - 56L)) {
                            val z64 = readBytesAt(ch, z64Off, 56)
                            val zbb = ByteBuffer.wrap(z64).order(ByteOrder.LITTLE_ENDIAN)
                            if (zbb.getInt(0) == 0x06064B50) {
                                cdCount = zbb.getLong(32)
                                cdSize = zbb.getLong(40)
                                cdOffset = zbb.getLong(48)
                            }
                        }
                    }
                }

                if (cdSize <= 0L || cdSize > 64L * 1024L * 1024L || cdOffset < 0L || cdOffset + cdSize > fileSize) {
                    fis.close()
                    return null
                }

                val cdBytes = readBytesAt(ch, cdOffset, cdSize.toInt())
                val cbb = ByteBuffer.wrap(cdBytes).order(ByteOrder.LITTLE_ENDIAN)
                val list = ArrayList<SeekableZipEntry>(cdCount.toInt().coerceIn(16, 200000))
                var p = 0
                val cdEnd = cdBytes.size
                while (p + 46 <= cdEnd) {
                    if (cbb.getInt(p) != 0x02014B50) break
                    val flags = cbb.getShort(p + 8).toInt() and 0xFFFF
                    val method = cbb.getShort(p + 10).toInt() and 0xFFFF
                    var compSize = cbb.getInt(p + 20).toLong() and 0xFFFFFFFFL
                    var uncompSize = cbb.getInt(p + 24).toLong() and 0xFFFFFFFFL
                    val nameLen = cbb.getShort(p + 28).toInt() and 0xFFFF
                    val extraLen = cbb.getShort(p + 30).toInt() and 0xFFFF
                    val commentLen = cbb.getShort(p + 32).toInt() and 0xFFFF
                    var lfhOff = cbb.getInt(p + 42).toLong() and 0xFFFFFFFFL
                    if (p + 46 + nameLen + extraLen + commentLen > cdEnd) break

                    val charset = if ((flags and 0x800) != 0) Charsets.UTF_8 else Charsets.ISO_8859_1
                    val name = String(cdBytes, p + 46, nameLen, charset)

                    if (extraLen >= 4 && (compSize == 0xFFFFFFFFL || uncompSize == 0xFFFFFFFFL || lfhOff == 0xFFFFFFFFL)) {
                        var ep = p + 46 + nameLen
                        val eEnd = ep + extraLen
                        while (ep + 4 <= eEnd) {
                            val hdrId = cbb.getShort(ep).toInt() and 0xFFFF
                            val dLen = cbb.getShort(ep + 2).toInt() and 0xFFFF
                            ep += 4
                            if (ep + dLen > eEnd) break
                            if (hdrId == 0x0001) {
                                var zp = ep
                                if (uncompSize == 0xFFFFFFFFL && zp + 8 <= ep + dLen) { uncompSize = cbb.getLong(zp); zp += 8 }
                                if (compSize == 0xFFFFFFFFL && zp + 8 <= ep + dLen) { compSize = cbb.getLong(zp); zp += 8 }
                                if (lfhOff == 0xFFFFFFFFL && zp + 8 <= ep + dLen) { lfhOff = cbb.getLong(zp); zp += 8 }
                                break
                            }
                            ep += dLen
                        }
                    }

                    list.add(
                        SeekableZipEntry(
                            name = name,
                            method = method,
                            compressedSize = compSize,
                            uncompressedSize = uncompSize,
                            localHeaderOffset = lfhOff,
                            isDirectory = name.endsWith("/")
                        )
                    )
                    p += 46 + nameLen + extraLen + commentLen
                }
                SeekableZipReader(fis, ch, list)
            } catch (_: Exception) {
                try { fis.close() } catch (_: Exception) {}
                null
            }
        }
    }
}

internal object FDemoRules {
    internal data class FDemoPv(
        val id: Int,
        val title: String,
        val artist: String,
        val charas: Set<String>,
        val levels: Map<String, Double>
    )

    fun findFDemoRoot(allPaths: List<String>, pvDbTexts: Map<String, String>): String? {
        val lowerPaths = HashSet<String>(allPaths.size * 2)
        for (p in allPaths) lowerPaths.add(p.lowercase(Locale.ROOT))
        for (key in pvDbTexts.keys) {
            val base = key.substringAfterLast('/')
            if (!base.equals("pv_db.txt", ignoreCase = true)) continue
            val root = key.substring(0, key.length - base.length)
            val lr = root.lowercase(Locale.ROOT)
            if ((lr + "objset/mikitm.farc") in lowerPaths &&
                (lr + "chritm_tbl.farc") in lowerPaths &&
                (lr + "bone_data.bin") in lowerPaths &&
                lowerPaths.any { it.startsWith(lr + "auth_3d/campv") }
            ) return root
        }
        return null
    }

    fun parseFDemoPvs(text: String, presentLower: Set<String>): List<FDemoPv> {
        val kv = HashMap<String, String>()
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val eq = line.indexOf('=')
            if (eq > 0) kv[line.substring(0, eq)] = line.substring(eq + 1)
        }
        val idRe = Regex("^pv_(\\d+)\\.song_name$")
        val ids = kv.keys.mapNotNull { idRe.find(it)?.groupValues?.get(1)?.toIntOrNull() }.toSortedSet()
        val out = ArrayList<FDemoPv>()
        for (id in ids) {
            val p = "pv_$id."
            val n3 = id.toString().padStart(3, '0')
            if ("auth_3d/campv$n3.farc" !in presentLower || "sound/song/pv_$n3.ogg" !in presentLower) continue
            if (presentLower.none { it.startsWith("script/pv$n3/") || it.startsWith("script/pv_${n3}_") }) continue
            val title = kv[p + "song_name_en"]?.takeIf { it.isNotBlank() } ?: kv[p + "song_name"]?.takeIf { it.isNotBlank() } ?: "pv_$n3"
            val artist = kv[p + "songinfo.music"].orEmpty()
            val charas = LinkedHashSet<String>()
            val num = kv[p + "performer.num"]?.toIntOrNull() ?: 1
            for (i in 0 until num) kv[p + "performer.$i.chara"]?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() }?.let { charas.add(it) }
            if (charas.isEmpty()) charas.add("mik")
            val levels = LinkedHashMap<String, Double>()
            for (d in listOf("easy", "normal", "hard", "extreme")) kv[p + "difficulty.$d.level"]?.toDoubleOrNull()?.let { levels[d] = it / 2.0 }
            out.add(FDemoPv(id, title, artist, charas, levels))
        }
        return out
    }

    fun fDemoFileOwner(relLower: String, pvs: List<FDemoPv>): Int? {
        val shared = setOf(
            "bone_data.bin", "chritm_tbl.farc", "pv_db.txt", "pv_field.txt", "stage_data.bin", "hand_item_data.txt",
            "auth_3d/auth_3d_db.bin", "objset/obj_db.bin", "objset/tex_db.bin", "mothead/rob_mot_tbl.bin",
            "rob/mot_db.farc", "rob/mot_cmn.farc"
        )
        if (relLower in shared) return 0
        if (relLower.startsWith("light_param/") && relLower.endsWith("_tst.txt")) return 0
        for (c in pvs.flatMap { it.charas }.toSet()) {
            if (relLower == "objset/${c}itm.farc" || relLower == "objset/${c}itm_ps3.farc" ||
                relLower == "rob/mot_$c.farc" || relLower.startsWith("skin_param/$c/")
            ) return 0
        }
        for (pv in pvs) {
            val n3 = pv.id.toString().padStart(3, '0')
            val tag = Regex("pv_?$n3(?![0-9])")
            val hit = when {
                relLower == "2d/aet_gam_pv$n3.bin" || relLower == "2d/spr_gam_pv$n3.farc" -> true
                relLower.startsWith("auth_3d/") && tag.containsMatchIn(relLower) -> true
                relLower.startsWith("light_param/") && tag.containsMatchIn(relLower) -> true
                relLower.startsWith("objset/stgpv$n3") || relLower == "objset/itmpv$n3.farc" -> true
                relLower == "pv_expression/exp_pv$n3.bin" -> true
                relLower == "rob/mot_pv$n3.farc" -> true
                relLower.startsWith("script/pv$n3/") || relLower.startsWith("script/pv_${n3}_") -> relLower.endsWith(".dsc")
                else -> false
            }
            if (hit) return pv.id
        }
        return null
    }
}
