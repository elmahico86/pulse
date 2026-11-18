package com.kei.pulse.appwatch

import com.kei.pulse.AppContainer
import com.kei.pulse.data.AutoTuneController
import com.kei.pulse.data.DisplayController
import com.kei.pulse.data.FanController
import com.kei.pulse.data.FpsReader
import com.kei.pulse.data.FrameLimiter
import com.kei.pulse.data.GovernorController
import com.kei.pulse.data.RefreshRateController
import com.kei.pulse.data.TelemetrySnapshot
import com.kei.pulse.model.AutoTdpBias
import com.kei.pulse.model.CpuPolicyInfo
import com.kei.pulse.model.DeviceProfiles
import com.kei.pulse.model.PerAppConfig
import com.kei.pulse.model.PerAppRestoreState
import com.kei.pulse.model.ProfileStateResolver
import com.kei.pulse.overlay.AutoTdpReadout
import com.kei.pulse.overlay.ClusterReadout
import com.kei.pulse.root.RootSupport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Coordinates the live AutoTDP session lifecycle: regulation knob updates (FPS target, bias, aggressive park,
 * prime boost ceiling, Odin power/GPU gates), session start/stop, per-tick closed-loop stepping, vendor perflock
 * cap re-assertions, and diagnostic logging.
 */
class AutoTdpSessionCoordinator(
    val autoTune: AutoTuneController = AutoTuneController(),
    private val container: AppContainer,
    private val fanController: FanController,
    private val refreshRateController: RefreshRateController,
    private val governorController: GovernorController,
    private val serviceScope: CoroutineScope,
    private val ensurePolicies: suspend () -> List<CpuPolicyInfo>,
    private val onNotice: (toast: String, notification: String) -> Unit,
) {
    var autoTdpPackage: String? = null
        private set

    private var autoTdpTick = 0
    private var autoTdpLogTick = 0

    /** Snapshot of what AutoTDP is doing now (per-cluster caps + clocks, GPU, learning) for the overlay. */
    fun buildAutoReadout(
        policies: List<CpuPolicyInfo>,
        telemetry: TelemetrySnapshot,
    ): AutoTdpReadout {
        val caps = autoTune.caps
        val cpuClusters = policies.filterNot { it.isGpu }
            .sortedByDescending { it.selectableMaxFreq } // prime first
            .map { ClusterReadout(caps[it.id] ?: 100, telemetry.cpuClocksMhz[it.id]) }
        val gpu = policies.firstOrNull { it.isGpu }
        return AutoTdpReadout(
            cpuClusters = cpuClusters,
            gpuCapPercent = gpu?.let { caps[it.id] ?: 100 },
            gpuMhz = telemetry.gpuMhz,
            targetFps = autoTune.targetFps,
            primeParked = autoTune.isPrimeParked,
            learningPercent = autoTune.learnedPercent(),
            learned = autoTune.powerModel.hasSplit(),
        )
    }

    /**
     * Set the live AutoTDP regulation knobs — target FPS / aggressive-park / efficiency-smoothness bias /
     * Odin-only watt cap / Odin 2 GPU clamp / prime boost ceiling — and enforce the frame cap, all from
     * [config] (per-app override, else the global default). Shared by [startAutoTdp] and the live Quick Access
     * edit path so a per-app change to the already-running game takes effect without an alt-tab.
     */
    suspend fun applyAutoTdpRegulation(pkg: String, config: PerAppConfig?) {
        val settings = container.settingsStorage.settings.first()
        val soc = container.repository.socModel()
        val policies = ensurePolicies()
        val allowedTargets = PerAppConfig.fpsTargetsFor(soc, DisplayController.cachedRefreshRate)
        val target = PerAppConfig.snapFpsTarget(
            config?.fpsTarget ?: settings.autoTdpFpsTarget,
            allowedTargets,
        )
        autoTune.targetFps = target
        // Per-app parking / bias override the global default (per-app-first).
        autoTune.aggressivePark = config?.aggressivePark ?: settings.autoTdpAggressivePark
        autoTune.bias = AutoTdpBias.resolve(config?.bias, settings.autoTdpBias)
        // Odin-only watt cap + prime-walled settle. The SD 8 Gen 2 (Thor/RP6) has a scaling prime + different
        // chassis, so it just chases the target there (the thermal ceiling stays as the universal backstop).
        autoTune.wattCapAndSettleEnabled = AutoTuneController.appliesOdinPowerTuning(soc)
        autoTune.odin2GpuClampEnabled = AutoTuneController.appliesOdin2Tuning(soc)
        val prime = policies.filterNot { it.isGpu }.maxByOrNull { it.selectableMaxFreq }
        autoTune.primeCeilingKHz = if (settings.primeCoreBoostLimited && prime != null) {
            DeviceProfiles.forSoc(soc).primeBoostLimitFreqKHz(prime)
        } else {
            null
        }
        // Enforce the target. Use the Game Mode fps cap (panel held at max refresh, 120 Hz, for latency) only
        // when the SoC honors it AND the target evenly divides 120 — 30/40/60/120 cap cleanly. 90 can't be
        // frame-paced at 120 Hz (floors to 60), and the 8 Gen 2 (Thor/RP6) doesn't honor the cap at all; both
        // take the refresh-rate path (the panel rate IS the cap). The clock loop holds [target].
        val maxRefresh = RefreshRateController.supportedRates(DisplayController.cachedRefreshRate).max()
        if (PerAppConfig.useGameModeCap(soc, target, maxRefresh)) {
            refreshRateController.setRate(maxRefresh)
            val applied = FrameLimiter.setCap(pkg, target)
            if (AUTO_DEBUG) {
                android.util.Log.d("PulseAutoTdp", "FRAME-CAP requested=$target applied=[${applied?.trim()}]")
            }
        } else {
            FrameLimiter.clear(pkg)
            refreshRateController.setRate(target)
        }
    }

    /**
     * Begin an AutoTDP session for [pkg]: snapshot the pre-game state (caps + fan + governor) when
     * entering from unbound, reopen the clocks to full as the loop's starting point, and lock the
     * managed controls — **Smart fan** + the **Balanced governor**.
     */
    suspend fun startAutoTdp(pkg: String, config: PerAppConfig?, isFirstBindEntry: Boolean) {
        val policies = ensurePolicies()
        val settings = container.settingsStorage.settings.first()
        if (isFirstBindEntry) {
            val priorGovernor = policies.firstOrNull { !it.isGpu }?.let { governorController.readGovernor(it) }
            container.perAppConfigStorage.persistRestoreState(
                PerAppRestoreState(
                    values = container.repository.readCurrentValues(),
                    appliedDisplayProfileId = ProfileStateResolver.MANUAL_PROFILE_ID,
                    activeTierLabel = settings.activeTierLabel,
                    fanMode = fanController.readMode(),
                    refreshRateHz = refreshRateController.readPeak(),
                    governor = priorGovernor,
                ),
            )
        }
        autoTune.release(policies) // reset state + reopen clocks to full — AutoTDP's starting point
        autoTune.powerModel = container.settingsStorage.loadPowerModel(container.repository.socModel() ?: "")
        // Regulate first so primeCeilingKHz is set before warmStart clamps the saved caps.
        applyAutoTdpRegulation(pkg, config)
        // Warm-start from this app's last converged caps so the loop fine-tunes instead of
        // re-discovering from full clocks every launch (gets quicker the more it's played).
        container.settingsStorage.loadAutoTdpCaps(pkg)?.let { autoTune.warmStart(policies, it) }
        autoTdpPackage = pkg
        autoTdpTick = 0
        if (settings.managedFanMode != FanController.CUSTOM) fanController.setMode(FanController.SMART)
        GovernorController.OPTIONS.firstOrNull { it.label == "Balanced" }
            ?.let { governorController.setGovernor(policies, it) }
        if (config != null && container.perAppConfigStorage.switchNotices.first()) {
            val appName = config.appLabel.takeIf { it.isNotBlank() } ?: pkg
            onNotice("PULSE · $appName: AutoTDP", "$appName: AutoTDP")
        }
    }

    /** End the AutoTDP session, reopening the clocks. The fan/governor/caps are reverted by restoreSnapshot. */
    fun stopAutoTdp(cachedPolicies: List<CpuPolicyInfo>) {
        val pkg = autoTdpPackage ?: return
        FrameLimiter.clear(pkg)
        val converged = autoTune.caps
        if (cachedPolicies.isNotEmpty()) autoTune.release(cachedPolicies)
        val learned = autoTune.powerModel
        serviceScope.launch {
            container.settingsStorage.persistPowerModel(learned)
            if (converged.values.any { it < 100 }) {
                container.settingsStorage.persistAutoTdpCaps(pkg, converged)
            }
        }
        autoTdpPackage = null
        autoTdpTick = 0
        autoTdpLogTick = 0
    }

    /**
     * Advance the AutoTDP loop on each 500ms poll. Passes the live battery draw so the controller
     * can learn the SoC's CPU/GPU power split; the learned model is persisted periodically.
     */
    fun stepAutoTdp(policies: List<CpuPolicyInfo>, telemetry: TelemetrySnapshot, fps: FpsReader.FpsSample?) {
        autoTdpTick++
        val drawW = telemetry.batteryDrawW?.takeIf { telemetry.isDischarging }
        val primePeak = policies.filterNot { it.isGpu }.maxByOrNull { it.selectableMaxFreq }
            ?.cpuIds?.mapNotNull { telemetry.cpuCoreLoadsPercent.getOrNull(it) }?.maxOrNull()
        val decision = autoTune.step(
            policies = policies,
            fps = fps?.fps,
            jankFrames = fps?.jankFrames,
            drawW = drawW,
            cpuTempC = telemetry.cpuTempC,
            gpuTempC = telemetry.gpuTempC,
            cpuBusyPercent = telemetry.cpuLoadPercent,
            gpuBusyPercent = telemetry.gpuBusyPercent,
            cpuPeakPercent = primePeak,
            cpuCorePeakPercent = telemetry.cpuCoreLoadsPercent.maxOrNull(),
            worstFrameMs = fps?.worstFrameTimeMs,
        )
        if (AUTO_DEBUG) logAutoTdp(policies, telemetry, fps, drawW, decision, primePeak)
        if (!autoTune.isPrimeParked) {
            val prime = policies.filterNot { it.isGpu }.maxByOrNull { it.selectableMaxFreq }
            if (prime != null && (autoTune.caps[prime.id] ?: 100) < 100) {
                AutoTuneController.applyCapsToDevice(listOf(prime), autoTune.caps)
            }
        }
        AutoTuneController.applyNonPrimeCpuCaps(policies, autoTune.caps)
        policies.firstOrNull { it.isGpu }?.let { gpu ->
            if ((autoTune.caps[gpu.id] ?: 100) < 100) {
                AutoTuneController.applyCapsToDevice(listOf(gpu), autoTune.caps)
            }
        }
        if (AUTO_DEBUG && autoTdpTick == 20) probePerflockNodes(policies)
        if (autoTdpTick % 40 == 0) {
            val learned = autoTune.powerModel
            serviceScope.launch { container.settingsStorage.persistPowerModel(learned) }
        }
    }

    private fun probePerflockNodes(policies: List<CpuPolicyInfo>) {
        val prime = policies.filterNot { it.isGpu }.maxByOrNull { it.selectableMaxFreq }
        val gpuRoot = policies.firstOrNull { it.isGpu }?.policyPath ?: "/sys/class/kgsl/kgsl-3d0"
        val candidates = listOf(
            "/sys/module/msm_performance/parameters/cpu_min_freq",
            "/sys/module/msm_performance/parameters/cpu_max_freq",
            "/sys/module/cpu_boost/parameters/input_boost_freq",
            "/sys/devices/system/cpu/cpu_boost/parameters/input_boost_freq",
            "/sys/devices/system/cpu/cpu_boost/parameters/input_boost_ms",
            "/proc/sys/kernel/sched_boost",
            "/sys/devices/system/cpu/cpu${prime?.cpuIds?.firstOrNull() ?: 6}/cpufreq/scaling_min_freq",
            "$gpuRoot/devfreq/governor",
            "$gpuRoot/devfreq/min_freq",
            "$gpuRoot/devfreq/max_freq",
            "$gpuRoot/default_pwrlevel",
            "$gpuRoot/thermal_pwrlevel",
            "$gpuRoot/idle_timer",
            "$gpuRoot/force_clk_on",
            "/sys/module/msm_performance/parameters/gpu_min_freq",
            "/sys/module/msm_performance/parameters/gpu_max_freq",
        )
        val dump = candidates.joinToString("\n") { path ->
            val v = RootSupport.runRootCommand("cat $path 2>/dev/null")
                ?.trim()?.replace("\n", " ")
            "  $path = ${if (v.isNullOrBlank()) "(absent)" else v}"
        }
        android.util.Log.d("PulseAutoTdp", "PERFLOCK-PROBE prime=policy${prime?.id} cpus=${prime?.cpuIds}\n$dump")
    }

    private fun logAutoTdp(
        policies: List<CpuPolicyInfo>,
        telemetry: TelemetrySnapshot,
        fps: FpsReader.FpsSample?,
        drawW: Float?,
        decision: AutoTuneController.Decision,
        primePeak: Int?,
    ) {
        if (autoTdpLogTick % 15 == 0) {
            val polStr = policies.joinToString(";") { p ->
                "${p.id}:${p.selectableMaxFreq}:${p.cpuIds.joinToString(",")}"
            }
            android.util.Log.d(
                "PulseAutoTdp",
                "AUTOTDP-SESSION tgt=${autoTune.targetFps} bias=${autoTune.bias} " +
                    "wattCap=${if (autoTune.wattCapAndSettleEnabled) 1 else 0} policies=$polStr",
            )
        }
        val caps = autoTune.caps
        val capsStr = policies.joinToString(",") { "${it.id}:${caps[it.id] ?: 100}" }
        val curStr = policies.filterNot { it.isGpu }
            .joinToString(",") { "${it.id}:${telemetry.cpuClocksMhz[it.id] ?: -1}" }
        val mmStr = if (autoTdpLogTick++ % 10 == 0) {
            fun readMhz(path: String) = RootSupport
                .runRootCommand("cat $path")?.trim()?.toIntOrNull()?.div(1000) ?: -1
            " mn/mx[" + policies.filterNot { it.isGpu }.joinToString(",") { p ->
                "${p.id}:${readMhz("${p.policyPath}/scaling_min_freq")}/${readMhz(p.scalingMaxPath)}"
            } + "]"
        } else {
            ""
        }
        android.util.Log.d(
            "PulseAutoTdp",
            "tgt=${autoTune.targetFps} fps=${fps?.fps?.let { String.format(java.util.Locale.US, "%.1f", it) } ?: "-"} " +
                "jank=${fps?.jankFrames ?: 0} tail=${fps?.worstFrameTimeMs?.let { String.format(java.util.Locale.US, "%.0f", it) } ?: "-"}ms " +
                "act=${decision.action} bn=${autoTune.bottleneckLabel} " +
                "cpuB=${telemetry.cpuLoadPercent ?: -1} cpuPk=${telemetry.cpuCoreLoadsPercent.maxOrNull() ?: -1} " +
                "primePk=${primePeak ?: -1} " +
                "io=${telemetry.cpuIowaitPercent ?: -1} " +
                "gpuB=${telemetry.gpuBusyPercent ?: -1} gpuL=${telemetry.gpuLoadPercent ?: -1} " +
                "capped=${autoTune.stalledDomainCount} " +
                "prk=${if (autoTune.isPrimeParked) 1 else 0} stl=${if (autoTune.isPrimeWalled) 1 else 0} " +
                "draw=${drawW?.let { String.format(java.util.Locale.US, "%.2f", it) } ?: "-"}W " +
                "cT=${telemetry.cpuTempC} gT=${telemetry.gpuTempC} " +
                "caps%[$capsStr] curMHz[$curStr]$mmStr gpu=${telemetry.gpuMhz} " +
                "gcap=${telemetry.gpuCeilingMhz ?: -1}[${telemetry.gpuMaxLevel ?: -1}/${telemetry.gpuMinLevel ?: -1}] " +
                "lrn=${autoTune.learnedPercent()}",
        )
    }

    companion object {
        private val AUTO_DEBUG = com.kei.pulse.BuildConfig.DEBUG
    }
}
