package com.spotifry.music.data.db

import androidx.room.Dao
import androidx.room.Query
import androidx.room.SkipQueryVerification
import androidx.room.Transaction
import com.spotifry.music.data.LOCAL_PREFIX
import com.spotifry.music.data.source.Song
import com.spotifry.music.data.sync.FoundItems
import com.spotifry.music.data.sync.ItemKey
import com.spotifry.music.data.sync.Items
import com.spotifry.music.data.sync.NEW_PLAYLIST
import com.spotifry.music.data.sync.SyncChanges
import com.spotifry.music.data.sync.SyncLibrary
import com.spotifry.music.data.sync.SyncOutside
import com.spotifry.music.data.sync.differences
import com.spotifry.music.data.sync.hasSyncDetails
import com.spotifry.music.data.sync.isSyncId
import com.spotifry.music.data.sync.songIds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class SyncCopyRow(val kind: String, val key: String, val value: String)
data class SyncPlaylistRow(val uid: String, val localId: Long)
data class SyncLocalRow(val uid: String, val count: Int)
data class SyncClearedRow(val id: String, val at: Long)

/** Everything one comparison needs from music.db, read together. */
class SyncRead(
    val songs: List<SongEntity>, val playlists: List<PlaylistEntity>, val playlistSongs: List<PlaylistSongEntity>,
    val history: List<HistoryEntity>, val plays: List<PlayCountEntity>, val listens: List<ListenEntity>, val notes: List<SongNoteEntity>,
    val cleared: SyncClearedRow?, val uids: List<SyncPlaylistRow>, val copy: Items, val localBefore: Map<String, Int>, val first: Boolean,
)

/** The library as sync items, and what changed since the last sync. Room doesn't know the sync_ tables ([AppDatabase.SYNC_TABLES]). */
@Dao
abstract class SyncDao(private val db: AppDatabase) {
    @SkipQueryVerification @Query("SELECT syncId FROM sync_state LIMIT 1") protected abstract suspend fun syncId(): String?
    @SkipQueryVerification @Query("SELECT kind, `key`, value FROM sync_copy") protected abstract suspend fun copyRows(): List<SyncCopyRow>
    @SkipQueryVerification @Query("SELECT uid, localId FROM sync_playlists") protected abstract suspend fun playlistRows(): List<SyncPlaylistRow>
    @SkipQueryVerification @Query("SELECT uid, count FROM sync_local") protected abstract suspend fun localRows(): List<SyncLocalRow>
    @SkipQueryVerification @Query("SELECT id, at FROM sync_cleared LIMIT 1") protected abstract suspend fun clearedRow(): SyncClearedRow?

    @SkipQueryVerification @Query("DELETE FROM sync_copy") protected abstract suspend fun dropCopy()
    @SkipQueryVerification @Query("DELETE FROM sync_playlists") protected abstract suspend fun dropUids()
    @SkipQueryVerification @Query("DELETE FROM sync_local") protected abstract suspend fun dropLocalCounts()
    @SkipQueryVerification @Query("UPDATE sync_state SET syncId = NULL") protected abstract suspend fun dropSyncId()
    @SkipQueryVerification @Query("DELETE FROM sync_cleared") protected abstract suspend fun dropCleared()
    @SkipQueryVerification @Query("INSERT INTO sync_cleared (id, at) VALUES (:id, :at)") protected abstract suspend fun insertCleared(id: String, at: Long)

    suspend fun library(outside: SyncOutside): SyncLibrary = withContext(Dispatchers.IO) { listed(outside, outside.read(), read(startOver = false)) }

    /** Forgets the last sync when a settings file lost its stamp. */
    suspend fun changes(outside: SyncOutside): SyncChanges = withContext(Dispatchers.IO) {
        val startOver = !outside.stamped
        val found = outside.read()
        val r = read(startOver)
        val d = differences(r.copy, listed(outside, found, r), r.localBefore)
        val named = d.set.flatMapTo(HashSet()) { (k, v) -> songIds(k, v) }
        val songs = r.songs.filter { it.id in named }.map { Song(it.id, it.title, it.artist, it.durationSec, it.thumbnailUrl) }.filter(::hasSyncDetails)
        SyncChanges(d.set, d.gone, d.keep, songs, r.first)
    }

    /** Clears what was listened to; the new marker ([id], random) tells the desktop to do the same. */
    @Transaction
    open suspend fun clearListening(id: String, at: Long) {
        db.history().clear()
        db.plays().clear()
        db.listens().clear()
        dropCleared()
        insertCleared(id, at)
    }

    @Transaction
    protected open suspend fun read(startOver: Boolean): SyncRead {
        if (startOver && syncId() != null) {
            dropCopy()
            dropUids()
            dropLocalCounts()
            dropSyncId()
        }
        val b = db.backup()
        return SyncRead(
            b.songs(), b.playlists(), b.playlistSongs(), b.history(), b.plays(), b.listens(), b.notes(), clearedRow(), playlistRows(),
            copyRows().associate { ItemKey(it.kind, it.key) to it.value }, localRows().associate { it.uid to it.count }, first = syncId() == null,
        )
    }

    /** Adds what music.db holds to [found]. Hashes pictures, so it runs after the transaction. */
    private fun listed(outside: SyncOutside, found: FoundItems, r: SyncRead): SyncLibrary {
        val uids = r.uids.associate { it.localId to it.uid }
        val rows = r.playlistSongs.groupBy { it.playlistId }
        val localCounts = HashMap<String, Int>()
        for (p in r.playlists) {
            val uid = uids[p.id] ?: "$NEW_PLAYLIST${p.id}"
            val item = ItemKey("playlist", uid)
            val (local, songs) = rows[p.id].orEmpty().partition { it.songId.startsWith(LOCAL_PREFIX) }
            if (local.isNotEmpty()) localCounts[uid] = local.size
            val (cover, logo) = with(outside) {
                found.picture(item, "cover", playlistCovers, p.cover) to found.picture(item, "nameLogo", playlistLogos, p.nameLogo)
            }
            found.put("playlist", uid, mapOf(
                "name" to p.name, "createdAt" to p.createdAt, "nameStyle" to p.nameStyle, "nameShow" to p.nameShow, "logoTint" to p.logoTint,
                "cover" to cover, "nameLogo" to logo,
            ))
            if (item in found.leftOut) continue
            songs.forEach { found.put("member", "$uid/${it.songId}", mapOf("addedAt" to it.addedAt), song = it.songId) }
            found.put("order", uid, songs.map { it.songId }.filter(::isSyncId))
        }
        r.songs.filter { it.isSaved }.forEach { found.put("saved", it.id, mapOf("savedAt" to (it.savedAt ?: 0))) }
        r.notes.forEach { found.put("note", it.songId, mapOf("text" to it.text, "editedAt" to it.editedAt)) }
        r.plays.forEach { found.put("play", it.songId, mapOf("count" to it.count, "lastPlayedAt" to it.lastPlayedAt)) }
        r.listens.forEach {
            found.put("listen", it.startedAt.toString(), mapOf("songId" to it.songId, "secondsHeard" to it.secondsHeard, "skipped" to it.skipped), song = it.songId)
        }
        r.history.forEach { found.put("history", it.songId, mapOf("playedAt" to it.playedAt)) }
        r.cleared?.let { found.put("cleared", "listening", mapOf("id" to it.id, "at" to it.at)) }
        found.fillMissing(r.copy)
        return SyncLibrary(found.items, localCounts, found.leftOut, found.unread)
    }
}
