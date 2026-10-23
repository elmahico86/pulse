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
    fun scriptFor8GbBaseTunesVfsPressureAndCompactsMemoryWithoutDropCaches() {
        val script = MemoryTuner.buildTuneScript(isBase8Gb = true)
        assertTrue(script.contains("echo 50 > /proc/sys/vm/vfs_cache_pressure"))
        assertTrue(script.contains("echo 1 > /proc/sys/vm/compact_memory"))
        assertFalse(script.contains("swappiness"))
        assertFalse(script.contains("drop_caches"))
    }

    @Test
    fun scriptForProMaxTunesSwappinessOnly() {
        val script = MemoryTuner.buildTuneScript(isBase8Gb = false)
        assertTrue(script.contains("echo 10 > /proc/sys/vm/swappiness"))
        assertFalse(script.contains("vfs_cache_pressure"))
        assertFalse(script.contains("drop_caches"))
    }

    @Test
    fun applyAndRestoreSnapshotsOriginalKernelVmValues() {
        val executedCommands = mutableListOf<String>()
        val tuner = MemoryTuner(
            runCommand = { cmd ->
                executedCommands.add(cmd)
                when {
                    cmd.contains("cat /proc/sys/vm/swappiness") -> "100\n"
                    cmd.contains("cat /proc/sys/vm/vfs_cache_pressure") -> "120\n"
                    else -> ""
                }
            },
        )

        tuner.applyMemoryTuning(isBase8Gb = true)
        assertTrue(executedCommands.any { it == "echo 50 > /proc/sys/vm/vfs_cache_pressure; echo 1 > /proc/sys/vm/compact_memory" })

        tuner.restoreMemoryTuning()
        assertEquals(
            "echo 100 > /proc/sys/vm/swappiness; echo 120 > /proc/sys/vm/vfs_cache_pressure",
            executedCommands.last(),
        )
    }

    @Test
    fun classifiesHighMemoryEmulators() {
        assertTrue(MemoryTuner.isHighMemoryEmulator("com.winlator"))
        assertTrue(MemoryTuner.isHighMemoryEmulator("com.winlator.cmod"))
        assertTrue(MemoryTuner.isHighMemoryEmulator("com.mobox"))
        assertTrue(MemoryTuner.isHighMemoryEmulator("com.termux"))
        assertTrue(MemoryTuner.isHighMemoryEmulator("com.eden.launcher"))
        assertTrue(MemoryTuner.isHighMemoryEmulator("org.yuzu.yuzu_emu"))
        assertTrue(MemoryTuner.isHighMemoryEmulator("org.suyu.suyu_emu"))
        assertTrue(MemoryTuner.isHighMemoryEmulator("org.sudachi.sudachi_emu"))
        assertTrue(MemoryTuner.isHighMemoryEmulator("org.citra.citra_emu.canary"))
        assertTrue(MemoryTuner.isHighMemoryEmulator("org.dolphinemu.dolphinemu"))
        assertTrue(MemoryTuner.isHighMemoryEmulator("xyz.nethersx2.android"))
        // Reject false positives containing substring fragments:
        assertFalse(MemoryTuner.isHighMemoryEmulator("com.android.chrome"))
        assertFalse(MemoryTuner.isHighMemoryEmulator("com.recalcitrante.app"))
        assertFalse(MemoryTuner.isHighMemoryEmulator("com.citrazen.notes"))
    }

    @Test
    fun supportsDynamicRegistrationOfCustomEmulatorPackages() {
        val tuner = MemoryTuner()
        val customApp = "com.custom.myemulator"
        assertFalse(tuner.isHighMemoryEmulator(customApp))
        tuner.registerHighMemoryPackage(customApp)
        assertTrue(tuner.isHighMemoryEmulator(customApp))
    }

    @Test
    fun classifiesComplexEmulatorsRequiringCpuFloor() {
        assertTrue(MemoryTuner.isComplexEmulator("xyz.nethersx2.android"))
        assertTrue(MemoryTuner.isComplexEmulator("xyz.aethersx2.android"))
        assertTrue(MemoryTuner.isComplexEmulator("com.winlator"))
        assertTrue(MemoryTuner.isComplexEmulator("com.winlator.glibc"))
        assertFalse(MemoryTuner.isComplexEmulator("org.yuzu.yuzu_emu"))
        assertFalse(MemoryTuner.isComplexEmulator("com.android.chrome"))
    }

    @Test
    fun isolatedInstanceSupportsDependencyInjectionAndCacheClear() {
        val executedCommands = mutableListOf<String>()
        var mockMeminfo = "MemTotal:        7985408 kB\n"

        val tuner = MemoryTuner(
            runCommand = { cmd ->
                executedCommands.add(cmd)
                when {
                    cmd.contains("cat /proc/sys/vm/swappiness") -> "60"
                    cmd.contains("cat /proc/sys/vm/vfs_cache_pressure") -> "100"
                    else -> null
                }
            },
            memInfoReader = { _ -> mockMeminfo },
        )

        assertTrue("First read detects 8GB Base model", tuner.isBaseModel8Gb())
        assertEquals(7985408L, tuner.readTotalMemKb())

        // Change mock source, verify cached value is returned
        mockMeminfo = "MemTotal:       15728640 kB\n"
        assertEquals("Cached total memory should be returned", 7985408L, tuner.readTotalMemKb())

        // Clear cache and verify updated value is read
        tuner.clearCache()
        assertEquals("Fresh value after clearCache", 15728640L, tuner.readTotalMemKb())
        assertFalse("16GB model is not Base", tuner.isBaseModel8Gb())

        // Verify command execution
        tuner.applyMemoryTuning(isBase8Gb = false)
        tuner.restoreMemoryTuning()
        assertTrue(executedCommands.any { it.contains("echo 10 > /proc/sys/vm/swappiness") })
        assertTrue(executedCommands.last().contains("echo 60 > /proc/sys/vm/swappiness"))
    }
}
