package com.portablediva.app

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import android.util.Base64
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

class NativeSfxPool(
    private val context: Context,
    private val pak: PakStore,
    private val sfxOverrideResolver: ((String) -> File?)? = null
) {

    private val tag = "DivaTouch"
    private val loaderPool = Executors.newFixedThreadPool(2)
    private val sfxDir = File(context.cacheDir, "native_sfx").apply { if (!exists()) mkdirs() }

    private val soundIds = ConcurrentHashMap<String, Int>()
    private val readyIds = ConcurrentHashMap<Int, Boolean>()
    private val loadingVersions = ConcurrentHashMap<String, Int>()
    @Volatile
    private var released = false

    private val soundPool: SoundPool = SoundPool.Builder()
        .setMaxStreams(12)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_GAME)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
        )
        .build()
        .apply {
            setOnLoadCompleteListener { _, sampleId, status ->
                if (status == 0) {
                    readyIds[sampleId] = true
                }
            }
        }

    fun loadFromBase64(key: String, b64: String) {
        if (released || key.isBlank() || b64.isBlank()) return
        val ver = loadingVersions.compute(key) { _, old -> (old ?: 0) + 1 } ?: 1
        loaderPool.execute {
            if (released || loadingVersions[key] != ver) return@execute
            try {
                val safeName = key.replace(Regex("[^A-Za-z0-9_.-]"), "_")
                val outFile = File(sfxDir, "${safeName}_v${ver}.mp3")
                val bytes = Base64.decode(b64, Base64.DEFAULT)
                FileOutputStream(outFile).use { it.write(bytes) }
                if (released || loadingVersions[key] != ver) {
                    try { outFile.delete() } catch (_: Exception) {}
                    return@execute
                }
                val newId = soundPool.load(outFile.absolutePath, 1)
                if (newId > 0) {
                    val prev = soundIds.put(key, newId)
                    if (prev != null && prev != newId) {
                        readyIds.remove(prev)
                        try { soundPool.unload(prev) } catch (_: Exception) {}
                    }
                }
            } catch (e: Throwable) {
                Log.w(tag, "NativeSfxPool loadFromBase64 failed for $key", e)
            }
        }
    }

    fun loadFromPak(key: String, pakEntryId: String) {
        if (released || key.isBlank() || pakEntryId.isBlank()) return
        val ver = loadingVersions.compute(key) { _, old -> (old ?: 0) + 1 } ?: 1
        loaderPool.execute {
            if (released || loadingVersions[key] != ver) return@execute
            try {
                val overrideFile = sfxOverrideResolver?.invoke(pakEntryId)
                val targetPath: String = if (overrideFile != null && overrideFile.isFile) {
                    overrideFile.absolutePath
                } else {
                    val entry = pak.getEntry(pakEntryId) ?: return@execute
                    val safeName = key.replace(Regex("[^A-Za-z0-9_.-]"), "_")
                    val ext = when (entry.mime) {
                        "audio/ogg" -> "ogg"
                        "audio/wav" -> "wav"
                        "audio/mp4" -> "m4a"
                        else -> "mp3"
                    }
                    val outFile = File(sfxDir, "${safeName}_pak_v${ver}.$ext")
                    pak.openStream(entry, 0L, entry.origLength)?.use { ins ->
                        FileOutputStream(outFile).use { fos ->
                            val buf = ByteArray(16384)
                            while (true) {
                                val r = ins.read(buf)
                                if (r <= 0) break
                                fos.write(buf, 0, r)
                            }
                        }
                    } ?: return@execute
                    if (released || loadingVersions[key] != ver) {
                        try { outFile.delete() } catch (_: Exception) {}
                        return@execute
                    }
                    outFile.absolutePath
                }
                if (released || loadingVersions[key] != ver) return@execute
                val newId = soundPool.load(targetPath, 1)
                if (newId > 0) {
                    val prev = soundIds.put(key, newId)
                    if (prev != null && prev != newId) {
                        readyIds.remove(prev)
                        try { soundPool.unload(prev) } catch (_: Exception) {}
                    }
                }
            } catch (e: Throwable) {
                Log.w(tag, "NativeSfxPool loadFromPak failed for $key ($pakEntryId)", e)
            }
        }
    }

    fun play(key: String, volume: Float): Boolean {
        if (released) return false
        val id = soundIds[key] ?: return false
        if (readyIds[id] != true) return false
        val v = volume.coerceIn(0f, 1f)
        if (v <= 0.001f) return true
        return try {
            soundPool.play(id, v, v, 1, 0, 1.0f) != 0
        } catch (_: Throwable) {
            false
        }
    }

    fun release() {
        released = true
        try { loaderPool.shutdownNow() } catch (_: Exception) {}
        try { soundPool.release() } catch (_: Exception) {}
        soundIds.clear()
        readyIds.clear()
    }
}
