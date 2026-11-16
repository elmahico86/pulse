package com.kei.pulse.data

import com.kei.pulse.model.CpuPolicyInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoTuneCapDetectionTest {

    private val policies = listOf(
        CpuPolicyInfo(
            id = 0,
            policyPath = "/p0",
            scalingMaxPath = "/p0/scaling_max_freq",
            currentMaxFreq = 2_000_000,
            selectableMaxFreq = 2_000_000,
            observedMaxFreq = 2_000_000,
            minFreq = 300_000,
            supportedFrequencies = listOf(300_000, 1_000_000, 2_000_000),
            cpuIds = listOf(0, 1, 2),
        ),
        CpuPolicyInfo(
            id = 7, // Prime
            policyPath = "/p7",
            scalingMaxPath = "/p7/scaling_max_freq",
            currentMaxFreq = 3_187_200,
            selectableMaxFreq = 3_187_200,
            observedMaxFreq = 3_187_200,
            minFreq = 595_200,
            supportedFrequencies = listOf(595_200, 2_016_000, 3_187_200),
            cpuIds = listOf(7),
        ),
        CpuPolicyInfo(
            id = CpuPolicyInfo.GPU_POLICY_ID,
            policyPath = "/gpu",
            scalingMaxPath = "/gpu/max_pwrlevel",
            currentMaxFreq = 680_000,
            selectableMaxFreq = 680_000,
            observedMaxFreq = 680_000,
            minFreq = 220_000,
            supportedFrequencies = listOf(220_000, 295_000, 384_000, 460_000, 520_000, 680_000),
            cpuIds = emptyList(),
        ),
    )

    private fun newController(target: Int) = AutoTuneController(
        writeCaps = { _, _ -> },
        releaseCaps = { _ -> },
        setCoresOnline = { _, _ -> },
    ).apply {
        targetFps = target
        wattCapAndSettleEnabled = false
    }

    private fun AutoTuneController.feed(
        fps: Float?,
        cpuBusy: Int? = null,
        gpuBusy: Int? = null,
        cpuPeak: Int? = null,
    ) = step(
        policies = policies,
        fps = fps,
        jankFrames = 0,
        drawW = null,
        cpuTempC = 50,
        gpuTempC = 50,
        cpuBusyPercent = cpuBusy,
        gpuBusyPercent = gpuBusy,
        cpuPeakPercent = cpuPeak,
        cpuCorePeakPercent = cpuPeak,
        worstFrameMs = null,
    )

    @Test
    fun locks50FpsPalEngineCapAfterPositiveStepAnd2SecondsStability() {
        val c = newController(60)
        // Step 1: Reach 60 FPS initially
        repeat(5) { c.feed(60f) }
        assertEquals(60, c.effectiveTargetFps)
        assertFalse(c.isEngineCapDetected)

        // Drop to 49.9 FPS (PAL range 49.6..50.4). First tick with bottleneck triggers RAISE
        val d1 = c.feed(49.9f, gpuBusy = 90)
        assertEquals(AutoTuneController.Action.RAISE, d1.action)

        // Now game stays in PAL cap range (49.9 FPS) for 4 ticks (> 2s at 500ms cadence)
        repeat(AutoTuneController.CAP_LOCK_MIN_TICKS) {
            c.feed(50.0f)
        }

        assertTrue("Engine cap lock should be detected", c.isEngineCapDetected)
        assertEquals("Effective target should lock to 50 FPS", 50, c.effectiveTargetFps)
    }

    @Test
    fun locks30FpsEngineCapAfterPositiveStepAnd2SecondsStability() {
        val c = newController(60)
        repeat(5) { c.feed(60f) }

        // Drop to 30.0 FPS with bottleneck triggers RAISE
        c.feed(30.0f, gpuBusy = 90)

        // Stably stays at 30 FPS for >= 4 ticks
        repeat(AutoTuneController.CAP_LOCK_MIN_TICKS) {
            c.feed(30.0f)
        }

        assertTrue("30 FPS Engine cap lock should be detected", c.isEngineCapDetected)
        assertEquals("Effective target should lock to 30 FPS", 30, c.effectiveTargetFps)
    }

    @Test
    fun fastUncapBreaksPalCapLockWhenFramerateExceeds51_5Fps() {
        val c = newController(60)
        repeat(5) { c.feed(60f) }
        c.feed(49.9f, gpuBusy = 90)
        repeat(AutoTuneController.CAP_LOCK_MIN_TICKS) { c.feed(50.0f) }
        assertTrue(c.isEngineCapDetected)
        assertEquals(50, c.effectiveTargetFps)

        // Game switches scene / PAL->NTSC and framerate exceeds 51.5 FPS
        c.feed(55.0f)
        assertFalse("Cap lock must break immediately when fps > 51.5", c.isEngineCapDetected)
        assertEquals("Target restored to configured 60 FPS", 60, c.effectiveTargetFps)
    }

    @Test
    fun fastUncapBreaks30FpsCapLockWhenFramerateExceeds31_5Fps() {
        val c = newController(60)
        repeat(5) { c.feed(60f) }
        c.feed(30.0f, gpuBusy = 90)
        repeat(AutoTuneController.CAP_LOCK_MIN_TICKS) { c.feed(30.0f) }
        assertTrue(c.isEngineCapDetected)

        // Game uncaps to 60 (exceeds 31.5 FPS)
        c.feed(35.0f)
        assertFalse("Cap lock must break immediately when fps > 31.5", c.isEngineCapDetected)
        assertEquals(60, c.effectiveTargetFps)
    }

    @Test
    fun resetSessionStateIsolatesVolatileState() {
        val c = newController(60)
        repeat(5) { c.feed(60f) }
        c.feed(50.0f, gpuBusy = 90)
        repeat(AutoTuneController.CAP_LOCK_MIN_TICKS) { c.feed(50.0f) }
        assertTrue(c.isEngineCapDetected)

        // Foreground app switch calls resetSessionState()
        c.resetSessionState()
        assertFalse("Volatile state cleared on resetSessionState", c.isEngineCapDetected)
        assertEquals("Effective target restored to 60", 60, c.effectiveTargetFps)
    }

    @Test
    fun antiSpikeIgnoresIsolatedDropUnderTwoCyclesWithoutBottleneck() {
        val c = newController(60)
        // Reach steady 60 target
        repeat(10) { c.feed(60f) }

        // Tick 1 of dip (e.g. shader compile dip to 55 FPS, no hardware bottleneck)
        val drop1 = c.feed(55.0f, cpuBusy = 30, gpuBusy = 30)
        assertEquals("Isolated drop < 2 cycles must be held to absorb JIT/shader spikes", AutoTuneController.Action.HOLD, drop1.action)

        // Tick 2 of sustained dip proceeds to raise
        val drop2 = c.feed(55.0f, cpuBusy = 30, gpuBusy = 30)
        assertEquals("Sustained drop >= 2 cycles must raise", AutoTuneController.Action.RAISE, drop2.action)
    }

    @Test
    fun locksPalCapWhenStartingDirectlyAt50FpsWithMaxClocks() {
        val c = newController(60)
        // Game boots directly into a PAL 50 FPS title with default 100% caps
        repeat(AutoTuneController.CAP_LOCK_MIN_TICKS) {
            c.feed(50.0f)
        }
        assertTrue("Engine cap lock should detect 50 FPS PAL even when starting at max clocks", c.isEngineCapDetected)
        assertEquals(50, c.effectiveTargetFps)
    }

    @Test
    fun vsyncDropTo30UnderGpuSaturationDoesNotLockCap() {
        val c = newController(60)
        repeat(5) { c.feed(60f, gpuBusy = 60) }
        repeat(10) { c.feed(30.0f, gpuBusy = 95) }
        assertFalse("GPU-saturated 30 fps is a bottleneck, not an engine cap", c.isEngineCapDetected)
        assertEquals(60, c.effectiveTargetFps)
    }

    @Test
    fun vsyncDropTo30WithModerateGpuBusyDoesNotLockCap() {
        val c = newController(60)
        repeat(5) { c.feed(60f, gpuBusy = 50) }
        // At 30 FPS (33.3ms frame), gpuBusy = 60% means ~20ms/frame (> 16.7ms budget for 60 FPS),
        // so it is a double-buffered VSync drop, not a true 30 FPS engine cap.
        repeat(10) { c.feed(30.0f, gpuBusy = 60) }
        assertFalse("Double-buffered VSync drop at 60% GPU busy must not lock 30 FPS cap", c.isEngineCapDetected)
        assertEquals(60, c.effectiveTargetFps)
    }

    @Test
    fun trueEngineCap30WithLowBusyStillLocks() {
        val c = newController(60)
        repeat(AutoTuneController.CAP_LOCK_MIN_TICKS) {
            c.feed(30.0f, gpuBusy = 30, cpuPeak = 30)
        }
        assertTrue("True 30 FPS engine cap with low GPU/core busy (< 45%) must lock", c.isEngineCapDetected)
        assertEquals(30, c.effectiveTargetFps)
    }

    @Test
    fun capLockIsClearedOnSustainedRenderGap() {
        val c = newController(60)
        repeat(AutoTuneController.CAP_LOCK_MIN_TICKS) { c.feed(50.0f, gpuBusy = 40) }
        assertTrue(c.isEngineCapDetected)
        // Trim down so there is headroom to raise after the render gap
        repeat(3) { c.feed(50.0f, gpuBusy = 40) }
        repeat(4) { c.step(policies, fps = null, jankFrames = null, drawW = null, cpuTempC = 50, gpuTempC = 50) }
        assertFalse("Sustained render gap (new ROM) must clear cap lock", c.isEngineCapDetected)
        assertEquals(60, c.effectiveTargetFps)
        // Because hadReachedTarget is false after a sustained render gap, the first below-target tick raises immediately
        val afterGap = c.feed(55.0f, cpuBusy = 30, gpuBusy = 30)
        assertEquals("First below-target tick after sustained render gap must not be held by anti-spike", AutoTuneController.Action.RAISE, afterGap.action)
    }

    @Test
    fun capLockIsReprobedAfterTimeoutWithExponentialBackoff() {
        val c = newController(60)
        repeat(AutoTuneController.CAP_LOCK_MIN_TICKS) { c.feed(30.0f, gpuBusy = 30) }
        assertTrue(c.isEngineCapDetected)
        // First lock reprobes after CAP_REPROBE_TICKS (60)
        repeat(AutoTuneController.CAP_REPROBE_TICKS) { c.feed(30.0f, gpuBusy = 30) }
        assertFalse("Cap lock must periodically re-probe to check if cap was temporary", c.isEngineCapDetected)

        // Re-locks on the same persistent 30 FPS content; second lock doubles backoff to 120 ticks
        repeat(AutoTuneController.CAP_LOCK_MIN_TICKS) { c.feed(30.0f, gpuBusy = 30) }
        assertTrue("Re-locks on persistent 30 FPS content", c.isEngineCapDetected)
        repeat(AutoTuneController.CAP_REPROBE_TICKS) { c.feed(30.0f, gpuBusy = 30) }
        assertTrue("Second lock stays active at 60 ticks due to 2x backoff (120 ticks)", c.isEngineCapDetected)
        repeat(AutoTuneController.CAP_REPROBE_TICKS) { c.feed(30.0f, gpuBusy = 30) }
        assertFalse("Second lock reprobes after 120 ticks", c.isEngineCapDetected)
    }

    @Test
    fun primeCeilingKHzBoundsPrimeCapPercentWithoutPhantomRaises() {
        val c = newController(60).apply {
            primeCeilingKHz = 2_016_000 // ~63% of 3_187_200 kHz
        }
        // First step clamps prime to 63%
        c.feed(60f)
        assertEquals(63, c.capFor(7))

        // Trim prime down
        repeat(4) { c.feed(65f) }
        assertTrue(c.capFor(7) < 63)

        // Raise back up via normal probe-climb and stall recovery: must stop at 63%, never exceeding primeCeilingKHz
        repeat(6) { stepIdx -> c.feed(30f + stepIdx * 4f, cpuBusy = 90) }
        assertEquals(63, c.capFor(7))
        repeat(5) { c.feed(10f, cpuBusy = 90) } // stall recovery (raiseAll) also respects primeCeilingKHz
        assertEquals(63, c.capFor(7))
    }
}
