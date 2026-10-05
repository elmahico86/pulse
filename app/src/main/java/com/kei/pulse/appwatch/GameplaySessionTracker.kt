package com.kei.pulse.appwatch

/**
 * Tracks accumulated gameplay session duration for foreground applications.
 * Accurately measures active foreground time while pausing during background or launcher transitions.
 */
class GameplaySessionTracker(
    private val clock: () -> Long = System::currentTimeMillis,
) {
    var activePackage: String? = null
        private set

    private var accumulatedMs: Long = 0L
    private var resumeAt: Long = 0L

    val isSessionActive: Boolean
        get() = activePackage != null && resumeAt > 0L

    fun startOrResume(pkg: String) {
        if (activePackage != pkg) {
            activePackage = pkg
            accumulatedMs = 0L
        }
        resumeAt = clock()
    }

    fun pause() {
        if (resumeAt > 0L) {
            accumulatedMs += clock() - resumeAt
            resumeAt = 0L
        }
    }

    fun elapsedMs(): Long {
        val currentSegment = if (resumeAt > 0L) clock() - resumeAt else 0L
        return accumulatedMs + currentSegment
    }

    fun reset() {
        activePackage = null
        accumulatedMs = 0L
        resumeAt = 0L
    }
}
