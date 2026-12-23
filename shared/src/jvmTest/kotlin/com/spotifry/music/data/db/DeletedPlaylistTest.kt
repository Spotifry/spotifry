package com.spotifry.music.data.db

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.spotifry.music.data.SpotifyPlaylist
import com.spotifry.music.data.SpotifyTrack
import com.spotifry.music.data.source.MusicSource
import com.spotifry.music.data.source.ResolvedStream
import com.spotifry.music.data.source.Song
import com.spotifry.music.ui.playlists.ImportState
import com.spotifry.music.ui.playlists.PlaylistImport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DeletedPlaylistTest {
    private val db = Room.inMemoryDatabaseBuilder<AppDatabase>(factory = { AppDatabase_Impl() })
        .setDriver(BundledSQLiteDriver()).setQueryCoroutineContext(Dispatchers.IO).build()
    private val scope = CoroutineScope(Dispatchers.Default + Job())
    private val dao = db.playlists()

    @Before fun song() = runBlocking { db.songs().upsert(Song("a", "A", "B", 200, null).toEntity()) }
    @After fun close() { scope.coroutineContext[Job]!!.cancel(); db.close() }

    @Test fun adding_to_a_deleted_playlist_returns_false() = runBlocking<Unit> {
        val id = dao.create("Mix"); dao.delete(id)
        assertFalse(dao.addSong(id, "a"))
        assertEquals(null, dao.row(id, "a"))
    }

    @Test fun undo_in_a_deleted_playlist_returns_false() = runBlocking<Unit> {
        val id = dao.create("Mix"); dao.addSong(id, "a")
        val row = dao.row(id, "a")!!
        dao.delete(id)
        assertFalse(dao.putBack(row))
        assertEquals(null, dao.row(id, "a"))
    }

    @Test fun adding_a_song_already_there_returns_true() = runBlocking<Unit> {
        val id = dao.create("Mix")
        assertTrue(dao.addSong(id, "a"))
        assertTrue(dao.addSong(id, "a"))
        assertTrue(dao.putBack(dao.row(id, "a")!!))
        assertEquals(listOf("a"), dao.observeSongs(id).first().map { it.id })
    }

    @Test fun import_into_a_deleted_playlist_stops() = runBlocking<Unit> {
        val searched = mutableListOf<String>()
        val source = object : MusicSource {
            override suspend fun search(query: String): List<Song> {
                synchronized(searched) { searched += query }
                // the fourth track is in the second group of three
                if (query.startsWith("Found4")) dao.observePlaylists().first().forEach { dao.delete(it.id) }
                return listOf(Song("yt-${query.take(6)}", query.substringBefore(' '), "A", 200, null))
            }
            override suspend fun resolve(song: Song, low: Boolean): ResolvedStream = error("unused")
            override suspend fun related(song: Song): List<Song> = emptyList()
        }
        val tracks = (1..7).map { SpotifyTrack("Found$it", "A", 201) }
        val import = PlaylistImport(scope, { SpotifyPlaylist("Gone", tracks) }, source, dao, db.songs())

        import.start("https://open.spotify.com/playlist/abc123")
        val end = withTimeout(5_000) { import.state.first { it is ImportState.Failed || it is ImportState.Done } }
        assertEquals(ImportState.Failed("That playlist was deleted."), end)
        assertFalse(searched.any { it.startsWith("Found7") })
    }
}
