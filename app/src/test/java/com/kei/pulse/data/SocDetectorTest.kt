package com.kei.pulse.data

import com.kei.pulse.model.DeviceProfiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SocDetectorTest {

    @Test
    fun `detects real AYN Odin 2 firmware with QCS8550 and Odin2 product model as SM8550`() {
        val props = mapOf(
            "ro.soc.model" to "QCS8550",
            "ro.vendor.qti.soc_model" to "QCS8550",
            "ro.product.model" to "Odin2",
            "ro.product.device" to "kalama",
            "ro.product.board" to "kalama",
        )
        val detector = SocDetector(
            propertyReader = { key -> props[key] },
            buildSocModel = { "QCS8550" },
            buildHardware = { "qcom" },
            buildBoard = { "kalama" },
            buildModel = { "Odin2" },
            buildDevice = { "kalama" },
        )

        val detected = detector.detectSocModel()
        assertEquals("SM8550", detected)
        assertEquals("SD 8 Gen 2", SocDetector.displayName(detected))
        val profile = DeviceProfiles.forSoc(detected)
        assertEquals(DeviceProfiles.ODIN2, profile)
        assertTrue(profile.appliesOdin2Tuning)
        assertTrue(profile.appliesOdinPowerTuning)
    }

    @Test
    fun `keeps QCS8550 for AYN Thor and Retroid Pocket 6`() {
        val thorSoc = SocDetector.normalizeSocModel(
            rawSoc = "QCS8550",
            productModel = "AYN Thor",
            productDevice = "thor",
            productBoard = "kalama",
        )
        assertEquals("QCS8550", thorSoc)
        assertEquals(DeviceProfiles.SD8GEN2, DeviceProfiles.forSoc(thorSoc))

        val rp6Soc = SocDetector.normalizeSocModel(
            rawSoc = "QCS8550",
            productModel = "Retroid Pocket 6",
            productDevice = "rp6",
            productBoard = "kalama",
        )
        assertEquals("QCS8550", rp6Soc)
        assertEquals(DeviceProfiles.SD8GEN2, DeviceProfiles.forSoc(rp6Soc))
    }

    @Test
    fun `filters supported refresh rates by panel capability`() {
        assertEquals(listOf(60), RefreshRateController.supportedRates(60.0f))
        assertEquals(listOf(60, 90), RefreshRateController.supportedRates(90.0f))
        assertEquals(listOf(60, 90, 120), RefreshRateController.supportedRates(120.0f))
    }
}
