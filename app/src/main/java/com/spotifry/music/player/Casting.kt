package com.spotifry.music.player

import com.spotifry.music.data.cast.Renderer
import com.spotifry.music.data.cast.RendererControl
import com.spotifry.music.data.cast.RendererFinder
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

/** The song that was playing when [device] stopped answering, and where it was. */
data class LostTv(val device: Renderer, val title: String, val positionMs: Long)

/** What the Audio output sheet shows about TVs and speakers. */
data class CastState(
    val devices: List<Renderer> = emptyList(),
    val searching: Boolean = false,
    /** The id of the device being connected to, and of the last one that couldn't be. */
    val connecting: String? = null,
    val failed: String? = null,
    /** Where the music plays; null is the phone. */
    val on: Renderer? = null,
    /** 0 to 100, or null when the device doesn't let the phone change it. */
    val volume: Int? = null,
    /** The song goes to the device as AAC, because it can't play the copy the phone plays. */
    val asAac: Boolean = false,
    val lost: LostTv? = null,
)

/** Finds TVs and speakers and moves the music to one and back. The playback service does the playing (see [Host]). */
class Casting(client: OkHttpClient) {
    interface Host {
        /** Moves the music to the device; throws when that fails, with the phone playing on as before. */
        suspend fun start(control: RendererControl, device: Renderer, volume: Int?, play: Boolean)
        /** Brings the music back to the phone at the same moment of the song, going on when it was playing or [play] is set. */
        fun stop(play: Boolean)
    }

    // a TV on the same Wi-Fi answers in milliseconds; one that was switched off must not hold things up for 10 s
    private val client = client.newBuilder().connectTimeout(3, TimeUnit.SECONDS).callTimeout(5, TimeUnit.SECONDS).build()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow(CastState())
    val state: StateFlow<CastState> = _state.asStateFlow()
    var host: Host? = null
    private var searching: Job? = null
    private var connecting: Job? = null
    private var volumeJob: Job? = null
    private var control: RendererControl? = null

    fun search() {
        if (searching?.isActive == true) return
        _state.update { it.copy(searching = true, failed = null) }
        searching = scope.launch {
            // no network at all is the same to the listener as nothing found
            val found = try { RendererFinder(client).find() } catch (e: CancellationException) { throw e } catch (_: Exception) { emptyList() }
            _state.update { it.copy(devices = found, searching = false) }
        }
    }

    /** [play] starts the music even if it was paused. */
    fun connect(device: Renderer, play: Boolean = false) {
        val host = host ?: return
        connecting?.cancel()
        _state.update { it.copy(connecting = device.id, failed = null) }
        connecting = scope.launch {
            val control = RendererControl(client, device)
            try {
                control.state() // is it there at all
                val volume = try { control.volume() } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
                host.start(control, device, volume, play)
                this@Casting.control = control
                _state.update { it.copy(connecting = null, on = device, volume = volume, lost = null) }
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                com.spotifry.music.data.Log.w("cast", "connecting: $e")
                _state.update { it.copy(connecting = null, failed = device.id) }
            }
        }
    }

    /** "Play on this phone". */
    fun leave(play: Boolean = false) {
        connecting?.cancel()
        _state.update { it.copy(connecting = null) }
        host?.stop(play)
        ended(null)
    }

    fun setVolume(percent: Int) {
        val control = control ?: return
        val v = percent.coerceIn(0, 100)
        if (_state.value.volume == null) return
        _state.update { it.copy(volume = v) }
        // a drag gives many values; only the one it rests on, or passes slowly, is sent
        volumeJob?.cancel()
        volumeJob = scope.launch { delay(80); try { control.setVolume(v) } catch (e: CancellationException) { throw e } catch (_: Exception) { } }
    }

    /** The device's own remote changed the volume; ignored while the listener is changing it here. */
    fun volumeIs(percent: Int) { if (volumeJob?.isActive != true) _state.update { if (it.volume == null) it else it.copy(volume = percent) } }
    fun sendsAac(on: Boolean) = _state.update { it.copy(asAac = on) }
    /** The music is back on the phone: [lost] says why when the listener didn't ask for it. */
    fun ended(lost: LostTv?) { control = null; volumeJob?.cancel(); _state.update { it.copy(on = null, volume = null, asAac = false, lost = lost) } }
    fun forgetLost() { if (_state.value.lost != null) _state.update { it.copy(lost = null) } }
}
