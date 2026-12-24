package com.spotifry.music.player

import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.DeviceInfo
import androidx.media3.common.ForwardingSimpleBasePlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.spotifry.music.data.cast.RendererControl
import com.spotifry.music.data.cast.RendererException
import com.spotifry.music.data.cast.SongServer
import com.spotifry.music.data.cast.TransportState
import com.spotifry.music.data.cast.TvSays
import com.spotifry.music.data.cast.TvWatch
import com.spotifry.music.data.source.Song
import com.spotifry.music.data.source.isRadio
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The player the session shows while a TV or speaker plays. The queue stays in the phone's own player ([exo]), which is
 * kept paused: shuffle, repeat, Up next and everything that listens to it work as always. Play, pause, place in the song
 * and volume are the TV's.
 */
@UnstableApi
class TvPlayer(
    private val exo: ExoPlayer, private val control: RendererControl, private val songs: TvSongs, private val server: SongServer,
    private val scope: CoroutineScope, volume: Int?, private val events: Events,
    private val now: () -> Long = SystemClock::elapsedRealtime,
) : ForwardingSimpleBasePlayer(exo) {
    interface Events {
        /** The song ended or couldn't play, and the queue is about to move on by itself. */
        fun movingOn()
        /** Repeat starts the same song again. */
        fun again(id: String)
        /** The sleep timer's "end of this song" was reached. */
        fun stoppedAtEnd()
        fun cantPlay(title: String)
        fun sendsAac(on: Boolean)
        fun volumeIs(percent: Int)
        fun setVolume(percent: Int)
        fun lost(title: String, positionMs: Long)
    }

    private var want = false
    private var loading = false
    private var ended = false
    /** The TV doesn't have the song (yet): Play sends it, starting at [startAt] of the whole song. */
    private var needsLoad = true
    private var startAt = 0L
    private var loadedId: String? = null
    private var watch: TvWatch? = null
    /** Sent once the TV plays: most refuse to jump before that. */
    private var seekTo: Long? = null
    private var asAac = false
    /** File types this device has refused, so the next song doesn't wait for the same refusal. */
    private val refused = mutableSetOf<String>()
    private var failures = 0
    private var volume = volume
    private var commandAt = 0L
    // the place in the song: [anchor] at [anchorAt], running on by itself while [running]
    private var anchor = 0L
    private var anchorAt = 0L
    private var running = false
    private var place: androidx.media3.common.SimpleBasePlayer.PositionSupplier = androidx.media3.common.SimpleBasePlayer.PositionSupplier.ZERO
    /** One command at a time, in the order given. */
    private val line = Mutex()
    private var loadJob: Job? = null
    private var pollJob: Job? = null

    private val song: Song? get() = exo.currentMediaItem?.toSong()
    private val trimStart get() = exo.currentMediaItem?.trim?.startMs ?: 0L
    val isWanted get() = want
    /** Where the song is now, counted like the phone's player does: from the trim's start. */
    val placeMs: Long get() = (whole() - trimStart).coerceAtLeast(0)
    private fun whole() = anchor + if (running) now() - anchorAt else 0

    private val queue = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            // the same song with a new trim or a new link: the TV just plays on
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED && mediaItem != null && mediaItem.mediaId == loadedId) return
            changed()
        }
    }

    /** Hands the music over. The phone plays until the TV has taken the song; throws when it doesn't. */
    suspend fun begin(play: Boolean) {
        startAt = exo.currentPosition.coerceAtLeast(0) + trimStart
        loadedId = exo.currentMediaItem?.mediaId
        val first = song
        if (play && first != null) {
            want = true
            send(first) {
                startAt = exo.currentPosition.coerceAtLeast(0) + trimStart
                exo.pause()
            }
        } else { exo.pause(); put(startAt, false) }
        // shortcut: the base class keeps its own listener on [exo] after [finish]; it does nothing then, one small object per connection
        exo.addListener(queue)
        // the phone may have moved to the next song meanwhile
        if (exo.currentMediaItem?.mediaId != loadedId) changed()
        pollJob = scope.launch { while (true) { delay(1_000); poll() } }
    }

    /** Stops following and lets go of the TV; the phone's player is left paused at the same place. */
    fun finish(stopTv: Boolean) {
        val at = placeMs
        exo.removeListener(queue)
        loadJob?.cancel(); pollJob?.cancel()
        running = false
        exo.seekTo(at)
        scope.launch { if (stopTv) quietly { control.stop() }; server.close() }
    }

    fun volumeIs(percent: Int) { if (volume != null && volume != percent) { volume = percent; invalidateState() } }

    // ---- sending songs ----

    private fun changed() {
        ended = false
        loadedId = exo.currentMediaItem?.mediaId
        startAt = exo.currentPosition.coerceAtLeast(0) + trimStart
        needsLoad = true
        put(startAt, false)
        if (loadedId == null) want = false
        if (want) load() else { loadJob?.cancel(); loading = false; command { control.stop() } }
        invalidateState()
    }

    private fun load(aac: Boolean = false) {
        val s = song ?: return
        loadJob?.cancel()
        loading = true
        ended = false
        loadedId = s.id
        put(startAt, false)
        invalidateState()
        loadJob = scope.launch {
            // the old song must not play on while the new one is looked up
            line.withLock { quietly { control.stop() } }
            delay(250) // several taps on Next only send the last song
            try { send(s, aac) } catch (e: CancellationException) { throw e } catch (e: Exception) {
                com.spotifry.music.data.Log.w("cast", "song=${s.id}: $e")
                loading = false
                // the poll waits while a song is being sent, so a TV that went away in between is noticed here
                if (e !is RendererException && gone()) { events.lost(s.title, placeMs); return@launch }
                cantPlay(refusedFile = e is RendererException)
            }
        }
    }

    private suspend fun gone() = try { control.state(); false } catch (e: CancellationException) { throw e } catch (_: RendererException) { false } catch (_: Exception) { true }

    private suspend fun send(s: Song, aac: Boolean = false, beforePlay: () -> Unit = {}) {
        loading = true
        var t = songs.track(s, aac)
        if (!t.aac && t.track.mime in refused && !s.isRadio) t = quietly { songs.track(s, true) } ?: t
        mime = t.track.mime
        val cover = songs.cover(s)?.let(server::add)
        line.withLock {
            control.load(server.add(t.track), s.title, s.artist, t.track.mime, cover)
            beforePlay()
            if (want) control.play()
        }
        asAac = t.aac
        events.sendsAac(asAac)
        needsLoad = false
        watch = TvWatch(now(), startAt)
        seekTo = startAt.takeIf { it > 1_500 && !s.isRadio }
        put(startAt, false)
        commandAt = now()
        invalidateState()
    }
    private var mime = ""

    private fun cantPlay(refusedFile: Boolean) {
        val s = song ?: return
        if (refusedFile && !asAac && !s.isRadio) { refused += mime; load(aac = true); return }
        events.cantPlay(s.title)
        // three in a row is the device, not the songs
        if (++failures < 3 && !s.isRadio && exo.hasNextMediaItem() && exo.nextMediaItemIndex != exo.currentMediaItemIndex) next()
        else { want = false; needsLoad = true; loading = false; put(startAt, false); invalidateState() }
    }

    private fun next() { events.movingOn(); exo.seekToNextMediaItem() }

    private fun songEnded() {
        val id = loadedId ?: return
        startAt = trimStart
        needsLoad = true
        val sameAgain = exo.repeatMode == Player.REPEAT_MODE_ONE || (exo.hasNextMediaItem() && exo.nextMediaItemIndex == exo.currentMediaItemIndex)
        if (exo.pauseAtEndOfMediaItems) {
            want = false
            events.stoppedAtEnd()
            if (!sameAgain && exo.hasNextMediaItem()) next() else { put(startAt, false); invalidateState() }
        } else if (sameAgain) { events.again(id); load() }
        else if (exo.hasNextMediaItem()) next()
        else { want = false; ended = true; put(startAt, false); invalidateState() }
    }

    // ---- following the TV ----

    private var misses = 0
    private var polls = 0

    private suspend fun poll() {
        val w = watch ?: return
        if (loading && needsLoad) return
        val state: TransportState
        val position: Long?
        try {
            state = control.state()
            position = if (state == TransportState.Playing) quietly { control.position() }?.positionMs else null
            if (++polls % 5 == 0) quietly { control.volume() }?.let(events::volumeIs)
            misses = 0
        } catch (e: CancellationException) { throw e } catch (_: RendererException) { misses = 0; return } catch (_: IOException) {
            if (++misses >= 3) events.lost(song?.title.orEmpty(), placeMs)
            return
        }
        // the answer is about a song that was replaced while asking
        if (w !== watch || needsLoad) return
        val radio = song?.isRadio == true
        val duration = song?.durationSec?.takeIf { it > 0 }?.times(1000)
        // right after a command the TV may still tell what it did before
        val settled = now() - commandAt > 3_000
        when (w.see(state, position, now(), duration, exo.currentMediaItem?.trim?.endMs)) {
            TvSays.Playing -> {
                loading = false
                failures = 0
                val jump = seekTo
                if (jump != null) { seekTo = null; w.moved(jump); commandAt = now(); command { control.seek(jump) } }
                if (!want && settled) want = true // someone pressed play on the TV's own remote
                if (want) {
                    val at = jump ?: w.positionMs
                    // the TV counts whole seconds, so small differences would only make the bar stutter
                    if (!running || (settled && kotlin.math.abs(whole() - at) > 1_800)) put(at, true)
                }
            }
            TvSays.Paused -> if (want && settled) { want = false; put(w.positionMs, false) }
            TvSays.Loading -> if (want) { loading = true; put(whole(), false) }
            TvSays.CantPlay -> if (want) { needsLoad = true; cantPlay(refusedFile = true); return }
            TvSays.Ended -> if (radio) stoppedThere(0) else if (want) { songEnded(); return } else stoppedThere(w.positionMs)
            TvSays.Stopped -> if (settled) stoppedThere(w.positionMs)
        }
        invalidateState()
    }

    /** Stopped on the TV itself, or it gave up a long pause: Play sends the song again from there. */
    private fun stoppedThere(at: Long) { want = false; loading = false; needsLoad = true; startAt = at; put(at, false) }

    private fun put(ms: Long, runs: Boolean) {
        anchor = ms; anchorAt = now(); running = runs
        val shown = (ms - trimStart).coerceAtLeast(0)
        place = if (runs) androidx.media3.common.SimpleBasePlayer.PositionSupplier.getExtrapolating(shown, 1f) else androidx.media3.common.SimpleBasePlayer.PositionSupplier.getConstant(shown)
    }

    private fun command(block: suspend () -> Unit) { scope.launch { line.withLock { quietly { block() } } } }

    /** A refused or lost command: the poll sees what the TV really does, and notices when it is gone. */
    private suspend fun <T> quietly(block: suspend () -> T): T? = try { block() } catch (e: CancellationException) { throw e } catch (_: Exception) { null }

    // ---- what the session sees and asks ----

    override fun getState(): State {
        val s = super.getState()
        val hasVolume = volume != null
        val commands = s.availableCommands.buildUpon().remove(Player.COMMAND_SET_SPEED_AND_PITCH)
            .addIf(Player.COMMAND_GET_DEVICE_VOLUME, hasVolume).addIf(Player.COMMAND_SET_DEVICE_VOLUME_WITH_FLAGS, hasVolume)
            .addIf(Player.COMMAND_ADJUST_DEVICE_VOLUME_WITH_FLAGS, hasVolume)
            // the phone only calls a song seekable once it has loaded it itself, which it needn't here
            .addIf(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM, song != null && song?.isRadio != true)
        val b = s.buildUpon().setAvailableCommands(commands.build())
            .setPlayerError(null)
            .setPlayWhenReady(want, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackSuppressionReason(Player.PLAYBACK_SUPPRESSION_REASON_NONE)
            .setPlaybackState(if (s.timeline.isEmpty) Player.STATE_IDLE else if (ended) Player.STATE_ENDED else if (loading) Player.STATE_BUFFERING else Player.STATE_READY)
            .setIsLoading(false)
            .setPlaybackParameters(PlaybackParameters.DEFAULT)
            .setContentPositionMs(place).setContentBufferedPositionMs(place)
            .setTotalBufferedDurationMs(androidx.media3.common.SimpleBasePlayer.PositionSupplier.ZERO)
            // makes the phone's volume keys change the TV's volume
            .setDeviceInfo(DeviceInfo.Builder(DeviceInfo.PLAYBACK_TYPE_REMOTE).setMinVolume(0).setMaxVolume(if (volume != null) 100 else 0).build())
            .setDeviceVolume(volume ?: 0).setIsDeviceMuted(false)
        return b.build()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        want = playWhenReady
        commandAt = now()
        if (playWhenReady) {
            failures = 0
            if (needsLoad) { if (!loading) load() } else command { control.play() }
        } else {
            put(whole(), false)
            if (needsLoad) { loadJob?.cancel(); loading = false; command { control.stop() } } else command { control.pause() }
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        if (mediaItemIndex == C.INDEX_UNSET) return Futures.immediateVoidFuture()
        if (mediaItemIndex != exo.currentMediaItemIndex) {
            exo.seekTo(mediaItemIndex, positionMs)
            return Futures.immediateVoidFuture()
        }
        val at = (if (positionMs == C.TIME_UNSET) 0 else positionMs) + trimStart
        ended = false
        if (song?.isRadio == true) return Futures.immediateVoidFuture()
        if (needsLoad) { startAt = at; put(at, false) }
        else {
            put(at, running)
            commandAt = now()
            // a jump before the TV has started waits for it
            if (watch?.started == true) { watch?.moved(at); command { control.seek(at) } } else seekTo = at
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleSetMediaItems(mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long): ListenableFuture<*> {
        loadedId = null // a new list starts its song, even when that is the one playing
        return super.handleSetMediaItems(mediaItems, startIndex, startPositionMs)
    }

    override fun handleStop(): ListenableFuture<*> { handleSetPlayWhenReady(false); return Futures.immediateVoidFuture() }

    override fun handleSetDeviceVolume(deviceVolume: Int, flags: Int): ListenableFuture<*> { events.setVolume(deviceVolume); return Futures.immediateVoidFuture() }
    override fun handleIncreaseDeviceVolume(flags: Int) = handleSetDeviceVolume((volume ?: 0) + VOLUME_STEP, flags)
    override fun handleDecreaseDeviceVolume(flags: Int) = handleSetDeviceVolume((volume ?: 0) - VOLUME_STEP, flags)

    private companion object { const val VOLUME_STEP = 4 }
}
