package com.spotifry.music.player

import android.os.Looper
import androidx.media3.common.Player
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import com.spotifry.music.data.cast.Renderer
import com.spotifry.music.data.cast.RendererControl
import com.spotifry.music.data.cast.SongServer
import com.spotifry.music.data.source.Song
import java.net.InetAddress
import java.net.URL
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The TV's player against a pretend TV that really fetches the songs. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class TvPlayerTest {
    private class Tv : Dispatcher() {
        @Volatile var state = "NO_MEDIA_PRESENT"
        @Volatile var at = 0
        @Volatile var refuses = ""
        val loaded = java.util.concurrent.CopyOnWriteArrayList<String>()
        val sent = java.util.concurrent.CopyOnWriteArrayList<String>()
        private var url = ""
        override fun dispatch(request: RecordedRequest): MockResponse {
            val action = request.getHeader("SOAPACTION")!!.substringAfter('#').trim('"')
            val body = request.body.readUtf8()
            sent += action
            var values = ""
            when (action) {
                "SetAVTransportURI" -> {
                    url = Regex("<CurrentURI>(.*?)</CurrentURI>").find(body)!!.groupValues[1]
                    if (refuses.isNotEmpty() && url.endsWith(refuses)) return MockResponse().setResponseCode(500).setBody("<e><errorCode>714</errorCode></e>")
                    loaded += URL(url).readText(); state = "STOPPED"; at = 0
                }
                "Play" -> state = "PLAYING"
                "Pause" -> state = "PAUSED_PLAYBACK"
                "Stop" -> state = "STOPPED"
                "Seek" -> at = Regex("(\\d+):(\\d+):(\\d+)").find(body)!!.groupValues.let { it[1].toInt() * 3600 + it[2].toInt() * 60 + it[3].toInt() }
                "GetTransportInfo" -> values = "<CurrentTransportState>$state</CurrentTransportState>"
                "GetPositionInfo" -> values = "<RelTime>0:%02d:%02d</RelTime>".format(at / 60, at % 60)
                "GetVolume" -> values = "<CurrentVolume>30</CurrentVolume>"
            }
            return MockResponse().setBody("""<s:Envelope xmlns:s="x"><s:Body><u:${action}Response xmlns:u="y">$values</u:${action}Response></s:Body></s:Envelope>""")
        }
    }

    private val tv = Tv()
    private val web = MockWebServer().apply { dispatcher = tv }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var exo: ExoPlayer
    private lateinit var player: TvPlayer
    private val refused = mutableListOf<String>()
    private var lost: Long? = null
    private var aac = false
    private val events = object : TvPlayer.Events {
        override fun movingOn() {}
        override fun again(id: String) {}
        override fun stoppedAtEnd() {}
        override fun cantPlay(title: String) { refused += title }
        override fun sendsAac(on: Boolean) { aac = on }
        override fun volumeIs(percent: Int) {}
        override fun setVolume(percent: Int) {}
        override fun lost(title: String, positionMs: Long) { lost = positionMs }
    }

    @Before fun start() {
        web.start(InetAddress.getByName("127.0.0.1"), 0)
        exo = ExoPlayer.Builder(ApplicationProvider.getApplicationContext()).build()
        exo.setMediaItems((1..3).map { Song("s$it", "Song $it", "Band", 200, null).toMediaItem(null) })
        val flac = DataSource.Factory { ByteArrayDataSource("fLaC a whole song".toByteArray()) }
        val m4a = DataSource.Factory { ByteArrayDataSource("0000ftyp a song in aac".toByteArray()) }
        val songs = TvSongs(flac, m4a, flac, { com.spotifry.music.data.source.ResolvedStream("https://a.example/x", "audio/mp4", 128, Long.MAX_VALUE) }, {})
        val control = RendererControl(OkHttpClient(), Renderer("tv", "TV", null, web.url("/t").toString(), web.url("/v").toString()))
        player = TvPlayer(exo, control, songs, SongServer(InetAddress.getByName("127.0.0.1")), scope, 30, events)
    }

    @After fun stop() { player.finish(false); scope.cancel(); exo.release(); runCatching { web.shutdown() } }

    /** Lets real network threads and the pretend clock both move until [ok]. */
    private fun until(what: String, ok: () -> Boolean) {
        repeat(200) { shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS); if (ok()) return; Thread.sleep(10) }
        throw AssertionError("never: $what; sent ${tv.sent}")
    }

    private fun play() { scope.launch { player.begin(true) }; until("playing") { player.isPlaying } }

    @Test fun theTvFetchesTheSongAndGetsTheNextOneAtTheEnd() {
        play()
        assertEquals("fLaC a whole song", tv.loaded.single())
        assertFalse(exo.playWhenReady)
        tv.at = 198
        until("near the end") { player.currentPosition > 190_000 }
        tv.state = "STOPPED"
        until("second song") { exo.currentMediaItemIndex == 1 && tv.loaded.size == 2 && player.isPlaying }
        assertTrue(player.currentPosition < 10_000)
    }

    @Test fun pauseSeekAndNextGoToTheTv() {
        play()
        player.pause()
        until("paused") { tv.state == "PAUSED_PLAYBACK" }
        assertFalse(player.isPlaying)
        player.seekTo(65_000)
        until("seek") { tv.at == 65 }
        assertEquals(65_000, player.currentPosition)
        player.play()
        until("playing again") { tv.state == "PLAYING" && player.isPlaying }
        player.seekToNextMediaItem()
        until("next") { tv.loaded.size == 2 && player.isPlaying && exo.currentMediaItemIndex == 1 }
    }

    @Test fun pauseOnTheTvsOwnRemoteShowsHere() {
        play()
        until("settled") { shadowOf(Looper.getMainLooper()).idleFor(4, TimeUnit.SECONDS); true }
        tv.state = "PAUSED_PLAYBACK"
        until("paused here") { !player.playWhenReady }
        tv.state = "PLAYING"
        until("playing here") { player.isPlaying }
    }

    @Test fun aRefusedFlacGoesAsAac() {
        tv.refuses = ".flac"
        scope.launch { runCatching { player.begin(false) } }
        until("begun") { player.playbackState == Player.STATE_READY }
        player.play()
        until("aac") { player.isPlaying }
        assertTrue(aac)
        assertTrue(tv.loaded.single().contains("aac"))
        assertTrue(refused.isEmpty())
    }

    @Test fun aSilentTvIsLostWhereItWas() {
        play()
        tv.at = 72
        until("at 1:12") { player.currentPosition >= 72_000 }
        web.shutdown()
        until("lost") { lost != null }
        assertTrue(lost!! >= 72_000)
    }

    @Test fun theLastSongEndsTheQueue() {
        exo.seekTo(2, 0)
        play()
        tv.at = 199
        until("near the end") { player.currentPosition > 190_000 }
        tv.state = "STOPPED"
        until("ended") { player.playbackState == Player.STATE_ENDED }
        assertFalse(player.playWhenReady)
    }
}
