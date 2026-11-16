package com.kei.pulse.appwatch

import com.kei.pulse.data.MemoryTuner
import com.kei.pulse.model.CpuPolicyInfo
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryTuningCoordinatorTest {

    private val policies = listOf(
        CpuPolicyInfo(
            id = 0,
            policyPath = "/p0",
            scalingMaxPath = "/p0/scaling_max_freq",
            currentMaxFreq = 2_016_000,
            selectableMaxFreq = 2_016_000,
            observedMaxFreq = 2_016_000,
            minFreq = 300_000,
            supportedFrequencies = listOf(300_000, 2_016_000),
            cpuIds = listOf(0, 1, 2),
        ),
    )

    @Test
    fun gatesTuningToOdin2OnlyAndIgnoresOdin3AndThor() = runTest {
        val commands = mutableListOf<String>()
        val floorCalls = mutableListOf<Int>()
        var currentSoc: String? = "CQ8725S" // Odin 3

        val tuner = MemoryTuner(
            runCommand = { cmd ->
                commands.add(cmd)
                "60"
            },
            memInfoReader = { "MemTotal: 7985408 kB\n" },
        )
        val coordinator = MemoryTuningCoordinator(
            memoryTuner = tuner,
            socModelProvider = { currentSoc },
            policiesProvider = { policies },
            setCpuFloor = { _, pct -> floorCalls.add(pct); true },
        )

        coordinator.onAppEnter("com.winlator")
        assertFalse("Odin 3 must not run Odin 2 VM tuning", coordinator.memoryTunedForEmulator)
        assertFalse("Odin 3 must not apply Odin 2 complex emulator floor", coordinator.complexEmulatorFloorApplied)
        assertTrue(commands.isEmpty())
        assertTrue(floorCalls.isEmpty())

        currentSoc = "QCS8550" // Thor / RP6
        coordinator.onAppEnter("xyz.nethersx2.android")
        assertFalse(coordinator.memoryTunedForEmulator)
        assertFalse(coordinator.complexEmulatorFloorApplied)
    }

    @Test
    fun appliesAndRestoresVmTuningAndCpuFloorAndPersistsCrashSnapshotOnOdin2() = runTest {
        val commands = mutableListOf<String>()
        val floorCalls = mutableListOf<Int>()
        var persistedSnapshot: Pair<Int?, Int?> = null to null

        val tuner = MemoryTuner(
            runCommand = { cmd ->
                commands.add(cmd)
                when {
                    cmd.contains("cat /proc/sys/vm/swappiness") -> "60"
                    cmd.contains("cat /proc/sys/vm/vfs_cache_pressure") -> "100"
                    else -> ""
                }
            },
            memInfoReader = { "MemTotal: 7985408 kB\n" },
        )
        val coordinator = MemoryTuningCoordinator(
            memoryTuner = tuner,
            socModelProvider = { "SM8550" },
            policiesProvider = { policies },
            persistVmSnapshot = { swap, vfs -> persistedSnapshot = swap to vfs },
            loadVmSnapshot = { persistedSnapshot },
            setCpuFloor = { _, pct -> floorCalls.add(pct); true },
        )

        // Enter complex + high-memory emulator (Winlator)
        coordinator.onAppEnter("com.winlator")
        assertTrue(coordinator.memoryTunedForEmulator)
        assertTrue(coordinator.complexEmulatorFloorApplied)
        assertEquals(60 to 100, persistedSnapshot)
        assertEquals(listOf(40), floorCalls)
        assertTrue(commands.any { it.contains("echo 50 > /proc/sys/vm/vfs_cache_pressure; echo 1 > /proc/sys/vm/compact_memory") })

        // Exit emulator -> restores VM values, clears persisted snapshot, resets CPU floor to 0
        coordinator.onAppExit()
        assertFalse(coordinator.memoryTunedForEmulator)
        assertFalse(coordinator.complexEmulatorFloorApplied)
        assertEquals(null to null, persistedSnapshot)
        assertEquals(listOf(40, 0), floorCalls)
        assertEquals("echo 60 > /proc/sys/vm/swappiness; echo 100 > /proc/sys/vm/vfs_cache_pressure", commands.last())
    }

    @Test
    fun recoverIfNeededRestoresSurvivingCrashSnapshotOnStartup() = runTest {
        val commands = mutableListOf<String>()
        var persistedSnapshot: Pair<Int?, Int?> = 85 to 110

        val tuner = MemoryTuner(runCommand = { cmd -> commands.add(cmd); "" })
        val coordinator = MemoryTuningCoordinator(
            memoryTuner = tuner,
            socModelProvider = { "SM8550" },
            policiesProvider = { policies },
            persistVmSnapshot = { swap, vfs -> persistedSnapshot = swap to vfs },
            loadVmSnapshot = { persistedSnapshot },
        )

        coordinator.recoverIfNeeded()
        assertEquals("echo 85 > /proc/sys/vm/swappiness; echo 110 > /proc/sys/vm/vfs_cache_pressure", commands.single())
        assertEquals(null to null, persistedSnapshot)
    }
}
