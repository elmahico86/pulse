package com.kei.pulse.root

import com.kei.pulse.model.CpuPolicyInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PerformanceCommandBuilderOdin2Test {

    private val builder = PerformanceCommandBuilder()

    private val sm8550Policies = listOf(
        CpuPolicyInfo(
            id = 0,
            policyPath = "/sys/devices/system/cpu/cpufreq/policy0",
            scalingMaxPath = "/sys/devices/system/cpu/cpufreq/policy0/scaling_max_freq",
            currentMaxFreq = 2_016_000,
            selectableMaxFreq = 2_016_000,
            observedMaxFreq = 2_016_000,
            minFreq = 300_000,
            supportedFrequencies = listOf(300_000, 1_000_000, 2_016_000),
            cpuIds = listOf(0, 1, 2),
        ),
        CpuPolicyInfo(
            id = 3,
            policyPath = "/sys/devices/system/cpu/cpufreq/policy3",
            scalingMaxPath = "/sys/devices/system/cpu/cpufreq/policy3/scaling_max_freq",
            currentMaxFreq = 2_803_200,
            selectableMaxFreq = 2_803_200,
            observedMaxFreq = 2_803_200,
            minFreq = 400_000,
            supportedFrequencies = listOf(400_000, 1_500_000, 2_803_200),
            cpuIds = listOf(3, 4),
        ),
        CpuPolicyInfo(
            id = 5,
            policyPath = "/sys/devices/system/cpu/cpufreq/policy5",
            scalingMaxPath = "/sys/devices/system/cpu/cpufreq/policy5/scaling_max_freq",
            currentMaxFreq = 2_803_200,
            selectableMaxFreq = 2_803_200,
            observedMaxFreq = 2_803_200,
            minFreq = 400_000,
            supportedFrequencies = listOf(400_000, 1_500_000, 2_803_200),
            cpuIds = listOf(5, 6),
        ),
        CpuPolicyInfo(
            id = 7, // Cortex-X3 Prime Core
            policyPath = "/sys/devices/system/cpu/cpufreq/policy7",
            scalingMaxPath = "/sys/devices/system/cpu/cpufreq/policy7/scaling_max_freq",
            currentMaxFreq = 3_187_200,
            selectableMaxFreq = 3_187_200,
            observedMaxFreq = 3_187_200,
            minFreq = 595_200,
            supportedFrequencies = listOf(595_200, 2_016_000, 3_187_200),
            cpuIds = listOf(7),
        ),
        CpuPolicyInfo(
            id = CpuPolicyInfo.GPU_POLICY_ID,
            policyPath = "/sys/class/kgsl/kgsl-3d0",
            scalingMaxPath = "/sys/class/kgsl/kgsl-3d0/max_pwrlevel",
            currentMaxFreq = 680_000,
            selectableMaxFreq = 680_000,
            observedMaxFreq = 680_000,
            minFreq = 220_000,
            supportedFrequencies = listOf(220_000, 295_000, 384_000, 460_000, 520_000, 680_000),
            cpuIds = emptyList(),
        ),
    )

    @Test
    fun clampsCortexX3Policy7To2016000WhenLimitPrimeBoostEnabled() {
        val scriptLimited = builder.buildApplyScript(
            policies = sm8550Policies,
            selectedValues = mapOf(
                0 to 2_016_000,
                3 to 2_803_200,
                5 to 2_803_200,
                7 to 3_187_200, // requested max 3.19 GHz
            ),
            isReset = false,
            limitPrimeBoost = true,
        )
        // Must clamp policy7 to 2016000
        assertTrue(scriptLimited.contains("echo 2016000 > /sys/devices/system/cpu/cpufreq/policy7/scaling_max_freq"))
        assertFalse("Must not allow 3187200 on policy7", scriptLimited.contains("echo 3187200 > /sys/devices/system/cpu/cpufreq/policy7/scaling_max_freq"))
        assertTrue(scriptLimited.contains("chmod 444 /sys/devices/system/cpu/cpufreq/policy7/scaling_max_freq"))
    }

    @Test
    fun allowsExactPrimeBoostWhenNotLimited() {
        val scriptUnlocked = builder.buildApplyScript(
            policies = sm8550Policies,
            selectedValues = mapOf(
                7 to 3_187_200,
            ),
            isReset = false,
            limitPrimeBoost = false,
        )
        // Must allow requested 3.187 GHz when prime boost is not limited
        assertTrue(scriptUnlocked.contains("echo 3187200 > /sys/devices/system/cpu/cpufreq/policy7/scaling_max_freq"))
        assertFalse(scriptUnlocked.contains("echo 2016000 > /sys/devices/system/cpu/cpufreq/policy7/scaling_max_freq"))

        // Manual per-app Balanced tier (e.g. 2_803_200 kHz) must be written unchanged
        val scriptBalanced = builder.buildApplyScript(
            policies = sm8550Policies,
            selectedValues = mapOf(
                7 to 2_803_200,
            ),
            isReset = false,
            limitPrimeBoost = false,
        )
        assertTrue(scriptBalanced.contains("echo 2803200 > /sys/devices/system/cpu/cpufreq/policy7/scaling_max_freq"))
        assertFalse(scriptBalanced.contains("echo 2016000 > /sys/devices/system/cpu/cpufreq/policy7/scaling_max_freq"))
    }

    @Test
    fun neverClampsNonSm8550DevicesEvenWithPolicy7() {
        val nonSm8550Policies = listOf(
            CpuPolicyInfo(
                id = 7,
                policyPath = "/sys/devices/system/cpu/cpufreq/policy7",
                scalingMaxPath = "/sys/devices/system/cpu/cpufreq/policy7/scaling_max_freq",
                currentMaxFreq = 3_000_000,
                selectableMaxFreq = 3_000_000,
                observedMaxFreq = 3_000_000,
                minFreq = 500_000,
                supportedFrequencies = listOf(500_000, 3_000_000),
            ),
        )
        val script = builder.buildApplyScript(
            policies = nonSm8550Policies,
            selectedValues = mapOf(7 to 3_000_000),
            isReset = false,
            limitPrimeBoost = true,
        )
        assertTrue("Non-SM8550 devices must not be clamped", script.contains("echo 3000000 > /sys/devices/system/cpu/cpufreq/policy7/scaling_max_freq"))
        assertFalse(script.contains("echo 2016000 > /sys/devices/system/cpu/cpufreq/policy7/scaling_max_freq"))

        // Authoritative socModelProvider for a different SoC overrides topology fallback
        val otherSocBuilder = PerformanceCommandBuilder(socModelProvider = { "CQ8725S" })
        assertFalse(otherSocBuilder.isSm8550(sm8550Policies))
    }

    @Test
    fun allowsStockMaxFrequencyOnReset() {
        val script = builder.buildApplyScript(
            policies = sm8550Policies,
            selectedValues = mapOf(
                7 to 3_187_200,
            ),
            isReset = true,
            limitPrimeBoost = true,
        )
        // Reset must restore full frequency and 644 permissions
        assertTrue(script.contains("echo 3187200 > /sys/devices/system/cpu/cpufreq/policy7/scaling_max_freq"))
        assertTrue(script.contains("chmod 644 /sys/devices/system/cpu/cpufreq/policy7/scaling_max_freq"))
    }

    @Test
    fun locksGpuMinAndMaxPowerLevelsReadOnly() {
        val script = builder.buildApplyScript(
            policies = sm8550Policies,
            selectedValues = mapOf(CpuPolicyInfo.GPU_POLICY_ID to 520_000),
            isReset = false,
        )
        assertTrue(script.contains("echo 5 > /sys/class/kgsl/kgsl-3d0/min_pwrlevel"))
        assertTrue(script.contains("echo 1 > /sys/class/kgsl/kgsl-3d0/max_pwrlevel"))
        assertTrue(script.contains("chmod 444 /sys/class/kgsl/kgsl-3d0/max_pwrlevel"))
    }
}
