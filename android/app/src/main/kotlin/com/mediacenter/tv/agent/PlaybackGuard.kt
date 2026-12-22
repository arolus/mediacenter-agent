// Keeps the TV screen awake while something is playing.
//
// Why (2026-12-21, JVC TV): VLC 3.7.2 dropped its keep-screen-on mid-film. The audio log showed
// VLC playing without a break 17:42:49–18:16:12, yet at 18:16:08 the 30-minute screen timeout
// fired, the system screensaver started and VLC stopped. So we do not rely on the player: while
// any app plays media audio we hold a screen wake lock ourselves, and release it once playback
// is paused, so a paused film still lets the screensaver come on after the normal timeout.
package com.mediacenter.tv.agent

import android.content.Context
import android.content.res.Configuration
import android.media.AudioManager
import android.os.PowerManager
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

object PlaybackGuard {
    private const val POLL_MS = 5_000L
    // Safety cap for one hold: re-acquired on the next poll if playback goes on.
    private const val HOLD_MAX_MS = 10 * 60_000L

    private var job: Job? = null
    private var lock: PowerManager.WakeLock? = null
    private var audio: AudioManager? = null
    private val clock = PlayClock()

    // The app calls these around a player launch (see MainActivity.playVideo).
    @JvmStatic fun beginPlay() = clock.reset(SystemClock.elapsedRealtime())

    // Time the player really played since beginPlay(), without pauses. 0 = not measured here
    // (phone node, silent film): the caller falls back to the wall clock.
    @JvmStatic fun playedMs(): Long {
        val am = audio ?: return 0
        clock.tick(SystemClock.elapsedRealtime(), am.isMusicActive)
        return clock.playedMs()
    }

    fun start(ctx: Context, scope: CoroutineScope) {
        if (job != null) return
        // TVs and boxes only: a phone node manages its own screen (idle lockNow in MainActivity).
        val tv = (ctx.resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK) ==
            Configuration.UI_MODE_TYPE_TELEVISION
        if (!tv) return
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        audio = am
        job = scope.launch {
            while (isActive) {
                val playing = am.isMusicActive
                clock.tick(SystemClock.elapsedRealtime(), playing)
                runCatching { update(pm, playing) }
                delay(POLL_MS)
            }
        }
    }

    @Suppress("DEPRECATION") // SCREEN_BRIGHT_WAKE_LOCK is deprecated but still honored; the
    // recommended FLAG_KEEP_SCREEN_ON needs a window, and the player's window is not ours.
    private fun update(pm: PowerManager, playing: Boolean) {
        val held = lock?.isHeld == true
        if (playing) {
            // ON_AFTER_RELEASE counts the release as user activity: the screen timeout then
            // starts from the moment playback stopped, not from the last remote key press.
            val l = lock ?: pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ON_AFTER_RELEASE,
                "mediacenter:playback").apply { setReferenceCounted(false) }.also { lock = it }
            l.acquire(HOLD_MAX_MS)
            if (!held) Log.i("screen: playback is on — keeping the screen awake")
        } else if (held) {
            lock?.release()
            Log.i("screen: playback stopped — screen timeout is back")
        }
    }

    fun stop() {
        job?.cancel(); job = null
        runCatching { if (lock?.isHeld == true) lock?.release() }
    }
}
