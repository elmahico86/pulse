package com.kei.pulse.data

import com.kei.pulse.root.RootSupport
import java.io.File

/**
 * Memory tuning for AYN Odin 2 models based on physical RAM detected from `/proc/meminfo`:
 *
 * - Base Model (8 GB):
 *     echo 80 > /proc/sys/vm/swappiness
 *     echo 50 > /proc/sys/vm/vfs_cache_pressure
 *     echo 3 > /proc/sys/vm/drop_caches
 *   Prevents swap thrashing and allocates contiguous pages before Turnip driver init.
 *
 * - Pro / Max Models (12 GB / 16 GB):
 *     echo 10 > /proc/sys/vm/swappiness
 *   Inhibits zRAM compression, unburdening CPU cores from redundant decompression.
 *
 * Reverts to stock (`swappiness=60`, `vfs_cache_pressure=100`) when leaving emulators.
 */
open class MemoryTuner(
    private val runCommand: (String) -> String? = RootSupport::runRootCommand,
    private val memInfoReader: (String) -> String? = { path ->
        File(path).takeIf { it.exists() }?.readText()?.takeIf { it.isNotBlank() }
    },
) {

    private var cachedTotalMemKb: Long? = null

    fun clearCache() {
        cachedTotalMemKb = null
    }

    fun readTotalMemKb(memInfoPath: String = "/proc/meminfo"): Long {
        if (memInfoPath == "/proc/meminfo") {
            cachedTotalMemKb?.let { return it }
        }
        return runCatching {
            val text = memInfoReader(memInfoPath) ?: runCommand("cat $memInfoPath")
            val kb = parseTotalMemKb(text)
            if (kb > 0L && memInfoPath == "/proc/meminfo") {
                cachedTotalMemKb = kb
            }
            kb
        }.getOrDefault(0L)
    }

    fun parseTotalMemKb(memInfoContent: String?): Long {
        if (memInfoContent.isNullOrBlank()) return 0L
        val match = Regex("""MemTotal:\s+(\d+)\s+kB""", RegexOption.IGNORE_CASE).find(memInfoContent)
        return match?.groupValues?.get(1)?.toLongOrNull() ?: 0L
    }

    fun isBaseModel8Gb(totalMemKb: Long = readTotalMemKb()): Boolean {
        return totalMemKb in 1..MEM_TOTAL_8GB_THRESHOLD_KB
    }

    private val customHighMemoryPackages = mutableSetOf<String>()

    fun registerHighMemoryPackage(packageName: String) {
        customHighMemoryPackages.add(packageName.lowercase().trim())
    }

    fun isHighMemoryEmulator(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        val pkg = packageName.lowercase().trim()
        if (customHighMemoryPackages.contains(pkg)) return true
        if (DEFAULT_HIGH_MEMORY_PREFIXES.any { pkg.startsWith(it) }) return true
        val segments = pkg.split('.', '_', '-')
        return segments.any { it in DEFAULT_EMULATOR_SEGMENTS }
    }

    fun isComplexEmulator(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        val pkg = packageName.lowercase().trim()
        if (pkg.startsWith("xyz.nethersx2.") || pkg.startsWith("xyz.aethersx2.") || pkg.startsWith("com.winlator")) return true
        val segments = pkg.split('.', '_', '-')
        return segments.any { it in DEFAULT_COMPLEX_EMULATOR_SEGMENTS }
    }

    fun buildTuneScript(isBase8Gb: Boolean): String = buildString {
        if (isBase8Gb) {
            appendLine("echo 80 > /proc/sys/vm/swappiness")
            appendLine("echo 50 > /proc/sys/vm/vfs_cache_pressure")
            appendLine("sync")
            appendLine("echo 3 > /proc/sys/vm/drop_caches")
        } else {
            appendLine("echo 10 > /proc/sys/vm/swappiness")
        }
    }

    fun buildRestoreScript(): String = buildString {
        appendLine("echo 60 > /proc/sys/vm/swappiness")
        appendLine("echo 100 > /proc/sys/vm/vfs_cache_pressure")
    }

    fun applyMemoryTuning(isBase8Gb: Boolean): Boolean {
        val script = buildTuneScript(isBase8Gb).lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("; ")
        runCommand(script)
        return true
    }

    fun restoreMemoryTuning(): Boolean {
        val script = buildRestoreScript().lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("; ")
        runCommand(script)
        return true
    }

    companion object : MemoryTuner() {
        const val MEM_TOTAL_8GB_THRESHOLD_KB = 9_000_000L

        val DEFAULT_HIGH_MEMORY_PREFIXES: Set<String> = setOf(
            "com.winlator",
            "com.mobox",
            "com.termux",
            "org.yuzu.",
            "org.suyu.",
            "org.sudachi.",
            "org.eden.",
            "org.citra.",
            "org.dolphinemu.",
            "xyz.nethersx2.",
            "xyz.aethersx2.",
            "org.vita3k.",
            "skyline.emu",
        )

        val DEFAULT_EMULATOR_SEGMENTS: Set<String> = setOf(
            "winlator",
            "mobox",
            "termux",
            "eden",
            "yuzu",
            "suyu",
            "sudachi",
            "citra",
            "dolphin",
            "dolphinemu",
            "nethersx2",
            "aethersx2",
            "vita3k",
            "cemu",
            "rpcsx",
        )

        val DEFAULT_COMPLEX_EMULATOR_SEGMENTS: Set<String> = setOf(
            "nethersx2",
            "aethersx2",
            "winlator",
        )
    }
}
