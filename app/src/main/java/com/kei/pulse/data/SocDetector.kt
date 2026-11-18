package com.kei.pulse.data

import android.os.Build
import java.io.BufferedReader
import java.io.InputStreamReader

open class SocDetector(
    private val propertyReader: (String) -> String? = Companion::readSystemProperty,
    private val buildSocModel: () -> String? = { runCatching { Build.SOC_MODEL }.getOrNull() },
    private val buildHardware: () -> String? = { runCatching { Build.HARDWARE }.getOrNull() },
    private val buildBoard: () -> String? = { runCatching { Build.BOARD }.getOrNull() },
    private val buildModel: () -> String? = { runCatching { Build.MODEL }.getOrNull() },
    private val buildDevice: () -> String? = { runCatching { Build.DEVICE }.getOrNull() },
) {

    companion object {
        @Volatile
        private var processCachedSocModel: String? = null

        // Friendly marketing names for the SoCs PULSE targets; raw codename is the fallback.
        private val FRIENDLY_NAMES = mapOf(
            "CQ8725S" to "Dragonwing Q8", // AYN Odin 3
            "SM8550" to "SD 8 Gen 2",     // AYN Odin 2
            "SM8550-AB" to "SD 8 Gen 2",  // AYN Odin 2
            "KALAMA" to "SD 8 Gen 2",     // AYN Odin 2
            "QCS8550" to "SD 8 Gen 2",    // Retroid Pocket 6 / AYN Thor
        )

        /** A display-friendly chip name for [raw], or [raw] itself (trimmed) when unmapped. */
        fun displayName(raw: String?): String? {
            val trimmed = raw?.trim()?.takeIf { it.isNotBlank() } ?: return null
            return FRIENDLY_NAMES[trimmed.uppercase()] ?: trimmed
        }

        /**
         * Distinguishes AYN Odin 2 (`ro.soc.model=QCS8550`, `ro.product.model=Odin2`, `ro.product.device=kalama`)
         * from AYN Thor and Retroid Pocket 6 (which also report `ro.soc.model=QCS8550`).
         * When Odin 2 hardware is identified, returns canonical `"SM8550"` so [com.kei.pulse.model.DeviceProfiles]
         * selects `DeviceProfiles.ODIN2`.
         */
        internal fun normalizeSocModel(
            rawSoc: String?,
            productModel: String?,
            productDevice: String?,
            productBoard: String?,
        ): String? {
            val soc = rawSoc?.trim()?.takeIf { it.isNotBlank() }
            val model = productModel?.trim()?.lowercase().orEmpty()
            val device = productDevice?.trim()?.lowercase().orEmpty()
            val board = productBoard?.trim()?.lowercase().orEmpty()

            val explicitOdin2 = model.contains("odin2") || model.contains("odin 2") ||
                device.contains("odin2") || device.contains("odin 2")
            if (explicitOdin2) return "SM8550"

            if (soc != null && soc.equals("QCS8550", ignoreCase = true)) {
                val isThorOrRetroid = model.contains("thor") || model.contains("retroid") ||
                    model.contains("rp6") || model.contains("pocket") ||
                    device.contains("thor") || device.contains("retroid") || device.contains("rp6")
                val isKalamaBsp = device == "kalama" || board == "kalama"
                if (isKalamaBsp && !isThorOrRetroid) {
                    return "SM8550"
                }
            }
            return soc
        }

        private fun readSystemProperty(name: String): String? {
            return runCatching {
                val process = ProcessBuilder("getprop", name)
                    .redirectErrorStream(true)
                    .start()
                val output = BufferedReader(InputStreamReader(process.inputStream)).use { it.readText() }
                process.waitFor()
                output.trim().takeIf { it.isNotBlank() }
            }.getOrNull()
        }
    }

    open fun detectSocModel(): String? {
        val isDefaultDetector = propertyReader === Companion::readSystemProperty
        if (isDefaultDetector) {
            processCachedSocModel?.let { return it }
        }
        val rawSoc = listOf(
            propertyReader("ro.soc.model"),
            propertyReader("ro.vendor.qti.soc_model"),
            propertyReader("ro.fota.platform"),
            buildSocModel(),
            buildHardware(),
            buildBoard(),
        ).firstOrNull { !it.isNullOrBlank() }?.trim()

        val productModel = listOf(
            propertyReader("ro.product.model"),
            propertyReader("ro.product.vendor.model"),
            buildModel(),
        ).firstOrNull { !it.isNullOrBlank() }?.trim()

        val productDevice = listOf(
            propertyReader("ro.product.device"),
            propertyReader("ro.product.vendor.device"),
            buildDevice(),
        ).firstOrNull { !it.isNullOrBlank() }?.trim()

        val productBoard = listOf(
            propertyReader("ro.product.board"),
            buildBoard(),
        ).firstOrNull { !it.isNullOrBlank() }?.trim()

        return normalizeSocModel(
            rawSoc = rawSoc,
            productModel = productModel,
            productDevice = productDevice,
            productBoard = productBoard,
        )?.also {
            if (isDefaultDetector) {
                processCachedSocModel = it
            }
        }
    }
}
