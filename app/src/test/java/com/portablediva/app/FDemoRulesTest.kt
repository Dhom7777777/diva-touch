package com.portablediva.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class FDemoRulesTest {
    private fun res(name: String): List<String> =
        javaClass.classLoader!!.getResourceAsStream("fdemo/$name")!!.bufferedReader(Charsets.UTF_8).readLines().filter { it.isNotBlank() }

    private val allPaths = res("files.txt")
    private val pvDb = res("pv_db_subset.txt").joinToString("\n")
    private val root = "NPJB90588/USRDIR/rom/"

    @Test
    fun detectsTheDumpRoot() {
        assertEquals(root, FDemoRules.findFDemoRoot(allPaths, mapOf(root + "pv_db.txt" to pvDb)))
    }

    @Test
    fun ignoresAMegaMixMod() {
        val modPaths = listOf("MyMod/rom/mod_pv_db.txt", "MyMod/rom/script/pv_900_hard.dsc", "MyMod/rom/sound/song/pv_900.ogg")
        assertEquals(null, FDemoRules.findFDemoRoot(modPaths, mapOf("MyMod/rom/mod_pv_db.txt" to "pv_900.song_name=x")))
    }

    @Test
    fun findsTheThreePvs() {
        val present = allPaths.map { it.substring(root.length).lowercase(Locale.ROOT) }.toSet()
        val pvs = FDemoRules.parseFDemoPvs(pvDb, present)
        assertEquals(listOf(606, 619, 626), pvs.map { it.id })
        val p606 = pvs.first { it.id == 606 }
        assertEquals(9.0, p606.levels["extreme"]!!, 0.001)
        assertEquals(setOf("mik", "luk"), p606.charas)
        assertTrue(pvs.all { it.title.isNotBlank() })
    }

    @Test
    fun copyRulesCoverEverythingTheEngineOpens() {
        val present = allPaths.map { it.substring(root.length) }
        val lowerToRel = present.associateBy { it.lowercase(Locale.ROOT) }
        val pvs = FDemoRules.parseFDemoPvs(pvDb, lowerToRel.keys)
        val selected = lowerToRel.filterKeys { FDemoRules.fDemoFileOwner(it, pvs) != null }.values.toSet()
        val traced = res("traced.txt").toSet()
        val missing = traced - selected
        assertTrue("copy rules miss files the engine opens: $missing", missing.isEmpty())
        val extra = selected - traced
        val allowed = listOf("skin_param/", "script/", "auth_3d/", "light_param/", "objset/stgpv")
        assertTrue("unexpected extra files: ${extra.filterNot { e -> allowed.any { e.startsWith(it) } }}", extra.all { e -> allowed.any { e.startsWith(it) } })
        assertTrue("copies too much: ${selected.size} files", selected.size < 400)
        assertNotNull(FDemoRules.fDemoFileOwner("auth_3d/campv606.farc", pvs))
        assertEquals(null, FDemoRules.fDemoFileOwner("shader_ps3.farc", pvs))
    }
}
