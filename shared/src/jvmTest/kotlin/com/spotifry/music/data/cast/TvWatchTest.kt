package com.spotifry.music.data.cast

import com.spotifry.music.data.cast.TransportState.*
import org.junit.Assert.assertEquals
import org.junit.Test

class TvWatchTest {
    private val long = 200_000L
    private fun playedTo(ms: Long) = TvWatch(0).apply { see(Playing, 0, 1_000, long); see(Playing, ms, 60_000, long) }

    @Test fun stoppedNearTheEndIsTheEnd() = assertEquals(TvSays.Ended, playedTo(197_000).see(Stopped, null, 61_000, long))
    @Test fun stoppedInTheMiddleWasTheRemote() {
        val w = playedTo(90_000)
        assertEquals(TvSays.Stopped, w.see(NoMedia, null, 61_000, long))
        assertEquals(90_000, w.positionMs)
    }
    @Test fun stoppedBeforeItEverPlayedGetsTenSeconds() {
        val w = TvWatch(0)
        assertEquals(TvSays.Loading, w.see(Stopped, null, 3_000, long))
        assertEquals(TvSays.CantPlay, w.see(Stopped, null, 11_000, long))
    }
    @Test fun aFileItGivesUpOnAtOnceCantPlay() {
        val w = TvWatch(0)
        // slow to fetch: that time isn't music
        assertEquals(TvSays.Playing, w.see(Playing, 0, 6_000, long))
        assertEquals(TvSays.CantPlay, w.see(Stopped, null, 7_000, long))
    }
    @Test fun aSlowStartIsNotAFailure() {
        val w = TvWatch(0)
        assertEquals(TvSays.Loading, w.see(Transitioning, null, 30_000, long))
        assertEquals(TvSays.CantPlay, w.see(Transitioning, null, 41_000, long))
    }
    @Test fun theTrimEndsTheSong() = assertEquals(TvSays.Ended, playedTo(100_000).see(Playing, 120_500, 61_000, long, endMs = 120_000))
    @Test fun aTvThatNeverSaysWhereItIsGoesByTheClock() {
        val w = TvWatch(0, startMs = 5_000)
        w.see(Playing, null, 4_000, long); w.see(Playing, null, 5_000, long); w.see(Playing, null, 6_000, long)
        assertEquals(7_000, w.positionMs)
    }
}
