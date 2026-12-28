package com.portablediva.app

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

class ChartScanner(private val context: Context, private val virtualHost: String) {

    private data class CachedValidation(
        val lastModified: Long,
        val fileLength: Long,
        val valid: Boolean
    )

    private val validationCache = ConcurrentHashMap<String, CachedValidation>()

    fun ensureImportFolders(): List<File> {
        val canonicalDirs = mutableListOf<File>()
        val scanDirs = mutableListOf<File>()
        val seenPaths = HashSet<String>()

        fun addScanDir(dir: File, createIfMissing: Boolean) {
            val key = try { dir.canonicalPath } catch (_: Exception) { dir.absolutePath }
            if (!seenPaths.add(key)) return
            if (createIfMissing) {
                canonicalDirs += dir
                if (!dir.exists()) {
                    try { dir.mkdirs() } catch (_: Exception) {}
                }
            }
            scanDirs += dir
        }

        context.getExternalFilesDir(null)?.let { filesDir ->
            addScanDir(File(filesDir, "imported-charts"), createIfMissing = true)
            filesDir.parentFile?.let { appDataDir ->
                addScanDir(File(appDataDir, "imported-charts"), createIfMissing = false)
            }
            addScanDir(filesDir, createIfMissing = false)
        }
        @Suppress("DEPRECATION")
        context.externalMediaDirs.firstOrNull()?.let { mediaBase ->
            addScanDir(File(mediaBase, "imported-charts"), createIfMissing = true)
            addScanDir(mediaBase, createIfMissing = false)
        }
        return scanDirs
    }

    fun scanAsJson(token: String): String {
        val out = JSONArray()
        val roots = ensureImportFolders()
        val seenKeys = HashSet<String>()
        val seenDscPaths = HashSet<String>()

        for ((rootIdx, rootDir) in roots.withIndex()) {
            if (!rootDir.isDirectory) continue
            val songDirs = rootDir.listFiles()
                ?.filter {
                    it.isDirectory &&
                        !it.name.equals("imported-charts", ignoreCase = true) &&
                        !it.name.equals("files", ignoreCase = true) &&
                        !it.name.equals("cache", ignoreCase = true)
                }
                ?.sortedBy { it.name.lowercase(Locale.ROOT) }
                ?: continue

            for (folder in songDirs) {
                val files = folder.listFiles()
                    ?.filter { it.isFile }
                    ?.sortedBy { it.name.lowercase(Locale.ROOT) }
                    ?: continue

                val songNameFile = files.firstOrNull {
                    it.name.equals("song-name.txt", ignoreCase = true) ||
                        it.name.equals("song_name.txt", ignoreCase = true)
                }
                val starsFile = files.firstOrNull { it.name.equals("stars.txt", ignoreCase = true) }

                val songTitle = parseSongName(songNameFile?.let { readSmallText(it) })
                    ?: guessTitleFromFolderName(folder.name)
                val starsMap = parseStarsText(starsFile?.let { readSmallText(it) }).toMutableMap()

                val dscMap = JSONObject()
                for (f in files) {
                    if (!f.name.endsWith(".dsc", ignoreCase = true)) continue
                    if (!isValidFtChartCached(f, seenDscPaths)) continue
                    val diffKey = matchPvDscDifficulty(f.name) ?: detectDifficultyFromFileName(f.name)
                    if (!dscMap.has(diffKey)) {
                        dscMap.put(diffKey, buildFileUrl(token, rootIdx, folder.name, f.name))
                        if (!starsMap.containsKey(diffKey)) starsMap[diffKey] = 8.0
                    }
                }
                if (dscMap.length() == 0) continue

                val dedupeKey = folder.name.lowercase(Locale.ROOT)
                if (!seenKeys.add(dedupeKey)) continue

                val media: List<File> = run {
                    if (!folder.name.endsWith("_nc", ignoreCase = true)) return@run files
                    val sib = File(folder.parentFile, folder.name.dropLast(3))
                    val have = files.map { it.name.lowercase(Locale.ROOT) }.toHashSet()
                    val extra = sib.listFiles()?.filter { it.isFile && !it.name.endsWith(".dsc", true) && it.name.lowercase(Locale.ROOT) !in have }
                        ?.sortedBy { it.name.lowercase(Locale.ROOT) } ?: emptyList()
                    files + extra
                }
                val audioFile = media.firstOrNull { it.name.equals("song.m4a", ignoreCase = true) }
                    ?: media.firstOrNull { isAudioFile(it.name) }
                val pvFile = media.firstOrNull { it.name.equals("pv.webm", ignoreCase = true) || it.name.equals("pv.mp4", ignoreCase = true) }
                    ?: media.firstOrNull { isVideoFile(it.name) }
                val songBgFile = media.firstOrNull {
                    it.nameWithoutExtension.equals("song_bg", ignoreCase = true) && isImageFile(it.name)
                }
                val songLogoFile = media.firstOrNull {
                    it.nameWithoutExtension.equals("song_logo", ignoreCase = true) && isImageFile(it.name)
                }
                val jacketFile = media.firstOrNull {
                    it.nameWithoutExtension.equals("jacket", ignoreCase = true) && isImageFile(it.name)
                } ?: media.firstOrNull {
                    isImageFile(it.name) && it != songBgFile && it != songLogoFile
                }

                val starsObj = JSONObject()
                for ((k, v) in starsMap) starsObj.put(k, v)

                var songArtist = "Imported Chart"
                var previewStart: Double? = null
                var previewDuration: Double? = null
                var pv3dId: Int? = null
                var pv3dPerformers: org.json.JSONArray? = null
                val consoleDiffs = org.json.JSONArray()
                run {
                    val cf = files.firstOrNull { it.name.equals("console.txt", ignoreCase = true) }
                    val names = cf?.let { readSmallText(it) }?.lines()?.map { it.trim() }?.filter { it.isNotEmpty() }
                    val legacyNc = cf == null && (folder.name.endsWith("_nc", ignoreCase = true) || songTitle.endsWith(" [NC]"))
                    val keys = LinkedHashSet<String>()
                    if (names != null) for (n in names) keys.add(matchPvDscDifficulty(n) ?: detectDifficultyFromFileName(n))
                    else if (legacyNc) dscMap.keys().forEach { keys.add(it) }
                    for (k in keys) if (dscMap.has(k)) consoleDiffs.put(k)
                }
                val metaFile = files.firstOrNull { it.name.equals("song-meta.json", ignoreCase = true) }
                if (metaFile != null) {
                    try {
                        val meta = JSONObject(metaFile.readText(Charsets.UTF_8))
                        val a = meta.optString("artist", "").trim()
                        if (a.isNotEmpty()) songArtist = a
                        if (meta.has("previewStart") && !meta.isNull("previewStart")) {
                            val ps = meta.optDouble("previewStart", -1.0)
                            if (ps >= 0.0) previewStart = ps
                        }
                        if (meta.has("previewDuration") && !meta.isNull("previewDuration")) {
                            val pd = meta.optDouble("previewDuration", -1.0)
                            if (pd >= 4.0) previewDuration = pd
                        }
                        if (meta.has("pv3d")) pv3dId = meta.optInt("pv3d", 0).takeIf { it > 0 }
                        pv3dPerformers = meta.optJSONArray("performers")
                    } catch (_: Exception) {}
                }

                val obj = JSONObject()
                obj.put("id", computeSongId(rootIdx, folder.name))
                obj.put("title", songTitle)
                obj.put("artist", songArtist)
                obj.put("pack", "T")
                obj.put("dscUrls", dscMap)
                obj.put("stars", starsObj)
                if (previewStart != null) obj.put("previewStart", previewStart)
                if (previewDuration != null) obj.put("previewDuration", previewDuration)
                if (pv3dId != null) obj.put("pv3dId", pv3dId)
                if (consoleDiffs.length() > 0) obj.put("consoleDiffs", consoleDiffs)
                if (pv3dPerformers != null) obj.put("pv3dPerformers", pv3dPerformers)
                if (audioFile != null) {
                    val liveMix = File(audioFile.parentFile ?: folder, "song.livemix")
                    val mixTag = when {
                        !liveMix.isFile -> ""
                        liveMix.readText().trim() == "mm" -> "#livemix-mm"
                        else -> "#livemix"
                    }
                    obj.put("audioUrl", buildFileUrl(token, rootIdx, audioFile.parentFile?.name ?: folder.name, audioFile.name) + mixTag)
                    obj.put("audioMime", guessAudioMime(audioFile.name))
                }
                if (pvFile != null) {
                    obj.put("pvUrl", buildFileUrl(token, rootIdx, pvFile.parentFile?.name ?: folder.name, pvFile.name))
                }
                if (jacketFile != null) {
                    obj.put("jacketUrl", buildFileUrl(token, rootIdx, jacketFile.parentFile?.name ?: folder.name, jacketFile.name))
                }
                if (songBgFile != null) {
                    obj.put("songBgUrl", buildFileUrl(token, rootIdx, songBgFile.parentFile?.name ?: folder.name, songBgFile.name))
                }
                if (songLogoFile != null) {
                    obj.put("songLogoUrl", buildFileUrl(token, rootIdx, songLogoFile.parentFile?.name ?: folder.name, songLogoFile.name))
                }
                val namesFile = files.firstOrNull { it.name.equals("filenames.json", ignoreCase = true) }
                if (namesFile != null) {
                    try {
                        obj.put("originalNames", JSONObject(namesFile.readText(Charsets.UTF_8)))
                    } catch (_: Exception) {}
                }
                out.put(obj)
            }
        }
        validationCache.keys.retainAll(seenDscPaths)
        return out.toString()
    }

    private fun isValidFtChartCached(file: File, seenDscPaths: MutableSet<String>): Boolean {
        val key = try {
            file.canonicalPath
        } catch (_: Exception) {
            file.absolutePath
        }
        seenDscPaths.add(key)
        val mtime = file.lastModified()
        val len = file.length()
        val cached = validationCache[key]
        if (cached != null && cached.lastModified == mtime && cached.fileLength == len) {
            return cached.valid
        }
        val valid = DscValidator.isValidFtChart(file)
        validationCache[key] = CachedValidation(mtime, len, valid)
        return valid
    }

    fun resolveSongDir(songId: String): File? {
        val roots = ensureImportFolders()
        for ((rootIdx, root) in roots.withIndex()) {
            if (!root.exists() || !root.isDirectory) continue
            val children = root.listFiles() ?: continue
            for (folder in children) {
                if (!folder.isDirectory) continue
                if (computeSongId(rootIdx, folder.name) == songId) {
                    return folder
                }
            }
        }
        return null
    }

    fun resolveImportedFile(rootIdx: Int, folderName: String, fileName: String): File? {
        if (folderName.isEmpty() || fileName.isEmpty() ||
            folderName == "." || folderName == ".." ||
            fileName == "." || fileName == ".." ||
            folderName.contains('/') || folderName.contains('\\') ||
            fileName.contains('/') || fileName.contains('\\')
        ) return null
        val roots = ensureImportFolders()
        if (rootIdx !in roots.indices) return null
        val root = roots[rootIdx].canonicalFile
        val songDir = File(root, folderName).canonicalFile
        if (!songDir.path.startsWith(root.path + File.separator)) return null
        val candidate = File(songDir, fileName).canonicalFile
        if (!candidate.path.startsWith(root.path + File.separator)) return null
        if (candidate.isFile) return candidate
        if (fileName.endsWith(".ogg", ignoreCase = true)) {
            val m4a = File(songDir, fileName.substringBeforeLast('.') + ".m4a")
            if (m4a.isFile) return m4a
        } else if (fileName.endsWith(".usm", ignoreCase = true)) {
            val webm = File(songDir, fileName.substringBeforeLast('.') + ".webm")
            if (webm.isFile) return webm
        }
        return null
    }

    private fun readSmallText(file: File): String? {
        if (!file.isFile || file.length() > 64 * 1024) return null
        return try {
            file.readText(Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    private fun buildFileUrl(token: String, rootIdx: Int, folderName: String, fileName: String): String {
        val segFolder = Uri.encode(folderName)
        val segFile = Uri.encode(fileName)
        return "https://$virtualHost/$token/imported/$rootIdx/$segFolder/$segFile"
    }

    private fun isAudioFile(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        return lower.endsWith(".mp3") || lower.endsWith(".ogg") || lower.endsWith(".wav") ||
            lower.endsWith(".flac") || lower.endsWith(".m4a") || lower.endsWith(".aac") ||
            lower.endsWith(".opus")
    }

    private fun isVideoFile(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        return lower.endsWith(".mp4") || lower.endsWith(".webm") || lower.endsWith(".m4v") ||
            lower.endsWith(".mkv") || lower.endsWith(".mov") || lower.endsWith(".usm")
    }

    private fun isImageFile(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        return lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".webp")
    }

    private fun guessAudioMime(name: String): String {
        val lower = name.lowercase(Locale.ROOT)
        if (lower.endsWith(".mp3")) return "audio/mpeg"
        if (lower.endsWith(".ogg")) return "audio/ogg"
        if (lower.endsWith(".wav")) return "audio/wav"
        if (lower.endsWith(".flac")) return "audio/flac"
        if (lower.endsWith(".m4a")) return "audio/mp4"
        if (lower.endsWith(".aac")) return "audio/aac"
        if (lower.endsWith(".opus")) return "audio/opus"
        return "audio/mpeg"
    }

    companion object {
        private val PV_DSC_REGEX = Regex("^pv_\\d+_(easy|normal|hard|extreme|extreme_1)\\.dsc$", RegexOption.IGNORE_CASE)
        private val HEX_CHARS = "0123456789abcdef".toCharArray()

        fun computeSongId(rootIdx: Int, folderName: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("$rootIdx:${folderName.lowercase(Locale.ROOT)}".toByteArray(Charsets.UTF_8))
            val hex = StringBuilder(32)
            for (i in 0 until 16) {
                val b = digest[i].toInt() and 0xFF
                hex.append(HEX_CHARS[b ushr 4])
                hex.append(HEX_CHARS[b and 0x0F])
            }
            return "imp_${rootIdx}_$hex"
        }

        fun matchPvDscDifficulty(fileName: String): String? {
            val m = PV_DSC_REGEX.matchEntire(fileName) ?: return null
            return when (m.groupValues[1].lowercase(Locale.ROOT)) {
                "easy" -> "easy"
                "normal" -> "normal"
                "hard" -> "hard"
                "extreme" -> "extreme"
                "extreme_1" -> "extra_extreme"
                else -> null
            }
        }

        fun detectDifficultyFromFileName(fileName: String): String {
            matchPvDscDifficulty(fileName)?.let { return it }
            val lower = fileName.lowercase(Locale.ROOT)
            return when {
                lower.contains("ex_ex") || lower.contains("exex") || lower.contains("extra_extreme") || lower.contains("extreme_1") -> "extra_extreme"
                lower.contains("extreme") || lower.contains("_ex.") -> "extreme"
                lower.contains("hard") -> "hard"
                lower.contains("normal") -> "normal"
                lower.contains("easy") -> "easy"
                else -> "extreme"
            }
        }

        fun guessTitleFromFolderName(folderName: String): String {
            val base = folderName
                .replace(Regex("^(pv_\\d+_?)", RegexOption.IGNORE_CASE), "")
                .replace(Regex("[_-]?(easy|normal|hard|extreme_1|extreme|ex_ex|exex)$", RegexOption.IGNORE_CASE), "")
                .replace('_', ' ')
                .trim()
            return if (base.isNotEmpty()) base else folderName.ifEmpty { "Imported Song" }
        }

        fun guessTitleFromFileName(fileName: String): String {
            val base = fileName.substringBeforeLast('.')
                .replace(Regex("^(pv_\\d+_?)", RegexOption.IGNORE_CASE), "")
                .replace(Regex("[_-]?(easy|normal|hard|extreme_1|extreme|ex_ex|exex)$", RegexOption.IGNORE_CASE), "")
                .replace('_', ' ')
                .trim()
            return if (base.isNotEmpty()) base else fileName.substringBeforeLast('.').ifEmpty { "Imported Song" }
        }

        fun parseSongName(raw: String?): String? {
            if (raw == null) return null
            val firstLine = raw.lineSequence()
                .map { it.removePrefix("\uFEFF").trim() }
                .firstOrNull { it.isNotEmpty() }
            return firstLine
        }

        fun parseStarsText(raw: String?): Map<String, Double> {
            val out = LinkedHashMap<String, Double>()
            if (raw == null) return out
            for (line in raw.lineSequence()) {
                val clean = line.removePrefix("\uFEFF").trim()
                if (clean.isEmpty() || clean.startsWith("#")) continue
                val sep = clean.indexOf('=').takeIf { it > 0 } ?: clean.indexOf(':').takeIf { it > 0 } ?: continue
                val rawKey = clean.substring(0, sep).trim().lowercase(Locale.ROOT)
                val rawVal = clean.substring(sep + 1).trim().replace("★", "").trim()
                val num = rawVal.toDoubleOrNull() ?: continue
                if (!num.isFinite() || num <= 0.0) continue
                val clamped = num.coerceIn(1.0, 10.0)
                val key = when (rawKey) {
                    "easy" -> "easy"
                    "normal" -> "normal"
                    "hard" -> "hard"
                    "extreme" -> "extreme"
                    "extra_extreme", "extra extreme", "ex_extreme", "exex", "extreme_1" -> "extra_extreme"
                    else -> continue
                }
                out[key] = clamped
            }
            return out
        }
    }
}
