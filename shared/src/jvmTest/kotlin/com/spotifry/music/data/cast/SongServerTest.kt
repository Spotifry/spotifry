package com.spotifry.music.data.cast

import java.net.InetAddress
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SongServerTest {
    private val server = SongServer(InetAddress.getByName("127.0.0.1"))
    private val song = ByteArray(100_000) { (it % 251).toByte() }
    private val track = SongServer.Track("audio/flac", song.size.toLong()) { from -> song.inputStream().apply { skip(from) } }
    @After fun stop() = server.close()

    private fun get(url: String, range: String? = null, method: String = "GET") =
        OkHttpClient().newCall(Request.Builder().url(url).method(method, null).apply { if (range != null) header("Range", range) }.build()).execute()

    @Test fun theTvGetsTheWholeSong() = get(server.add(track)).use {
        assertEquals(200, it.code)
        assertEquals("audio/flac", it.header("Content-Type"))
        assertArrayEquals(song, it.body!!.bytes())
    }

    @Test fun aPartOfTheSongIsWhatSeekingAsksFor() = get(server.add(track), "bytes=500-999").use {
        assertEquals(206, it.code)
        assertEquals("bytes 500-999/100000", it.header("Content-Range"))
        assertArrayEquals(song.copyOfRange(500, 1000), it.body!!.bytes())
    }

    @Test fun onlyAddressesItGaveOutAnswer() {
        val url = server.add(track)
        get(url.substringBeforeLast('/') + "/00000000000000000000000000000000.flac").use { assertEquals(404, it.code) }
        get(url.substringBeforeLast('/') + "/../etc/passwd").use { assertEquals(404, it.code) }
        // and the oldest stop working
        repeat(6) { server.add(track) }
        get(url).use { assertEquals(404, it.code) }
    }

    @Test fun askingOnlyAboutTheSongSendsNoMusic() = get(server.add(track), method = "HEAD").use {
        assertEquals("100000", it.header("Content-Length"))
        assertEquals(0, it.body!!.bytes().size)
    }

    @Test fun aLiveStationHasNoLengthAndNoParts() {
        get(server.add(SongServer.Track("audio/mpeg", null) { song.inputStream() }), "bytes=0-").use {
            assertEquals(200, it.code)
            assertNull(it.header("Content-Length"))
            assertArrayEquals(song, it.body!!.bytes())
        }
    }

    @Test fun aSongThatCantBeReadIsAnError() =
        get(server.add(SongServer.Track("audio/mpeg", 10) { throw java.io.IOException("gone") })).use { assertEquals(502, it.code) }

    @Test fun ranges() {
        assertEquals(5L..99L, SongServer.parseRange("bytes=5-", 100))
        assertEquals(90L..99L, SongServer.parseRange("bytes=-10", 100))
        assertEquals(5L..99L, SongServer.parseRange("bytes=5-500", 100))
        assertTrue(SongServer.parseRange("bytes=100-", 100)!!.isEmpty())
        assertNull(SongServer.parseRange("bytes=1-2,5-6", 100))
        assertNull(SongServer.parseRange("bytes=-", 100))
    }

    @Test fun theFirstBytesSayWhatAFileIs() {
        fun type(s: String) = SongServer.audioType(s.toByteArray(Charsets.ISO_8859_1))
        assertEquals("audio/flac", type("fLaC\u0000\u0000"))
        assertEquals("audio/mp4", type("\u0000\u0000\u0000\u0018ftypdash"))
        assertEquals("audio/webm", type("\u001A\u0045\u00DF\u00A3aaaa"))
        assertEquals("audio/mpeg", type("ID3\u0004"))
        assertEquals("audio/mpeg", type("\u00FF\u00FB\u0090"))
        assertEquals("audio/aac", type("\u00FF\u00F1\u0050"))
        assertNull(type("<html>"))
        assertNull(type(""))
    }
}
