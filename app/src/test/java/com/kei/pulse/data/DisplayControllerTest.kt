package com.kei.pulse.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayControllerTest {

    @Test
    fun standard60HzExposes30_60ExactDivisorTargetsOnly() {
        val targets = DisplayController.fpsTargetsForRefreshRate(60f)
        assertEquals(listOf(30, 60), targets)
        assertFalse("40 fps excluded on 60 Hz to prevent judder", targets.contains(40))
        assertFalse("45 fps excluded on 60 Hz to prevent judder", targets.contains(45))
        assertFalse("50 fps excluded as manual target on 60 Hz (handled via AutoTDP cap-lock)", targets.contains(50))
        assertFalse("120 fps excluded on 60 Hz", targets.contains(120))
    }

    @Test
    fun highRefreshExposes30_40_60_120Targets() {
        val targets120 = DisplayController.fpsTargetsForRefreshRate(120f)
        assertEquals(listOf(30, 40, 60, 120), targets120)

        val targets144 = DisplayController.fpsTargetsForRefreshRate(144f)
        assertEquals(listOf(30, 40, 60, 120), targets144)

        val targets115 = DisplayController.fpsTargetsForRefreshRate(115f)
        assertEquals(listOf(30, 40, 60, 120), targets115)
    }

    @Test
    fun cachedRefreshRateDefaultsTo60Hz() {
        DisplayController.cachedRefreshRate = 60f
        assertEquals(listOf(30, 60), DisplayController.getSupportedFpsTargets())

        DisplayController.cachedRefreshRate = 120f
        assertEquals(listOf(30, 40, 60, 120), DisplayController.getSupportedFpsTargets())
    }
}
