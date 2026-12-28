package com.portablediva.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

class UiModReader(private val context: Context, private val importer: ModZipImporter) {

    data class Result(val success: Boolean, val message: String, val spriteCount: Int = 0)

    val root: File get() = File(context.filesDir, "uimods").apply { mkdirs() }
    private val activeFile: File get() = File(root, "active.txt")

    private val sheetSuffixes = listOf(
        "spr_gam_cmn.farc",
        "spr_gam_cmn_a.farc",
        "spr_gam_cmn_b.farc",
        "spr_gam_pause.farc",
        "spr_gam_result.farc",
        "spr_gam_f.farc",
        "spr_gam_chance.farc",
        "spr_gam_cmn.bin"
    )

    private fun langRank(path: String): Int {
        val p = path.lowercase(Locale.ROOT).replace('\\', '/')
        return when {
            "rom_steam_en/" in p -> 0
            "/rom/2d/" in "/$p" && "rom_steam" !in p -> 1
            "rom_ps4/" in p -> 2
            "rom_switch/" in p -> 3
            "rom_steam/" in p -> 4
            else -> 5
        }
    }

    fun import(archiveFile: File, modId: String, title: String, progress: (String) -> Unit): Result {
        val id = modId.replace(Regex("[^A-Za-z0-9_-]"), "_").ifBlank { "mod" }
        val entries = try {
            ArchiveReader.listEntries(archiveFile).filter { !it.isFolder }
        } catch (e: Exception) {
            return Result(false, "Couldn't open that archive (${e.message ?: "invalid file"}).")
        }

        val sheetEntriesByBase = LinkedHashMap<String, ArchiveReader.Entry>()
        entries.filter { e ->
            val low = e.path.lowercase(Locale.ROOT)
            sheetSuffixes.any { low.endsWith("/$it") || low == it }
        }.sortedBy { langRank(it.path) }.forEach { e ->
            val base = e.path.substringAfterLast('/').lowercase(Locale.ROOT)
            if (base !in sheetEntriesByBase) sheetEntriesByBase[base] = e
        }

        val sprDbEntries = entries.filter {
            Regex("(?i)(^|/)(mod_|mdata_)?spr_db\\.bin$").containsMatchIn(it.path)
        }.sortedBy { langRank(it.path) }

        val aetEntries = entries.filter {
            val low = it.path.lowercase(Locale.ROOT)
            low.endsWith("aet_gam_cmn.bin") || low.endsWith("aet_gam_cmn.farc")
        }.sortedBy { langRank(it.path) }

        val skinPngEntries = entries.mapNotNull { e ->
            Regex("(?i)(?:^|/)_skin_image/([^/]+)\\.png$").find(e.path)?.let {
                val clean = it.groupValues[1].lowercase(Locale.ROOT).replace(Regex("[^a-z0-9_]"), "_")
                e to clean
            }
        }.sortedWith(compareBy({ !it.second.startsWith("skin") }, { it.second }))

        val skinFarcEntries = entries.filter {
            Regex("(?i)(^|/)spr_skin_[^/]+\\.farc$").containsMatchIn(it.path)
        }.sortedBy { langRank(it.path) }.take(8)

        if (sheetEntriesByBase.isEmpty() && aetEntries.isEmpty() && skinPngEntries.isEmpty() && skinFarcEntries.isEmpty()) {
            return Result(false, "This mod doesn't change the song screen (no sprites, layout, or skins found).")
        }

        val wantIndices = LinkedHashSet<Int>()
        sheetEntriesByBase.values.forEach { wantIndices.add(it.index) }
        sprDbEntries.forEach { wantIndices.add(it.index) }
        aetEntries.firstOrNull()?.let { wantIndices.add(it.index) }
        skinPngEntries.forEach { wantIndices.add(it.first.index) }
        skinFarcEntries.forEach { wantIndices.add(it.index) }

        progress("Extracting UI files...")
        val extracted = try {
            ArchiveReader.extractToBytes(archiveFile, wantIndices, 64L * 1024 * 1024)
        } catch (e: Exception) {
            Log.w("DivaTouch", "UI mod archive extract failed", e)
            return Result(false, "Couldn't extract files from this archive.")
        }

        val sprDbAll = HashMap<String, MutableMap<Int, String>>()
        for (dbEntry in sprDbEntries) {
            val bytes = extracted[dbEntry.index] ?: continue
            try { importer.parseSprDbInto(bytes, sprDbAll) } catch (_: Exception) {}
        }

        val out = File(root, id)
        out.deleteRecursively()
        out.mkdirs()

        val allSprites = ArrayList<Pair<String, Bitmap>>()
        val seenNames = HashSet<String>()
        if (sheetEntriesByBase.isNotEmpty()) {
            progress("Reading sprites...")
            for ((base, entry) in sheetEntriesByBase) {
                val raw = extracted[entry.index] ?: continue
                val blobs: List<Pair<String, ByteArray>> = if (base.endsWith(".farc")) {
                    val files = try { importer.unpackFarc(raw) } catch (_: Exception) { emptyMap() }
                    files.entries.filter { it.key.endsWith(".bin", true) }.map { it.key.lowercase(Locale.ROOT) to it.value }
                } else {
                    listOf(base to raw)
                }
                for ((binName, blob) in blobs) {
                    val dbNames = sprDbAll[binName] ?: sprDbAll["spr_gam_cmn.bin"]
                    try {
                        extractSpritesFromBlob(blob, dbNames, seenNames, allSprites, progress)
                    } catch (e: OutOfMemoryError) {
                        allSprites.forEach { it.second.recycle() }
                        out.deleteRecursively()
                        return Result(false, "This mod's sprites are too big for this phone.")
                    } catch (e: Exception) {
                        Log.w("DivaTouch", "UI sheet $binName failed", e)
                    }
                }
            }
        }

        val spriteCount = try {
            packSprites(allSprites, out)
        } finally {
            allSprites.forEach { try { it.second.recycle() } catch (_: Exception) {} }
        }

        var hasAet = false
        val aetEntry = aetEntries.firstOrNull()
        if (aetEntry != null) {
            val raw = extracted[aetEntry.index]
            if (raw != null) {
                progress("Reading animations...")
                try {
                    val aetBin: ByteArray? = if (aetEntry.path.lowercase(Locale.ROOT).endsWith(".farc")) {
                        val unpacked = importer.unpackFarc(raw)
                        unpacked.entries.firstOrNull { it.key.endsWith(".bin", true) }?.value
                    } else raw
                    if (aetBin != null) {
                        val aet = AetReader.toJson(aetBin)
                        if (aet != null && aet.length() > 0) {
                            File(out, "aet.json").writeText(aet.toString())
                            hasAet = true
                        }
                    }
                } catch (e: Exception) {
                    Log.w("DivaTouch", "UI mod animations skipped", e)
                }
            }
        }

        val skins = JSONArray()
        val skinDir = File(out, "skins")
        for ((entry, name) in skinPngEntries) {
            val bytes = extracted[entry.index] ?: continue
            skinDir.mkdirs()
            FileOutputStream(File(skinDir, "$name.png")).use { it.write(bytes) }
            skins.put(name)
        }
        if (skins.length() == 0 && skinFarcEntries.isNotEmpty()) {
            progress("Reading skins...")
            var skinIdx = 0
            for (entry in skinFarcEntries) {
                val raw = extracted[entry.index] ?: continue
                try {
                    val unpacked = importer.unpackFarc(raw)
                    val blob = unpacked.entries.firstOrNull { it.key.endsWith(".bin", true) }?.value ?: continue
                    val bb = ByteBuffer.wrap(blob).order(ByteOrder.LITTLE_ENDIAN)
                    val txpOff = bb.getInt(4)
                    if (txpOff > 0 && txpOff < blob.size) {
                        val bmp = importer.decodeTxpTexture(blob, bb, txpOff, 0)
                        if (bmp != null) {
                            skinDir.mkdirs()
                            val sName = "skin_$skinIdx"
                            FileOutputStream(File(skinDir, "$sName.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 95, it) }
                            bmp.recycle()
                            skins.put(sName)
                            skinIdx++
                        }
                    }
                } catch (_: Exception) {}
            }
        }
        if (skins.length() > 0) File(out, "skin.txt").writeText(skins.getString(0))

        if (spriteCount == 0 && !hasAet && skins.length() == 0) {
            out.deleteRecursively()
            return Result(false, "Couldn't read any usable sprites, layouts, or skins from this mod.")
        }

        File(out, "info.json").writeText(JSONObject()
            .put("id", id).put("title", title).put("file", archiveFile.name).put("sprites", spriteCount)
            .put("aet", hasAet).put("skins", skins)
            .put("added", System.currentTimeMillis()).toString())
        setEnabled(id, true)
        return Result(true, "Done! $title is on.", spriteCount)
    }

    private fun extractSpritesFromBlob(
        blob: ByteArray,
        dbNames: Map<Int, String>?,
        seenNames: MutableSet<String>,
        outList: MutableList<Pair<String, Bitmap>>,
        progress: (String) -> Unit
    ) {
        val bb = ByteBuffer.wrap(blob).order(ByteOrder.LITTLE_ENDIAN)
        val txpOff = bb.getInt(4)
        val sprCnt = bb.getInt(12)
        val sprOff = bb.getInt(16)
        val nameOff = bb.getInt(24)
        if (txpOff <= 0 || sprCnt <= 0 || sprCnt > 20000 || sprOff + sprCnt * 0x28 > blob.size) return

        fun cstr(o: Int): String {
            if (o <= 0 || o >= blob.size) return ""
            var e = o
            while (e < blob.size && blob[e] != 0.toByte()) e++
            return String(blob, o, e - o, Charsets.UTF_8)
        }

        data class Sp(val name: String, val tex: Int, val x: Int, val y: Int, val w: Int, val h: Int)
        val byTex = LinkedHashMap<Int, ArrayList<Sp>>()
        for (i in 0 until sprCnt) {
            val o = sprOff + i * 0x28
            val tex = bb.getInt(o)
            val px = bb.getFloat(o + 24).toInt()
            val py = bb.getFloat(o + 28).toInt()
            val pw = bb.getFloat(o + 32).toInt()
            val ph = bb.getFloat(o + 36).toInt()
            if (pw <= 0 || ph <= 0) continue
            var name = (dbNames?.get(i) ?: cstr(if (nameOff > 0 && nameOff + i * 4 < blob.size) bb.getInt(nameOff + i * 4) else 0)).uppercase(Locale.ROOT)
            for (pre in listOf("SPR_GAM_CMN_", "SPR_GAM_PAUSE_", "SPR_GAM_RESULT_", "SPR_GAM_F_", "SPR_GAM_")) {
                if (name.startsWith(pre)) { name = name.substring(pre.length); break }
            }
            if (name.isEmpty() || name in seenNames) continue
            seenNames.add(name)
            byTex.getOrPut(tex) { ArrayList() }.add(Sp(name, tex, px, py, pw, ph))
        }

        var ti = 0
        for ((tex, list) in byTex) {
            ti++
            progress("Reading sprites ($ti/${byTex.size})...")
            val sheet = importer.decodeTxpTexture(blob, bb, txpOff, tex) ?: continue
            val sw = sheet.width; val sh = sheet.height
            for (sp in list) {
                val x = sp.x.coerceIn(0, sw - 1)
                val y = sp.y.coerceIn(0, sh - 1)
                val w = sp.w.coerceAtMost(sw - x)
                val h = sp.h.coerceAtMost(sh - y)
                if (w > 0 && h > 0) outList.add(sp.name to Bitmap.createBitmap(sheet, x, y, w, h))
            }
            sheet.recycle()
        }
    }

    private fun packSprites(cut: List<Pair<String, Bitmap>>, out: File): Int {
        if (cut.isEmpty()) {
            File(out, "map.json").writeText(JSONObject().put("pages", 0).put("sprites", JSONObject()).toString())
            return 0
        }
        val sorted = cut.sortedByDescending { it.second.height }
        val pageW = 2048; val pageH = 2048; val pad = 2
        val pages = ArrayList<Bitmap>()
        val canvases = ArrayList<Canvas>()
        val map = JSONObject()
        fun newPage(): Int {
            val b = Bitmap.createBitmap(pageW, pageH, Bitmap.Config.ARGB_8888)
            pages.add(b); canvases.add(Canvas(b)); return pages.size - 1
        }
        var p = newPage(); var cx = 0; var cy = 0; var rh = 0
        for ((name, bmp) in sorted) {
            val w = bmp.width; val h = bmp.height
            if (w > pageW || h > pageH) continue
            if (cx + w > pageW) { cx = 0; cy += rh + pad; rh = 0 }
            if (cy + h > pageH) { p = newPage(); cx = 0; cy = 0; rh = 0 }
            canvases[p].drawBitmap(bmp, null, Rect(cx, cy, cx + w, cy + h), null)
            map.put(name, JSONArray().put(p).put(cx).put(cy).put(w).put(h))
            cx += w + pad; if (h > rh) rh = h
        }
        pages.forEachIndexed { i, bmp ->
            FileOutputStream(File(out, "page$i.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bmp.recycle()
        }
        File(out, "map.json").writeText(JSONObject().put("pages", pages.size).put("sprites", map).toString())
        return map.length()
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

    fun setActive(id: String) {
        val clean = id.trim()
        if (clean.isEmpty()) writeActive(emptyList()) else setEnabled(clean, true)
    }

    fun activeJson(): String = JSONArray(activeList()).toString()

    fun delete(id: String): Boolean {
        val clean = id.replace(Regex("[^A-Za-z0-9_-]"), "_")
        if (clean.isEmpty()) return false
        val dir = File(root, clean)
        writeActive(activeList().filter { it != clean })
        return !dir.exists() || dir.deleteRecursively()
    }

    fun setSkin(id: String, skin: String) {
        val clean = id.replace(Regex("[^A-Za-z0-9_-]"), "_")
        val s = skin.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9_]"), "")
        val dir = File(root, clean)
        if (!dir.isDirectory) return
        if (s.isNotEmpty() && s != "random" && !File(dir, "skins/$s.png").exists()) return
        File(dir, "skin.txt").writeText(s)
    }

    fun activeSkinFile(): File? {
        val id = activeList().lastOrNull { d ->
            (try { File(root, "$d/skin.txt").readText().trim() } catch (_: Exception) { "" }).isNotEmpty()
        } ?: return null
        val dir = File(root, id)
        val pick = try { File(dir, "skin.txt").readText().trim() } catch (_: Exception) { "" }
        if (pick.isEmpty()) return null
        if (pick == "random") {
            return File(dir, "skins").listFiles { f -> f.name.endsWith(".png") }?.randomOrNull()
        }
        return File(dir, "skins/$pick.png").takeIf { it.exists() }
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
                info.put("skin", try { File(d, "skin.txt").readText().trim() } catch (_: Exception) { "" })
                arr.put(info)
            } catch (_: Exception) {}
        }
        return arr.toString()
    }
}

object AetReader {
    fun toJson(b: ByteArray): JSONObject? {
        val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        fun u32(o: Int) = if (o in 0..(b.size - 4)) bb.getInt(o) else 0
        fun f32(o: Int) = if (o in 0..(b.size - 4)) bb.getFloat(o).toDouble() else 0.0
        fun r4(v: Double) = Math.round(v * 10000.0) / 10000.0
        fun cs(o: Int): String {
            if (o <= 0 || o >= b.size) return ""
            var e = o
            while (e < b.size && b[e] != 0.toByte()) e++
            return String(b, o, e - o, Charsets.UTF_8)
        }
        fun curve(o: Int): Any {
            val n = u32(o); val p = u32(o + 4)
            if (n <= 0 || p <= 0) return 0.0
            if (n == 1) return r4(f32(p))
            val fr = JSONArray(); val vs = JSONArray(); val ts = JSONArray()
            for (i in 0 until n) {
                fr.put(r4(f32(p + i * 4)))
                vs.put(r4(f32(p + n * 4 + i * 8)))
                ts.put(r4(f32(p + n * 4 + i * 8 + 4)))
            }
            return JSONArray().put(fr).put(vs).put(ts)
        }

        val out = JSONObject()
        var scenePtrOff = 0
        var sceneGuard = 0
        while (scenePtrOff + 4 <= b.size && sceneGuard < 16) {
            val so = u32(scenePtrOff)
            if (so <= 0 || so + 48 > b.size) break
            scenePtrOff += 4
            sceneGuard++

            val ccount = u32(so + 32); val cptr = u32(so + 36)
            val vcount = u32(so + 40); val vptr = u32(so + 44)
            if (ccount <= 0 || ccount > 100000 || cptr <= 0) continue

            val comps = HashMap<Int, Pair<Int, Int>>()
            for (i in 0 until ccount) { val co = cptr + i * 8; comps[co] = u32(co) to u32(co + 4) }
            class Vid(val w: Int, val h: Int, val src: String)
            val vids = HashMap<Int, Vid>()
            for (i in 0 until vcount) {
                val vo = vptr + i * 0x14
                val sc = u32(vo + 12); val sp = u32(vo + 16)
                var name = if (sc > 0) cs(u32(sp)).uppercase(Locale.ROOT) else ""
                for (pre in listOf("SPR_GAM_CMN_", "GAM_CMN_", "SPR_GAM_PAUSE_", "SPR_GAM_RESULT_", "SPR_GAM_")) {
                    if (name.startsWith(pre)) { name = name.substring(pre.length); break }
                }
                vids[vo] = Vid(bb.getShort(vo + 4).toInt() and 0xFFFF, bb.getShort(vo + 6).toInt() and 0xFFFF, name)
            }
            fun layer(lo: Int, depth: Int): JSONObject {
                val node = JSONObject()
                node.put("n", cs(u32(lo))).put("s", r4(f32(lo + 4))).put("e", r4(f32(lo + 8)))
                    .put("o", r4(f32(lo + 12))).put("ts", r4(f32(lo + 16)))
                val typ = b[lo + 23].toInt() and 0xFF
                node.put("t", typ)
                val item = u32(lo + 24); val mc = u32(lo + 32); val mp = u32(lo + 36); val vid = u32(lo + 40)
                if (vid > 0) {
                    val f = JSONArray()
                    for (k in 0 until 8) f.put(curve(vid + 4 + k * 8))
                    node.put("v", JSONObject().put("b", b[vid].toInt() and 0xFF).put("m", b[vid + 1].toInt() and 0xFF).put("f", f))
                }
                if (mc in 1..1000) {
                    val mk = JSONObject()
                    for (k in 0 until mc) mk.put(cs(u32(mp + k * 8 + 4)), r4(f32(mp + k * 8)))
                    node.put("mk", mk)
                }
                if (typ == 3 && depth < 32) {
                    comps[item]?.let { (lc, lp) ->
                        val c = JSONArray()
                        for (k in 0 until lc) c.put(layer(lp + k * 0x30, depth + 1))
                        node.put("c", c)
                    }
                } else if (typ == 1) {
                    vids[item]?.let { v ->
                        node.put("sz", JSONArray().put(v.w).put(v.h))
                        if (v.src.isNotEmpty()) node.put("spr", v.src)
                    }
                }
                return node
            }
            val (lc, lp) = comps[cptr + (ccount - 1) * 8] ?: continue
            for (k in 0 until lc) {
                val l = layer(lp + k * 0x30, 0)
                val ln = l.optString("n", "")
                if (ln.isNotEmpty() && !out.has(ln)) out.put(ln, l)
            }
        }
        return if (out.length() > 0) out else null
    }
}
