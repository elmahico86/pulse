package com.kei.pulse.appwatch

import com.kei.pulse.data.AutoTuneController
import com.kei.pulse.data.CpuFloorController
import com.kei.pulse.data.MemoryTuner
import com.kei.pulse.model.CpuPolicyInfo

/**
 * Coordinates RAM kernel parameter tuning (`swappiness`, `vfs_cache_pressure`, `compact_memory`)
 * and the 40% CPU floor for complex emulators (NetherSX2, AetherSX2, Winlator) on Odin hardware.
 */
class MemoryTuningCoordinator(
    private val memoryTuner: MemoryTuner,
    private val cpuFloorController: CpuFloorController = CpuFloorController(),
    private val socModelProvider: () -> String?,
    private val policiesProvider: suspend () -> List<CpuPolicyInfo>,
) {
    var memoryTunedForEmulator: Boolean = false
        private set

    var complexEmulatorFloorApplied: Boolean = false
        private set

    suspend fun onAppEnter(foreground: String) {
        onAppExit()
        if (!AutoTuneController.appliesOdinPowerTuning(socModelProvider())) return

        if (memoryTuner.isHighMemoryEmulator(foreground)) {
            val isBase8Gb = memoryTuner.isBaseModel8Gb()
            memoryTuner.applyMemoryTuning(isBase8Gb)
            memoryTunedForEmulator = true
        }
        if (memoryTuner.isComplexEmulator(foreground)) {
            cpuFloorController.setFloor(policiesProvider(), COMPLEX_EMULATOR_CPU_FLOOR_PERCENT)
            complexEmulatorFloorApplied = true
        }
    }

    suspend fun onAppExit() {
        if (memoryTunedForEmulator) {
            memoryTuner.restoreMemoryTuning()
            memoryTunedForEmulator = false
        }
        if (complexEmulatorFloorApplied) {
            cpuFloorController.setFloor(policiesProvider(), 0)
            complexEmulatorFloorApplied = false
        }
    }

    fun onDestroyAsync(cachedPolicies: List<CpuPolicyInfo>) {
        if (memoryTunedForEmulator) {
            Thread { runCatching { memoryTuner.restoreMemoryTuning() } }.start()
            memoryTunedForEmulator = false
        }
        if (complexEmulatorFloorApplied && cachedPolicies.isNotEmpty()) {
            Thread { runCatching { cpuFloorController.setFloor(cachedPolicies, 0) } }.start()
            complexEmulatorFloorApplied = false
        }
    }

    companion object {
        const val COMPLEX_EMULATOR_CPU_FLOOR_PERCENT = 40
    }
}
