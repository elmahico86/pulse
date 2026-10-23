package com.kei.pulse.root

import android.content.Context
import java.io.File
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

object RootSupport {

    // Process-wide serialization of PServer access. The binder cannot service overlapping
    // transacts reliably, and several callers (per-app watcher apply, telemetry poll, tile,
    // sleep monitor) hit it concurrently. Every PServer path — cat() reads and the
    // runGeneratedScript apply pipeline — funnels through runRootCommand, so locking here
    // serializes all of them at command granularity. Each command is short and all callers
    // run on Dispatchers.IO, so a blocking lock is fine. runGeneratedScript does not lock
    // itself, so there is no re-entrancy.
    private val pServerLock = ReentrantLock()

    @Volatile
    private var cachedRootExec: RootExec? = null

    private fun getOrConnectExec(): RootExec {
        val cached = cachedRootExec
        if (cached != null && cached.isAlive) {
            return cached
        }
        val newExec = RootExec()
        cachedRootExec = newExec
        return newExec
    }

    fun runRootCommand(command: String): String? {
        return pServerLock.withLock {
            var exec = getOrConnectExec()
            var res = exec.executeAsRoot(command)
            if (res.isFailure && !exec.isAlive) {
                // If binder died, re-resolve ServiceManager once and retry
                cachedRootExec = null
                exec = getOrConnectExec()
                res = exec.executeAsRoot(command)
            }
            res.getOrNull()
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
        val scriptDir = File(context.filesDir, "root-scripts")
        if (!scriptDir.exists()) {
            scriptDir.mkdirs()
        }

        val scriptFile = File(scriptDir, scriptName)
        scriptFile.writeText(scriptContents)
        scriptFile.setReadable(true, false)
        scriptFile.setExecutable(true, false)

        val command = "sh ${scriptFile.absolutePath}"
        return runRootCommand(command)
    }
}
