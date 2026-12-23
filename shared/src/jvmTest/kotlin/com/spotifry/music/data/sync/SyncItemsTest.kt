package com.spotifry.music.data.sync

import androidx.room.Room
import androidx.room.execSQL
import androidx.room.useWriterConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.spotifry.music.data.MemoryPrefs
import com.spotifry.music.data.Prefs
import com.spotifry.music.data.Settings
import com.spotifry.music.data.db.AppDatabase
import com.spotifry.music.data.db.AppDatabase_Impl
import com.spotifry.music.data.db.ListenEntity
import com.spotifry.music.data.db.SongNoteEntity
import com.spotifry.music.data.source.Song
import com.spotifry.music.data.db.toEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

private const val UID = "11111111111111111111111111111111"
private const val A = "aaaaaaaaaaa"
private const val B = "bbbbbbbbbbb"
private const val LOCAL = "local:5"
private val PNG_START = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0D, 0x0A, 0x1A, 0x0A)
private val JPEG = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2)

class SyncItemsTest {
    @get:Rule val tmp = TemporaryFolder()
    private val db = Room.inMemoryDatabaseBuilder<AppDatabase>(factory = { AppDatabase_Impl() })
        .setDriver(BundledSQLiteDriver()).setQueryCoroutineContext(Dispatchers.IO).addCallback(AppDatabase.ADD_SYNC_TABLES).build()
    private val app = MemoryPrefs()
    private val trims = MemoryPrefs()
    private val covers by lazy { tmp.newFolder("covers") }
    private val logos by lazy { tmp.newFolder("logos") }
    private val artistLogos by lazy { tmp.newFolder("artists") }
    private val outside by lazy { SyncOutside(app, trims, covers, logos, artistLogos) }
    private val dao = db.sync()

    @After fun close() = db.close()

    private fun set(prefs: Prefs = app, block: Prefs.Editor.() -> Unit) { prefs.edit().apply(block).commit() }
    private suspend fun sql(text: String, vararg args: Any) = db.useWriterConnection { c ->
        c.usePrepared(text) { s ->
            args.forEachIndexed { i, a -> if (a is String) s.bindText(i + 1, a) else s.bindLong(i + 1, (a as Number).toLong()) }
            s.step()
        }
    }
    private suspend fun count(table: String) = db.useWriterConnection { c -> c.usePrepared("SELECT COUNT(*) FROM $table") { it.step(); it.getLong(0) } }
    private fun library() = runBlocking { dao.library(outside) }
    private fun changes() = runBlocking { dao.changes(outside) }

    private fun key(kind: String, key: String) = ItemKey(kind, key)
    private fun item(kind: String, key: String, value: Any?) = ItemKey(kind, key) to canonical(value)
    private fun fixture(name: String) = javaClass.getResource("/sync/$name")!!.readText()
    private fun keysOf(a: JSONArray) = a.map { it as JSONObject; key(it.getString("kind"), it.getString("key")) }
    private fun itemsOf(a: JSONArray): Items = keysOf(a).zip(a.map { canonical((it as JSONObject).get("value")) }).toMap()

    /** As after a sync that ended with [copy]. */
    private suspend fun synced(copy: Items) {
        sql("DELETE FROM sync_copy")
        sql("INSERT OR REPLACE INTO sync_state (id, syncId) VALUES (1, 's1')")
        copy.forEach { (k, v) -> sql("INSERT INTO sync_copy (kind, key, value) VALUES (?, ?, ?)", k.kind, k.key, v) }
        listOf(app, trims).forEach { p -> set(p) { putString(SYNC_STAMP, "x") } }
    }
    private suspend fun mapUid(id: Long, uid: String = UID) = sql("INSERT INTO sync_playlists (uid, localId) VALUES (?, ?)", uid, id)

    /** The library items.json lists: one of everything. */
    private suspend fun everything(): Long {
        db.songs().upsert(Song(A, "First", "Daft Punk", 100, "https://img.example/a.jpg").toEntity())
        db.songs().upsert(Song(B, "Second", "Daft Punk", 200, null).toEntity())
        db.songs().markSaved(A, "/music/a.m4a", "/music/a.jpg", 500)
        File(covers, "c.jpg").writeBytes(JPEG)
        File(logos, "l.png").writeBytes(PNG_START + byteArrayOf(1, 2, 3, 4))
        File(artistLogos, "d.png").writeBytes(PNG_START + "artist".toByteArray())
        sql("INSERT INTO playlists (id, name, createdAt, cover, nameStyle, nameLogo, logoTint, nameShow) VALUES (3, 'Road  trip', 7, 'c.jpg', 'neon', 'l.png', 1, 'own')")
        sql("INSERT INTO playlist_songs (playlistId, songId, position, addedAt) VALUES (3, ?, 0, 11)", A)
        sql("INSERT INTO playlist_songs (playlistId, songId, position, addedAt) VALUES (3, ?, 1, 12)", B)
        mapUid(3)
        db.history().record(A, 10)
        db.plays().count(A, 10)
        db.listens().insert(ListenEntity(9000, A, 40))
        db.notes().put(SongNoteEntity(A, "  first  dance\n", 600))
        sql("INSERT INTO sync_cleared (id, at) VALUES ('cccccccccccccccccccccccccccccccc', 5)")
        set(trims) { putString(A, "1000,2000") }
        set {
            putString(Settings.NAME, "Sam"); putString(Settings.BIO, "Plays   loud"); putString(Settings.FRAME, "vinyl")
            putString(Settings.ARTISTS, "Daft Punk\thttps://music.example/daft-punk\t")
            putString(Settings.ARTIST_NAMES, "daft punk\town\tcomic\td.png\t1")
            putStringSet("not_suggested", setOf(B))
            putString(Settings.ADD_ONS, """[{"key":"one","base":"https://addon.example/one","name":"One","on":false}]""")
            putString(Settings.RADIO_FAVOURITES, """[{"stationuuid":"961a0000-0000-0000-0000-000000000001","name":"Harbor FM","url_resolved":"https://radio.example/harbor"}]""")
            putInt(Settings.LYRICS_SHIFT + A, -250); putString(Settings.LYRICS_PICK + A, "Deezer")
        }
        return 3
    }

    @Test fun canonical_ignores_key_order_spacing_and_nulls() {
        assertEquals("""{"a":[1,null,{"c":true}],"b":"x"}""", canonical(JSONObject("""{ "b":"x", "z":null, "a":[1, null, {"d":null,"c":true}] }""")))
        assertEquals(canonical(mapOf("n" to 100)), canonical(JSONObject("""{"n":100.0}""")))
    }

    @Test fun every_kind_is_listed() = runBlocking<Unit> {
        everything()
        assertEquals(itemsOf(JSONArray(fixture("items.json"))), library().items)
    }

    @Test fun the_desktops_changes_match() = runBlocking<Unit> {
        val want = JSONObject(fixture("changes.json"))
        val id = everything()
        db.playlists().addSong(id, LOCAL)
        synced(itemsOf(want.getJSONArray("copy")))
        val before = want.getJSONObject("localBefore")
        before.keys().forEach { sql("INSERT INTO sync_local (uid, count) VALUES (?, ?)", it, before.getInt(it)) }
        val localNow = want.getJSONObject("localNow")
        assertEquals(localNow.keySet().associateWith { localNow.getInt(it) }, library().localCounts)
        val got = changes()
        assertEquals(itemsOf(want.getJSONArray("set")), got.set)
        assertEquals(keysOf(want.getJSONArray("gone")).toSet(), got.gone)
        assertEquals(want.getJSONArray("keep").toList().toSet(), got.keep)
        assertEquals(want.getJSONArray("songs").map { it as JSONObject
            Song(it.getString("id"), it.getString("title"), it.getString("artist"), it.getLong("durationSec"), it.opt("thumbnailUrl") as? String)
        }, got.songs)
        assertFalse(got.first)
    }

    @Test fun local_songs_never_appear() = runBlocking<Unit> {
        db.songs().upsert(Song(LOCAL, "Mine", "Me", 10, null).toEntity())
        db.songs().markSaved(LOCAL, "/music/x.mp3", null, 5)
        val id = db.playlists().create("Mine")
        db.playlists().addSong(id, LOCAL)
        db.history().record(LOCAL, 1); db.plays().count(LOCAL, 1); db.listens().insert(ListenEntity(1, LOCAL, 40))
        db.notes().put(SongNoteEntity(LOCAL, "n", 1))
        set(trims) { putString(LOCAL, "1,2") }
        set { putStringSet("not_suggested", setOf(LOCAL)); putInt(Settings.LYRICS_SHIFT + LOCAL, 1); putString(Settings.LYRICS_PICK + LOCAL, "x") }
        val got = library()
        assertEquals(mapOf("new:$id" to 1), got.localCounts)
        assertEquals("[]", got.items[key("order", "new:$id")])
        assertEquals(setOf("playlist", "order"), got.items.keys.map { it.kind }.toSet())
        assertFalse(got.items.toString().contains("local:"))
    }

    @Test fun differences_find_add_edit_remove() {
        val copy = mapOf(item("note", "keep", "k"), item("note", "edit", "a"), item("note", "drop", "d"))
        val now = mapOf(item("note", "keep", "k"), item("note", "edit", "b"), item("note", "add", "n"))
        val c = differences(copy, SyncLibrary(now, emptyMap()), emptyMap())
        assertEquals(mapOf(item("note", "edit", "b"), item("note", "add", "n")), c.set)
        assertEquals(setOf(key("note", "drop")), c.gone)
    }

    @Test fun trimmed_history_is_not_gone() {
        val copy = listOf("history", "saved", "play", "listen").associate { item(it, "1", 1) }
        val c = differences(copy, SyncLibrary(emptyMap(), emptyMap()), emptyMap())
        assertEquals(emptySet<ItemKey>(), c.gone)
    }

    @Test fun download_time_is_not_a_change() {
        val now = SyncLibrary(mapOf(item("saved", A, mapOf("savedAt" to 2))), emptyMap())
        assertEquals(emptyMap<ItemKey, String>(), differences(mapOf(item("saved", A, mapOf("savedAt" to 1))), now, emptyMap()).set)
        assertEquals(now.items, differences(emptyMap(), now, emptyMap()).set)
    }

    @Test fun gained_local_song_sets_keep() {
        fun keep(before: Int, now: Int) = differences(emptyMap(), SyncLibrary(emptyMap(), mapOf(UID to now)), mapOf(UID to before)).keep
        assertEquals(setOf(UID), keep(0, 1))
        assertEquals(emptySet<String>(), keep(1, 1))
        assertEquals(emptySet<String>(), keep(1, 0))
        // the desktop doesn't know a playlist without a uid, and gets it whole in set
        assertEquals(emptySet<String>(), differences(emptyMap(), SyncLibrary(mapOf(item("playlist", "new:3", "P")), mapOf("new:3" to 1)), emptyMap()).keep)
    }

    @Test fun cleared_is_compared_by_id() {
        val listening = listOf("play", "listen", "history").associate { item(it, "1", 1) }
        fun marker(id: String, at: Int) = item("cleared", "listening", mapOf("id" to id, "at" to at))
        fun set(now: Pair<ItemKey, String>) = differences(listening + marker("a", 5), SyncLibrary(listening + now, emptyMap()), emptyMap()).set
        assertEquals(emptyMap<ItemKey, String>(), set(marker("a", 9)))
        assertEquals(listening + marker("b", 5), set(marker("b", 5)))
    }

    @Test fun a_placeholder_is_not_sent_as_details() = runBlocking<Unit> {
        val real = Song(B, B, "", 200, null) // only the length is known: still details
        db.songs().upsert(Song(A, A, "", 0, null).toEntity())
        db.songs().upsert(real.toEntity())
        listOf(A, B).forEach { db.plays().count(it, 1) }
        val c = changes()
        assertEquals(setOf(key("play", A), key("play", B)), c.set.keys)
        assertEquals(listOf(real), c.songs)
    }

    @Test fun missing_picture_file_is_not_a_removal() = runBlocking<Unit> {
        everything()
        synced(library().items)
        listOf(File(covers, "c.jpg"), File(logos, "l.png"), File(artistLogos, "d.png")).forEach { assertTrue(it.delete()) }
        val c = changes()
        assertEquals(emptyMap<ItemKey, String>() to emptySet<ItemKey>(), c.set to c.gone)
        synced(emptyMap())
        val set = changes().set
        assertFalse(JSONObject(set[key("playlist", UID)]!!).has("cover"))
        assertFalse(JSONObject(set[key("artistName", "daft punk")]!!).has("logoFile"))
    }

    @Test fun an_unusable_picture_counts_as_missing() = runBlocking<Unit> {
        everything()
        synced(mapOf(item("playlist", UID, mapOf("cover" to "0ld", "nameLogo" to "0ld2"))))
        File(covers, "c.jpg").writeBytes(PNG_START + byteArrayOf(1))
        File(logos, "l.png").writeBytes(PNG_START + ByteArray(4 * 1024 * 1024))
        val value = JSONObject(changes().set[key("playlist", UID)]!!)
        assertEquals("0ld" to "0ld2", value.get("cover") to value.get("nameLogo"))
        synced(emptyMap())
        assertFalse(JSONObject(changes().set[key("playlist", UID)]!!).has("cover"))
    }

    @Test fun an_unchanged_picture_is_not_read_again() {
        val f = File(covers, "c.jpg").apply { writeBytes(JPEG); setLastModified(1_000_000) }
        val first = outside.pictureHash(f)
        // same name, size and time: only a second read could tell the bytes differ
        f.writeBytes(JPEG.reversedArray()); f.setLastModified(1_000_000)
        assertEquals(first, outside.pictureHash(f))
        f.writeBytes(JPEG.copyOf().also { it[5] = 9 }); f.setLastModified(2_000_000)
        assertNotEquals(first, outside.pictureHash(f))
    }

    @Test fun values_are_read_raw() {
        set {
            putString(Settings.FRAME, "comet"); putString(Settings.NAME, " a  b ")
            putString(Settings.ARTIST_NAMES, "X\tposter\tcomic\t\t\nX\ttext\tneon\tgone.png\t0")
            putString(Settings.ARTISTS, " Two  Spaces \tu\tt\ntwo  spaces\tv\tw")
        }
        assertEquals(mapOf(
            item("profile", "user_frame", "comet"), item("profile", "user_name", " a  b "),
            item("artistName", "X", mapOf("show" to "poster", "style" to "comic")),
            item("artist", "two  spaces", mapOf("name" to " Two  Spaces ", "url" to "u", "thumbnailUrl" to "t")),
        ), library().items)
    }

    @Test fun empty_fields_are_null() {
        set { putString(Settings.ARTIST_NAMES, "X\t\t\t\t"); putString(Settings.ARTISTS, "X\t\t") }
        assertEquals(mapOf(item("artistName", "X", mapOf("style" to "")), item("artist", "x", mapOf("name" to "X", "url" to ""))), library().items)
    }

    @Test fun a_clear_sends_all_listening() = runBlocking<Unit> {
        repeat(7) { db.plays().count(A, 10); db.plays().count(B, 10) }
        db.history().record(A, 10); db.listens().insert(ListenEntity(10, A, 40))
        synced(library().items)
        dao.clearListening("d".repeat(32), 20)
        repeat(7) { db.plays().count(A, 10) }
        db.history().record(A, 10); db.listens().insert(ListenEntity(10, A, 40))
        val c = changes()
        assertEquals(setOf(key("cleared", "listening"), key("play", A), key("history", A), key("listen", "10")), c.set.keys)
        assertEquals(canonical(mapOf("count" to 7, "lastPlayedAt" to 10)), c.set[key("play", A)])
        assertEquals(emptySet<ItemKey>(), c.gone)
    }

    @Test fun a_bad_own_item_is_left_out() = runBlocking<Unit> {
        db.notes().put(SongNoteEntity(A, "é".repeat(8 * 1024) + "x", 1)) // one byte over
        db.notes().put(SongNoteEntity(B, "é".repeat(8 * 1024), 1))
        db.notes().put(SongNoteEntity("../etc", "n", 1))
        db.listens().insert(ListenEntity(1, "a/b", 40))
        set { putString(Settings.NAME, "n".repeat(4 * 1024 + 1)); putString(Settings.FRAME, "n".repeat(5 * 1024)) }
        val want = setOf(key("note", B), key("profile", "user_frame"))
        assertEquals(want, changes().set.keys)
        synced(mapOf(item("note", A, 1), item("note", "../etc", 1), item("profile", "user_name", "Sam")))
        val c = changes()
        assertEquals(want, c.set.keys)
        assertEquals(emptySet<ItemKey>(), c.gone)
    }

    @Test fun a_damaged_count_is_left_out() = runBlocking<Unit> {
        db.listens().insert(ListenEntity(1, A, -1)); db.listens().insert(ListenEntity(2, A, 0))
        sql("INSERT INTO plays (songId, count, lastPlayedAt) VALUES (?, -5, 1), (?, 0, 1)", A, B)
        assertEquals(setOf(key("listen", "2"), key("play", B)), changes().set.keys)
    }

    @Test fun a_bad_playlist_is_left_out_whole() = runBlocking<Unit> {
        val id = db.playlists().create("x".repeat(16 * 1024 + 1))
        db.playlists().addSong(id, A)
        assertEquals(emptyMap<ItemKey, String>(), changes().set)
        mapUid(id)
        // synced while the name still passed, with a song removed since
        synced(mapOf(item("playlist", UID, 1), item("member", "$UID/$A", 1), item("member", "$UID/$B", 1), item("order", UID, listOf(B, A))))
        val c = changes()
        assertEquals(emptyMap<ItemKey, String>() to emptySet<ItemKey>(), c.set to c.gone)
    }

    @Test fun a_bad_song_id_is_only_dropped_from_its_playlist() = runBlocking<Unit> {
        val id = db.playlists().create("P")
        listOf("../etc", A).forEach { db.playlists().addSong(id, it) }
        mapUid(id)
        synced(mapOf(item("member", "$UID/../etc", 1)))
        val c = changes()
        assertEquals(setOf(key("playlist", UID), key("member", "$UID/$A"), key("order", UID)), c.set.keys)
        assertEquals("""["$A"]""", c.set[key("order", UID)])
        assertEquals(emptySet<ItemKey>(), c.gone)
    }

    @Test fun an_unreadable_entry_stops_removals_of_its_kind() = runBlocking<Unit> {
        set(trims) { putInt("old", 1); putString("new", "1,2") }
        set {
            putString(Settings.LYRICS_SHIFT + "old", "x"); putInt(Settings.LYRICS_SHIFT + "new", 5)
            putInt(Settings.LYRICS_PICK + "old", 1); putString(Settings.LYRICS_PICK + "new", "Deezer")
            putString(Settings.ADD_ONS, """[{"base":"old"},{"base":"new","name":"N"}]""")
            putString(Settings.RADIO_FAVOURITES, """[{"name":"old"},{"stationuuid":"new"}]""")
            putString(Settings.ARTISTS, "old\tu\n\nnew\tu\tt"); putString(Settings.ARTIST_NAMES, "old\ttext\nnew\ttext\tneon\t\t")
        }
        val kinds = setOf("trim", "lyricsShift", "lyricsPick", "addOn", "station", "artist", "artistName")
        synced((kinds + "note").associate { item(it, "old", "v") })
        val c = changes()
        assertEquals(kinds.map { key(it, "new") }.toSet(), c.set.keys)
        assertEquals(setOf(key("note", "old")), c.gone)
    }

    @Test fun an_unreadable_setting_is_not_a_removal() = runBlocking<Unit> {
        val lists = mapOf(Settings.ADD_ONS to "addOn", Settings.RADIO_FAVOURITES to "station", Settings.ARTISTS to "artist", Settings.ARTIST_NAMES to "artistName", "not_suggested" to "notSuggested", Settings.NAME to "profile")
        for ((pref, kind) in lists) {
            synced(mapOf(item(kind, "one", "v")))
            set { putInt(pref, 1) }
            assertEquals(pref, emptySet<ItemKey>(), changes().gone)
            if (kind in setOf("addOn", "station", "artist", "artistName")) {
                set { putString(pref, "[{broken") }
                assertEquals(pref, emptySet<ItemKey>(), changes().gone)
            }
            set { remove(pref) }
            assertEquals(pref, setOf(key(kind, "one")), changes().gone)
        }
    }

    @Test fun a_settings_file_without_its_stamp_starts_over() = runBlocking<Unit> {
        everything()
        assertTrue(changes().first)
        for (file in listOf(app, trims)) {
            synced(library().items + item("note", B, "old"))
            sql("INSERT OR IGNORE INTO sync_playlists (uid, localId) VALUES (?, 3)", UID)
            sql("INSERT INTO sync_local (uid, count) VALUES (?, 1)", UID)
            assertFalse(changes().first)
            set(file) { remove(SYNC_STAMP) }
            val c = changes()
            assertTrue(c.first)
            assertEquals(library().items, c.set)
            assertTrue(key("playlist", "new:3") in c.set)
            assertEquals(emptySet<ItemKey>(), c.gone)
            assertEquals(listOf(0L, 0L, 0L), listOf("sync_copy", "sync_playlists", "sync_local").map { count(it) })
            assertEquals(0L, count("sync_state WHERE syncId IS NOT NULL"))
        }
    }

    @Test fun the_stamp_is_not_a_trim() = runBlocking<Unit> {
        synced(emptyMap())
        assertEquals(emptyMap<ItemKey, String>(), library().items)
    }

    @Test fun clearing_makes_a_new_marker() = runBlocking<Unit> {
        dao.clearListening("a".repeat(32), 1)
        dao.clearListening("b".repeat(32), 2)
        assertEquals(mapOf(item("cleared", "listening", mapOf("id" to "b".repeat(32), "at" to 2))), library().items)
        db.history().record(A, 1); db.plays().count(A, 1); db.listens().insert(ListenEntity(1, A, 40))
        val before = library().items
        db.useWriterConnection { it.execSQL("CREATE TRIGGER stop BEFORE DELETE ON listens BEGIN SELECT RAISE(ABORT, 'stop'); END") }
        assertTrue(runCatching { dao.clearListening("c".repeat(32), 3) }.isFailure)
        assertEquals(before, library().items)
    }
}
