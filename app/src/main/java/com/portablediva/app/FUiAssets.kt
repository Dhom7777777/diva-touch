package com.portablediva.app

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

object FUiAssets {
    private val SPRITES = mapOf(
        "spr_sel_mdl" to listOf(
            "THM_BASE", "THMB_BG_A", "THMB_BG_USE", "THM_BASE_TXT_B", "THM_BASE_TXT_USE", "THM_BASE_TXT_A",
            "TXT_BASE_A01", "TXT_BASE_A2", "FRM_CHARA_VO01", "TXT_CHARA_VO01", "TXT_CHARA_VO02", "TXT_CHARA_VO03",
            "RDM_CH01", "RDM_TXT", "ICON_MDL_ON", "ICON_MDL_OFF", "BTN_LBG_A", "BTN_LBG_B"
        ),
        "spr_sel_option" to listOf("BTN_SS_A", "BTN_SS_B", "ICON_OPTION_ON", "ICON_OPTION_OFF", "TXT_BASE_A", "ARROW_D"),
        "spr_sel_cmn" to listOf("FRM_TIT_C_ICON", "BG03_BASE", "BG03_CODE02")
    )

    fun extractModulesJson(context: Context, farcBytes: ByteArray, outFile: File): ByteArray? {
        return try {
            val imp = ModZipImporter(context)
            val txt = imp.unpackFarc(farcBytes).values.firstOrNull()?.toString(Charsets.UTF_8) ?: return null
            val mods = HashMap<Int, JSONObject>()
            val re = Regex("^module\\.(\\d+)\\.(\\w+)=(.*)$")
            for (line in txt.lineSequence()) {
                val m = re.find(line.trim()) ?: continue
                mods.getOrPut(m.groupValues[1].toInt()) { JSONObject().put("id", m.groupValues[1].toInt()) }
                    .put(m.groupValues[2], m.groupValues[3].trim())
            }
            val arr = JSONArray()
            for (k in mods.keys.sorted()) arr.put(mods[k])
            if (arr.length() == 0) return null
            val bytes = arr.toString().toByteArray(Charsets.UTF_8)
            outFile.parentFile?.mkdirs()
            outFile.writeBytes(bytes)
            bytes
        } catch (e: Exception) {
            Log.w("DivaTouch", "F module list extract failed", e)
            null
        }
    }

    fun extract(context: Context, read: (String) -> ByteArray?, outDir: File, log: (String) -> Unit) {
        val imp = ModZipImporter(context)
        outDir.mkdirs()
        try {
            val farc = read("gm_module_tbl.farc") ?: read("rom/gm_module_tbl.farc")
            val txt = farc?.let { imp.unpackFarc(it).values.firstOrNull() }?.toString(Charsets.UTF_8)
            if (txt != null) {
                val mods = HashMap<Int, JSONObject>()
                val re = Regex("^module\\.(\\d+)\\.(\\w+)=(.*)$")
                for (line in txt.lineSequence()) {
                    val m = re.find(line.trim()) ?: continue
                    mods.getOrPut(m.groupValues[1].toInt()) { JSONObject().put("id", m.groupValues[1].toInt()) }
                        .put(m.groupValues[2], m.groupValues[3].trim())
                }
                val arr = JSONArray()
                for (k in mods.keys.sorted()) arr.put(mods[k])
                File(outDir, "modules.json").writeText(arr.toString(), Charsets.UTF_8)
                log("Module list: ${arr.length()} modules")
                val thumbs = File(outDir, "thumb").apply { mkdirs() }
                var n = 0
                for (k in mods.keys.sorted()) {
                    val name = "2d/spr_mdl_thmb" + k.toString().padStart(3, '0') + ".farc"
                    val bytes = read(name) ?: continue
                    val bmp = firstSprites(imp, bytes, null).values.firstOrNull() ?: continue
                    save(bmp, File(thumbs, k.toString().padStart(3, '0') + ".webp"), 88)
                    n++
                    if (n % 10 == 0) log("Module pictures ($n)...")
                }
            }
        } catch (e: Exception) {
            Log.w("DivaTouch", "F module list failed", e)
        }
        val sprDir = File(outDir, "spr").apply { mkdirs() }
        for ((set, names) in SPRITES) {
            try {
                val bytes = read("2d/$set.farc") ?: continue
                for ((nm, bmp) in firstSprites(imp, bytes, names.toSet())) save(bmp, File(sprDir, "$nm.webp"), 92)
            } catch (e: Exception) {
                Log.w("DivaTouch", "F sprites $set failed", e)
            }
        }
        try {
            val atlas = read("2d/spr_fnt_24.farc")?.let { firstSprites(imp, it, null).values.firstOrNull() }
            val map = read("fontmap.farc")?.let { imp.unpackFarc(it).values.firstOrNull() }
            if (atlas != null && map != null) {
                FileOutputStream(File(outDir, "font.png")).use { atlas.compress(Bitmap.CompressFormat.PNG, 100, it) }
                val bb = ByteBuffer.wrap(map).order(ByteOrder.LITTLE_ENDIAN)
                val base = 0x920
                val cnt = bb.getInt(base + 20)
                val tab = bb.getInt(base + 24)
                val o = JSONObject()
                for (i in 0 until cnt) {
                    val e = tab + 8 * i
                    if (e + 8 > map.size) break
                    val code = bb.getShort(e).toInt() and 0xFFFF
                    val idx = bb.getShort(e + 4).toInt() and 0xFFFF
                    val left = map[e + 6].toInt() and 255
                    val w = map[e + 7].toInt() and 255
                    if (!o.has(code.toString())) o.put(code.toString(), JSONArray().put(idx and 255).put(idx shr 8).put(left).put(w))
                }
                File(outDir, "font.json").writeText(JSONObject().put("cell", 26).put("glyphs", o).toString(), Charsets.UTF_8)
            }
        } catch (e: Exception) {
            Log.w("DivaTouch", "F font failed", e)
        }
    }

    fun spriteMap(context: Context, farc: ByteArray, want: Set<String>?): Map<String, Bitmap> = firstSprites(ModZipImporter(context), farc, want)
    fun saveImage(bmp: Bitmap, f: File, q: Int) = save(bmp, f, q)

    private fun save(bmp: Bitmap, f: File, q: Int) {
        @Suppress("DEPRECATION")
        FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.WEBP, q, it) }
        bmp.recycle()
    }

    private fun firstSprites(imp: ModZipImporter, farc: ByteArray, want: Set<String>?): Map<String, Bitmap> {
        val out = LinkedHashMap<String, Bitmap>()
        val blob = imp.unpackFarc(farc).values.firstOrNull() ?: return out
        val bb = ByteBuffer.wrap(blob).order(ByteOrder.LITTLE_ENDIAN)
        val txpOff = bb.getInt(4)
        val sprCnt = bb.getInt(12)
        val sprOff = bb.getInt(16)
        val nameOff = bb.getInt(24)
        val tex = HashMap<Int, Bitmap?>()
        try {
            for (i in 0 until sprCnt) {
                val p = bb.getInt(nameOff + 4 * i)
                var z = p
                while (z < blob.size && blob[z] != 0.toByte()) z++
                val nm = String(blob, p, z - p, Charsets.US_ASCII).uppercase(Locale.ROOT)
                if (want != null && nm !in want) continue
                val e = sprOff + i * 0x28
                val ti = bb.getInt(e)
                val sheet = tex.getOrPut(ti) { imp.decodeTxpTexture(blob, bb, txpOff, ti) } ?: continue
                val x = Math.round(bb.getFloat(e + 24)).coerceIn(0, sheet.width - 1)
                val y = Math.round(bb.getFloat(e + 28)).coerceIn(0, sheet.height - 1)
                val w = Math.round(bb.getFloat(e + 32)).coerceAtMost(sheet.width - x)
                val h = Math.round(bb.getFloat(e + 36)).coerceAtMost(sheet.height - y)
                if (w < 1 || h < 1) continue
                val c = Bitmap.createBitmap(sheet, x, y, w, h)
                out[nm] = if (c === sheet) c.copy(Bitmap.Config.ARGB_8888, false) else c
            }
        } finally {
            for (b in tex.values) try { b?.recycle() } catch (_: Exception) {}
        }
        return out
    }
}
