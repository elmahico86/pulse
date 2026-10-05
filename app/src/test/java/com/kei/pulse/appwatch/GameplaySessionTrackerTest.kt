package com.kei.pulse.appwatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GameplaySessionTrackerTest {

    @Test
    fun tracksElapsedDurationAcrossPauseAndResume() {
        var currentTime = 1000L
        val tracker = GameplaySessionTracker(clock = { currentTime })

        tracker.startOrResume("com.game.retro")
        assertTrue(tracker.isSessionActive)
        assertEquals("com.game.retro", tracker.activePackage)

        // Advance 5 seconds in game
        currentTime = 6000L
        assertEquals(5000L, tracker.elapsedMs())

        // Pause (e.g. alt-tab to launcher)
        tracker.pause()
        assertFalse(tracker.isSessionActive)
        assertEquals(5000L, tracker.elapsedMs())

        // 10 seconds spent in launcher (should not count)
        currentTime = 16000L
        assertEquals(5000L, tracker.elapsedMs())

        // Resume game
        tracker.startOrResume("com.game.retro")
        assertTrue(tracker.isSessionActive)

        // Advance 3 more seconds
        currentTime = 19000L
        assertEquals(8000L, tracker.elapsedMs())
    }

    @Test
    fun resetsAccumulatedTimeWhenPackageChanges() {
        var currentTime = 1000L
        val tracker = GameplaySessionTracker(clock = { currentTime })

        tracker.startOrResume("com.game.one")
        currentTime = 5000L
        assertEquals(4000L, tracker.elapsedMs())

        // Switching to a different game resets the timer for the new game
        tracker.startOrResume("com.game.two")
        assertEquals("com.game.two", tracker.activePackage)
        assertEquals(0L, tracker.elapsedMs())

        currentTime = 7000L
        assertEquals(2000L, tracker.elapsedMs())
    }

    @Test
    fun resetClearsAllState() {
        var currentTime = 1000L
        val tracker = GameplaySessionTracker(clock = { currentTime })

        tracker.startOrResume("com.game.one")
        currentTime = 4000L
        tracker.reset()

        assertEquals(null, tracker.activePackage)
        assertFalse(tracker.isSessionActive)
        assertEquals(0L, tracker.elapsedMs())
    }
}
