package com.spotifry.music.data.cast

/** What the TV's answers mean for the song it was given. */
enum class TvSays { Loading, Playing, Paused, Ended, Stopped, CantPlay }

/**
 * Follows one song on the TV. A TV only says "stopped", whether the song ended, someone pressed stop on its remote, or
 * it couldn't play the file; which one it was follows from what came before. [startMs] is where the song begins.
 */
class TvWatch(private val loadedAt: Long, startMs: Long = 0) {
    /** How far into the song the TV was last heard, in milliseconds of the whole song. */
    var positionMs = startMs
        private set
    var started = false
        private set
    private var playedMs = 0L
    private var seenAt = loadedAt

    /** The listener moved to [ms]. */
    fun moved(ms: Long) { positionMs = ms }

    /** [endMs] is where the song's own trim ends it, [durationMs] the whole song's length when known. */
    fun see(state: TransportState, position: Long?, now: Long, durationMs: Long?, endMs: Long? = null): TvSays {
        val passed = now - seenAt
        seenAt = now
        return when (state) {
            TransportState.Playing -> {
                // the time before the first "playing" went to fetching, not to music
                val heard = if (started) passed else 0
                started = true
                playedMs += heard
                // some devices never say where they are: then the clock does
                positionMs = position ?: (positionMs + heard)
                if (endMs != null && positionMs >= endMs) TvSays.Ended else TvSays.Playing
            }
            // a few say paused while they still fetch the start
            TransportState.Paused -> if (started) TvSays.Paused else waiting(now, STOPPED_MS)
            TransportState.Stopped, TransportState.NoMedia -> when {
                !started -> waiting(now, STOPPED_MS)
                durationMs != null && positionMs >= durationMs - END_MS -> TvSays.Ended
                // it said "playing" and gave up at once: the file, not the listener
                playedMs < GAVE_UP_MS && now - loadedAt < STOPPED_MS -> TvSays.CantPlay
                durationMs == null -> TvSays.Ended
                else -> TvSays.Stopped
            }
            TransportState.Transitioning, TransportState.Other -> if (started) TvSays.Loading else waiting(now, LOADING_MS)
        }
    }

    private fun waiting(now: Long, limit: Long) = if (now - loadedAt > limit) TvSays.CantPlay else TvSays.Loading

    private companion object {
        /** The TV is asked once a second and its own count lags, so the last answer before the end can be a few seconds short. */
        const val END_MS = 5_000L
        const val STOPPED_MS = 10_000L
        const val LOADING_MS = 40_000L
        const val GAVE_UP_MS = 2_500L
    }
}
