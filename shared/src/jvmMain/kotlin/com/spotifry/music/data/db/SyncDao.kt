package com.spotifry.music.data.db

import androidx.room.Dao
import androidx.room.Query
import androidx.room.SkipQueryVerification
import androidx.room.Transaction
import androidx.room.Upsert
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
import com.spotifry.music.data.sync.songIds
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class SyncCopyRow(val kind: String, val key: String, val value: String)
data class SyncPlaylistRow(val uid: String, val localId: Long)
data class SyncLocalRow(val uid: String, val count: Int)
data class SyncClearedRow(val id: String, val at: Long)
/** [desktop] and [phoneKey] are key ids, in hex; [name] and [address] are the desktop's. Not a data class: its text would show them. */
class SyncPairRow(val desktop: String?, val phoneKey: String?, val name: String?, val address: String?, val syncId: String?, val lastAt: Long?)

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

    /** Null on a phone that isn't paired. */
    @SkipQueryVerification @Query("SELECT desktop, phoneKey, name, address, syncId, lastAt FROM sync_state LIMIT 1") abstract suspend fun pair(): SyncPairRow?
    @SkipQueryVerification @Query("INSERT INTO sync_state (id, desktop, phoneKey, name, address) VALUES (1, :desktop, :phoneKey, :name, :address)")
    abstract suspend fun putPair(desktop: String, phoneKey: String, name: String, address: String)
    @SkipQueryVerification @Query("UPDATE sync_state SET address = :address") abstract suspend fun putAddress(address: String)
    @SkipQueryVerification @Query("UPDATE sync_state SET lastAt = :at") abstract suspend fun putLastAt(at: Long)

    @SkipQueryVerification @Query("DELETE FROM sync_state") protected abstract suspend fun dropState()
    @SkipQueryVerification @Query("DELETE FROM sync_copy") protected abstract suspend fun dropCopy()
    @SkipQueryVerification @Query("DELETE FROM sync_playlists") protected abstract suspend fun dropUids()
    @SkipQueryVerification @Query("DELETE FROM sync_local") protected abstract suspend fun dropLocalCounts()
    @SkipQueryVerification @Query("UPDATE sync_state SET syncId = NULL") protected abstract suspend fun dropSyncId()
    @SkipQueryVerification @Query("DELETE FROM sync_cleared") protected abstract suspend fun dropCleared()
    @SkipQueryVerification @Query("INSERT INTO sync_cleared (id, at) VALUES (:id, :at)") protected abstract suspend fun insertCleared(id: String, at: Long)

    @SkipQueryVerification @Query("INSERT OR REPLACE INTO sync_playlists (uid, localId) VALUES (:uid, :localId)") abstract suspend fun putUid(uid: String, localId: Long)
    @SkipQueryVerification @Query("DELETE FROM sync_playlists WHERE localId NOT IN (SELECT id FROM playlists)") protected abstract suspend fun dropUnusedUids()
    @SkipQueryVerification @Query("INSERT OR REPLACE INTO sync_local (uid, count) VALUES (:uid, :count)") protected abstract suspend fun putLocalCount(uid: String, count: Int)
    @SkipQueryVerification @Query("INSERT OR REPLACE INTO sync_copy (kind, `key`, value) VALUES (:kind, :key, :value)") protected abstract suspend fun putCopy(kind: String, key: String, value: String)
    @SkipQueryVerification @Query("DELETE FROM sync_copy WHERE kind = :kind AND `key` = :key") protected abstract suspend fun dropCopy(kind: String, key: String)
    @SkipQueryVerification @Query("INSERT OR IGNORE INTO sync_state (id) VALUES (1)") protected abstract suspend fun ensureState()
    @SkipQueryVerification @Query("UPDATE sync_state SET syncId = :id") protected abstract suspend fun setSyncId(id: String)
    @SkipQueryVerification @Query("SELECT body FROM sync_todo ORDER BY id") abstract suspend fun todo(): List<String>
    @SkipQueryVerification @Query("INSERT INTO sync_todo (body) VALUES (:body)") protected abstract suspend fun addTodo(body: String)
    @SkipQueryVerification @Query("DELETE FROM sync_todo") protected abstract suspend fun dropTodo()
    @Query("DELETE FROM history WHERE playedAt <= :at") protected abstract suspend fun dropHistoryUpTo(at: Long)
    @Query("DELETE FROM listens WHERE startedAt <= :at") protected abstract suspend fun dropListensUpTo(at: Long)
    @Query("DELETE FROM plays WHERE songId = :songId") abstract suspend fun dropPlays(songId: String)
    @Upsert abstract suspend fun put(e: PlayCountEntity)
    @Upsert abstract suspend fun put(e: ListenEntity)
    @Upsert abstract suspend fun put(e: PlaylistSongEntity)
    /** The id of a new playlist. */
    @Upsert abstract suspend fun put(e: PlaylistEntity): Long

    suspend fun library(outside: SyncOutside): SyncLibrary = withContext(Dispatchers.IO) { listed(outside, outside.read(), read(), outside::pictureHash) }

    /** What music.db holds now, for use inside [transaction]: reads no picture. */
    internal suspend fun snapshot(outside: SyncOutside): Pair<SyncRead, SyncLibrary> = read().let { it to listed(outside, FoundItems(), it, outside::knownHash) }

    /** Everything in [block] is saved together or not at all. */
    @Transaction
    open suspend fun transaction(block: suspend () -> Unit) = block()

    /**
     * Forgets the last sync, so the next one is a first sync, which removes nothing. For a lost stamp and a
     * `restart` answer. The clear marker stays, and an unfinished sync_todo too: finish it before.
     */
    @Transaction
    open suspend fun startOver() {
        dropCopy()
        dropUids()
        dropLocalCounts()
        dropSyncId()
    }

    /** Empties every sync table, for unpairing. The clear marker goes too: another phone would tell of this one's clear too early. */
    @Transaction
    open suspend fun forgetPairing() {
        startOver()
        dropState()
        dropTodo()
        dropCleared()
    }

    /** The other device's clear. [at] 0 only takes over its marker. */
    @Transaction
    open suspend fun clearUpTo(id: String, at: Long) {
        if (at > 0) { dropHistoryUpTo(at); dropListensUpTo(at) }
        dropCleared()
        insertCleared(id, at)
    }

    /** What both devices agreed on, and the [todo] rows for what is kept outside music.db. Part of the caller's [transaction]. */
    @Transaction
    open suspend fun agreed(syncId: String, set: Items, gone: Set<ItemKey>, localCounts: Map<String, Int>, todo: List<String>) {
        gone.forEach { dropCopy(it.kind, it.key) }
        set.forEach { (k, v) -> putCopy(k.kind, k.key, v) }
        dropLocalCounts()
        localCounts.forEach { (uid, n) -> putLocalCount(uid, n) }
        dropUnusedUids()
        ensureState()
        setSyncId(syncId)
        todo.forEach { addTodo(it) }
    }

    /** Both devices hold the same: only the numbers of `local:` songs can be new. */
    @Transaction
    open suspend fun same(localCounts: Map<String, Int>) {
        dropLocalCounts()
        localCounts.forEach { (uid, n) -> if (!uid.startsWith(NEW_PLAYLIST)) putLocalCount(uid, n) }
    }

    /** The [todo] rows are done. [notKept], with its old value, couldn't be stored here: the copy goes back to that, or the next sync would report an edit or a removal. */
    @Transaction
    open suspend fun finished(notKept: Map<ItemKey, String?>) {
        notKept.forEach { (k, old) -> if (old == null) dropCopy(k.kind, k.key) else putCopy(k.kind, k.key, old) }
        dropTodo()
    }

    /** Makes a first sync when there is no shared copy or a settings file lost its stamp, and stamps both files for it. */
    suspend fun changes(outside: SyncOutside): SyncChanges = withContext(Dispatchers.IO) {
        // its settings aren't written yet, so they would look like fresh edits
        check(todo().isEmpty()) { "the last sync isn't finished" }
        // without a sync number there is no shared copy, whatever its table still holds
        if (!outside.stamped || syncId() == null) {
            // in this order, before reading: a crash in between never marks a damaged file as good, and a file lost later is noticed
            startOver()
            outside.stamp()
        }
        val found = outside.read()
        val r = read()
        val d = differences(r.copy, listed(outside, found, r, outside::pictureHash), r.localBefore)
        val named = d.set.flatMapTo(HashSet()) { (k, v) -> songIds(k, v) }
        val songs = r.songs.filter { it.id in named }.map { Song(it.id, it.title, it.artist, it.durationSec, it.thumbnailUrl) }.filter(::hasSyncDetails)
        SyncChanges(d.set, d.gone, d.keep, songs, r.first, d.library)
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
    protected open suspend fun read(): SyncRead {
        val b = db.backup()
        return SyncRead(
            b.songs(), b.playlists(), b.playlistSongs(), b.history(), b.plays(), b.listens(), b.notes(), clearedRow(), playlistRows(),
            copyRows().associate { ItemKey(it.kind, it.key) to it.value }, localRows().associate { it.uid to it.count }, first = syncId() == null,
        )
    }

    /** Adds what music.db holds to [found]. With a [hash] that reads pictures it must run after the transaction. */
    private fun listed(outside: SyncOutside, found: FoundItems, r: SyncRead, hash: (File) -> String?): SyncLibrary {
        val uids = r.uids.associate { it.localId to it.uid }
        val rows = r.playlistSongs.groupBy { it.playlistId }
        val localCounts = HashMap<String, Int>()
        for (p in r.playlists) {
            val uid = uids[p.id] ?: "$NEW_PLAYLIST${p.id}"
            val item = ItemKey("playlist", uid)
            val (local, songs) = rows[p.id].orEmpty().partition { it.songId.startsWith(LOCAL_PREFIX) }
            if (local.isNotEmpty()) localCounts[uid] = local.size
            val (cover, logo) = with(outside) {
                found.picture(item, "cover", playlistCovers, p.cover, hash) to found.picture(item, "nameLogo", playlistLogos, p.nameLogo, hash)
            }
            found.put("playlist", uid, mapOf(
                "name" to p.name, "createdAt" to p.createdAt, "nameStyle" to p.nameStyle, "nameShow" to p.nameShow, "logoTint" to p.logoTint,
                "cover" to cover, "nameLogo" to logo,
            ))
            if (item in found.leftOut) continue
            songs.forEach { found.put("member", "$uid/${it.songId}", mapOf("addedAt" to it.addedAt), song = it.songId) }
            found.put("order", uid, songs.map { it.songId }.filter { ItemKey("member", "$uid/$it") in found.items })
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
