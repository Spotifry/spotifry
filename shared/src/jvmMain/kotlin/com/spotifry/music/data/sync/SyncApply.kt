package com.spotifry.music.data.sync

import com.spotifry.music.data.MAX_COVER_BYTES
import com.spotifry.music.data.PickedArtist
import com.spotifry.music.data.RadioFavourites
import com.spotifry.music.data.RestoreQueue
import com.spotifry.music.data.Settings
import com.spotifry.music.data.db.AppDatabase
import com.spotifry.music.data.db.ListenEntity
import com.spotifry.music.data.db.PlayCountEntity
import com.spotifry.music.data.db.PlaylistEntity
import com.spotifry.music.data.db.PlaylistSongEntity
import com.spotifry.music.data.db.SongNoteEntity
import com.spotifry.music.data.db.SyncRead
import com.spotifry.music.data.db.toEntity
import com.spotifry.music.data.isJpeg
import com.spotifry.music.data.isPlainFileName
import com.spotifry.music.data.isPng
import com.spotifry.music.data.source.Song
import com.spotifry.music.data.source.addOnBase
import com.spotifry.music.data.source.parseStations
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okio.ByteString
import okio.ByteString.Companion.decodeHex
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/** One change to make here. [old] is what the desktop believes is here, null for nothing; a null [new] removes. Both are [canonical]. */
class SyncOp(val item: ItemKey, val old: String?, val new: String?)

/** The desktop's answer. [copySet] and [copyGone] turn the old shared copy into the new one; [assign] gives `new:<local id>` its uid. */
class SyncReply(
    val syncId: String, val ops: List<SyncOp>, val copySet: Items, val copyGone: Set<ItemKey>,
    val assign: Map<String, String>, val songs: List<Song>, val want: List<String>,
)

/** The whole answer is refused. The message never holds anything that arrived. */
class BadReply(message: String) : Exception(message)

internal val PLAYLIST_KINDS = setOf("playlist", "member", "order")
/** Kinds kept in the database; `saved` and the rest wait in sync_todo. */
private val DATABASE_KINDS = PLAYLIST_KINDS + LISTENING + CLEARED.kind + "note"
private val UID = Regex("[0-9a-f]{32}")
private val HASH = Regex("[0-9a-f]{64}")
private val NEW_ID = Regex("$NEW_PLAYLIST[0-9]{1,18}")

// checks on what arrives

private fun need(ok: Boolean, what: String) { if (!ok) throw BadReply("bad $what in the answer") }

private fun Any?.isWhole() = this is Int || this is Long
private fun Any?.isTextOrNull() = this == null || this is String
private fun Any?.isHashOrNull() = this == null || this is String && HASH.matches(this)

private fun goodKey(k: ItemKey): Boolean = fits(k.key) && when (k.kind) {
    "playlist", "order" -> UID.matches(k.key)
    "member" -> '/' in k.key && UID.matches(k.key.substringBefore('/')) && isSyncId(k.key.substringAfter('/'))
    in SONG_KEYED -> isSyncId(k.key)
    "listen" -> k.key.toLongOrNull().let { isTime(it) && it.toString() == k.key }
    "profile" -> k.key == Settings.NAME || k.key == Settings.BIO || k.key == Settings.FRAME
    "artist", "artistName", "addOn", "station" -> k.key.isNotEmpty()
    else -> k == CLEARED
}

/** [v] is parsed JSON, not null. */
private fun goodValue(k: ItemKey, v: Any): Boolean {
    val o = v as? JSONObject
    fun f(name: String) = o?.opt(name)?.takeIf { it != JSONObject.NULL }
    fun count(name: String) = (f(name) as? Int)?.let { it >= 0 } == true
    if (!fits(v, maxText(k)) || !timeFits(k, ::f)) return false
    return when (k.kind) {
        "playlist" -> f("name") is String && f("logoTint") is Boolean && f("nameStyle").isTextOrNull() && f("nameShow").isTextOrNull() &&
            f("cover").isHashOrNull() && f("nameLogo").isHashOrNull()
        "member", "saved", "history" -> true // only a time
        "order" -> v is JSONArray && v.list().all { it is String && isSyncId(it) }
        "note" -> f("text") is String
        "play" -> count("count")
        "listen" -> (f("songId") as? String)?.let(::isSyncId) == true && count("secondsHeard") && f("skipped") is Boolean
        "cleared" -> f("id") is String
        "artist" -> f("name") is String && f("url") is String && f("thumbnailUrl").isTextOrNull()
        "artistName" -> f("style") is String && f("show").isTextOrNull() && f("logoFile").isHashOrNull() && f("tint").let { it == null || it is Boolean }
        "notSuggested" -> v == true
        "addOn" -> f("name") is String && f("base") == k.key
        "station" -> f("stationuuid") == k.key
        "lyricsShift" -> v is Int
        else -> v is String // trim, profile, lyricsPick
    }
}

/** Checks everything but the pictures, before anything is used. */
fun parseReply(json: String): SyncReply = readAnswer(json, ::readReply)

internal fun readReply(o: JSONObject): SyncReply {
    fun objects(a: JSONArray) = a.list().map { it as? JSONObject ?: throw BadReply("bad list in the answer") }
    fun text(o: JSONObject, name: String) = o.opt(name) as? String ?: throw BadReply("bad text in the answer")
    fun key(o: JSONObject) = ItemKey(text(o, "kind"), text(o, "key")).also { need(goodKey(it), "key") }
    fun value(k: ItemKey, v: Any?) = if (v == null || v == JSONObject.NULL) null else { need(goodValue(k, v), "value"); canonical(v) }
    val copy = o.getJSONObject("copy")
    val ops = objects(o.getJSONArray("ops")).map { op -> key(op).let { SyncOp(it, value(it, op.opt("old")), value(it, op.opt("new"))) } }
    val gone = objects(copy.getJSONArray("gone")).mapTo(HashSet(), ::key)
    // a copy row equal to its op's new value isn't sent twice, so the ops fill those in
    val set = HashMap<ItemKey, String>()
    for (op in ops) if (op.new != null && op.item !in gone) set[op.item] = op.new
    for (i in objects(copy.getJSONArray("set"))) key(i).let { set[it] = value(it, i.opt("value")) ?: throw BadReply("bad value in the answer") }
    return SyncReply(
        text(o, "syncId").also { need(it.isNotEmpty() && fits(it), "syncId") },
        ops, set, gone,
        o.getJSONObject("assign").fields().map { (new, uid) -> need(NEW_ID.matches(new) && uid is String && UID.matches(uid), "uid"); new to uid as String }.toMap(),
        objects(o.getJSONArray("songs")).map { s ->
            val thumb = s.opt("thumbnailUrl").takeIf { it != JSONObject.NULL }
            val seconds = s.opt("durationSec")
            need(isSyncId(text(s, "id")) && seconds.isWhole() && thumb.isTextOrNull() && fits(s), "song")
            Song(text(s, "id"), text(s, "title"), text(s, "artist"), syncSeconds((seconds as Number).toLong()), thumb as String?)
        },
        o.getJSONArray("want").list().map { need(it is String && HASH.matches(it), "hash"); it as String },
    )
}

internal fun <T> readAnswer(json: String, read: (JSONObject) -> T): T = try {
    read(JSONObject(json))
} catch (e: JSONException) {
    throw BadReply("the answer can't be read") // without the cause: its message quotes the text
} catch (e: NumberFormatException) {
    throw BadReply("the answer can't be read")
} catch (e: StackOverflowError) {
    throw BadReply("the answer can't be read")
}

/** Makes the desktop's changes here. What the listener changed since [SyncLibrary] was read stays, and a crash halfway is finished later. */
class SyncApply(
    private val db: AppDatabase, private val outside: SyncOutside, private val waiting: RestoreQueue,
    private val settings: Settings, private val radio: RadioFavourites,
) {
    private val dao = db.sync()
    private val one = Mutex()

    /** Call when the app starts and before every comparison. */
    suspend fun finishLeftovers() = withContext(Dispatchers.IO + NonCancellable) { one.withLock { deleteUnused(finish()) } }

    /** The paired desktop's key id. Without this phone's key, or with another one, the database came from another phone: that unpairs. */
    suspend fun paired(phone: ByteArray?): ByteArray? = withContext(Dispatchers.IO + NonCancellable) {
        one.withLock {
            val row = dao.pair() ?: return@withLock null
            val desktop = row.desktop?.takeIf { phone != null && row.phoneKey == phone.toByteString().hex() }
            if (desktop == null) forget()
            desktop?.decodeHex()?.toByteArray()
        }
    }

    /** Once both sides said yes. Starts from nothing, also with the same desktop again. */
    suspend fun pair(desktop: ByteArray, phone: ByteArray, name: String, address: String) = withContext(Dispatchers.IO + NonCancellable) {
        one.withLock {
            if (dao.pair() != null) forget()
            dao.putPair(desktop.toByteString().hex(), phone.toByteString().hex(), name, address)
        }
    }

    /** The library stays. Delete the key after this. */
    suspend fun unpair() = withContext(Dispatchers.IO + NonCancellable) { one.withLock { forget() } }

    /** What the last sync still had to write is written first. */
    private suspend fun forget() {
        deleteUnused(finish())
        dao.forgetPairing()
    }

    /** [sent] is the library the changes were read from; [pictures] by hash. Throws [BadReply] before anything is changed. */
    suspend fun apply(reply: SyncReply, sent: SyncLibrary, pictures: Map<String, ByteString>) = withContext(Dispatchers.IO) {
        // not stopped halfway: a stop just after the transaction would look like a failure and take its pictures away
        one.withLock { withContext(NonCancellable) {
            val old = ArrayList(finish())
            try {
                val adjusted = reply.withSentPictures(sent)
                val files = savePictures(neededPictures(adjusted, pictures))
                old += files.values
                dao.library(outside) // hashes every picture: no file is read inside the transaction
                dao.transaction { Changes(adjusted.withoutMissing(files.keys), sent, files, old).apply() }
                old += finish()
            } finally {
                deleteUnused(old)
            }
        } }
    }

    // pictures

    private class Place(val item: ItemKey, val field: String)
    private fun fieldsOf(kind: String) = when (kind) { "playlist" -> listOf("cover", "nameLogo"); "artistName" -> listOf("logoFile"); else -> emptyList() }
    private fun folderOf(field: String) = when (field) { "cover" -> outside.playlistCovers; "nameLogo" -> outside.playlistLogos; else -> outside.artistLogos }

    /** After a picture nobody had, the desktop's old one differs from the one here, and an untouched item would look edited: the one in [sent] counts. */
    private fun SyncReply.withSentPictures(sent: SyncLibrary): SyncReply {
        val newNames = assign.entries.associate { (new, uid) -> uid to new }
        val ops = ops.map { op ->
            val fields = fieldsOf(op.item.kind)
            if (op.old == null || fields.isEmpty()) return@map op
            val had = JSONObject(sent.items[op.item] ?: sent.items[op.item.copy(key = newNames[op.item.key] ?: return@map op)] ?: return@map op)
            SyncOp(op.item, canonical(fields.fold(JSONObject(op.old)) { o, field -> o.put(field, had.opt(field)) }), op.new)
        }
        return SyncReply(syncId, ops, copySet, copyGone, assign, songs, want)
    }

    /** The pictures the ops bring, checked. One that nobody has is left out. */
    private fun neededPictures(reply: SyncReply, pictures: Map<String, ByteString>): Map<Place, ByteString> {
        pictures.forEach { (hash, b) -> need(b.size <= MAX_COVER_BYTES && b.sha256().hex() == hash, "picture") }
        val needed = LinkedHashMap<Place, ByteString>()
        for (op in reply.ops) for (field in fieldsOf(op.item.kind)) {
            fun hash(v: String?) = v?.let { JSONObject(it).opt(field) as? String }
            val hash = hash(op.new)?.takeIf { it != hash(op.old) } ?: continue
            val b = pictures[hash] ?: outside.pictureFile(hash)?.readBytes()?.toByteString()?.takeIf { it.sha256().hex() == hash } ?: continue
            need(if (field == "cover") isJpeg(b) else isPng(b), "picture")
            needed[Place(op.item, field)] = b
        }
        return needed
    }

    /** A picture that isn't in [found] keeps its old value, in the op and in the copy, so the next sync reports nothing. */
    private fun SyncReply.withoutMissing(found: Set<Pair<ItemKey, String>>): SyncReply {
        val set = copySet.toMutableMap()
        val ops = ops.map { op ->
            val new = op.new?.takeIf { fieldsOf(op.item.kind).isNotEmpty() }?.let(::JSONObject) ?: return@map op
            val old = JSONObject(op.old ?: "{}")
            val missing = fieldsOf(op.item.kind).filter { new.opt(it) is String && new.opt(it) != old.opt(it) && (op.item to it) !in found }
            if (missing.isEmpty()) return@map op
            fun kept(v: JSONObject) = canonical(missing.fold(v) { o, field -> o.put(field, old.opt(field)) })
            set[op.item]?.let { set[op.item] = kept(JSONObject(it)) }
            SyncOp(op.item, op.old, kept(new))
        }
        return SyncReply(syncId, ops, set, copyGone, assign, songs, want)
    }

    /** A file of its own for each place, under a new name, by item and field. */
    private fun savePictures(needed: Map<Place, ByteString>): Map<Pair<ItemKey, String>, File> {
        val files = LinkedHashMap<Pair<ItemKey, String>, File>()
        try {
            for ((place, b) in needed) {
                val f = File(folderOf(place.field).apply { mkdirs() }, "sync-${UUID.randomUUID()}.${if (place.field == "cover") "jpg" else "png"}")
                files[place.item to place.field] = f
                // on the disk before the database names it
                FileOutputStream(f).use { it.write(b.toByteArray()); it.fd.sync() }
            }
        } catch (e: Throwable) {
            files.values.forEach { it.delete() }
            throw e
        }
        return files
    }

    /** After a failure too: whatever is still named somewhere stays. */
    private suspend fun deleteUnused(files: List<File>) {
        if (files.isEmpty()) return
        val lists = db.backup().playlists()
        val used = lists.mapNotNull { it.cover } + lists.mapNotNull { it.nameLogo } + dao.todo().map { JSONObject(it).optString("file") } + outside.artistLogoNames()
        files.filter { it.name !in used }.forEach { it.delete() }
    }

    // the part in the database

    /** Everything here runs inside one transaction and compares with the snapshot taken at its start. Adds files no longer shown to [old]. */
    private inner class Changes(val reply: SyncReply, val sent: SyncLibrary, val files: Map<Pair<ItemKey, String>, File>, val old: MutableList<File>) {
        lateinit var r: SyncRead
        lateinit var now: SyncLibrary
        /** Uid to id, for playlists that exist. */
        val ids = HashMap<String, Long>()
        /** The desktop knows the ones deleted here since then only by the uid it just gave them. */
        val deleted = HashSet<String>()
        /** Uid to the `new:` name the playlist still had when it was sent. */
        val newNames = HashMap<String, String>()

        suspend fun apply() {
            dao.snapshot(outside).let { r = it.first; now = it.second }
            val ops = reply.ops.filter { it.item.kind in DATABASE_KINDS }
            addSongs(ops)
            listening(ops)
            playlists(ops)
            for (op in ops) if (op.item.kind == "note" && !now.leavesOut(op.item) && now.items[op.item] == op.old) {
                val v = op.new?.let(::JSONObject)
                if (v == null) db.notes().delete(op.item.key) else db.notes().put(SongNoteEntity(op.item.key, v.getString("text"), v.getLong("editedAt")))
            }
            val counts = sent.localCounts.mapKeys { reply.assign[it.key] ?: it.key }.filterKeys { it in ids }
            dao.agreed(reply.syncId, reply.copySet, reply.copyGone, counts, todo())
        }

        /** One row per change, since Android can't read one very large value. */
        private fun todo(): List<String> = reply.ops.filter { it.item.kind !in DATABASE_KINDS && !(it.item.kind == "saved" && it.item in now.items) }.map {
            JSONObject().put("kind", it.item.kind).put("key", it.item.key).put("old", it.old).put("new", it.new).put("file", files[it.item to "logoFile"]?.name).toString()
        }

        private suspend fun addSongs(ops: List<SyncOp>) {
            val here = r.songs.associate { it.id to it.toSong() }
            for (s in reply.songs) if (here[s.id]?.let(::isPlaceholder) != false) db.songs().upsert(s.toEntity())
            val named = (ops + reply.ops.filter { it.item.kind == "saved" }).flatMapTo(HashSet()) { op -> op.new?.let { songIds(op.item, it) }.orEmpty() }
            (named - here.keys - reply.songs.map { it.id }.toSet()).forEach { db.songs().upsert(Song(it, it, "", 0, null).toEntity()) }
        }

        private suspend fun listening(ops: List<SyncOp>) {
            val clear = ops.find { it.item == CLEARED && it.new != null }
            val marker = clearId(now.items[CLEARED])
            fun at(v: String?) = v?.let { JSONObject(it).getLong("at") }
            val later = at(now.items[CLEARED])?.let { mine -> at(clear?.new)?.let { it > mine } } == true
            // the listener cleared meanwhile: the next sync carries that, unless the desktop's clear is the later one
            if (!later && (marker != clearId(sent.items[CLEARED]) || clear != null && marker != clearId(clear.old))) return
            var clearedTo = 0L
            clear?.new?.let(::JSONObject)?.let { clearedTo = it.getLong("at"); dao.clearUpTo(it.getString("id"), clearedTo) }
            // a row the clear just took counts as not there
            fun here(at: Long) = clearedTo <= 0 || at > clearedTo
            for (op in ops) {
                if (op.item.kind !in LISTENING || now.leavesOut(op.item)) continue
                val text = now.items[op.item]
                val n = text?.let(::JSONObject)
                val v = op.new?.let(::JSONObject)
                when (op.item.kind) {
                    "play" -> {
                        val o = op.old?.let(::JSONObject)
                        val (had, before) = (n?.getLong("count") ?: 0) to (o?.getLong("count") ?: 0)
                        val count = (had + (v?.getLong("count") ?: 0) - before).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
                        val at = if (v == null || had > before) n?.getLong("lastPlayedAt") else v.getLong("lastPlayedAt")
                        if (count == 0) dao.dropPlays(op.item.key) else dao.put(PlayCountEntity(op.item.key, count, at ?: v!!.getLong("lastPlayedAt")))
                    }
                    "history" -> if (v != null) {
                        val at = n?.getLong("playedAt")?.takeIf(::here)
                        if (at == null || v.getLong("playedAt") > at) db.history().record(op.item.key, v.getLong("playedAt"))
                    }
                    "listen" -> if (v != null) {
                        val startedAt = op.item.key.toLong()
                        val heard = n?.getInt("secondsHeard")?.takeIf { here(startedAt) }
                        val new = v.getInt("secondsHeard")
                        if (heard == null || new > heard || new == heard && text == op.old) dao.put(ListenEntity(startedAt, v.getString("songId"), new, v.getBoolean("skipped")))
                    }
                }
            }
        }

        private fun nameOf(uid: String) = newNames[uid] ?: uid
        private fun order(v: String?) = v?.let { JSONArray(it).list().map { s -> s as String } }.orEmpty()

        private suspend fun playlists(ops: List<SyncOp>) {
            val here = r.playlists.associateBy { it.id }
            r.uids.forEach { if (it.localId in here) ids[it.uid] = it.localId }
            for ((new, uid) in reply.assign) {
                val id = new.removePrefix(NEW_PLAYLIST).toLong()
                if (id !in here || id in ids.values) { deleted += uid; continue }
                dao.putUid(uid, id)
                ids[uid] = id
                newNames[uid] = new
            }
            for ((uid, part) in ops.filter { it.item.kind in PLAYLIST_KINDS }.groupBy { it.item.key.substringBefore('/') }) {
                val whole = part.find { it.item.kind == "playlist" }
                val row = ids[uid]?.let(here::get)
                if (now.leavesOut(ItemKey("playlist", nameOf(uid)))) continue
                val id = when {
                    row == null -> {
                        // only one that wasn't here when the changes were read is new; any other was deleted since
                        if (uid in deleted || whole?.new == null || whole.old != null) continue
                        dao.put(changed(PlaylistEntity(name = "", createdAt = 0), null, whole)).also { ids[uid] = it; dao.putUid(uid, it) }
                    }
                    whole != null && whole.new == null -> { if (sameAsSent(uid)) remove(row); continue }
                    else -> { if (whole != null) change(row, whole); row.id }
                }
                songs(id, uid, part)
            }
        }

        /** [row] with each field that is still as the desktop believed set to the new value; all of them when [here] is null, for a new playlist. */
        private fun changed(row: PlaylistEntity, here: JSONObject?, op: SyncOp): PlaylistEntity {
            val o = JSONObject(op.old ?: "{}")
            val v = JSONObject(op.new!!)
            fun <T> pick(field: String, mine: T, theirs: () -> T): T {
                val now = here?.let { canonical(it.opt(field)) }
                return if (now == null || now == canonical(o.opt(field)) && now != canonical(v.opt(field))) theirs() else mine
            }
            fun text(field: String) = v.opt(field) as? String
            fun file(field: String) = files[op.item to field]?.name
            return row.copy(
                name = pick("name", row.name) { v.getString("name") }, createdAt = pick("createdAt", row.createdAt) { v.getLong("createdAt") },
                nameStyle = pick("nameStyle", row.nameStyle) { text("nameStyle") }, nameShow = pick("nameShow", row.nameShow) { text("nameShow") },
                logoTint = pick("logoTint", row.logoTint) { v.getBoolean("logoTint") },
                cover = pick("cover", row.cover) { file("cover") }, nameLogo = pick("nameLogo", row.nameLogo) { file("nameLogo") },
            )
        }

        private suspend fun change(row: PlaylistEntity, op: SyncOp) {
            val new = changed(row, JSONObject(now.items.getValue(ItemKey("playlist", nameOf(op.item.key)))), op)
            if (new == row) return
            dao.put(new)
            if (new.cover != row.cover) drop(outside.playlistCovers, row.cover)
            if (new.nameLogo != row.nameLogo) drop(outside.playlistLogos, row.nameLogo)
        }

        private suspend fun remove(row: PlaylistEntity) {
            db.playlists().delete(row.id)
            drop(outside.playlistCovers, row.cover)
            drop(outside.playlistLogos, row.nameLogo)
        }

        private fun drop(dir: File, name: String?) { if (name != null && isPlainFileName(name)) old += File(dir, name) }

        private fun sameAsSent(uid: String): Boolean {
            val name = nameOf(uid)
            fun SyncLibrary.whole() = items.filterKeys { it.kind in PLAYLIST_KINDS && it.key.substringBefore('/') == name } to (localCounts[name] ?: 0)
            return now.whole() == sent.whole()
        }

        /** Members, then their order. A `local:` song, or one with an id that can't sync, keeps its position number. */
        private suspend fun songs(id: Long, uid: String, part: List<SyncOp>) {
            val rows = r.playlistSongs.filter { it.playlistId == id }
            val before = rows.map { it.songId }
            val present = LinkedHashSet(before)
            var next = (rows.maxOfOrNull { it.position } ?: -1) + 1
            for (op in part) {
                if (op.item.kind != "member") continue
                val song = op.item.key.substringAfter('/')
                val item = ItemKey("member", "${nameOf(uid)}/$song")
                if (now.leavesOut(item) || now.items[item] != op.old) continue
                if (op.new == null) { db.playlists().removeSong(id, song); present -= song; continue }
                val position = rows.find { it.songId == song }?.position ?: next++
                dao.put(PlaylistSongEntity(id, song, position, JSONObject(op.new).getLong("addedAt")))
                present += song
            }
            val op = part.find { it.item.kind == "order" && it.new != null } ?: return
            val was = order(op.old)
            val synced = before.filter(::isSyncId)
            val both = was.toSet() intersect synced.toSet()
            if (was.filter { it in both } != synced.filter { it in both }) return
            val new = (order(op.new).filter { it in present } + present.filter(::isSyncId)).distinct().toMutableList()
            before.forEachIndexed { i, song -> if (!isSyncId(song)) new.add(minOf(i, new.size), song) }
            db.playlists().setOrder(id, new)
        }
    }

    // the part outside it

    /** Tab-separated lines can't hold every text, an add-on link must be one this app accepts, and a station one it can show. */
    private fun canStore(op: SyncOp): Boolean {
        val v = op.new?.takeIf { op.item.kind in setOf("addOn", "station", "artist", "artistName") }?.let(::JSONObject) ?: return true
        if (op.item.kind == "addOn") return addOnBase(op.item.key) != null
        if (op.item.kind == "station") return parseStations("[${op.new}]").isNotEmpty() // the next star tap would drop it
        if (op.item.key.isBlank() || (listOf(op.item.key) + v.fields().values).any { it is String && it.any { c -> c in "\t\n\r" } }) return false
        return op.item.kind != "artist" || PickedArtist(v.getString("name"), "", null).key == op.item.key
    }

    /** Writes what sync_todo still holds, then empties it. Returns the artist logos this replaced. */
    private suspend fun finish(): List<File> {
        val rows = dao.todo().map(::JSONObject)
        if (rows.isEmpty()) return emptyList()
        fun JSONObject.op() = SyncOp(ItemKey(getString("kind"), getString("key")), opt("old") as? String, opt("new") as? String)
        val (saved, ops) = rows.map { it.op() }.partition { it.item.kind == "saved" }
        val logos = rows.filter { it.has("file") }.associate { it.op().item to it.getString("file") }
        val before = outside.artistLogoNames()
        outside.items() // reads the logos here, not on the main thread

        // the screens edit on the main thread too, and nothing here lets go of it: no edit gets between comparing and writing
        val notKept = withContext(Dispatchers.Main) {
            val now = outside.read(outside::knownHash)
            now.fillMissing(ops.filter { it.old != null }.associate { it.item to it.old!! })
            val (keep, not) = ops.partition { it.item !in now.leftOut && it.item.kind !in now.closed && canStore(it) }
            val go = keep.filter { now.items[it.item] == it.old && it.old != it.new }.groupBy { it.item.kind }
            radio.applySynced(go["station"].orEmpty())
            settings.applySynced((go - "station" - "trim").values.flatten(), logos)
            outside.applySynced(go["trim"].orEmpty())
            not.associate { it.item to it.old }
        }
        val here = db.backup().savedIds().toSet()
        // oldest first, so the Saved page comes back in its old order, as after a restore
        val wanted = saved.filter { it.new != null }.sortedBy { JSONObject(it.new!!).getLong("savedAt") }.map { it.item.key } - here
        if (wanted.isNotEmpty()) waiting.add(wanted)
        dao.finished(notKept)
        return (before - outside.artistLogoNames().toSet()).map { File(outside.artistLogos, it) }
    }
}
