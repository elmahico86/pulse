package com.kei.pulse.root

import android.content.Context
import java.io.File
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

object RootSupport {

    // Process-wide serialization of PServer access and script staging. The binder cannot service
    // overlapping transacts reliably, and several callers (per-app watcher apply, telemetry poll,
    // tile, sleep monitor) hit it concurrently. Every PServer path — cat() reads and the
    // runGeneratedScript apply pipeline — funnels through pServerLock, serializing both script
    // file staging and binder execution across all Dispatchers.IO callers.
    private val pServerLock = ReentrantLock()

    @Volatile
    private var cachedRootExec: RootExec? = null

    @Volatile
    private var cachedScriptDir: File? = null

    /**
     * Caches the world-readable script directory (`files/root-scripts`) so any long or multi-statement
     * root command can be staged as a script file (`sh /data/.../script.sh`, ~75 bytes) instead of hitting
     * `PServerBinder`'s ~180–200 byte inline command truncation limit.
     */
    fun init(context: Context) {
        val dir = File(context.applicationContext.filesDir, "root-scripts")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        cachedScriptDir = dir
    }

    private fun getOrConnectExec(): RootExec {
        val cached = cachedRootExec
        if (cached != null && cached.isAlive) {
            return cached
        }
        val newExec = RootExec()
        cachedRootExec = newExec
        return newExec
    }

    private fun executeSingleCommandLocked(command: String): String? {
        var exec = getOrConnectExec()
        var res = exec.executeAsRoot(command)
        if (res.isFailure && !exec.isAlive) {
            // If binder died, re-resolve ServiceManager once and retry
            cachedRootExec = null
            exec = getOrConnectExec()
            res = exec.executeAsRoot(command)
        }
        return res.getOrNull()
    }

    fun runRootCommand(command: String): String? {
        if (command.length > MAX_INLINE_COMMAND_LENGTH && command.contains("; ")) {
            return runScript("inline-batch.sh", command.replace("; ", "\n"))
        }
        return pServerLock.withLock {
            executeSingleCommandLocked(command)
        }
    }

    /**
     * Executes a multi-line or compound shell script safely under `pServerLock`.
     * When [init] has been called with an Android [Context], writes a temporary script file into
     * `files/root-scripts/` and executes `"sh <path>"` (~75 bytes) to avoid `PServerBinder` inline
     * command truncation. In unit-test or uninitialized environments, splits the script into individual
     * short commands and executes them sequentially.
     */
    @android.annotation.SuppressLint("SetWorldReadable")
    fun runScript(
        scriptName: String,
        scriptContents: String,
    ): String? {
        return pServerLock.withLock {
            val scriptDir = cachedScriptDir
            if (scriptDir != null) {
                if (!scriptDir.exists()) {
                    scriptDir.mkdirs()
                }
                val scriptFile = File(scriptDir, scriptName)
                scriptFile.writeText(scriptContents)
                scriptFile.setReadable(true, false)
                scriptFile.setExecutable(true, false)
                return@withLock executeSingleCommandLocked("sh ${scriptFile.absolutePath}")
            }
            var lastResult: String? = null
            scriptContents.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .flatMap { line ->
                    line.split("; ").map { it.trim() }.filter { it.isNotEmpty() }.asSequence()
                }
                .forEach { stmt ->
                    lastResult = executeSingleCommandLocked(stmt)
                }
            lastResult
        }
    }

    // The generated script lives in app-private storage but MUST be world-readable/-executable: the stock
    // PServer service runs it as root from a DIFFERENT uid, so it has to read+exec our file. This is the core
    // of the no-root mechanism, not an oversight — hence the deliberate suppression.
    @android.annotation.SuppressLint("SetWorldReadable")
    fun runGeneratedScript(
        context: Context,
        scriptName: String,
        scriptContents: String,
    ): String? {
        init(context)
        return runScript(scriptName, scriptContents)
    }

    private const val MAX_INLINE_COMMAND_LENGTH = 100
}
