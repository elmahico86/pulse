package com.kei.pulse.data

import com.kei.pulse.root.RootSupport
import java.io.File

/**
 * Memory tuning for AYN Odin 2 models based on physical RAM detected from `/proc/meminfo`:
 *
 * - Base Model (8 GB):
 *     echo 50 > /proc/sys/vm/vfs_cache_pressure
 *     echo 1 > /proc/sys/vm/compact_memory
 *   Keeps swappiness at stock to avoid zRAM CPU compression overhead on SM8550, reduces VFS cache
 *   reclaim pressure to retain shader/texture files in page cache, and compacts memory pages for
 *   Turnip/Vulkan contiguous allocations without dropping active page cache.
 *
 * - Pro / Max Models (12 GB / 16 GB):
 *     echo 10 > /proc/sys/vm/swappiness
 *   Inhibits unnecessary zRAM compression when ample physical RAM is available.
 *
 *Snapshots original kernel `swappiness` and `vfs_cache_pressure` values before tuning and restores
 * them when leaving the emulator session.
 */
class MemoryTuner(
    private val runCommand: (String) -> String? = RootSupport::runRootCommand,
    private val memInfoReader: (String) -> String? = { path ->
        File(path).takeIf { it.exists() }?.readText()?.takeIf { it.isNotBlank() }
    },
) {

    private var cachedTotalMemKb: Long? = null
    private var savedSwappiness: Int? = null
    private var savedVfsPressure: Int? = null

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

    fun parseTotalMemKb(memInfoContent: String?): Long = Companion.parseTotalMemKb(memInfoContent)

    fun isBaseModel8Gb(totalMemKb: Long = readTotalMemKb()): Boolean = Companion.isBaseModel8Gb(totalMemKb)

    private val customHighMemoryPackages = mutableSetOf<String>()

    fun registerHighMemoryPackage(packageName: String) {
        customHighMemoryPackages.add(packageName.lowercase().trim())
    }

    fun isHighMemoryEmulator(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        val pkg = packageName.lowercase().trim()
        if (customHighMemoryPackages.contains(pkg)) return true
        return Companion.isHighMemoryEmulator(pkg)
    }

    fun isComplexEmulator(packageName: String?): Boolean = Companion.isComplexEmulator(packageName)

    fun buildTuneScript(isBase8Gb: Boolean): String = Companion.buildTuneScript(isBase8Gb)

    fun applyMemoryTuning(isBase8Gb: Boolean): Boolean {
        if (savedSwappiness == null && savedVfsPressure == null) {
            savedSwappiness = runCommand("cat /proc/sys/vm/swappiness 2>/dev/null")?.trim()?.toIntOrNull()
            savedVfsPressure = runCommand("cat /proc/sys/vm/vfs_cache_pressure 2>/dev/null")?.trim()?.toIntOrNull()
        }
        val cmd = if (isBase8Gb) {
            // Keep swappiness at stock to avoid zRAM CPU overhead on SM8550;
            // reduce VFS cache pressure to retain shader/texture files in page cache,
            // and compact pages without dropping active page cache.
            "echo 50 > /proc/sys/vm/vfs_cache_pressure; echo 1 > /proc/sys/vm/compact_memory"
        } else {
            // 12 GB / 16 GB: plenty of physical RAM; discourage unnecessary zRAM swap.
            "echo 10 > /proc/sys/vm/swappiness"
        }
        runCommand(cmd)
        return true
    }

    fun restoreMemoryTuning(): Boolean {
        val cmds = buildList {
            savedSwappiness?.let { add("echo $it > /proc/sys/vm/swappiness") }
            savedVfsPressure?.let { add("echo $it > /proc/sys/vm/vfs_cache_pressure") }
        }
        savedSwappiness = null
        savedVfsPressure = null
        if (cmds.isNotEmpty()) runCommand(cmds.joinToString("; "))
        return true
    }

    companion object {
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

        fun parseTotalMemKb(memInfoContent: String?): Long {
            if (memInfoContent.isNullOrBlank()) return 0L
            val match = Regex("""MemTotal:\s+(\d+)\s+kB""", RegexOption.IGNORE_CASE).find(memInfoContent)
            return match?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        }

        fun isBaseModel8Gb(totalMemKb: Long): Boolean {
            return totalMemKb in 1..MEM_TOTAL_8GB_THRESHOLD_KB
        }

        fun isHighMemoryEmulator(packageName: String?): Boolean {
            if (packageName.isNullOrBlank()) return false
            val pkg = packageName.lowercase().trim()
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
                appendLine("echo 50 > /proc/sys/vm/vfs_cache_pressure")
                appendLine("echo 1 > /proc/sys/vm/compact_memory")
            } else {
                appendLine("echo 10 > /proc/sys/vm/swappiness")
            }
        }
    }
}
