package com.kei.pulse.data

import com.kei.pulse.root.RootSupport

/**
 * Resolution / render-scale control via `wm size` + `wm density`, run as root through
 * PServer. Fully reversible (`wm size reset` / `wm density reset`) and cannot harm the
 * hardware — worst case the UI looks wrong until reset or reboot. Lowering resolution is a
 * real performance lever on the GPU (fewer pixels to render).
 */
class DisplayController {

    data class DisplaySpec(val width: Int, val height: Int, val density: Int)

    fun readNative(): DisplaySpec? {
        val sizeOut = RootSupport.runRootCommand("wm size") ?: return null
        val densOut = RootSupport.runRootCommand("wm density").orEmpty()
        val size = Regex("Physical size:\\s*(\\d+)x(\\d+)").find(sizeOut) ?: return null
        val w = size.groupValues[1].toIntOrNull() ?: return null
        val h = size.groupValues[2].toIntOrNull() ?: return null
        val d = Regex("Physical density:\\s*(\\d+)").find(densOut)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        return DisplaySpec(w, h, d)
    }

    /** percent >= 100 resets to native. Aspect ratio is preserved (both axes scaled). */
    fun applyScale(native: DisplaySpec, percent: Int): Boolean {
        if (percent >= 100) return reset()
        val w = (native.width.toLong() * percent / 100).toInt()
        val h = (native.height.toLong() * percent / 100).toInt()
        val d = if (native.density > 0) (native.density.toLong() * percent / 100).toInt() else 0
        val cmd = buildString {
            append("wm size ${w}x${h}")
            if (d > 0) append("; wm density $d")
        }
        RootSupport.runRootCommand(cmd)
        return true
    }

    fun reset(): Boolean {
        RootSupport.runRootCommand("wm size reset; wm density reset")
        return true
    }

    companion object {
        /** Offered render scales (percent of native). 100 = native. */
        val SCALES = listOf(100, 85, 75, 67, 50)

        /** Target FPS options for high-refresh panels (>= 115 Hz, e.g. 120 Hz). */
        val TARGETS_HIGH_REFRESH = listOf(30, 40, 60, 120)

        /** Target FPS options for standard 60 Hz panels (exact integer divisors only; PAL 50 FPS is handled via volatile cap-lock under 60 FPS target). */
        val TARGETS_60HZ = listOf(30, 60)

        @Volatile
        var cachedRefreshRate: Float = 60f

        /**
         * Resolves supported FPS targets for a given refresh rate:
         * - >= 115 Hz: [30, 40, 60, 120]
         * - Standard 60 Hz (< 115 Hz): [30, 60]
         */
        fun fpsTargetsForRefreshRate(refreshRate: Float): List<Int> =
            if (refreshRate >= 115f) TARGETS_HIGH_REFRESH else TARGETS_60HZ

        /**
         * Reads the active video mode refresh rate from WindowManager (defaultDisplay.mode.refreshRate)
         * or cached rate, and returns the exact compatible divisor target FPS list to prevent frame judder.
         */
        fun getSupportedFpsTargets(context: android.content.Context? = null): List<Int> {
            val rate = if (context != null) readRefreshRate(context) else cachedRefreshRate
            return fpsTargetsForRefreshRate(rate)
        }

        /**
         * Queries the active display's maximum supported refresh rate (`supportedModes.maxOf { it.refreshRate }`)
         * via WindowManager and updates [cachedRefreshRate], so runtime `peak_refresh_rate` changes made by PULSE
         * never alter the panel's capability detection.
         */
        fun readRefreshRate(context: android.content.Context): Float {
            return runCatching {
                val wm = context.getSystemService(android.content.Context.WINDOW_SERVICE) as? android.view.WindowManager
                val display = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                    context.display ?: @Suppress("DEPRECATION") wm?.defaultDisplay
                } else {
                    @Suppress("DEPRECATION")
                    wm?.defaultDisplay
                }
                val maxSupported = display?.supportedModes?.maxOfOrNull { it.refreshRate }
                val rate = maxSupported ?: display?.mode?.refreshRate ?: 60f
                cachedRefreshRate = rate
                rate
            }.getOrDefault(cachedRefreshRate)
        }
    }
}
