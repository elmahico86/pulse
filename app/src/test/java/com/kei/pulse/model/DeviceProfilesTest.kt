package com.kei.pulse.model

import com.kei.pulse.data.AutoTuneController
import com.kei.pulse.data.FanController
import com.kei.pulse.root.PerformanceCommandBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins every per-device invariant row AND asserts the legacy consumers agree with the table — so a device
 * fact can never again live (and silently diverge) in two places. The bug class: an assumption true on the
 * Odin, false on the Thor/RP6, baked into imperative code.
 */
class DeviceProfilesTest {

    @Test
    fun `soc resolution maps the known devices and falls back conservatively`() {
        assertEquals(DeviceProfiles.ODIN3, DeviceProfiles.forSoc("CQ8725S"))
        assertEquals(DeviceProfiles.ODIN3, DeviceProfiles.forSoc(" cq8725s ")) // trims + case-insensitive
        assertEquals(DeviceProfiles.ODIN2, DeviceProfiles.forSoc("SM8550"))
        assertEquals(DeviceProfiles.ODIN2, DeviceProfiles.forSoc("SM8550-AB"))
        assertEquals(DeviceProfiles.ODIN2, DeviceProfiles.forSoc("kalama"))
        assertEquals(DeviceProfiles.SD8GEN2, DeviceProfiles.forSoc("QCS8550"))
        assertEquals(DeviceProfiles.UNKNOWN, DeviceProfiles.forSoc(null))
        assertEquals(DeviceProfiles.UNKNOWN, DeviceProfiles.forSoc("SM8650"))
    }

    @Test
    fun `odin 3 row - floored prime, game-mode cap, no 90hz target, watt tuning on, odin2 tuning off`() {
        val p = DeviceProfiles.ODIN3
        assertTrue(p.primeIsVendorFloored)
        assertTrue(p.honorsGameModeFpsCap)
        assertEquals(listOf(30, 60, 120), p.fpsTargetOptions)
        assertFalse("the Odin panel has no 90 Hz mode — Android floors a 90 cap to 60", 90 in p.fpsTargetOptions)
        assertTrue(p.appliesOdinPowerTuning)
        assertFalse("Odin 3 must not inherit Odin 2 fork-specific tuning", p.appliesOdin2Tuning)
        assertNull("Odin 3 Oryon prime does not use Cortex-X3 2.016 GHz ceiling", p.primeEfficiencyCeilingKHz)
        assertEquals(FanController.SMART, p.fanReleaseMode)
    }

    @Test
    fun `odin 2 row - scaling prime, 2016 mhz efficiency ceiling, odin2 tuning on, portal 120hz support`() {
        val p = DeviceProfiles.ODIN2
        assertFalse(p.primeIsVendorFloored)
        assertFalse(p.honorsGameModeFpsCap)
        assertEquals(listOf(30, 60), p.fpsTargetOptions)
        assertTrue(p.appliesOdinPowerTuning)
        assertTrue(p.appliesOdin2Tuning)
        assertEquals(PerformanceCommandBuilder.CORTEX_X3_MAX_FREQ_KHZ, p.primeEfficiencyCeilingKHz)

        // Odin 2 Base/Pro/Max @ 60 Hz -> [30, 60]; Odin 2 Portal @ 120 Hz -> [30, 40, 60, 120]
        assertEquals(listOf(30, 60), PerAppConfig.fpsTargetsFor("SM8550", panelMaxHz = 60f))
        assertEquals(listOf(30, 40, 60, 120), PerAppConfig.fpsTargetsFor("SM8550", panelMaxHz = 120f))
    }

    @Test
    fun `sd 8 gen 2 row - scaling prime, refresh path with 90hz preserved at 120hz, watt tuning off`() {
        val p = DeviceProfiles.SD8GEN2
        assertFalse("the 8 Gen 2 prime genuinely scales — the Odin watt cap/settle must not apply", p.primeIsVendorFloored)
        assertFalse(p.honorsGameModeFpsCap)
        assertEquals(listOf(60, 90, 120), p.fpsTargetOptions)
        assertEquals(listOf(60, 90, 120), PerAppConfig.fpsTargetsFor("QCS8550", panelMaxHz = 120f))
        assertFalse(p.appliesOdinPowerTuning)
        assertFalse(p.appliesOdin2Tuning)
        assertNull(p.primeEfficiencyCeilingKHz)
        assertEquals(FanController.SMART, p.fanReleaseMode)
    }

    @Test
    fun `unknown device gets conservative defaults`() {
        val p = DeviceProfiles.UNKNOWN
        assertFalse(p.primeIsVendorFloored)
        assertFalse(p.honorsGameModeFpsCap)
        assertFalse(p.appliesOdinPowerTuning)
        assertFalse(p.appliesOdin2Tuning)
        assertNull(p.primeEfficiencyCeilingKHz)
        assertEquals(FanController.SMART, p.fanReleaseMode)
    }

    @Test
    fun `primeBoostLimitFreqKHz uses 2016000 on Odin 2 and second-highest OPP on Odin 3 and Thor`() {
        val x3Prime = CpuPolicyInfo(
            id = 7,
            policyPath = "/p7",
            scalingMaxPath = "/p7/scaling_max_freq",
            currentMaxFreq = 3_187_200,
            selectableMaxFreq = 3_187_200,
            observedMaxFreq = 3_187_200,
            minFreq = 595_200,
            supportedFrequencies = listOf(595_200, 2_016_000, 2_803_200, 3_187_200),
            cpuIds = listOf(7),
        )
        assertEquals(2_016_000, DeviceProfiles.ODIN2.primeBoostLimitFreqKHz(x3Prime))
        assertEquals(2_803_200, DeviceProfiles.SD8GEN2.primeBoostLimitFreqKHz(x3Prime))

        val oryonPrime = x3Prime.copy(
            currentMaxFreq = 4_320_000,
            selectableMaxFreq = 4_320_000,
            observedMaxFreq = 4_320_000,
            supportedFrequencies = listOf(1_000_000, 3_283_200, 4_204_800, 4_320_000),
        )
        assertEquals(4_204_800, DeviceProfiles.ODIN3.primeBoostLimitFreqKHz(oryonPrime))
    }

    // ── Consumers must agree with the table (no second copy of a device fact) ───────────────────────

    @Test
    fun `perappconfig game-mode-cap and fps targets delegate to the table`() {
        for (soc in listOf("CQ8725S", "SM8550", "QCS8550", null, "SM8650")) {
            assertEquals(soc ?: "null", DeviceProfiles.forSoc(soc).honorsGameModeFpsCap, PerAppConfig.isGameModeCapSoc(soc))
            assertEquals(soc ?: "null", DeviceProfiles.forSoc(soc).fpsTargetOptions, PerAppConfig.fpsTargetsFor(soc, panelMaxHz = 60f))
        }
    }

    @Test
    fun `autotune odin power tuning and odin2 tuning delegate to the table`() {
        for (soc in listOf("CQ8725S", "SM8550", "QCS8550", null, "SM8650")) {
            assertEquals(
                soc ?: "null",
                DeviceProfiles.forSoc(soc).appliesOdinPowerTuning,
                AutoTuneController.appliesOdinPowerTuning(soc),
            )
            assertEquals(
                soc ?: "null",
                DeviceProfiles.forSoc(soc).appliesOdin2Tuning,
                AutoTuneController.appliesOdin2Tuning(soc),
            )
        }
    }
}
