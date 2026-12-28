package com.portablediva.app

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.Locale

class FDumpFolder(private val context: Context) {

    data class Indexed(val docId: String, val size: Long)

    companion object {
        private const val INDEX_FILE = "fdump-index.json"
        @Volatile private var cache: Pair<Uri, Map<String, Indexed>>? = null

        private fun f3dDir(context: Context): File =
            File(context.getExternalFilesDir(null) ?: context.filesDir, "f3d")

        fun loaded(context: Context): Pair<Uri, Map<String, Indexed>>? {
            cache?.let { return it }
            val f = File(f3dDir(context), INDEX_FILE)
            if (!f.isFile) return null
            return try {
                val o = JSONObject(f.readText(Charsets.UTF_8))
                val tree = Uri.parse(o.getString("tree"))
                val arr = o.getJSONArray("files")
                val map = HashMap<String, Indexed>(arr.length() * 2)
                for (i in 0 until arr.length()) {
                    val e = arr.getJSONArray(i)
                    map[e.getString(0).lowercase(Locale.ROOT)] = Indexed(e.getString(1), e.getLong(2))
                }
                Pair(tree, map).also { cache = it }
            } catch (e: Exception) {
                Log.w("DivaTouch", "F dump index unreadable", e)
                null
            }
        }

        fun open(context: Context, rel: String): Pair<InputStream, Long>? {
            val (tree, map) = loaded(context) ?: return null
            val hit = map[rel.lowercase(Locale.ROOT)] ?: return null
            return try {
                val ins = if (hit.docId.startsWith("zip:")) ZipDump.openEntry(context, tree, hit.docId) else {
                    val uri = DocumentsContract.buildDocumentUriUsingTree(tree, hit.docId)
                    context.contentResolver.openInputStream(uri)
                } ?: return null
                Pair(ins, hit.size)
            } catch (e: Exception) {
                Log.w("DivaTouch", "F dump file failed: $rel", e)
                null
            }
        }
    }

    val songFiles = ArrayList<File>()

    private data class Node(val rel: String, val docId: String, val size: Long, val isDir: Boolean)

    private fun listChildren(tree: Uri, parentDocId: String): List<Triple<String, String, Pair<Boolean, Long>>> {
        val out = ArrayList<Triple<String, String, Pair<Boolean, Long>>>()
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentDocId)
        context.contentResolver.query(
            childrenUri,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE
            ), null, null, null
        )?.use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0) ?: continue
                val name = c.getString(1) ?: continue
                val dir = c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR
                val size = if (c.isNull(3)) -1L else c.getLong(3)
                out.add(Triple(id, name, Pair(dir, size)))
            }
        }
        return out
    }

    private fun performersOf(pvDb: String, id: Int): JSONArray {
        val p = "pv_$id.performer."
        val kv = HashMap<String, String>()
        for (raw in pvDb.lineSequence()) {
            val l = raw.trim()
            if (!l.startsWith(p) && !l.startsWith("pv_$id.performer")) continue
            val eq = l.indexOf('=')
            if (eq > 0) kv[l.substring(0, eq)] = l.substring(eq + 1)
        }
        val num = kv["pv_$id.performer.num"]?.toIntOrNull() ?: 1
        val arr = JSONArray()
        for (i in 0 until num) arr.put(JSONObject().apply {
            put("chara", kv[p + "$i.chara"] ?: "")
            put("costume", kv[p + "$i.pv_costume"]?.toIntOrNull() ?: 0)
            put("type", kv[p + "$i.type"] ?: "VOCAL")
        })
        return arr
    }

    fun importTree(tree: Uri, destRoot: File, onProgress: (String) -> Unit) = import(tree, false, destRoot, onProgress)

    fun importZip(zip: Uri, destRoot: File, onProgress: (String) -> Unit) = import(zip, true, destRoot, onProgress)

    private fun import(tree: Uri, isZip: Boolean, destRoot: File, onProgress: (String) -> Unit): ModZipImporter.ImportResult {
        val fail = { msg: String -> ModZipImporter.ImportResult(false, 0, emptyList(), msg) }
        val all = ArrayList<Node>()
        if (isZip) {
            onProgress("Reading your F zip...")
            try {
                for (e in ZipDump.list(context, tree)) all.add(Node(e.name, e.docId, e.size, false))
            } catch (e: Exception) {
                Log.w("DivaTouch", "F zip unreadable", e)
                return fail("Couldn't read that zip. Make sure it's a normal .zip of your F dump (not .rar/.7z).")
            }
        } else {
            onProgress("Reading your F dump folder...")
            val stack = ArrayDeque<Pair<String, String>>()
            stack.add(Pair(DocumentsContract.getTreeDocumentId(tree), ""))
            var dirs = 0
            while (stack.isNotEmpty()) {
                val (docId, prefix) = stack.removeLast()
                for ((id, name, info) in listChildren(tree, docId)) {
                    val rel = if (prefix.isEmpty()) name else "$prefix/$name"
                    if (info.first) { stack.add(Pair(id, rel)); dirs++ } else all.add(Node(rel, id, info.second, false))
                }
                if (dirs % 20 == 0) onProgress("Reading your F dump folder (${all.size} files)...")
            }
        }
        val lowerSet = HashSet<String>(all.size * 2)
        for (n in all) lowerSet.add(n.rel.lowercase(Locale.ROOT))
        val root = all.map { it.rel }.filter { it.substringAfterLast('/').equals("pv_db.txt", true) }
            .map { it.substring(0, it.length - "pv_db.txt".length) }
            .sortedBy { it.length }
            .firstOrNull { r ->
                val lr = r.lowercase(Locale.ROOT)
                lowerSet.any { it.startsWith(lr + "objset/") } && lowerSet.any { it.startsWith(lr + "auth_3d/") }
            } ?: return fail(if (isZip) "This zip doesn't have a Project DIVA F dump in it (no pv_db.txt with objset/ and auth_3d/)."
                else "This folder isn't a Project DIVA F dump (no pv_db.txt with objset/ and auth_3d/). Pick the USRDIR or rom folder.")
        val rootLower = root.lowercase(Locale.ROOT)
        val rom = all.filter { it.rel.lowercase(Locale.ROOT).startsWith(rootLower) }
            .map { it.copy(rel = it.rel.substring(root.length)) }
        val relByLower = LinkedHashMap<String, Node>()
        for (n in rom) relByLower[n.rel.lowercase(Locale.ROOT)] = n
        if (relByLower.keys.none { it.startsWith("objset/") && it.endsWith("_ps3.farc") })
            return fail("This isn't a Project DIVA F dump. Only Project DIVA F (PS3) files can be imported here. " +
                "For Megamix+ mods, use Select Zip.")
        if ("bone_data.bin" !in relByLower) return fail("This F dump is missing bone_data.bin.")

        fun openNode(n: Node): InputStream =
            if (isZip) ZipDump.openEntry(context, tree, n.docId)!!
            else context.contentResolver.openInputStream(DocumentsContract.buildDocumentUriUsingTree(tree, n.docId))!!
        fun read(n: Node): ByteArray = openNode(n).use { it.readBytes() }
        fun copy(n: Node, out: File) {
            out.parentFile?.mkdirs()
            openNode(n).use { ins -> FileOutputStream(out).use { os -> ins.copyTo(os, 256 * 1024) } }
        }

        val pvDbText = String(read(relByLower["pv_db.txt"]!!), Charsets.UTF_8)
        val pvs = FDemoRules.parseFDemoPvs(pvDbText, relByLower.keys)
        if (pvs.isEmpty()) return fail("Found your F dump, but no song with a 3D PV in it.")

        val f3d = f3dDir(context)
        if (f3d.exists()) f3d.deleteRecursively()
        f3d.mkdirs()
        val files = JSONArray()
        val manifestFiles = JSONArray()
        for (n in rom) {
            val lr = n.rel.lowercase(Locale.ROOT)
            files.put(JSONArray().put(n.rel).put(n.docId).put(n.size))
            if (lr.startsWith("sound/")) continue
            manifestFiles.put(JSONArray().put(n.rel).put(n.size))
        }
        File(f3d, INDEX_FILE).writeText(JSONObject().put("tree", tree.toString()).put("zip", isZip).put("files", files).toString(), Charsets.UTF_8)
        cache = null
        val shared = JSONArray()
        val perPv = JSONObject()
        for (pv in pvs) {
            val n3 = pv.id.toString().padStart(3, '0')
            val own = JSONArray()
            for (lr in relByLower.keys) if (lr.endsWith(".dsc") && (lr.startsWith("script/pv$n3/") || lr.startsWith("script/pv_${n3}_"))) own.put(relByLower[lr]!!.rel)
            perPv.put(pv.id.toString(), own)
        }
        File(f3d, "manifest.json").writeText(JSONObject().apply {
            put("source", if (isZip) "zip" else "folder")
            put("lazy", true)
            put("files", manifestFiles)
            put("shared", shared)
            put("pv", perPv)
        }.toString(), Charsets.UTF_8)

        val cores = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(cores)
        val readRel: (String) -> ByteArray? = { rel -> relByLower[rel.lowercase(Locale.ROOT)]?.let { read(it) } }
        pool.execute {
            try { FUiAssets.extract(context, readRel, File(f3d, "ui"), {}) } catch (e: Throwable) { Log.w("DivaTouch", "F menu art failed", e) }
        }
        val packName = "Project DIVA F (full dump)"
        ModZipImporter(context).removeExternalPack(destRoot, packName)
        val done = java.util.concurrent.atomic.AtomicInteger(0)
        val results = arrayOfNulls<Pair<String, String>>(pvs.size)
        val jobs = ArrayList<java.util.concurrent.Future<*>>()
        for ((i, pv) in pvs.withIndex()) {
            val n3 = pv.id.toString().padStart(3, '0')
            val song = relByLower["sound/song/pv_$n3.ogg"] ?: continue
            val charts = listOf("easy", "normal", "hard", "extreme").mapNotNull { d ->
                (relByLower["script/pv$n3/pv_${n3}_$d.dsc"] ?: relByLower["script/pv_${n3}_$d.dsc"])?.let { Pair(d, it) }
            }.filter { (d, _) -> pv.levels.isEmpty() || pv.levels.containsKey(d) }
            if (charts.isEmpty()) continue
            val folderName = "F " + pv.title.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim()
            jobs.add(pool.submit {
                val dir = File(destRoot, folderName)
                if (dir.exists()) dir.deleteRecursively()
                dir.mkdirs()
                try {
                    for ((d, n) in charts) copy(n, File(dir, "pv_${n3}_$d.dsc"))
                    val ogg = File(dir, "song.ogg")
                    copy(song, ogg)
                    File(dir, "song.livemix").writeText("4ch", Charsets.UTF_8)
                    try {
                        readRel("2d/spr_song_thmb$n3.farc")?.let { FUiAssets.spriteMap(context, it, null).values.firstOrNull() }
                            ?.let { FUiAssets.saveImage(it, File(dir, "jacket.webp"), 90) }
                        readRel("2d/spr_sel_titpv$n3.farc")?.let { FUiAssets.spriteMap(context, it, setOf("PV_TIT")).values.firstOrNull() }
                            ?.let { FUiAssets.saveImage(it, File(dir, "song_logo.webp"), 95) }
                    } catch (e: Throwable) { Log.w("DivaTouch", "F jacket failed $n3", e) }
                    File(dir, "song-name.txt").writeText(pv.title, Charsets.UTF_8)
                    val stars = StringBuilder()
                    for ((d, lv) in pv.levels) stars.append(d).append('=')
                        .append(if (lv % 1.0 == 0.0) lv.toInt().toString() else String.format(Locale.US, "%.1f", lv)).append('\n')
                    File(dir, "stars.txt").writeText(stars.toString(), Charsets.UTF_8)
                    File(dir, "song-meta.json").writeText(JSONObject().apply {
                        put("artist", pv.artist.ifBlank { "Project DIVA F" })
                        put("modPack", packName)
                        put("pv3d", pv.id)
                        put("performers", performersOf(pvDbText, pv.id))
                    }.toString(2), Charsets.UTF_8)
                    results[i] = Pair(pv.title, folderName)
                } catch (e: Throwable) {
                    Log.w("DivaTouch", "F song $n3 failed", e)
                    dir.deleteRecursively()
                }
                onProgress("Added ${done.incrementAndGet()} songs (\"${pv.title}\")...")
            })
        }
        for (j in jobs) try { j.get() } catch (_: Throwable) {}
        pool.shutdown()
        pool.awaitTermination(10, java.util.concurrent.TimeUnit.MINUTES)
        val titles = results.filterNotNull().map { it.first }
        val folders = results.filterNotNull().map { it.second }
        if (folders.isEmpty()) return fail("No playable songs were found in this F dump.")
        ModZipImporter(context).registerExternalPack(destRoot, packName, folders)
        return ModZipImporter.ImportResult(true, folders.size, titles, "Imported ${folders.size} Project DIVA F songs with 3D PVs")
    }
}
