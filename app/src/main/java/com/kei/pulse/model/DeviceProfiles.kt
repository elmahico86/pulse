package com.kei.pulse.model

import com.kei.pulse.data.FanController
import com.kei.pulse.root.PerformanceCommandBuilder

/**
 * Per-device hardware invariants as DATA — the single source for facts that used to live as scattered
 * `ro.soc.model` string checks. Every row is pinned by `DeviceProfilesTest`, and the test also asserts the
 * consumers ([PerAppConfig.fpsTargetsFor], `AutoTuneController.appliesOdinPowerTuning`) agree with the table,
 * so a device fact can't silently drift between call sites. The recurring field-bug class this kills:
 * an assumption that's true on the Odin but false on the Thor/RP6 baked into imperative code.
 */
data class DeviceProfile(
    val name: String,
    /**
     * The `fan_mode` PULSE hands the fan to when RELEASING management (the managed→unmanaged edge).
     * Vendor Smart everywhere today — the adaptive, thermally safe mode the rest of PULSE also restores
     * (game-exit snapshot, Custom-stop, revert-to-stock). NOT a claim about the vendor's boot default
     * (the Thor reportedly boots Sport — unverified; PULSE never touches a fan it wasn't managing).
     */
    val fanReleaseMode: Int,
    /**
     * The prime cluster ignores a lower `scaling_max` mid-game (vendor floor): capping it sheds no heat or
     * power — only parking does, and thermal trims must skip it. True on the Odin's Q8; the SD 8 Gen 2's
     * prime genuinely scales (595→3187 MHz confirmed by log).
     */
    val primeIsVendorFloored: Boolean,
    /** Firmware honors the Game Mode fps cap (`cmd game mode --fps`); others enforce via the panel refresh. */
    val honorsGameModeFpsCap: Boolean,
    /** AutoTDP fps-target options this panel can actually pace (Odin has no 90/40 Hz mode; caps floor). */
    val fpsTargetOptions: List<Int>,
    /** Odin-tuned watt cap + prime-walled settle apply (tight ~13–14 W chassis, vendor-floored prime). */
    val appliesOdinPowerTuning: Boolean,
    /** True only for AYN Odin 2 (`SM8550` / `kalama`) fork-specific hardware tuning (GPU 76% unsaturated cap, VM memory tuning). */
    val appliesOdin2Tuning: Boolean = false,
    /**
     * Optional efficiency ceiling (kHz) for the prime cluster when "Prime boost limit" is enabled
     * (2.016 GHz on Odin 2's Cortex-X3; null on other devices, which drop only the top turbo OPP).
     */
    val primeEfficiencyCeilingKHz: Int? = null,
) {
    /**
     * Resolves the frequency ceiling (kHz) for [prime] when "Prime boost limit" is enabled, used identically
     * by both manual mode (`TunerViewModel`) and AutoTDP (`ForegroundAppMonitorService`):
     * - If [primeEfficiencyCeilingKHz] is defined (Odin 2), snaps to the highest supported OPP <= ceiling.
     * - Otherwise (Odin 3, Thor, RP6), drops the top turbo bin (second-highest OPP).
     */
    fun primeBoostLimitFreqKHz(prime: CpuPolicyInfo): Int {
        val freqs = prime.supportedFrequencies
        if (freqs.isEmpty()) return primeEfficiencyCeilingKHz ?: prime.selectableMaxFreq
        val ceiling = primeEfficiencyCeilingKHz
        return if (ceiling != null) {
            freqs.filter { it <= ceiling }.maxOrNull() ?: freqs.first()
        } else {
            freqs.getOrNull(freqs.size - 2) ?: freqs.last()
        }
    }
}

object DeviceProfiles {

    /** AYN Odin 3 — Dragonwing Q8 (`CQ8725S`), Adreno 830, 60/120 Hz panel. All rows hardware-verified. */
    val ODIN3 = DeviceProfile(
        name = "AYN Odin 3 (Dragonwing Q8)",
        fanReleaseMode = FanController.SMART,
        primeIsVendorFloored = true,
        honorsGameModeFpsCap = true,
        fpsTargetOptions = listOf(30, 60, 120),
        appliesOdinPowerTuning = true,
        appliesOdin2Tuning = false,
        primeEfficiencyCeilingKHz = null,
    )

    /** AYN Odin 2 — Snapdragon 8 Gen 2 (`SM8550` / `SM8550-AB` / `kalama`), Adreno 740, 60 Hz panel (30/60 exact divisors; 120 Hz Portal gets 30/40/60/120). */
    val ODIN2 = DeviceProfile(
        name = "AYN Odin 2 (SD 8 Gen 2)",
        fanReleaseMode = FanController.SMART,
        primeIsVendorFloored = false,
        honorsGameModeFpsCap = false,
        fpsTargetOptions = listOf(30, 60),
        appliesOdinPowerTuning = true,
        appliesOdin2Tuning = true,
        primeEfficiencyCeilingKHz = PerformanceCommandBuilder.CORTEX_X3_MAX_FREQ_KHZ,
    )

    /** AYN Thor + Retroid Pocket 6 — SD 8 Gen 2 (`QCS8550`), Adreno 740, panels do 90 Hz via refresh. */
    val SD8GEN2 = DeviceProfile(
        name = "SD 8 Gen 2 (AYN Thor / Retroid Pocket 6)",
        fanReleaseMode = FanController.SMART,
        primeIsVendorFloored = false,
        honorsGameModeFpsCap = false,
        fpsTargetOptions = listOf(60, 90, 120),
        appliesOdinPowerTuning = false,
        appliesOdin2Tuning = false,
        primeEfficiencyCeilingKHz = null,
    )

    /** Unknown hardware: conservative — Smart release, no watt cap/settle, refresh-path fps targets. */
    val UNKNOWN = DeviceProfile(
        name = "Unknown device",
        fanReleaseMode = FanController.SMART,
        primeIsVendorFloored = false,
        honorsGameModeFpsCap = false,
        fpsTargetOptions = listOf(60, 90, 120),
        appliesOdinPowerTuning = false,
        appliesOdin2Tuning = false,
        primeEfficiencyCeilingKHz = null,
    )

    /** Resolve by `ro.soc.model` (normalized by [com.kei.pulse.data.SocDetector]); null/unknown ⇒ [UNKNOWN]. */
    fun forSoc(socModel: String?): DeviceProfile = when (socModel?.trim()?.uppercase()) {
        "CQ8725S" -> ODIN3
        "SM8550", "SM8550-AB", "KALAMA", "ODIN2" -> ODIN2
        "QCS8550" -> SD8GEN2
        else -> UNKNOWN
    }
}
