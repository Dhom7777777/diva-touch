package com.portablediva.app

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

class SfxModReader(private val context: Context, private val importer: ModZipImporter) {

    data class Result(val success: Boolean, val message: String, val soundCount: Int = 0)

    val root: File get() = File(context.filesDir, "sfxmods").apply { mkdirs() }
    private val activeFile: File get() = File(root, "active.txt")

    private val audioExts = setOf("wav", "ogg", "mp3", "m4a", "flac")

    private fun classifySlot(stem: String): String {
        val s = stem.lowercase(Locale.ROOT)
        return when {
            s.contains("slide_long") || s.contains("chain") -> "chain"
            s.contains("slide") || s.contains("flick") || s.contains("scratch") -> "slide"
            s.contains("button") || s.contains("btn") || s.contains("clap") ||
                s.contains("tambourine") || s.contains("bell") || s.contains("wood") ||
                s.contains("stick") || s.contains("wataiko") || s.contains("hh") ||
                s.contains("hit") || s.contains("note") -> "button"
            else -> "any"
        }
    }

    private fun niceLabel(stem: String): String {
        val cleaned = stem.replace(Regex("^\\d+_"), "").replace('_', ' ').trim()
        if (cleaned.isEmpty()) return stem
        return cleaned.split(' ').filter { it.isNotEmpty() }.joinToString(" ") { w ->
            w.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() }
        }
    }

    fun import(archiveFile: File, modId: String, title: String, progress: (String) -> Unit): Result {
        val id = modId.replace(Regex("[^A-Za-z0-9_-]"), "_").ifBlank { "sfx" }
        val entries = try {
            ArchiveReader.listEntries(archiveFile).filter { !it.isFolder }
        } catch (e: Exception) {
            return Result(false, "Couldn't open that archive (${e.message ?: "invalid file"}).")
        }

        val looseAudio = entries.filter { e ->
            val ext = e.path.substringAfterLast('.', "").lowercase(Locale.ROOT)
            ext in audioExts && e.size <= 24L * 1024 * 1024
        }
        var soundFarcs = entries.filter { e ->
            val low = e.path.lowercase(Locale.ROOT)
            val base = low.substringAfterLast('/')
            low.endsWith(".farc") && (
                "/sound/" in "/$low" ||
                base.startsWith("se_") ||
                base.contains("button") ||
                base.contains("slide") ||
                base.contains("sfx") ||
                base.contains("sound") ||
                base.contains("audio")
            ) && e.size <= 64L * 1024 * 1024
        }
        if (looseAudio.isEmpty() && soundFarcs.isEmpty()) {
            soundFarcs = entries.filter { e ->
                e.path.lowercase(Locale.ROOT).endsWith(".farc") && e.size <= 64L * 1024 * 1024
            }
        }

        if (looseAudio.isEmpty() && soundFarcs.isEmpty()) {
            return Result(false, "No playable sound files found in this mod.")
        }

        val wantIndices = LinkedHashSet<Int>()
        looseAudio.forEach { wantIndices.add(it.index) }
        soundFarcs.forEach { wantIndices.add(it.index) }

        progress("Extracting sounds...")
        val extracted = try {
            ArchiveReader.extractToBytes(archiveFile, wantIndices, 64L * 1024 * 1024)
        } catch (e: Exception) {
            Log.w("DivaTouch", "SFX mod extract failed", e)
            return Result(false, "Couldn't extract sounds from this archive.")
        }

        val out = File(root, id)
        out.deleteRecursively()
        val soundsDir = File(out, "sounds").apply { mkdirs() }
        val mapObj = JSONObject()
        val seenStems = LinkedHashSet<String>()
        var count = 0

        fun saveAudio(rawName: String, bytes: ByteArray) {
            if (bytes.size < 64) return
            val base = rawName.substringAfterLast('/').substringAfterLast('\\')
            val ext = base.substringAfterLast('.', "").lowercase(Locale.ROOT)
            if (ext !in audioExts) return
            val stem = base.substringBeforeLast('.').lowercase(Locale.ROOT)
                .replace(Regex("[^a-z0-9_]+"), "_")
                .trim('_')
            if (stem.isEmpty()) return
            val destName = "$stem.$ext"
            FileOutputStream(File(soundsDir, destName)).use { it.write(bytes) }
            mapObj.put(stem, destName)
            if (seenStems.add(stem)) count++
        }

        for (e in looseAudio) {
            val bytes = extracted[e.index] ?: continue
            saveAudio(e.path, bytes)
        }
        for (e in soundFarcs) {
            val bytes = extracted[e.index] ?: continue
            progress("Unpacking ${e.path.substringAfterLast('/')}...")
            try {
                val unpacked = importer.unpackFarc(bytes)
                for ((innerName, innerBytes) in unpacked) {
                    saveAudio(innerName, innerBytes)
                }
            } catch (ex: Exception) {
                Log.w("DivaTouch", "SFX farc unpack skipped: ${e.path}", ex)
            }
        }

        if (count == 0) {
            out.deleteRecursively()
            return Result(false, "This sound mod uses an audio format the app can't play yet.")
        }

        val soundList = JSONArray()
        for (stem in seenStems) {
            soundList.put(JSONObject()
                .put("stem", stem)
                .put("key", "sfxmod/$id/$stem")
                .put("slot", classifySlot(stem))
                .put("label", niceLabel(stem)))
        }

        File(out, "map.json").writeText(mapObj.toString())
        File(out, "info.json").writeText(JSONObject()
            .put("id", id)
            .put("title", title)
            .put("file", archiveFile.name)
            .put("sounds", count)
            .put("soundList", soundList)
            .put("added", System.currentTimeMillis())
            .toString())

        setEnabled(id, true)
        return Result(true, "$title is ready ($count sound${if (count == 1) "" else "s"})! You can also pick it in Customization.", count)
    }

    fun resolveSeFile(seId: String): File? {
        val raw = seId.removePrefix("se/")
        if (raw.isEmpty()) return null

        if (raw.startsWith("sfxmod/")) {
            val parts = raw.removePrefix("sfxmod/").split('/')
            if (parts.size == 2) {
                val modId = parts[0].replace(Regex("[^A-Za-z0-9_-]"), "")
                val stem = parts[1].lowercase(Locale.ROOT).replace(Regex("[^a-z0-9_]"), "")
                if (modId.isNotEmpty() && stem.isNotEmpty()) {
                    val soundsDir = File(File(root, modId), "sounds")
                    for (ext in audioExts) {
                        val f = File(soundsDir, "$stem.$ext")
                        if (f.isFile) return f
                    }
                }
            }
            return null
        }

        val rawStem = raw.lowercase(Locale.ROOT)
        val act = activeList()
        if (act.isEmpty()) return null
        val stripped = rawStem.replace(Regex("^\\d+_"), "")
        val isMainButton = rawStem == "01_button1"
        val isMainSlide = rawStem == "slide_se13" || rawStem == "slide_se01"

        for (i in act.lastIndex downTo 0) {
            val dir = File(root, act[i])
            val soundsDir = File(dir, "sounds")
            if (!soundsDir.isDirectory) continue
            for (ext in audioExts) {
                val f = File(soundsDir, "$rawStem.$ext")
                if (f.isFile) return f
            }
            if (stripped != rawStem) {
                for (ext in audioExts) {
                    val f = File(soundsDir, "$stripped.$ext")
                    if (f.isFile) return f
                }
            }
            val fallback = when {
                isMainButton -> "button"
                isMainSlide -> "slide"
                rawStem.startsWith("slide_ok") -> "slide_ok"
                rawStem.startsWith("slide_long") -> "chain"
                else -> null
            }
            if (fallback != null) {
                for (ext in audioExts) {
                    val f = File(soundsDir, "$fallback.$ext")
                    if (f.isFile) return f
                }
            }
            if (isMainButton) {
                val files = soundsDir.listFiles()?.filter { it.isFile } ?: emptyList()
                if (files.size == 1 && classifySlot(files[0].nameWithoutExtension) != "slide") {
                    return files[0]
                }
            }
        }
        return null
    }

    fun activeList(): List<String> = try {
        activeFile.readLines().map { it.trim() }
            .filter { it.isNotEmpty() && File(root, "$it/info.json").exists() }
            .distinct()
    } catch (_: Exception) { emptyList() }

    private fun writeActive(list: List<String>) = activeFile.writeText(list.joinToString("\n"))

    fun setEnabled(id: String, enabled: Boolean) {
        val clean = id.trim()
        if (clean.isEmpty()) return
        if (enabled && !File(root, "$clean/info.json").exists()) return
        val list = activeList().filter { it != clean }.toMutableList()
        if (enabled) list.add(clean)
        writeActive(list)
    }

    fun movePriority(id: String, delta: Int) {
        val clean = id.trim()
        val list = activeList().toMutableList()
        val idx = list.indexOf(clean)
        if (idx < 0) return
        val target = (idx + delta).coerceIn(0, list.lastIndex)
        if (target == idx) return
        list.removeAt(idx)
        list.add(target, clean)
        writeActive(list)
    }

    fun delete(id: String): Boolean {
        val clean = id.replace(Regex("[^A-Za-z0-9_-]"), "_")
        if (clean.isEmpty()) return false
        val dir = File(root, clean)
        writeActive(activeList().filter { it != clean })
        return !dir.exists() || dir.deleteRecursively()
    }

    fun listJson(): String {
        val act = activeList()
        val arr = JSONArray()
        root.listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.lastModified() }?.forEach { d ->
            try {
                val info = JSONObject(File(d, "info.json").readText())
                val prio = act.indexOf(d.name)
                info.put("active", prio >= 0)
                info.put("priority", prio)
                if (!info.has("soundList")) {
                    val soundList = JSONArray()
                    val soundsDir = File(d, "sounds")
                    val seen = LinkedHashSet<String>()
                    soundsDir.listFiles()?.filter { it.isFile }?.sortedBy { it.name }?.forEach { sf ->
                        val stem = sf.nameWithoutExtension.lowercase(Locale.ROOT)
                        if (seen.add(stem)) {
                            soundList.put(JSONObject()
                                .put("stem", stem)
                                .put("key", "sfxmod/${d.name}/$stem")
                                .put("slot", classifySlot(stem))
                                .put("label", niceLabel(stem)))
                        }
                    }
                    info.put("soundList", soundList)
                }
                arr.put(info)
            } catch (_: Exception) {}
        }
        return arr.toString()
    }
}
