package com.kei.pulse.appwatch

import com.kei.pulse.data.AutoTuneController
import com.kei.pulse.data.CpuFloorController
import com.kei.pulse.data.MemoryTuner
import com.kei.pulse.model.CpuPolicyInfo

/**
 * Coordinates RAM kernel parameter tuning (`swappiness`, `vfs_cache_pressure`, `compact_memory`)
 * and the 40% CPU floor for complex emulators (NetherSX2, AetherSX2, Winlator) on AYN Odin 2 hardware.
 * Persists the pre-emulator kernel VM snapshot to DataStore so a process crash or force-stop mid-game
 * can still restore the original values on the next service startup.
 */
class MemoryTuningCoordinator(
    private val memoryTuner: MemoryTuner,
    private val cpuFloorController: CpuFloorController = CpuFloorController(),
    private val socModelProvider: () -> String?,
    private val policiesProvider: suspend () -> List<CpuPolicyInfo>,
    private val persistVmSnapshot: suspend (Int?, Int?) -> Unit = { _, _ -> },
    private val loadVmSnapshot: suspend () -> Pair<Int?, Int?> = { null to null },
    private val setCpuFloor: (List<CpuPolicyInfo>, Int) -> Boolean = { policies, pct ->
        cpuFloorController.setFloor(policies, pct)
    },
) {
    var memoryTunedForEmulator: Boolean = false
        private set

    var complexEmulatorFloorApplied: Boolean = false
        private set

    /**
     * Startup safety net: if the process died while an emulator session had tuned `/proc/sys/vm/`,
     * restore the persisted snapshot and clear it from storage.
     */
    suspend fun recoverIfNeeded() {
        val (savedSwap, savedVfs) = loadVmSnapshot()
        if (savedSwap != null || savedVfs != null) {
            memoryTuner.seedSnapshot(savedSwap, savedVfs)
            memoryTuner.restoreMemoryTuning()
            persistVmSnapshot(null, null)
            memoryTunedForEmulator = false
        }
    }

    suspend fun onAppEnter(foreground: String) {
        onAppExit()
        if (!AutoTuneController.appliesOdin2Tuning(socModelProvider())) return

        if (memoryTuner.isHighMemoryEmulator(foreground)) {
            val isBase8Gb = memoryTuner.isBaseModel8Gb()
            memoryTuner.applyMemoryTuning(isBase8Gb)
            val (swap, vfs) = memoryTuner.currentSnapshot()
            persistVmSnapshot(swap, vfs)
            memoryTunedForEmulator = true
        }
        if (memoryTuner.isComplexEmulator(foreground)) {
            setCpuFloor(policiesProvider(), COMPLEX_EMULATOR_CPU_FLOOR_PERCENT)
            complexEmulatorFloorApplied = true
        }
    }

    suspend fun onAppExit() {
        if (memoryTunedForEmulator) {
            memoryTuner.restoreMemoryTuning()
            persistVmSnapshot(null, null)
            memoryTunedForEmulator = false
        }
        if (complexEmulatorFloorApplied) {
            setCpuFloor(policiesProvider(), 0)
            complexEmulatorFloorApplied = false
        }
    }

    fun onDestroyAsync(cachedPolicies: List<CpuPolicyInfo>) {
        if (memoryTunedForEmulator) {
            Thread { runCatching { memoryTuner.restoreMemoryTuning() } }.start()
            memoryTunedForEmulator = false
        }
        if (complexEmulatorFloorApplied && cachedPolicies.isNotEmpty()) {
            Thread { runCatching { setCpuFloor(cachedPolicies, 0) } }.start()
            complexEmulatorFloorApplied = false
        }
    }

    companion object {
        const val COMPLEX_EMULATOR_CPU_FLOOR_PERCENT = 40
    }
}
