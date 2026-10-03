package com.kei.pulse.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryTunerTest {

    @Test
    fun parsesMemTotalFromMeminfo() {
        val meminfo8Gb = """
            MemTotal:        7985408 kB
            MemFree:          524288 kB
            MemAvailable:    3145728 kB
        """.trimIndent()
        assertEquals(7985408L, MemoryTuner.parseTotalMemKb(meminfo8Gb))

        val meminfo16Gb = """
            MemTotal:       15728640 kB
            MemFree:         1048576 kB
        """.trimIndent()
        assertEquals(15728640L, MemoryTuner.parseTotalMemKb(meminfo16Gb))
    }

    @Test
    fun identifies8GbBaseVs12_16GbModels() {
        assertTrue("8 GB model is base", MemoryTuner.isBaseModel8Gb(7_985_408L))
        assertFalse("12 GB model is Pro", MemoryTuner.isBaseModel8Gb(11_800_000L))
        assertFalse("16 GB model is Max", MemoryTuner.isBaseModel8Gb(15_728_640L))
    }

    @Test
    fun scriptFor8GbBaseTunesSwappinessVfsAndDropCaches() {
        val script = MemoryTuner.buildTuneScript(isBase8Gb = true)
        assertTrue(script.contains("echo 80 > /proc/sys/vm/swappiness"))
        assertTrue(script.contains("echo 50 > /proc/sys/vm/vfs_cache_pressure"))
        assertTrue(script.contains("echo 3 > /proc/sys/vm/drop_caches"))
    }

    @Test
    fun scriptForProMaxTunesSwappinessOnly() {
        val script = MemoryTuner.buildTuneScript(isBase8Gb = false)
        assertTrue(script.contains("echo 10 > /proc/sys/vm/swappiness"))
        assertFalse(script.contains("vfs_cache_pressure"))
        assertFalse(script.contains("drop_caches"))
    }

    @Test
    fun restoreScriptRevertsToKernelDefaults() {
        val script = MemoryTuner.buildRestoreScript()
        assertTrue(script.contains("echo 60 > /proc/sys/vm/swappiness"))
        assertTrue(script.contains("echo 100 > /proc/sys/vm/vfs_cache_pressure"))
    }

    @Test
    fun classifiesHighMemoryEmulators() {
        assertTrue(MemoryTuner.isHighMemoryEmulator("com.winlator"))
        assertTrue(MemoryTuner.isHighMemoryEmulator("com.mobox"))
        assertTrue(MemoryTuner.isHighMemoryEmulator("com.termux"))
        assertTrue(MemoryTuner.isHighMemoryEmulator("com.eden.launcher"))
        assertTrue(MemoryTuner.isHighMemoryEmulator("org.yuzu.yuzu_emu"))
        assertTrue(MemoryTuner.isHighMemoryEmulator("org.suyu.suyu_emu"))
        assertTrue(MemoryTuner.isHighMemoryEmulator("org.sudachi.sudachi_emu"))
        assertFalse(MemoryTuner.isHighMemoryEmulator("com.android.chrome"))
    }

    @Test
    fun classifiesComplexEmulatorsRequiringCpuFloor() {
        assertTrue(MemoryTuner.isComplexEmulator("xyz.nethersx2.android"))
        assertTrue(MemoryTuner.isComplexEmulator("xyz.aethersx2.android"))
        assertTrue(MemoryTuner.isComplexEmulator("com.winlator"))
        assertFalse(MemoryTuner.isComplexEmulator("org.yuzu.yuzu_emu"))
    }
}
