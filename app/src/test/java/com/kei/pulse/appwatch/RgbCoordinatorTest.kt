package com.kei.pulse.appwatch

import com.kei.pulse.data.RgbController
import com.kei.pulse.data.TelemetrySnapshot
import com.kei.pulse.model.AppSettings
import com.kei.pulse.model.RgbMode
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RgbCoordinatorTest {

    private class FakeRgbController(var isAvailable: Boolean = true) : RgbController(null) {
        var lastColor: Triple<Int, Int, Int>? = null
        var lastManual: Quad? = null
        var offCalled = false

        data class Quad(val lc: Int, val lb: Float, val rc: Int, val rb: Float)

        override fun available(): Boolean = isAvailable

        override fun setColor(r: Int, g: Int, b: Int) {
            lastColor = Triple(r, g, b)
        }

        override fun setManual(leftColor: Int, leftBrightness: Float, rightColor: Int, rightBrightness: Float) {
            lastManual = Quad(leftColor, leftBrightness, rightColor, rightBrightness)
        }

        override fun off() {
            offCalled = true
        }
    }

    @Test
    fun drivesManualBatteryHeatAndTurnsOffWhenSwitchedToOff() = runTest {
        val fake = FakeRgbController(isAvailable = true)
        val coordinator = RgbCoordinator(fake)

        // Manual mode
        val manualSettings = AppSettings(
            rgbMode = RgbMode.MANUAL,
            rgbManualLeftColor = 0xFF112233.toInt(),
            rgbManualLeftBrightness = 0.8f,
            rgbManualRightColor = 0xFF445566.toInt(),
            rgbManualRightBrightness = 0.6f,
        )
        coordinator.updateRgb(manualSettings) { TelemetrySnapshot() }
        assertEquals(FakeRgbController.Quad(0xFF112233.toInt(), 0.8f, 0xFF445566.toInt(), 0.6f), fake.lastManual)

        // Battery mode at 100% -> green (0, 255, 0)
        coordinator.updateRgb(AppSettings(rgbMode = RgbMode.BATTERY)) {
            TelemetrySnapshot(batteryPercent = 100)
        }
        assertEquals(Triple(0, 255, 0), fake.lastColor)

        // Heat mode at 30°C -> cool blue (0, 80, 255)
        coordinator.updateRgb(AppSettings(rgbMode = RgbMode.HEAT)) {
            TelemetrySnapshot(cpuTempC = 30, gpuTempC = 28)
        }
        assertEquals(Triple(0, 80, 255), fake.lastColor)

        // Switching to OFF calls off() once
        assertFalse(fake.offCalled)
        coordinator.updateRgb(AppSettings(rgbMode = RgbMode.OFF)) { TelemetrySnapshot() }
        assertTrue(fake.offCalled)
    }

    @Test
    fun darkenForSleepSetsBlackOnlyWhenModeIsNotOff() {
        val fake = FakeRgbController(isAvailable = true)
        val coordinator = RgbCoordinator(fake)

        coordinator.darkenForSleep(AppSettings(rgbMode = RgbMode.OFF))
        assertEquals(null, fake.lastColor)

        coordinator.darkenForSleep(AppSettings(rgbMode = RgbMode.BATTERY))
        assertEquals(Triple(0, 0, 0), fake.lastColor)
    }
}
