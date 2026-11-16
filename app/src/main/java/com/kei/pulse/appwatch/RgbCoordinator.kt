package com.kei.pulse.appwatch

import android.content.Context
import com.kei.pulse.data.RgbController
import com.kei.pulse.data.TelemetrySnapshot
import com.kei.pulse.model.AppSettings
import com.kei.pulse.model.RgbMode

/**
 * Coordinates joystick RGB LED updates (Battery / Heat / Manual modes) and screen-off darkening.
 */
class RgbCoordinator(
    private val rgbController: RgbController,
) {
    constructor(context: Context) : this(RgbController(context.applicationContext))
    private var rgbOn = false

    fun darkenForSleep(settings: AppSettings) {
        if (settings.rgbMode != RgbMode.OFF) {
            rgbController.setColor(0, 0, 0)
        }
    }

    suspend fun updateRgb(settings: AppSettings, telemetryProvider: suspend () -> TelemetrySnapshot) {
        try {
            if (settings.rgbMode == RgbMode.OFF || !rgbController.available()) {
                if (rgbOn) {
                    rgbController.off()
                    rgbOn = false
                }
                return
            }
            when (settings.rgbMode) {
                RgbMode.MANUAL -> rgbController.setManual(
                    settings.rgbManualLeftColor,
                    settings.rgbManualLeftBrightness,
                    settings.rgbManualRightColor,
                    settings.rgbManualRightBrightness,
                )
                RgbMode.BATTERY -> {
                    val pct = telemetryProvider().batteryPercent ?: 100
                    val c = RgbController.batteryColor(pct)
                    rgbController.setColor(c.first, c.second, c.third)
                }
                RgbMode.HEAT -> {
                    val t = telemetryProvider()
                    val c = RgbController.heatColor(maxOf(t.cpuTempC ?: 0, t.gpuTempC ?: 0))
                    rgbController.setColor(c.first, c.second, c.third)
                }
                RgbMode.OFF -> return
            }
            rgbOn = true
        } catch (t: Throwable) {
            android.util.Log.e("PulseRgb", "rgb update failed", t)
        }
    }
}
