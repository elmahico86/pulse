package com.kei.pulse.appwatch

import android.os.SystemClock
import android.util.Log
import com.kei.pulse.data.AutoTuneController
import com.kei.pulse.data.FanController
import com.kei.pulse.data.FanCurveController
import com.kei.pulse.data.TelemetrySnapshot
import com.kei.pulse.model.AppSettings
import com.kei.pulse.model.CustomFanGate
import com.kei.pulse.model.CustomFanState
import com.kei.pulse.model.DeviceProfiles
import com.kei.pulse.model.FanAction
import com.kei.pulse.model.FanArbiter
import com.kei.pulse.model.FanCurve
import com.kei.pulse.model.FanTempController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Coordinator for fan management: encapsulates vendor mode tracking, custom curve PI control,
 * idle-on-smart gating, and the fast duty re-assert loop.
 *
 * Separates device-level fan hardware steering from ForegroundAppMonitorService's orchestration loop.
 */
class FanSessionCoordinator(
    private val fanController: FanController,
    private val fanCurveController: FanCurveController = FanCurveController(),
    private val fanTempController: FanTempController = FanTempController(),
    private val socModelProvider: () -> String?,
    private val showToast: (String) -> Unit = {},
    private val isSwitchNoticesEnabled: suspend () -> Boolean = { false },
) {
    companion object {
        const val FAN_RECHECK_MS = 120L
        const val FAN_SLEW_MS = 300L
        const val POLL_INTERVAL_MS = 500L
    }

    var customFanRunning: Boolean = false
        private set

    var lastManagedFan: Int? = null
        private set

    var fanReleasedToVendor: Boolean = false

    private var customFanGate = CustomFanState()
    private var smoothedFanTempC: Float? = null
    private var fanOverrideNotified = false
    private var lastFanDecisionLog: String? = null
    private var lastDriftLogMs = 0L
    private var fanLoopJob: Job? = null
    private var customFanSupportedCache: Boolean? = null

    fun fanLog(msg: String) {
        if (msg != lastFanDecisionLog) {
            lastFanDecisionLog = msg
            Log.d("PulseFan", msg)
        }
    }

    suspend fun isCustomFanSupported(): Boolean {
        customFanSupportedCache?.let { return it }
        val ok = FanController.customFanAvailable()
        if (ok) {
            fanCurveController.period =
                FanCurveController.readPeriodFromDevice() ?: FanCurveController.DEFAULT_PERIOD
        }
        customFanSupportedCache = ok
        return ok
    }

    suspend fun runCustomFan(
        settings: AppSettings,
        telemetry: TelemetrySnapshot,
        autoTdpActive: Boolean,
        autoTuneThermalCeilingC: Int?,
        serviceScope: CoroutineScope,
    ): Boolean {
        if (!isCustomFanSupported()) return false
        fanCurveController.slewPerSecond = settings.fanResponseStep
        val rawTemp = maxOf(telemetry.cpuTempC ?: 0, telemetry.gpuTempC ?: 0)
        val sm = smoothedFanTempC?.let { it * 0.6f + rawTemp * 0.4f } ?: rawTemp.toFloat()
        smoothedFanTempC = sm

        val effectiveCurve = settings.fanCurve.shiftedBy(settings.fanBias)
        val targetPercent: Int = if (settings.fanSmartEnabled) {
            val targetC = if (autoTdpActive && autoTuneThermalCeilingC != null) {
                AutoTuneController.autoTdpFanTargetC(settings.fanTargetTempC, autoTuneThermalCeilingC)
            } else {
                settings.fanTargetTempC
            }
            fanTempController.update(sm.roundToInt(), targetC, POLL_INTERVAL_MS / 1000.0)
        } else {
            effectiveCurve.percentFor(sm.roundToInt())
        }

        if (!autoTdpActive) {
            customFanGate = CustomFanGate.next(customFanGate, sm.roundToInt(), targetPercent, FanCurve.MIN_PERCENT)
            if (!customFanGate.active) {
                if (customFanRunning) {
                    stopCustomFan(restoreVendor = true, serviceScope = serviceScope)
                } else if (fanController.readMode() != FanController.SMART) {
                    serviceScope.launch(Dispatchers.IO) { fanController.setMode(FanController.SMART) }
                }
                lastManagedFan = FanController.SMART
                fanLog("CUSTOM idle → vendor Smart (target=$targetPercent floor=${FanCurve.MIN_PERCENT} temp=${sm.roundToInt()} idle=${customFanGate.idleTicks})")
                return true
            }
        }

        val intendedDuty = FanCurve.percentToDuty(fanCurveController.appliedPercent, fanCurveController.period)
        fanController.ensureManualMode(intendedDuty)
        if (settings.fanSmartEnabled) {
            fanCurveController.setTargetPercent(targetPercent)
        } else {
            fanCurveController.curve = effectiveCurve
            fanCurveController.setTarget(sm.roundToInt())
        }
        customFanRunning = true
        ensureFanReassertLoop(serviceScope)
        lastManagedFan = FanController.CUSTOM
        fanLog("CUSTOM fan running (autoTdp=$autoTdpActive smart=${settings.fanSmartEnabled} temp=${sm.roundToInt()} applied=${fanCurveController.appliedPercent}% target=$targetPercent)")
        return true
    }

    suspend fun reassertManagedFan(
        settings: AppSettings,
        autoTdpActive: Boolean,
        boundFanMode: Int?,
        telemetry: TelemetrySnapshot,
        autoTuneThermalCeilingC: Int?,
        serviceScope: CoroutineScope,
    ) {
        if (FanCurveController.externalControlActive) return
        if (settings.managedFanMode != null) fanReleasedToVendor = false

        val action = FanArbiter.decide(
            autoTdpActive = autoTdpActive,
            boundFanMode = boundFanMode,
            managedFanMode = settings.managedFanMode,
            customFanSupported = isCustomFanSupported(),
            releaseLatched = fanReleasedToVendor,
            releaseMode = DeviceProfiles.forSoc(socModelProvider() ?: "").fanReleaseMode,
            readLiveMode = { fanController.readMode() },
        )
        fanLog("arbiter=$action auto=$autoTdpActive bound=$boundFanMode managed=${settings.managedFanMode} latched=$fanReleasedToVendor")
        when (action) {
            is FanAction.RunCustomLoop -> {
                if (!runCustomFan(settings, telemetry, autoTdpActive, autoTuneThermalCeilingC, serviceScope)) {
                    stopCustomFan(serviceScope = serviceScope)
                    fanController.setMode(FanController.SMART)
                }
            }
            is FanAction.SetVendorMode -> {
                stopCustomFan(serviceScope = serviceScope)
                val isInitialTransition = action.mode != lastManagedFan
                if (isInitialTransition) {
                    lastManagedFan = action.mode
                    fanOverrideNotified = false
                }
                Log.d("PulseFan", "fan_mode set/re-applied, want=${action.mode} initial=$isInitialTransition")
                fanController.setMode(action.mode)
                if (!isInitialTransition && !fanOverrideNotified && isSwitchNoticesEnabled()) {
                    fanOverrideNotified = true
                    showToast("PULSE · system Fan tile changed the fan — re-applied ${FanController.labelFor(action.mode)}")
                }
            }
            is FanAction.ReleaseToVendor -> {
                stopCustomFan(serviceScope = serviceScope)
                lastManagedFan = null
                fanReleasedToVendor = true
                Log.d("PulseFan", "release edge — normalizing fan to ${FanController.labelFor(action.mode)}")
                fanController.setMode(action.mode)
            }
            FanAction.None -> {
                if (!autoTdpActive && boundFanMode == null && settings.managedFanMode == null) {
                    stopCustomFan(restoreVendor = true, serviceScope = serviceScope)
                    lastManagedFan = null
                    fanReleasedToVendor = true
                } else {
                    stopCustomFan(serviceScope = serviceScope)
                }
            }
        }
    }

    fun stopCustomFan(restoreVendor: Boolean = false, serviceScope: CoroutineScope? = null) {
        customFanGate = CustomFanState()
        if (customFanRunning) {
            customFanRunning = false
            fanLoopJob?.cancel()
            fanLoopJob = null
            fanCurveController.reset()
            fanTempController.reset()
            smoothedFanTempC = null
            if (restoreVendor && serviceScope != null) {
                serviceScope.launch(Dispatchers.IO) { fanController.setMode(FanController.SMART) }
            }
        }
    }

    fun ensureFanReassertLoop(serviceScope: CoroutineScope) {
        if (fanLoopJob?.isActive == true) return
        fanLoopJob = serviceScope.launch {
            var sinceSlewMs = 0L
            while (customFanRunning) {
                try {
                    if (!FanCurveController.externalControlActive) {
                        val live = FanCurveController.readDutyFromDevice()
                        if (fanCurveController.reconcileActualDuty(live)) {
                            fanCurveController.reassertCurrentDuty()
                            val now = SystemClock.elapsedRealtime()
                            if (now - lastDriftLogMs > 800) {
                                lastDriftLogMs = now
                                Log.d("PulseFan", "fast-loop drift: node=$live fan_mode=${fanController.readMode()} re-pinned=${fanCurveController.appliedPercent}%")
                            }
                        }
                        sinceSlewMs += FAN_RECHECK_MS
                        if (sinceSlewMs >= FAN_SLEW_MS) {
                            fanCurveController.slew(sinceSlewMs)
                            sinceSlewMs = 0L
                        }
                    }
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    Log.e("PulseFan", "fan reassert loop iteration failed", t)
                }
                delay(FAN_RECHECK_MS)
            }
        }
    }

    fun resetState() {
        stopCustomFan()
        lastManagedFan = null
        fanReleasedToVendor = false
        fanOverrideNotified = false
        smoothedFanTempC = null
    }
}
