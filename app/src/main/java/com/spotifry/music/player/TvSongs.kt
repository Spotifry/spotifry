package com.spotifry.music.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceInputStream
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import com.spotifry.music.data.cast.SongServer
import com.spotifry.music.data.source.NoAudioException
import com.spotifry.music.data.source.Song
import com.spotifry.music.data.source.isLocal
import com.spotifry.music.data.source.isRadio
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A song ready for the TV to fetch from the phone; [aac] when it isn't the copy the phone itself would play. */
class TvTrack(val track: SongServer.Track, val aac: Boolean)

/**
 * Songs as a TV can fetch them, read the way the phone's own player reads them ([songs]: saved file, song cache, or the
 * link), so nothing already on the phone is downloaded again. [network] reads plain links.
 */
@UnstableApi
class TvSongs(
    private val songs: DataSource.Factory, private val network: DataSource.Factory, private val covers: DataSource.Factory,
    private val aac: suspend (Song) -> com.spotifry.music.data.source.ResolvedStream?,
    /** The link kept for a song was refused: forget it, so the next read looks it up again. */
    private val forgetLink: (String) -> Unit,
) {
    /** [wantAac]: the device refused the usual copy. */
    suspend fun track(song: Song, wantAac: Boolean): TvTrack = withContext(Dispatchers.IO) {
        if (song.isRadio) return@withContext TvTrack(station(song), false)
        val own = if (wantAac) null else try { ownCopy(song) } catch (e: IOException) {
            // a DASH playlist has no single file to send, so AAC takes its place; anything else is a real failure
            if (generateSequence<Throwable>(e) { it.cause }.any { it is DashCopyException }) null else throw e
        }
        if (own != null && own.mime != "audio/webm") return@withContext TvTrack(own, false)
        // Opus in WebM, the usual YouTube copy, plays on hardly any TV
        val converted = try { aacCopy(song) } catch (e: IOException) { if (own == null) throw e else null }
        if (converted != null) TvTrack(converted, true) else TvTrack(own ?: throw NoAudioException("no copy of ${song.id} a TV can play"), false)
    }

    /** The song's picture, or null when there is none to read. */
    suspend fun cover(song: Song): SongServer.Track? = withContext(Dispatchers.IO) {
        val uri = song.localThumbPath?.let { java.io.File(it) }?.takeIf { it.exists() }?.let(Uri::fromFile) ?: song.thumbnailUrl?.let(Uri::parse) ?: return@withContext null
        try {
            val bytes = read(covers, DataSpec(uri)).use { it.readBytes() }
            val png = bytes.size > 3 && bytes[1] == 'P'.code.toByte() && bytes[2] == 'N'.code.toByte()
            SongServer.Track(if (png) "image/png" else "image/jpeg", bytes.size.toLong()) { from -> bytes.inputStream().apply { skip(from) } }
        } catch (_: IOException) { null }
    }

    private fun ownCopy(song: Song): SongServer.Track {
        val item = song.toMediaItem(null).localConfiguration!!
        fun spec(from: Long) = DataSpec.Builder().setUri(item.uri).setKey(item.customCacheKey).setPosition(from).build()
        val (head, length) = retried(song) { peek(songs, spec(0)) }
        // an MP3 with no tag can start with anything the player would skip over
        return SongServer.Track(SongServer.audioType(head) ?: "audio/mpeg", length) { from -> retried(song) { read(songs, spec(from)) } }
    }

    private suspend fun aacCopy(song: Song): SongServer.Track? {
        if (song.isLocal) return null
        val link = aac(song) ?: return null
        fun spec(from: Long) = DataSpec.Builder().setUri(Uri.parse(if (from == 0L) openRange(link.url) else link.url)).setPosition(from).build()
        val (_, length) = peek(network, spec(0))
        return SongServer.Track("audio/mp4", length) { from -> read(network, spec(from)) }
    }

    private fun station(song: Song): SongServer.Track {
        val spec = DataSpec(Uri.parse(song.streamUrl ?: throw IOException("station without an address")))
        val source = network.createDataSource()
        val type = try { source.open(spec); source.responseHeaders.entries.firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }?.value?.firstOrNull() } finally { source.close() }
        return SongServer.Track(type?.substringBefore(';')?.trim()?.replace("audio/aacp", "audio/aac") ?: "audio/mpeg", null) { read(network, spec) }
    }

    /** Once more after the two failures a second try mends: a refused link, and a song that now comes from another source. */
    private fun <T> retried(song: Song, block: () -> T): T = try { block() } catch (e: IOException) {
        val causes = generateSequence<Throwable>(e) { it.cause }.toList()
        if (causes.any { it is HttpDataSource.InvalidResponseCodeException }) forgetLink(song.id) else if (causes.none { it is SourceChangedException }) throw e
        block()
    }

    private fun peek(from: DataSource.Factory, spec: DataSpec): Pair<ByteArray, Long?> {
        val source = from.createDataSource()
        try {
            val length = source.open(spec)
            val head = ByteArray(12)
            var n = 0
            while (n < head.size) { val r = source.read(head, n, head.size - n); if (r < 0) break; n += r }
            return head to length.takeIf { it != C.LENGTH_UNSET.toLong() }
        } finally { source.close() }
    }

    private fun read(from: DataSource.Factory, spec: DataSpec): InputStream = DataSourceInputStream(from.createDataSource(), spec).apply {
        try { open() } catch (e: IOException) { close(); throw e }
    }
}
