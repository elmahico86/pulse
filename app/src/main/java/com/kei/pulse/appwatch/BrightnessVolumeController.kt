package com.kei.pulse.appwatch

import android.content.Context
import android.media.AudioManager
import android.provider.Settings
import androidx.core.content.getSystemService
import com.kei.pulse.root.RootSupport

/**
 * Controller for system display brightness and audio stream volume percentages.
 * Decouples system audio/display framework interactions from service lifecycle logic.
 */
class BrightnessVolumeController(
    private val context: Context,
    private val runRootCommand: (String) -> String? = RootSupport::runRootCommand,
) {
    /**
     * Apply screen brightness (0..100) globally via root: disable auto-brightness, set the 0..255 value.
     */
    fun applyBrightnessPercent(percent: Int) {
        val v = (percent.coerceIn(0, 100) * 255 / 100).coerceIn(1, 255)
        runRootCommand("settings put system screen_brightness_mode 0")
        runRootCommand("settings put system screen_brightness $v")
    }

    /**
     * Apply media volume (0..100) via AudioManager.
     */
    fun applyVolumePercent(percent: Int) {
        val am = context.getSystemService<AudioManager>() ?: return
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (max > 0) {
            am.setStreamVolume(AudioManager.STREAM_MUSIC, percent.coerceIn(0, 100) * max / 100, 0)
        }
    }

    /**
     * Read current screen brightness as 0..100; null if unreadable.
     */
    fun readBrightnessPercent(): Int? = try {
        val v = Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
        (v * 100 / 255).coerceIn(0, 100)
    } catch (_: Exception) {
        null
    }

    /**
     * Read current media volume as 0..100; null if unreadable.
     */
    fun readVolumePercent(): Int? {
        val am = context.getSystemService<AudioManager>() ?: return null
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        return if (max > 0) (am.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / max).coerceIn(0, 100) else null
    }
}
