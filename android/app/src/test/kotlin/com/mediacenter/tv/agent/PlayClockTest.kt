package com.mediacenter.tv.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayClockTest {
    // 2026-12-22: no episode was ever marked, because the duration was unknown to both VLC and
    // the library and nobody asked the file.
    @Test fun episodeIsWatchedWhenOnlyTheFileKnowsTheDuration() {
        val dur = resolveDuration(null, 0) { 476_000 }
        assertEquals(476_000, dur)
        assertTrue(isWatched("series", 470_000, dur))
    }

    @Test fun fileIsNotProbedWhenDurationIsKnown() {
        assertEquals(10, resolveDuration(10, 20) { error("probed") })
        assertEquals(20, resolveDuration(-1, 20) { error("probed") })
    }

    @Test fun thresholds() {
        assertFalse(isWatched("series", 399, 600))
        assertTrue(isWatched("series", 400, 600))
        assertFalse(isWatched("movie", 919, 1000))
        assertTrue(isWatched("movie", 920, 1000))
        assertFalse(isWatched("series", 1000, 0))
    }

    @Test fun pauseIsNotCounted() {
        val c = PlayClock()
        c.reset(0)
        c.tick(5_000, true)       // started
        c.tick(65_000, false)     // paused after a minute
        c.tick(665_000, true)     // ten minutes later resumed
        c.tick(695_000, false)
        assertEquals(90_000, c.playedMs())
    }

    @Test fun resetForgetsThePreviousFilm() {
        val c = PlayClock()
        c.reset(0); c.tick(1_000, true); c.tick(9_000, true)
        c.reset(10_000)
        c.tick(12_000, false)
        assertEquals(0, c.playedMs())
    }
}
