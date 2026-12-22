// How long the film really played, and whether that counts as watched.
// Pure logic without Android classes — covered by PlayClockTest.
package com.mediacenter.tv.agent

// VLC does not report its position, so we measure playing time ourselves. Wall-clock time since
// launch would count pauses too, and a paused episode would be marked watched.
class PlayClock {
    private var lastAt = -1L
    private var lastPlaying = false
    private var played = 0L

    @Synchronized fun reset(now: Long) { lastAt = now; lastPlaying = false; played = 0 }

    // An interval counts when playback was on at its start.
    @Synchronized fun tick(now: Long, playing: Boolean) {
        if (lastAt >= 0 && lastPlaying) played += now - lastAt
        lastAt = now
        lastPlaying = playing
    }

    @Synchronized fun playedMs(): Long = played
}

// Episodes count as watched from 2/3: series end with long credits, previews of the next episode
// and recaps, and nobody comes back for them. Movies keep the 92% rule.
internal fun watchedThreshold(type: String, durationMs: Long): Long =
    if (type == "series") durationMs * 2 / 3 else durationMs * 92 / 100

internal fun isWatched(type: String, posMs: Long, durationMs: Long): Boolean =
    durationMs > 0 && posMs >= watchedThreshold(type, durationMs)

// First known duration wins: from the player, from the library record, from the file itself.
// Neither VLC nor the scanner fills the first two in practice, so the probe is what works.
internal fun resolveDuration(fromPlayer: Long?, fromLibrary: Long, probe: () -> Long): Long =
    fromPlayer?.takeIf { it > 0 } ?: fromLibrary.takeIf { it > 0 } ?: probe()
