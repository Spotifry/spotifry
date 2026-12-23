package com.spotifry.music.data.sync

import androidx.room.Room
import androidx.room.execSQL
import androidx.room.useWriterConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.spotifry.music.data.BackupFile
import com.spotifry.music.data.Backups
import com.spotifry.music.data.MemoryPrefs
import com.spotifry.music.data.NameLook
import com.spotifry.music.data.PickedArtist
import com.spotifry.music.data.Prefs
import com.spotifry.music.data.RadioFavourites
import com.spotifry.music.data.RestoreQueue
import com.spotifry.music.data.Settings
import com.spotifry.music.data.db.AppDatabase
import com.spotifry.music.data.db.AppDatabase_Impl
import com.spotifry.music.data.db.HistoryEntity
import com.spotifry.music.data.db.ListenEntity
import com.spotifry.music.data.db.PlayCountEntity
import com.spotifry.music.data.db.PlaylistEntity
import com.spotifry.music.data.db.PlaylistSongEntity
import com.spotifry.music.data.db.SongNoteEntity
import com.spotifry.music.data.db.toEntity
import com.spotifry.music.data.source.RadioStation
import com.spotifry.music.data.source.Song
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okio.ByteString
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

private const val UID = "11111111111111111111111111111111"
private const val UID2 = "22222222222222222222222222222222"
private const val A = "aaaaaaaaaaa"
private const val B = "bbbbbbbbbbb"
private const val C = "ccccccccccc"
private const val D = "ddddddddddd"
private val PNG_START = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0D, 0x0A, 0x1A, 0x0A)
private val JPEG = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2)
private val LOGO = PNG_START + byteArrayOf(1, 2, 3, 4)
private val ARTIST_LOGO = PNG_START + "artist".toByteArray()
private val NOTHING = emptyMap<ItemKey, String>() to emptySet<ItemKey>()

/** Can stop like a crash before a write, and shows each saved state. */
private class TestPrefs(var onSave: (Map<String, Any?>) -> Unit = {}) : MemoryPrefs() {
    var crash = false
    override fun edit(): Prefs.Editor { check(!crash) { "crash" }; return super.edit() }
    override fun saved(): Boolean { onSave(all); return true }
}

@OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
class SyncApplyTest {
    @get:Rule val tmp = TemporaryFolder()
    private val main = newSingleThreadContext("main")
    private val db = Room.inMemoryDatabaseBuilder<AppDatabase>(factory = { AppDatabase_Impl() })
        .setDriver(BundledSQLiteDriver()).setQueryCoroutineContext(Dispatchers.IO).addCallback(AppDatabase.ADD_SYNC_TABLES).build()
    private val dao = db.sync()
    private val app = TestPrefs()
    private val trims = TestPrefs()
    private val waitingPrefs = MemoryPrefs()
    private val covers by lazy { tmp.newFolder("covers") }
    private val logos by lazy { tmp.newFolder("logos") }
    private val artistLogos by lazy { tmp.newFolder("artists") }

    /** The running app; [restart] builds it again from what is stored. */
    private inner class Running {
        val outside = SyncOutside(app, trims, covers, logos, artistLogos)
        val settings = Settings(app)
        val radio = RadioFavourites(app)
        val waiting = RestoreQueue(waitingPrefs, db.songs(), save = {}, metered = { false })
        val sync = SyncApply(db, outside, waiting, settings, radio)
    }
    private lateinit var on: Running
    private fun restart() { on = Running() }

    @Before fun start() { Dispatchers.setMain(main); restart() }
    @After fun stop() { db.close(); Dispatchers.resetMain(); main.close() }

    private fun key(kind: String, key: String) = ItemKey(kind, key)
    private fun item(kind: String, key: String, value: Any?) = ItemKey(kind, key) to canonical(value)
    private fun hash(b: ByteArray) = b.toByteString().sha256().hex()
    private fun pictures(vararg b: ByteArray): Map<String, ByteString> = b.associate { hash(it) to it.toByteString() }
    private fun set(prefs: Prefs = app, block: Prefs.Editor.() -> Unit) { prefs.edit().apply(block).commit() }
    private suspend fun sql(text: String) = db.useWriterConnection { it.execSQL(text) }
    private suspend fun count(table: String) = db.useWriterConnection { c -> c.usePrepared("SELECT COUNT(*) FROM $table") { it.step(); it.getLong(0) } }
    private suspend fun library() = dao.library(on.outside)
    private suspend fun changes() = dao.changes(on.outside)
    private suspend fun news() = changes().let { it.set to it.gone }
    private suspend fun songsOf(id: Long) = db.backup().playlistSongs().filter { it.playlistId == id }.map { it.songId }
    private suspend fun playlistId(uid: String = UID) = db.useWriterConnection { c -> c.usePrepared("SELECT localId FROM sync_playlists WHERE uid = '$uid'") { if (it.step()) it.getLong(0) else null } }
    private suspend fun songs(vararg ids: String) = ids.forEach { db.songs().upsert(Song(it, "Title $it", "Artist", 100, null).toEntity()) }
    private fun itemsOf(a: JSONArray): Items = a.map { it as JSONObject }.associate { key(it.getString("kind"), it.getString("key")) to canonical(it.get("value")) }
    private fun opsOf(a: JSONArray) = a.map { it as JSONObject; SyncOp(key(it.getString("kind"), it.getString("key")), textOf(it.opt("old")), textOf(it.opt("new"))) }
    private fun textOf(v: Any?) = if (v == null || v == JSONObject.NULL) null else canonical(v)
    private fun samples(start: String) = File(javaClass.getResource("/sync/items.json")!!.toURI()).parentFile.listFiles { f -> f.name.startsWith(start) && f.extension == "json" }!!.sorted()

    private fun parsed(v: String?): Any = if (v == null) JSONObject.NULL else JSONTokener(v).nextValue()
    private fun JSONObject.at(k: ItemKey) = put("kind", k.kind).put("key", k.key)
    private fun reply(
        ops: List<SyncOp>, set: Items = emptyMap(), gone: Collection<ItemKey> = emptyList(), assign: Map<String, String> = emptyMap(), songs: List<Song> = emptyList(),
    ) = parseReply(JSONObject().put("state", "apply").put("syncId", "s2")
        .put("ops", JSONArray(ops.map { JSONObject().at(it.item).put("old", parsed(it.old)).put("new", parsed(it.new)) }))
        .put("copy", JSONObject().put("set", JSONArray(set.map { (k, v) -> JSONObject().at(k).put("value", parsed(v)) })).put("gone", JSONArray(gone.map { JSONObject().at(it) })))
        .put("assign", JSONObject(assign)).put("want", JSONArray())
        .put("songs", JSONArray(songs.map { JSONObject().put("id", it.id).put("title", it.title).put("artist", it.artist).put("durationSec", it.durationSec).put("thumbnailUrl", it.thumbnailUrl ?: JSONObject.NULL) }))
        .toString())

    private fun final(k: ItemKey, assign: Map<String, String>): ItemKey {
        val id = k.key.substringBefore('/')
        return if (k.kind in PLAYLIST_KINDS) k.copy(key = (assign[id] ?: id) + k.key.removePrefix(id)) else k
    }

    /** What the desktop answers when the merged library is [want]. */
    private fun answer(sent: SyncLibrary, want: Items, assign: Map<String, String> = emptyMap(), songs: List<Song> = emptyList()): SyncReply {
        val had = sent.items.mapKeys { final(it.key, assign) }
        val ops = (had.keys + want.keys).filter { had[it] != want[it] && !(it.kind == "saved" && it in had) }
            .sortedWith(compareBy({ it.kind }, { it.key })).map { SyncOp(it, had[it], want[it]) }
        return reply(ops, want, had.keys - want.keys, assign, songs)
    }

    /** Both devices agree on what is here now. */
    private suspend fun synced() {
        listOf(app, trims).forEach { p -> set(p) { putString(SYNC_STAMP, "1") } }
        sql("DELETE FROM sync_copy")
        val here = library()
        dao.agreed("s1", here.items, emptySet(), here.localCounts, emptyList())
        assertEquals(NOTHING, news())
    }
    private suspend fun playlist(vararg ids: String, uid: String = UID, name: String = "P"): Long {
        val id = dao.put(PlaylistEntity(name = name, createdAt = 1))
        ids.forEachIndexed { i, s -> dao.put(PlaylistSongEntity(id, s, i, 10L + i)) }
        dao.putUid(uid, id)
        return id
    }
    private fun member(song: String, at: Long, uid: String = UID) = item("member", "$uid/$song", mapOf("addedAt" to at))
    private fun marker(id: Char, at: Long) = item("cleared", "listening", mapOf("id" to id.toString().repeat(32), "at" to at))
    private suspend fun refused(reply: SyncReply, pictures: Map<String, ByteString> = emptyMap()) {
        val before = library().items
        val e = runCatching { on.sync.apply(reply, library(), pictures) }.exceptionOrNull()
        assertTrue("$e", e is BadReply)
        assertEquals(before, library().items)
        assertEquals(0L, count("sync_copy"))
        assertEquals(0, pictureFiles())
    }
    private fun pictureFiles() = covers.list()!!.size + logos.list()!!.size + artistLogos.list()!!.size

    // cases as files

    /** Makes the phone hold exactly [items]. An order may name local: songs, and the kind `waiting` is the download list. */
    private suspend fun load(items: Items, pictures: Map<String, ByteString> = emptyMap()) {
        for (t in listOf("songs", "playlists", "history", "plays", "listens", "song_notes", "sync_playlists", "sync_cleared")) sql("DELETE FROM $t")
        for (p in listOf(app, trims)) set(p) { clear() }
        for (d in listOf(covers, logos, artistLogos)) d.listFiles()!!.forEach { it.delete() }
        restart()
        on.waiting.forget()
        on.waiting.add(items.keys.filter { it.kind == "waiting" }.map { it.key })
        val rest = items.filterKeys { it.kind !in PLAYLIST_KINDS && it.kind != "saved" && it.kind != "waiting" }
        on.sync.apply(reply(rest.map { (k, v) -> SyncOp(k, null, v) }), SyncLibrary(emptyMap(), emptyMap()), pictures)
        for (p in listOf(app, trims)) set(p) { putString(SYNC_STAMP, "1") }
        for ((k, v) in items) {
            val o = if (v.startsWith("{")) JSONObject(v) else continue
            if (k.kind == "saved") { songs(k.key); db.songs().markSaved(k.key, "/f/${k.key}", null, o.getLong("savedAt")) }
            if (k.kind != "playlist") continue
            fun file(field: String, dir: File) = (o.opt(field) as? String)?.also { File(dir, it).writeBytes(pictures.getValue(it).toByteArray()) }
            val id = PlaylistEntity(
                k.key.removePrefix("new:").takeIf { it != k.key }?.toLong() ?: 0, o.getString("name"), o.optLong("createdAt"),
                nameStyle = o.opt("nameStyle") as? String, nameShow = o.opt("nameShow") as? String, logoTint = o.optBoolean("logoTint", true),
                cover = file("cover", covers), nameLogo = file("nameLogo", logos),
            ).let { p -> dao.put(p).takeIf { it > 0 } ?: p.id }
            if (!k.key.startsWith("new:")) dao.putUid(k.key, id)
            JSONArray(items[key("order", k.key)] ?: "[]").forEachIndexed { i, s ->
                dao.put(PlaylistSongEntity(id, s as String, i, items[key("member", "${k.key}/$s")]?.let { JSONObject(it).getLong("addedAt") } ?: 0))
            }
        }
        sql("DELETE FROM sync_copy"); sql("UPDATE sync_state SET syncId = NULL")
    }
    private suspend fun state(): Items = library().items.mapValues { (k, v) -> if (k.kind == "order") playlistId(k.key)?.let { canonical(songsOf(it)) } ?: v else v } +
        on.waiting.ids.value.associate { key("waiting", it) to "true" }

    /** {"sent":[items],"now":[items],"ops":[…],"after":[items]}, and maybe "pictures" and "copy". The answer's copy isn't in the file: here it is what the ops bring. */
    private suspend fun case(name: String, json: String) {
        val o = JSONObject(json)
        fun part(p: String) = itemsOf(o.getJSONArray(p))
        val orders = part("sent").filterKeys { it.kind == "order" }.mapValues { JSONArray(it.value).map { s -> s as String } }
        val sent = SyncLibrary(
            part("sent") + orders.mapValues { (_, s) -> canonical(s.filterNot { it.startsWith("local:") }) },
            orders.entries.associate { (k, s) -> k.key to s.count { it.startsWith("local:") } }.filterValues { it > 0 },
        )
        val pictures = o.optJSONObject("pictures")?.fields().orEmpty().mapValues { (it.value as String).decodeBase64()!! }
        load(part("now"), pictures)
        assertEquals("$name, loaded", part("now"), state())
        val (gone, new) = opsOf(o.getJSONArray("ops")).partition { it.new == null }
        on.sync.apply(reply(opsOf(o.getJSONArray("ops")), new.associate { it.item to it.new!! }, gone.map { it.item }), sent, pictures)
        assertEquals(name, part("after"), state())
        if (o.has("copy")) {
            assertEquals("$name, copy", part("copy"), part("copy").mapValues { copyOf(it.key) })
            assertEquals("$name, copy", part("copy").size.toLong(), count("sync_copy"))
        }
    }

    @Test fun apply_samples() = runBlocking<Unit> {
        val files = samples("apply_")
        assertEquals(36, files.size)
        val failed = files.mapNotNull { f -> runCatching { case(f.name, f.readText()) }.exceptionOrNull() }
        assertEquals(emptyList<Throwable>(), failed)
    }

    @Test fun the_desktops_merge_results_apply() = runBlocking<Unit> {
        // no phone library can be built from these without inventing data
        val skipped = setOf(
            "merge_add_edit_remove_travel_both_ways.json", // add-on, station and artist keys that aren't their values' own
            // a picture hash without its picture
            "merge_first_sync_keeps_what_the_phone_left_empty.json", "merge_first_sync_removes_nothing.json", "merge_rename_here_cover_there_keeps_both.json",
        )
        val files = samples("merge_")
        assertEquals(25, files.size)
        for (f in files.filter { it.name !in skipped }) {
            val o = JSONObject(f.readText())
            val copy = itemsOf(o.getJSONArray("copy"))
            val set = itemsOf(o.getJSONObject("phone").getJSONArray("set"))
            fun keys(a: JSONArray) = a.map { it as JSONObject; key(it.getString("kind"), it.getString("key")) }.toSet()
            val phone = copy - keys(o.getJSONObject("phone").getJSONArray("gone")) - (if (CLEARED in set) copy.keys.filter { it.kind in LISTENING } else emptyList()).toSet() + set
            load(phone)
            assertEquals("${f.name}, loaded", phone, library().items)
            if (!o.getBoolean("first")) dao.agreed("s1", copy, emptySet(), emptyMap(), emptyList())
            val result = o.getJSONObject("result")
            val assign = result.getJSONObject("assignPhone").let { a -> a.keySet().associateWith { a.getString(it) } }
            val newSet = itemsOf(result.getJSONObject("copy").getJSONArray("set")); val newGone = keys(result.getJSONObject("copy").getJSONArray("gone"))
            on.sync.apply(reply(opsOf(result.getJSONArray("phone")), newSet, newGone, assign), library(), emptyMap())
            val merged = copy - newGone + newSet
            fun withoutSaved(i: Items) = i.filterKeys { it.kind != "saved" }
            assertEquals(f.name, withoutSaved(merged), withoutSaved(library().items))
            assertEquals(f.name, NOTHING, news())
        }
    }

    @Test fun applies_every_kind() = runBlocking<Unit> {
        val want = itemsOf(JSONArray(javaClass.getResource("/sync/items.json")!!.readText()))
        val read = changes()
        val sent = read.library
        assertTrue(read.first)
        on.sync.apply(answer(sent, want, songs = listOf(Song(A, "First", "Daft Punk", 100, null))), sent, pictures(JPEG, LOGO, ARTIST_LOGO))
        assertEquals(want.filterKeys { it.kind != "saved" }, library().items)
        assertEquals(listOf(A), on.waiting.ids.value)
        assertEquals(NOTHING, news())
        assertFalse(changes().first)
        assertEquals("First", db.songs().get(A)!!.title)
        assertEquals("Harbor FM", on.radio.stations.value.single().name)
        assertEquals("Sam", on.settings.name.value)
        assertEquals(mapOf(A to -250), on.settings.lyricsShift.value)
        assertEquals(mapOf(A to "Deezer"), on.settings.lyricsPick.value)
        // and everything a removal can take goes again
        val left = want.filterKeys { it.kind in setOf("saved", "play", "listen", "history", "cleared") }
        val now = library()
        on.sync.apply(answer(now, left), now, emptyMap())
        assertEquals(left - key("saved", A), library().items)
        assertEquals(NOTHING, news())
        assertEquals("no picture stays behind", 0, pictureFiles())
    }

    @Test fun edit_during_sync_stays() = runBlocking<Unit> {
        suspend fun write(word: String) {
            db.notes().put(SongNoteEntity(A, word, 1))
            set(trims) { putString(A, word) }
            set { putString(Settings.ARTISTS, "X\t$word\t"); putString(Settings.RADIO_FAVOURITES, """[{"stationuuid":"s","name":"$word","url_resolved":"https://r.example/x"}]""") }
            playlistId()?.let { db.playlists().rename(it, word) }
        }
        playlist()
        write("old"); synced()
        val sent = library()
        write("mine"); restart()
        val mine = library().items
        val keys = listOf(key("note", A), key("trim", A), key("artist", "x"), key("station", "s"), key("playlist", UID))
        on.sync.apply(answer(sent, sent.items + keys.associateWith { sent.items[it]!!.replace("old", "theirs") }), sent, emptyMap())
        assertEquals(mine, library().items)
        assertEquals(keys.toSet(), changes().set.keys)
    }

    private fun Items.with(kind: String, k: String, field: String, value: Any?) = this + item(kind, k, JSONObject(this[key(kind, k)]!!).put(field, value))

    @Test fun cover_applies_beside_a_new_name() = runBlocking<Unit> {
        val id = playlist(name = "old")
        synced()
        val sent = library()
        db.playlists().rename(id, "mine")
        on.sync.apply(answer(sent, sent.items.with("playlist", UID, "cover", hash(JPEG))), sent, pictures(JPEG))
        val p = db.playlists().byId(id)!!
        assertEquals("mine" to hash(JPEG), p.name to hash(File(covers, p.cover!!).readBytes()))
        assertEquals(setOf(key("playlist", UID)), changes().set.keys)
    }

    @Test fun a_picture_file_nobody_uses_goes() = runBlocking<Unit> {
        val id = playlist()
        File(covers, "old.jpg").writeBytes(JPEG)
        db.playlists().setCover(id, "old.jpg")
        synced()
        val sent = library()
        on.sync.apply(answer(sent, sent.items.with("playlist", UID, "cover", hash(JPEG + 9))), sent, pictures(JPEG + 9))
        assertEquals(listOf(db.playlists().coverOf(id)), covers.list()!!.toList())
        assertEquals(NOTHING, news())
        // the listener picks one meanwhile: theirs stays, the one that came goes
        val again = library()
        val before = db.playlists().coverOf(id)!!
        File(covers, "mine.jpg").writeBytes(JPEG + 7)
        db.playlists().setCover(id, "mine.jpg")
        on.sync.apply(answer(again, again.items.with("playlist", UID, "cover", hash(JPEG + 5))), again, pictures(JPEG + 5))
        assertEquals("mine.jpg", db.playlists().coverOf(id))
        assertEquals("the replaced one may still be wanted by Undo", setOf("mine.jpg", before), covers.list()!!.toSet())
    }

    @Test fun a_missing_picture_file_does_not_block_a_new_one() = runBlocking<Unit> {
        val id = playlist()
        File(covers, "c.jpg").writeBytes(JPEG); db.playlists().setCover(id, "c.jpg")
        File(artistLogos, "a.png").writeBytes(ARTIST_LOGO); set { putString(Settings.ARTIST_NAMES, "x\town\tneon\ta.png\t1") }
        synced()
        File(covers, "c.jpg").delete(); File(artistLogos, "a.png").delete()
        restart()
        val sent = library()
        val want = sent.items.with("playlist", UID, "cover", hash(JPEG + 1)).with("artistName", "x", "logoFile", hash(LOGO))
        on.sync.apply(answer(sent, want), sent, pictures(JPEG + 1, LOGO))
        assertEquals(want, library().items)
        assertEquals(1 to 1, covers.list()!!.size to artistLogos.list()!!.size)
    }

    @Test fun a_broken_picture_file_blocks_nothing() = runBlocking<Unit> {
        // empty, and of the wrong type
        for (bytes in listOf(ByteArray(0), LOGO)) {
            load(emptyMap())
            val id = playlist(A)
            File(covers, "c.jpg").writeBytes(bytes); db.playlists().setCover(id, "c.jpg")
            File(artistLogos, "a.png").writeBytes(bytes.copyOf(minOf(bytes.size, 3))); set { putString(Settings.ARTIST_NAMES, "x\town\tneon\ta.png\t1") }
            restart(); synced()
            // a changed look
            var sent = library()
            var want = sent.items.with("artistName", "x", "style", "gothic")
            on.sync.apply(answer(sent, want), sent, emptyMap())
            assertEquals(want to NOTHING, library().items to news())
            // a new cover
            sent = library()
            want = want.with("playlist", UID, "cover", hash(JPEG))
            on.sync.apply(answer(sent, want), sent, pictures(JPEG))
            assertEquals(want to NOTHING, library().items to news())
            // a removed playlist, its cover broken again
            File(covers, "d.jpg").writeBytes(bytes); db.playlists().setCover(id, "d.jpg")
            restart(); synced()
            sent = library()
            on.sync.apply(answer(sent, sent.items.filterKeys { it.kind !in PLAYLIST_KINDS }), sent, emptyMap())
            assertEquals(0L to NOTHING, count("playlists") to news())
        }
    }

    @Test fun a_picture_nobody_has_does_not_block() = runBlocking<Unit> {
        for (crash in listOf(false, true)) {
            load(emptyMap())
            val id = playlist(A)
            File(covers, "c.jpg").writeBytes(JPEG); db.playlists().setCover(id, "c.jpg")
            File(logos, "l.png").writeBytes(LOGO); db.playlists().setNameLogo(id, "l.png")
            File(artistLogos, "a.png").writeBytes(ARTIST_LOGO); set { putString(Settings.ARTIST_NAMES, "x\town\tneon\ta.png\t1") }
            restart(); synced()
            val sent = library()
            fun look(style: String, logo: String?) = item("artistName", "y", mapOf("show" to "own", "style" to style, "logoFile" to logo))
            fun list(cover: String?) = mapOf(member(B, 1, UID2), item("order", UID2, listOf(B)), item("playlist", UID2, mapOf("name" to "New", "createdAt" to 7, "logoTint" to true, "cover" to cover, "nameLogo" to cover)))
            // what everyone ends up with here, and what the desktop names
            val here = sent.items.with("playlist", UID, "name", "N").with("artistName", "x", "style", "gothic") + look("bold", null) + list(null) + item("note", A, mapOf("text" to "n", "editedAt" to 1))
            val want = here.with("playlist", UID, "cover", hash(JPEG + 1)).with("playlist", UID, "nameLogo", hash(LOGO + 1)).with("artistName", "x", "logoFile", hash(LOGO + 2)) + look("bold", hash(LOGO + 3)) + list(hash(JPEG + 4))
            app.crash = crash
            assertEquals(crash, runCatching { on.sync.apply(answer(sent, want), sent, emptyMap()) }.isFailure)
            app.crash = false
            restart(); on.sync.finishLeftovers()
            assertEquals(here, library().items)
            assertEquals(NOTHING, news())
            for (k in here.keys) assertEquals("$k", here[k], copyOf(k))
            assertEquals(3, pictureFiles())
            // only the picture differs, one of two is there, and the listener picks another meanwhile
            val again = library()
            File(artistLogos, "b.png").writeBytes(LOGO); set { putString(Settings.ARTIST_NAMES, app.getString(Settings.ARTIST_NAMES, "")!!.replace("a.png", "b.png")) }
            restart()
            val more = again.items.with("playlist", UID, "cover", hash(JPEG + 1)).with("playlist", UID, "nameLogo", hash(LOGO + 1)).with("artistName", "x", "logoFile", hash(LOGO + 2))
            on.sync.apply(answer(again, more), again, pictures(LOGO + 1))
            assertEquals(again.items.with("playlist", UID, "nameLogo", hash(LOGO + 1)).with("artistName", "x", "logoFile", hash(LOGO)), library().items)
            assertEquals(setOf(key("artistName", "x")) to emptySet<ItemKey>(), news().let { it.first.keys to it.second })
            assertEquals(again.items[key("artistName", "x")], copyOf(key("artistName", "x")))
        }
    }

    // the desktop names another picture than the one here, after one that nobody had

    private fun Items.pictured(cover: ByteArray, logo: ByteArray) = with("playlist", UID, "cover", hash(cover)).with("artistName", "x", "logoFile", hash(logo))
    private suspend fun show(cover: ByteArray, logo: ByteArray) {
        val (c, l) = "${hash(cover)}.jpg" to "${hash(logo)}.png"
        File(covers, c).writeBytes(cover); db.playlists().setCover(playlistId()!!, c)
        File(artistLogos, l).writeBytes(logo); set { putString(Settings.ARTIST_NAMES, "x\town\tneon\t$l\t1") }
        restart()
    }
    /** A playlist and an artist look with their pictures, synced; and the same as the desktop has it. */
    private suspend fun apart(): Pair<SyncLibrary, SyncLibrary> {
        load(emptyMap())
        playlist(A); show(JPEG, LOGO); synced()
        return library().let { it to SyncLibrary(it.items.pictured(JPEG + 2, LOGO + 2), emptyMap()) }
    }
    private suspend fun settled(here: Items) {
        assertEquals(here, library().items)
        assertEquals(NOTHING, news())
        for ((k, v) in here) if (k.kind == "playlist" || k.kind == "artistName") assertEquals(v, copyOf(k))
    }

    @Test fun an_undo_during_the_sync_stays() = runBlocking<Unit> {
        val before = apart().first
        show(JPEG + 1, LOGO + 1)
        val sent = library()
        show(JPEG, LOGO)
        on.sync.apply(answer(sent, sent.items.pictured(JPEG + 3, LOGO + 3)), sent, pictures(JPEG + 3, LOGO + 3))
        assertEquals(before.items, library().items)
        assertEquals(setOf(key("playlist", UID), key("artistName", "x")), changes().set.keys)
    }

    @Test fun a_second_missing_picture_reports_nothing() = runBlocking<Unit> {
        val (sent, there) = apart()
        on.sync.apply(answer(there, there.items.pictured(JPEG + 3, LOGO + 3)), sent, emptyMap())
        settled(sent.items)
    }

    @Test fun a_rename_after_a_missing_picture_reports_nothing() = runBlocking<Unit> {
        fun Items.edited() = with("playlist", UID, "name", "M").with("artistName", "x", "style", "gothic")
        for (found in listOf(false, true)) for (crash in listOf(false, true)) {
            val (sent, there) = apart()
            app.crash = crash
            val run = runCatching { on.sync.apply(answer(there, there.items.edited()), sent, if (found) pictures(JPEG + 2, LOGO + 2) else emptyMap()) }
            app.crash = false
            assertEquals(crash, run.isFailure)
            restart(); on.sync.finishLeftovers()
            settled((if (found) there else sent).items.edited())
        }
    }

    @Test fun a_new_cover_after_a_missing_picture_arrives() = runBlocking<Unit> {
        val (sent, there) = apart()
        val want = there.items.pictured(JPEG + 3, LOGO + 3)
        on.sync.apply(answer(there, want), sent, pictures(JPEG + 3, LOGO + 3))
        settled(want)
        assertEquals("the replaced ones go", 2, pictureFiles())
    }

    @Test fun a_playlist_removed_after_a_missing_picture_is_removed() = runBlocking<Unit> {
        val (sent, there) = apart()
        on.sync.apply(answer(there, emptyMap()), sent, emptyMap())
        settled(emptyMap())
        assertEquals(0, pictureFiles())
    }

    @Test fun a_look_that_cant_be_stored_after_a_missing_logo_keeps_the_own_copy() = runBlocking<Unit> {
        val (sent, there) = apart()
        val (x, new) = key("artistName", "x") to there.items.with("artistName", "x", "style", "a\nb")
        on.sync.apply(reply(listOf(SyncOp(x, there.items[x], new[x])), mapOf(x to new[x]!!)), sent, emptyMap())
        settled(sent.items)
    }

    @Test fun a_picture_sent_under_a_new_name_is_found() = runBlocking<Unit> {
        val id = dao.put(PlaylistEntity(name = "P", createdAt = 1))
        File(covers, "c.jpg").writeBytes(JPEG); db.playlists().setCover(id, "c.jpg")
        val sent = changes().library
        val assign = mapOf("new:$id" to UID)
        val there = SyncLibrary(sent.items.mapKeys { final(it.key, assign) }.with("playlist", UID, "cover", null), emptyMap())
        val want = there.items.with("playlist", UID, "cover", hash(JPEG + 3))
        val r = answer(there, want)
        on.sync.apply(SyncReply(r.syncId, r.ops, want, r.copyGone, assign, r.songs, r.want), sent, pictures(JPEG + 3))
        assertEquals(want, library().items)
        assertEquals(NOTHING, news())
    }

    @Test fun a_picture_already_here_is_copied() = runBlocking<Unit> {
        playlist()
        File(artistLogos, "a.png").writeBytes(LOGO)
        val sent = library()
        val want = sent.items.with("playlist", UID, "nameLogo", hash(LOGO))
        on.sync.apply(answer(sent, want), sent, emptyMap())
        assertEquals(want, library().items)
        assertEquals(1 to 1, logos.list()!!.size to artistLogos.list()!!.size)
    }

    @Test fun order_applies_beside_an_added_song() = runBlocking<Unit> {
        val id = playlist(A, B, C)
        synced()
        val sent = library()
        db.playlists().addSong(id, D)
        on.sync.apply(answer(sent, sent.items + item("order", UID, listOf(C, B, A))), sent, emptyMap())
        assertEquals(listOf(C, B, A, D), songsOf(id))
        assertEquals(setOf(key("order", UID), key("member", "$UID/$D")), changes().set.keys)
    }

    @Test fun order_is_left_when_the_listener_reordered() = runBlocking<Unit> {
        val id = playlist(A, B, C)
        synced()
        val sent = library()
        db.playlists().setOrder(id, listOf(B, A, C))
        on.sync.apply(answer(sent, sent.items + item("order", UID, listOf(C, B, A))), sent, emptyMap())
        assertEquals(listOf(B, A, C), songsOf(id))
    }

    @Test fun local_songs_keep_their_place() = runBlocking<Unit> {
        val id = playlist(A, "local:5", B)
        synced()
        val sent = library()
        on.sync.apply(answer(sent, sent.items + item("order", UID, listOf(B, A))), sent, emptyMap())
        assertEquals(listOf(B, "local:5", A), songsOf(id))
        assertEquals(emptySet<String>(), changes().keep)
    }

    @Test fun playlist_changed_during_sync_is_not_removed() = runBlocking<Unit> {
        val edits: List<suspend (Long) -> Unit> = listOf(
            { db.playlists().rename(it, "mine") }, { db.playlists().addSong(it, C) }, { db.playlists().removeSong(it, A) },
            { db.playlists().setOrder(it, listOf(B, A)) }, { db.playlists().addSong(it, "local:5") },
        )
        for (edit in edits) {
            load(emptyMap())
            val id = playlist(A, B)
            synced()
            val sent = library()
            edit(id)
            val mine = db.backup().playlistSongs()
            on.sync.apply(answer(sent, emptyMap()), sent, emptyMap())
            assertEquals(mine, db.backup().playlistSongs())
            assertEquals(id, playlistId())
            val c = changes()
            assertEquals("sent whole", library().items to emptySet<ItemKey>(), c.set to c.gone)
        }
        // and one nobody touched goes
        val sent = library()
        on.sync.apply(answer(sent, emptyMap()), sent, emptyMap())
        assertEquals(0L to 0L, count("playlists") to count("playlist_songs"))
        assertNull(playlistId())
    }

    @Test fun op_for_a_playlist_deleted_here_is_skipped() = runBlocking<Unit> {
        val id = playlist(A)
        synced()
        val sent = library()
        db.playlists().delete(id)
        on.sync.apply(answer(sent, sent.items.with("playlist", UID, "name", "New") + member(B, 5) + item("order", UID, listOf(B, A))), sent, emptyMap())
        assertEquals(0L, count("playlists"))
        assertEquals(PLAYLIST_KINDS, changes().gone.map { it.kind }.toSet())
    }

    @Test fun assigned_uids_are_kept_and_a_deleted_playlist_stays_deleted() = runBlocking<Unit> {
        val kept = dao.put(PlaylistEntity(name = "Kept", createdAt = 1)); db.playlists().addSong(kept, A); db.playlists().addSong(kept, "local:1")
        val deleted = dao.put(PlaylistEntity(name = "Deleted", createdAt = 2)); db.playlists().addSong(deleted, A)
        val sent = changes().library
        db.playlists().delete(deleted)
        val assign = mapOf("new:$kept" to UID, "new:$deleted" to UID2)
        val want = sent.items.mapKeys { final(it.key, assign) } + member(B, 5) + item("order", UID, listOf(B, A)) + member(B, 5, UID2) + item("order", UID2, listOf(B, A))
        on.sync.apply(answer(sent, want, assign), sent, emptyMap())
        assertEquals(listOf("Kept"), db.backup().playlists().map { it.name })
        assertEquals(kept to null, playlistId() to playlistId(UID2))
        val c = changes()
        assertEquals(emptyMap<ItemKey, String>() to emptySet<String>(), c.set to c.keep)
        assertTrue(c.gone.isNotEmpty() && c.gone.all { UID2 in it.key })
        db.playlists().addSong(kept, "local:2")
        assertEquals(setOf(UID), changes().keep)
    }

    private fun play(count: Int, at: Long) = canonical(mapOf("count" to count, "lastPlayedAt" to at))

    @Test fun play_during_sync_is_counted() = runBlocking<Unit> {
        suspend fun after(sent: Int, now: Int, new: String?): PlayCountEntity? {
            dao.put(PlayCountEntity(A, sent, 10))
            val before = library()
            dao.put(PlayCountEntity(A, now, if (now > sent) 50 else 10))
            on.sync.apply(reply(listOf(SyncOp(key("play", A), play(sent, 10), new))), before, emptyMap())
            return db.backup().plays().singleOrNull()
        }
        assertEquals(PlayCountEntity(A, 9, 50), after(5, 6, play(8, 30)))
        assertEquals(PlayCountEntity(A, 8, 30), after(5, 5, play(8, 30)))
        assertEquals(PlayCountEntity(A, 1, 50), after(7, 8, null))
        assertNull(after(7, 7, null))
    }

    @Test fun play_of_zero_removes_the_row() = runBlocking<Unit> {
        dao.put(PlayCountEntity(A, 2, 10))
        on.sync.apply(reply(listOf(SyncOp(key("play", A), play(5, 10), play(1, 10)))), library(), emptyMap())
        assertEquals(0L, count("plays"))
    }

    private suspend fun listening() {
        db.history().record(A, 10); dao.put(PlayCountEntity(A, 3, 10)); db.listens().insert(ListenEntity(10, A, 40))
    }

    @Test fun clearing_during_sync_wins() = runBlocking<Unit> {
        dao.clearListening("a".repeat(32), 1); listening(); synced()
        val sent = library()
        dao.clearListening("b".repeat(32), 20)
        db.history().record(B, 30)
        val mine = library().items
        val want = mapOf(marker('c', 15), item("play", A, mapOf("count" to 9, "lastPlayedAt" to 90)), item("history", C, mapOf("playedAt" to 90)), item("listen", "90", mapOf("songId" to C, "secondsHeard" to 60, "skipped" to false)))
        on.sync.apply(answer(sent, want), sent, emptyMap())
        assertEquals(mine, library().items)
        assertEquals("the copy still is applied", want.size.toLong() to 1L, count("sync_copy") to count("sync_state WHERE syncId = 's2'"))
        assertEquals(setOf(CLEARED, key("history", B)), changes().set.keys)
    }

    @Test fun a_later_clear_from_the_desktop_wins() = runBlocking<Unit> {
        dao.clearListening("a".repeat(32), 1); listening(); synced()
        val sent = library()
        dao.clearListening("b".repeat(32), 20)
        listOf(A to 30L, B to 50L).forEach { (s, at) -> db.history().record(s, at); db.listens().insert(ListenEntity(at, s, 40)); dao.put(PlayCountEntity(s, 1, at)) }
        val want = mapOf(marker('c', 40), item("history", C, mapOf("playedAt" to 90)))
        on.sync.apply(answer(sent, want), sent, emptyMap())
        // A was played 3 times before and once since the clear here: never below 0
        val b = library().items.filterKeys { it.key == B || it.key == "50" }
        assertEquals(3, b.size)
        assertEquals(want + b, library().items)
        assertEquals(b.keys, changes().set.keys)
    }

    @Test fun a_clear_here_with_the_same_or_a_later_time_stays() = runBlocking<Unit> {
        // null: no marker here any more, so no time to be later than
        for (at in listOf(40L, 41L, null)) {
            load(emptyMap()); dao.clearListening("a".repeat(32), 1); listening(); synced()
            val sent = library()
            if (at == null) sql("DELETE FROM sync_cleared") else dao.clearListening("b".repeat(32), at)
            db.history().record(B, 10); dao.put(PlayCountEntity(B, 1, 10))
            val mine = library().items
            on.sync.apply(answer(sent, mapOf(marker('c', 40), item("play", A, mapOf("count" to 9, "lastPlayedAt" to 90)), item("history", C, mapOf("playedAt" to 90)))), sent, emptyMap())
            assertEquals("$at", mine, library().items)
        }
    }

    private val lastTime = 4_102_444_800_000
    /** One item of each kind with a time. */
    private fun timed(at: Long) = mapOf(
        item("playlist", UID, mapOf("name" to "P", "createdAt" to at, "logoTint" to true)), member(A, at), item("order", UID, listOf(A)), item("saved", A, mapOf("savedAt" to at)),
        item("note", A, mapOf("text" to "n", "editedAt" to at)), item("play", A, mapOf("count" to 1, "lastPlayedAt" to at)), item("history", A, mapOf("playedAt" to at)),
        marker('c', at), item("listen", "$at", mapOf("songId" to A, "secondsHeard" to 40, "skipped" to false)),
    )

    @Test fun a_time_out_of_range_refuses_the_message() = runBlocking<Unit> {
        for (at in listOf(0, lastTime)) {
            load(emptyMap())
            on.sync.apply(answer(library(), timed(at)), library(), emptyMap())
            assertEquals(timed(at) - key("saved", A), library().items)
        }
        for (at in listOf(-1, lastTime + 1)) for ((k, v) in timed(at)) {
            if (k.kind == "order") continue
            val tries = listOf<() -> Unit>({ reply(listOf(SyncOp(k, null, v))) }, { reply(listOf(SyncOp(k, v, null))) }, { reply(emptyList(), set = mapOf(k to v)) }) +
                if (k.kind == "listen") listOf { reply(emptyList(), gone = listOf(k)) } else emptyList()
            for (t in tries) assertTrue("${k.kind} $at", runCatching(t).exceptionOrNull() is BadReply)
        }
    }

    @Test fun an_own_item_with_an_odd_time_is_left_out() = runBlocking<Unit> {
        for (at in listOf(-1, lastTime + 1)) {
            load(emptyMap())
            val id = playlist(A)
            songs(A); db.songs().markSaved(A, "/f/a", null, 5)
            db.notes().put(SongNoteEntity(A, "n", 5)); dao.clearListening("a".repeat(32), 1); listening()
            synced()
            sql("UPDATE playlists SET createdAt = $at WHERE id = $id"); sql("UPDATE songs SET savedAt = $at"); sql("UPDATE song_notes SET editedAt = $at")
            sql("UPDATE plays SET lastPlayedAt = $at"); sql("UPDATE history SET playedAt = $at"); sql("UPDATE sync_cleared SET at = $at"); sql("UPDATE listens SET startedAt = $at")
            db.notes().put(SongNoteEntity(B, "good", 6))
            assertEquals(setOf(key("note", B)), library().items.keys)
            assertEquals(setOf(key("note", B)) to emptySet<ItemKey>(), news().let { it.first.keys to it.second })
        }
    }

    @Test fun a_member_with_an_odd_time_is_not_in_the_order() = runBlocking<Unit> {
        val id = playlist(A, B, C)
        sql("UPDATE playlist_songs SET addedAt = -1 WHERE songId = '$B'")
        val here = library().items
        assertEquals(canonical(listOf(A, C)), here[key("order", UID)])
        assertEquals(setOf("$UID/$A", "$UID/$C"), here.keys.filter { it.kind == "member" }.map { it.key }.toSet())
        // the rest of the order still syncs, and the song stays
        synced()
        val sent = library()
        on.sync.apply(answer(sent, sent.items + item("order", UID, listOf(C, A))), sent, emptyMap())
        assertEquals(listOf(C, A, B), songsOf(id))
        assertEquals(NOTHING, news())
    }

    @Test fun clear_keeps_what_came_after() = runBlocking<Unit> {
        listOf(A to 5L, B to 15L, C to 16L).forEach { (s, at) -> db.history().record(s, at); db.listens().insert(ListenEntity(at, s, 40)); dao.put(PlayCountEntity(s, 1, at)) }
        on.sync.apply(reply(listOf(SyncOp(CLEARED, null, marker('c', 15).second))), library(), emptyMap())
        assertEquals(listOf(HistoryEntity(C, 16)) to listOf(16L), db.backup().history() to db.backup().listens().map { it.startedAt })
        assertEquals("plays have their own ops", 3L, count("plays"))
        assertEquals(marker('c', 15).second, library().items[CLEARED])
    }

    @Test fun a_row_the_clear_removed_comes_back_by_its_own_op() = runBlocking<Unit> {
        listOf(A to 5L, B to 20L, C to 6L).forEach { (s, at) -> db.history().record(s, at); db.listens().insert(ListenEntity(at, s, 40)) }
        fun h(at: Int) = canonical(mapOf("playedAt" to at))
        fun l(song: String, sec: Int) = canonical(mapOf("songId" to song, "secondsHeard" to sec, "skipped" to false))
        on.sync.apply(reply(listOf(
            SyncOp(CLEARED, null, marker('c', 15).second),
            SyncOp(key("history", A), h(5), h(5)), SyncOp(key("listen", "5"), l(A, 40), l(A, 40)),
            SyncOp(key("history", C), h(6), h(4)), SyncOp(key("listen", "6"), l(C, 40), l(C, 30)),
            // not taken by the clear, and neither later nor longer: left
            SyncOp(key("history", B), h(20), h(18)), SyncOp(key("listen", "20"), l(B, 40), l(B, 30)),
        )), library(), emptyMap())
        assertEquals(setOf(HistoryEntity(A, 5), HistoryEntity(C, 4), HistoryEntity(B, 20)), db.backup().history().toSet())
        assertEquals(setOf(ListenEntity(5, A, 40), ListenEntity(6, C, 30), ListenEntity(20, B, 40)), db.backup().listens().toSet())
    }

    @Test fun cleared_is_compared_by_id_only() = runBlocking<Unit> {
        dao.clearListening("a".repeat(32), 7); listening()
        val sent = SyncLibrary(library().items + marker('a', 3), emptyMap())
        on.sync.apply(reply(listOf(SyncOp(CLEARED, marker('a', 2).second, marker('c', 15).second))), sent, emptyMap())
        assertEquals(marker('c', 15).second, library().items[CLEARED])
        assertEquals(0L, count("history"))
    }

    @Test fun cleared_at_zero_removes_nothing() = runBlocking<Unit> {
        listening(); db.history().record(B, 0)
        val sent = library()
        on.sync.apply(reply(listOf(SyncOp(CLEARED, null, marker('c', 0).second))), sent, emptyMap())
        assertEquals(sent.items + marker('c', 0), library().items)
    }

    @Test fun equal_listen_takes_the_changed_skipped() = runBlocking<Unit> {
        fun l(sec: Int, skipped: Boolean) = canonical(mapOf("songId" to A, "secondsHeard" to sec, "skipped" to skipped))
        suspend fun after(now: Int, new: String): ListenEntity {
            dao.put(ListenEntity(9, A, now, false))
            on.sync.apply(reply(listOf(SyncOp(key("listen", "9"), l(40, false), new))), library(), emptyMap())
            return db.backup().listens().single()
        }
        assertEquals(ListenEntity(9, A, 40, true), after(40, l(40, true)))
        assertEquals("changed here meanwhile", ListenEntity(9, A, 50, false), after(50, l(50, true)))
        assertEquals("longer", ListenEntity(9, A, 60, true), after(50, l(60, true)))
        assertEquals("shorter", ListenEntity(9, A, 50, false), after(50, l(45, true)))
    }

    @Test fun history_keeps_the_newest_20() = runBlocking<Unit> {
        repeat(20) { db.history().record("local:$it", 100L + it) }
        fun op(song: String, at: Int) = SyncOp(key("history", song), null, canonical(mapOf("playedAt" to at)))
        on.sync.apply(reply(listOf(op(A, 5), op(B, 500))), library(), emptyMap())
        val left = db.backup().history().map { it.songId }
        assertEquals(20, left.size)
        assertTrue(B in left && A !in left && "local:0" !in left)
    }

    // crashes and what is kept outside music.db

    private val outsideValues = mapOf(
        item("trim", A, "1,2"), item("profile", "user_name", "Sam"), item("artist", "x", mapOf("name" to "X", "url" to "u")),
        item("station", "s", mapOf("stationuuid" to "s", "name" to "S", "url_resolved" to "https://r.example")), item("saved", A, mapOf("savedAt" to 5)),
        item("notSuggested", B, true), item("artistName", "x", mapOf("show" to "own", "style" to "neon", "logoFile" to hash(ARTIST_LOGO))),
    )
    private suspend fun crashed(crash: TestPrefs = app, keep: Boolean = false) {
        synced()
        val sent = library()
        crash.crash = true
        assertTrue(runCatching { on.sync.apply(answer(sent, if (keep) sent.items + outsideValues else outsideValues), sent, pictures(ARTIST_LOGO)) }.isFailure)
        crash.crash = false
        restart()
    }

    @Test fun crash_before_settings_are_written() = runBlocking<Unit> {
        for (crash in listOf(app, trims)) {
            load(emptyMap()); on.waiting.forget()
            crashed(crash)
            assertTrue("no comparison before it is finished", runCatching { changes() }.isFailure)
            repeat(2) {
                on.sync.finishLeftovers()
                assertEquals(outsideValues - key("saved", A), library().items)
                assertEquals(listOf(A), on.waiting.ids.value)
                assertEquals(NOTHING, news())
                assertEquals(0L, count("sync_todo"))
            }
        }
    }

    @Test fun a_logo_replaced_by_a_leftover_run_goes_with_the_next_sync() = runBlocking<Unit> {
        File(artistLogos, "a.png").writeBytes(LOGO); set { putString(Settings.ARTIST_NAMES, "x\town\tneon\ta.png\t1") }
        restart()
        crashed()
        assertEquals(2, artistLogos.list()!!.size)
        // also when the next answer is refused
        assertTrue(runCatching { on.sync.apply(reply(emptyList()), library(), mapOf(hash(JPEG) to LOGO.toByteString())) }.exceptionOrNull() is BadReply)
        assertEquals(1, artistLogos.list()!!.size)
        assertEquals(hash(ARTIST_LOGO), hash(artistLogos.listFiles()!!.single().readBytes()))
    }

    @Test fun leftovers_leave_a_newer_edit_alone() = runBlocking<Unit> {
        crashed()
        set { putString(Settings.NAME, "Mine") }; set(trims) { putString(A, "7,8") }
        restart()
        on.sync.finishLeftovers()
        assertEquals("Mine" to "7,8", app.getString(Settings.NAME, null) to trims.getString(A, null))
        assertEquals(setOf(key("profile", "user_name"), key("trim", A)), changes().set.keys)
    }

    @Test fun a_failed_transaction_changes_nothing() = runBlocking<Unit> {
        val id = playlist(A); synced()
        val sent = library()
        sql("CREATE TRIGGER stop BEFORE UPDATE ON sync_state BEGIN SELECT RAISE(ABORT, 'stop'); END")
        assertTrue(runCatching { on.sync.apply(answer(sent, outsideValues + item("note", A, mapOf("text" to "n", "editedAt" to 1))), sent, pictures(ARTIST_LOGO)) }.isFailure)
        assertEquals(sent.items, library().items)
        assertEquals(id, playlistId())
        assertEquals(NOTHING, news())
        assertEquals(0, pictureFiles())
    }

    @Test fun making_a_first_sync_stamps_both_files() = runBlocking<Unit> {
        db.notes().put(SongNoteEntity(A, "n", 5)); synced()
        // a crash before either stamp: the old state is gone already, so a damaged file never passes as a good one
        for (crash in listOf(app, trims)) {
            sql("UPDATE sync_state SET syncId = 's1'"); dao.agreed("s1", mapOf(item("trim", B, "1,2")), emptySet(), emptyMap(), emptyList())
            for (p in listOf(app, trims)) set(p) { remove(SYNC_STAMP) }
            crash.crash = true
            assertTrue(runCatching { changes() }.isFailure)
            crash.crash = false
            assertEquals(0L, count("sync_copy"))
        }
        // what changes just after the stamps is still read
        trims.onSave = { trims.onSave = {}; set(trims) { putString(A, "3,4") } }
        val c = changes()
        assertTrue(c.first && on.outside.stamped)
        assertEquals("3,4", trims.getString(A, null))
        assertEquals(setOf(key("note", A), key("trim", A)), c.set.keys)
        // applying and leftovers never do
        for (crash in listOf(false, true)) {
            val now = library()
            for (p in listOf(app, trims)) set(p) { remove(SYNC_STAMP) }
            sql("UPDATE sync_state SET syncId = NULL")
            app.crash = crash
            runCatching { on.sync.apply(answer(now, outsideValues + item("trim", B, "$crash")), now, pictures(ARTIST_LOGO)) }
            app.crash = false
            on.sync.finishLeftovers()
            assertEquals("$crash", trims.getString(B, null))
            assertFalse(app.contains(SYNC_STAMP) || trims.contains(SYNC_STAMP))
        }
    }

    @Test fun a_file_lost_after_the_first_message_starts_over() = runBlocking<Unit> {
        val none = emptyList<Nothing>()
        val losses = mapOf<String, suspend () -> Unit>(
            "settings" to { set { clear() } }, "trims" to { set(trims) { clear() } },
            "restore" to { Backups(db.backup(), app, trims, on.waiting, "1").restore(BackupFile("1", 1, none, none, none, none, none, mapOf(Settings.NAME to "Restored"), emptyMap())) },
        )
        for ((name, lose) in losses) for (crash in listOf(false, true)) {
            load(outsideValues.filterKeys { it.kind !in setOf("saved", "artistName") })
            for (p in listOf(app, trims)) set(p) { remove(SYNC_STAMP) }
            val c = changes()
            assertTrue(name, c.first)
            val reply = answer(c.library, c.library.items + item("note", A, mapOf("text" to "n", "editedAt" to 1)) + item("trim", B, "5,6"))
            if (crash) { trims.crash = true; assertTrue(runCatching { on.sync.apply(reply, c.library, emptyMap()) }.isFailure); trims.crash = false }
            lose()
            restart()
            if (crash) on.sync.finishLeftovers() else on.sync.apply(reply, c.library, emptyMap())
            val next = changes()
            assertEquals("$name $crash", true to emptySet<ItemKey>(), next.first to next.gone)
            assertTrue(key("note", A) in next.set && key("trim", B) in next.set)
        }
    }

    @Test fun a_first_sync_with_nothing_to_write_is_not_repeated() = runBlocking<Unit> {
        val c = changes()
        on.sync.apply(reply(emptyList()), c.library, emptyMap())
        assertFalse(changes().first)
    }

    @Test fun a_restore_starts_sync_over() = runBlocking<Unit> {
        set(trims) { putString(A, "1,2") }; set { putString(Settings.ARTISTS, "X\tu\t") }
        synced()
        val backups = Backups(db.backup(), app, trims, on.waiting, "1")
        val b = backups.build()
        assertFalse(SYNC_STAMP in b.settings || SYNC_STAMP in b.trims)
        val none = emptyList<Nothing>()
        backups.restore(BackupFile("1", 1, none, none, none, none, none, mapOf(SYNC_STAMP to "1"), mapOf(SYNC_STAMP to "1")))
        assertFalse(app.contains(SYNC_STAMP) || trims.contains(SYNC_STAMP))
        assertFalse(app.contains(Settings.ARTISTS))
        val c = changes()
        assertEquals(true to emptySet<ItemKey>(), c.first to c.gone)
    }

    @Test fun running_settings_follow() = runBlocking<Unit> {
        synced()
        val sent = library()
        on.sync.apply(answer(sent, outsideValues), sent, pictures(ARTIST_LOGO))
        assertEquals(listOf(PickedArtist("X", "u", null)), on.settings.artists.value)
        on.settings.setArtists(on.settings.artists.value + PickedArtist("Y", "", null))
        on.settings.setArtistName("y", NameLook())
        on.radio.toggle(RadioStation("t", "T", "https://t.example", null, "", "", "", 0))
        restart()
        assertEquals(listOf("X", "Y"), on.settings.artists.value.map { it.name })
        assertEquals(setOf("x", "y"), on.settings.artistNames.value.keys)
        assertEquals(listOf("t", "s"), on.radio.stations.value.map { it.uuid })
    }

    @Test fun settings_change_on_the_main_thread() = runBlocking<Unit> {
        val threads = HashSet<String>()
        listOf(app, trims).forEach { it.onSave = { threads += Thread.currentThread().name.substringBefore(" @") } }
        on.sync.apply(answer(library(), outsideValues), library(), pictures(ARTIST_LOGO))
        assertEquals(setOf("main"), threads)
    }

    @Test fun only_the_changed_line_is_rewritten() = runBlocking<Unit> {
        set {
            putString(Settings.ARTIST_NAMES, "a\tposter\tcomic\t\t2\nb\ttext\tneon\tgone.png\t0\nbad")
            putString(Settings.ARTISTS, "One\tu\t\nbad\nTwo\tu\t\none\tsecond\t")
            putString(Settings.ADD_ONS, """[{"base":"new"},{"key":"o","base":"https://o.example","name":"O","on":true,"later":[1]}]""")
        }
        restart(); synced()
        val sent = library()
        val want = sent.items - key("artist", "one") + item("artistName", "b", mapOf("show" to "x", "style" to "")) + item("addOn", "https://o.example", mapOf("name" to "Oh", "base" to "https://o.example"))
        on.sync.apply(answer(sent, want), sent, emptyMap())
        assertEquals("a\tposter\tcomic\t\t2\nb\tx\t\t\t\nbad", app.getString(Settings.ARTIST_NAMES, null))
        assertEquals("bad\nTwo\tu\t", app.getString(Settings.ARTISTS, null))
        assertEquals(canonical(JSONArray("""[{"base":"new"},{"key":"o","base":"https://o.example","name":"Oh","on":true,"later":[1]}]""")), canonical(JSONArray(app.getString(Settings.ADD_ONS, null)!!)))
        assertEquals("Oh", on.settings.addOnNames.value["o"])
    }

    @Test fun unreadable_values_here_are_left_alone() = runBlocking<Unit> {
        synced()
        val sent = library()
        val long = "x".repeat(17 * 1024)
        set { putString(Settings.RADIO_FAVOURITES, "[{broken"); putString(Settings.NAME, long) }
        set(trims) { putInt(A, 1) }
        db.notes().put(SongNoteEntity(A, long, 1))
        restart()
        on.sync.apply(answer(sent, outsideValues + item("note", A, mapOf("text" to "n", "editedAt" to 2))), sent, pictures(ARTIST_LOGO))
        assertEquals("[{broken" to long, app.getString(Settings.RADIO_FAVOURITES, null) to app.getString(Settings.NAME, null))
        assertEquals(1 to long, trims.all[A] to db.backup().notes().single().text)
        // once it reads again, what never got in isn't reported as removed
        set { putString(Settings.RADIO_FAVOURITES, "[]"); remove(Settings.NAME) }; set(trims) { remove(A) }
        assertEquals(NOTHING, news())
    }

    private suspend fun copyOf(k: ItemKey) = db.useWriterConnection { c -> c.usePrepared("SELECT value FROM sync_copy WHERE kind = '${k.kind}' AND key = '${k.key}'") { if (it.step()) it.getText(0) else null } }

    @Test fun an_edit_that_cant_be_stored_keeps_the_old_copy() = runBlocking<Unit> {
        fun artist(k: String, name: String, url: String) = item("artist", k, mapOf("name" to name, "url" to url))
        fun station(k: String, url: String, name: String = "S") = item("station", k, mapOf("stationuuid" to k, "name" to name, "url_resolved" to url))
        for (crash in listOf(false, true)) {
            load(mapOf(artist("x", "X", "u"), station("s", "https://r.example")))
            synced()
            val sent = library()
            val news = mapOf(artist("x", "X", "a\tb"), artist("y", "Y", "a\nb"), item("addOn", "http://far.example", mapOf("name" to "Far", "base" to "http://far.example")),
                station("s", "ftp://r.example"), station("t", "https://r.example", name = " "))
            app.crash = crash
            assertEquals(crash, runCatching { on.sync.apply(answer(sent, sent.items + news), sent, emptyMap()) }.isFailure)
            app.crash = false
            restart(); on.sync.finishLeftovers()
            assertEquals(sent.items, library().items)
            assertEquals(NOTHING, news())
            for (k in news.keys) assertEquals("$k", sent.items[k], copyOf(k))
            // a star tap drops nothing that then looks removed
            on.radio.toggle(RadioStation("mine", "M", "https://m.example", null, "", "", "", 0))
            assertEquals(emptySet<ItemKey>(), changes().gone)
        }
    }

    @Test fun new_add_on_starts_off() = runBlocking<Unit> {
        set { putString(Settings.ADD_ONS, """[{"key":"one","base":"https://a.example","name":"One","on":true}]""") }
        restart(); synced()
        val sent = library()
        fun addOn(base: String) = item("addOn", base, mapOf("name" to "One", "base" to base))
        on.sync.apply(answer(sent, sent.items + addOn("https://b.example") + addOn("https://c.example") + addOn("http://far.example")), sent, emptyMap())
        assertEquals(listOf("one" to true, "one-2" to false, "one-3" to false), on.settings.addOns.value.map { it.key to it.on })
        assertEquals(listOf("monochrome", "addon-one", "addon-one-2", "addon-one-3"), on.settings.losslessOrder.value)
        assertEquals("a refused link isn't reported as removed", NOTHING, news())
    }

    private fun saved(id: String, at: Int) = SyncOp(key("saved", id), null, canonical(mapOf("savedAt" to at)))

    @Test fun saved_goes_to_the_waiting_list() = runBlocking<Unit> {
        songs(A, B); db.songs().markSaved(B, "/f/b", null, 1)
        on.waiting.add(listOf(C))
        on.sync.apply(reply(listOf(saved(A, 9), saved(B, 1), saved(C, 3), saved(D, 2))), library(), emptyMap())
        assertEquals("oldest first, like a restore", listOf(C, D, A), on.waiting.ids.value)
        assertEquals("the queue drops a song without a row", D, db.songs().get(D)!!.title)
    }

    @Test fun forgotten_download_is_not_offered_again() = runBlocking<Unit> {
        synced()
        val sent = library()
        on.sync.apply(answer(sent, mapOf(item("saved", A, mapOf("savedAt" to 9)))), sent, emptyMap())
        on.waiting.forget()
        restart(); on.sync.finishLeftovers()
        assertEquals(NOTHING, news())
        assertEquals(emptyList<String>(), on.waiting.ids.value)
    }

    @Test fun adding_while_downloading_loses_nothing() = runBlocking<Unit> {
        val done = (0 until 300).map { "done$it" }; val new = (0 until 300).map { "new$it" }
        songs(*done.toTypedArray())
        val started = CompletableDeferred<Unit>()
        val q = RestoreQueue(waitingPrefs, db.songs(), { started.complete(Unit); db.songs().markSaved(it.id, "/f", null, 1) }, { false })
        q.add(done)
        val run = launch(Dispatchers.IO) { q.run(wifiOnly = false) }
        started.await()
        launch(Dispatchers.IO) { new.forEach { q.add(listOf(it)); Thread.yield() } }.join()
        run.join()
        assertEquals(new, q.ids.value)
        assertEquals(new, waitingPrefs.getString("restore_pending", "")!!.lines())
    }

    // checks on what arrives

    @Test fun bad_reply_changes_nothing() = runBlocking<Unit> {
        covers; logos; artistLogos
        db.notes().put(SongNoteEntity(A, "mine", 1))
        fun refusedText(name: String, make: () -> SyncReply) {
            val e = runCatching(make).exceptionOrNull()
            assertTrue("$name: $e", e is BadReply)
            assertNull("may hold library content", e!!.cause)
        }
        val good = SyncOp(key("note", B), null, canonical(mapOf("text" to "n", "editedAt" to 1)))
        fun bad(kind: String, k: String, v: Any?) {
            val (at, value) = item(kind, k, v)
            refusedText("new $kind") { reply(listOf(good, SyncOp(at, null, value))) }
            refusedText("old $kind") { reply(listOf(good, SyncOp(at, value, null))) }
            refusedText("copy $kind") { reply(listOf(good), set = mapOf(at to value)) }
        }
        fun note(text: Any?, at: Any? = 1) = mapOf("text" to text, "editedAt" to at)
        fun list(name: Any? = "P", cover: Any? = null, tint: Any? = true) = mapOf("name" to name, "createdAt" to 1, "logoTint" to tint, "cover" to cover)
        bad("note", A, "text"); bad("note", A, note(5)); bad("note", A, note("n", "1")); bad("note", A, note("n", 1.5)); bad("note", A, note("n", null))
        for (id in listOf("../x", "a/b", "local:5", "", "x".repeat(16 * 1024 + 1))) {
            bad("note", id, note("n")); bad("member", "$UID/$id", mapOf("addedAt" to 1)); bad("order", UID, listOf(id))
            bad("listen", "1", mapOf("songId" to id, "secondsHeard" to 1, "skipped" to false)); bad("trim", id, "1,2")
        }
        bad("note", A, note("é".repeat(8 * 1024) + "x"))
        bad("profile", "user_name", "n".repeat(5 * 1024)); bad("profile", "user_bio", "n".repeat(5 * 1024)); bad("profile", "user_photo", "x"); bad("profile", "user_name", 1)
        bad("playlist", UID, list(name = null)); bad("playlist", UID, list(cover = "../x")); bad("playlist", UID, list(tint = 1))
        for (uid in listOf("new:3", "x", UID.dropLast(1), UID + "1", "A".repeat(32), "g".repeat(32))) {
            bad("playlist", uid, list()); bad("order", uid, emptyList<String>()); bad("member", "$uid/$A", mapOf("addedAt" to 1))
            refusedText("assign") { reply(listOf(good), assign = mapOf("new:3" to uid)) }
            refusedText("gone") { reply(listOf(good), gone = listOf(key("order", uid))) }
        }
        bad("member", UID, mapOf("addedAt" to 1))
        bad("play", A, mapOf("count" to -1, "lastPlayedAt" to 1)); bad("play", A, mapOf("count" to 3_000_000_000, "lastPlayedAt" to 1)); bad("history", A, mapOf("playedAt" to "1"))
        bad("listen", "x", mapOf("songId" to A, "secondsHeard" to 1, "skipped" to false)); bad("listen", "1", mapOf("songId" to A, "secondsHeard" to 1, "skipped" to 0))
        bad("cleared", "x", mapOf("id" to "a", "at" to 1)); bad("cleared", "listening", mapOf("at" to 1)); bad("saved", A, true); bad("notSuggested", A, false)
        bad("station", "s", mapOf("stationuuid" to "t")); bad("addOn", "https://a", mapOf("name" to "A", "base" to "https://b")); bad("artist", "x", mapOf("name" to "X"))
        bad("artistName", "x", mapOf("style" to "", "tint" to "1")); bad("lyricsShift", A, 1.5); bad("lyricsPick", A, 1); bad("trim", A, 5); bad("order", UID, listOf(5))
        bad("later", "x", 1)
        refusedText("unknown kind gone") { reply(listOf(good), gone = listOf(key("later", "x"))) }
        refusedText("gone") { reply(listOf(good), gone = listOf(key("note", "../x"))) }
        refusedText("assign") { reply(listOf(good), assign = mapOf("3" to UID)) }
        for (s in listOf(Song("../x", "t", "a", 1, null), Song("local:1", "t", "a", 1, null), Song(A, "x".repeat(16 * 1024 + 1), "a", 1, null))) refusedText("song") { reply(listOf(good), songs = listOf(s)) }
        fun read(seconds: Long) = reply(listOf(good), songs = listOf(Song(A, "t", "a", seconds, null))).songs.single().durationSec
        assertEquals(listOf(0L, 4_294_967_295, 0L), listOf(-5L, 4_294_967_295, 4_294_967_296).map(::read))
        fun whole(ops: String = "[]", want: String = "[]") = """{"syncId":"s","ops":$ops,"copy":{"set":[],"gone":[]},"assign":{},"songs":[],"want":$want}"""
        parseReply(whole())
        for (text in listOf("", "[]", "{", "{}", whole(ops = "[{}]"), whole(ops = "[1]"), whole(want = """["x"]"""), whole().replace("\"s\"", "5"), "[".repeat(200_000))) refusedText("text") { parseReply(text) }

        fun covered(b: ByteArray, field: String = "cover") = reply(listOf(good, SyncOp(key("playlist", UID), null, canonical(list() + (field to hash(b))))))
        val big = JPEG + ByteArray(5 * 1024 * 1024)
        refused(covered(big), pictures(big))
        refused(covered(JPEG), mapOf(hash(JPEG) to LOGO.toByteString()))
        refused(covered(LOGO), pictures(LOGO))
        refused(covered(JPEG, "nameLogo"), pictures(JPEG))
        refused(reply(listOf(good)), mapOf(hash(JPEG) to LOGO.toByteString()))
    }

    @Test fun text_is_kept_exactly() = runBlocking<Unit> {
        val text = "  \uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67  \n\t".repeat(300)
        val want = mapOf(item("note", A, mapOf("text" to text, "editedAt" to 1)), item("profile", "user_name", " a \n b "), item("trim", A, " x "))
        on.sync.apply(answer(library(), want), library(), emptyMap())
        assertEquals(want, library().items)
        assertEquals(text, db.backup().notes().single().text)
    }

    @Test fun a_value_with_no_place_in_the_lines_is_left_out() = runBlocking<Unit> {
        synced()
        val sent = library()
        fun artist(k: String, name: String) = item("artist", k, mapOf("name" to name, "url" to ""))
        on.sync.apply(answer(sent, mapOf(artist("a\tb", "A\tB"), item("artistName", "a\nb", mapOf("style" to "")), artist("other", "Name"), artist("ok", "Ok"))), sent, emptyMap())
        assertEquals(setOf(key("artist", "ok")), library().items.keys)
        assertEquals(NOTHING, news())
    }

    @Test fun an_artist_under_another_key_is_not_stored() = runBlocking<Unit> {
        fun artist(k: String, name: String) = item("artist", k, mapOf("name" to name, "url" to "u"))
        load(mapOf(artist("x", "X"))); synced()
        val sent = library()
        on.sync.apply(answer(sent, mapOf(artist("x", "Other"), artist("Y", "Y"), artist("z", "Z"))), sent, emptyMap())
        assertEquals(sent.items + artist("z", "Z"), library().items)
        assertEquals(NOTHING, news())
        assertEquals(sent.items[key("artist", "x")] to null, copyOf(key("artist", "x")) to copyOf(key("artist", "Y")))
    }

    @Test fun unknown_uid_creates_the_playlist() = runBlocking<Unit> {
        // deleted here before the sync and kept by the desktop: its old id may still be mapped
        val old = playlist(A); synced(); db.playlists().delete(old)
        val sent = library()
        val want = mapOf(item("playlist", UID, mapOf("name" to " Kept ", "createdAt" to 7, "logoTint" to false, "nameLogo" to hash(LOGO), "nameShow" to "own")), item("order", UID, listOf(B, A)), member(A, 1), member(B, 2))
        on.sync.apply(answer(sent, want), sent, pictures(LOGO))
        assertEquals(want, library().items)
        assertEquals(listOf(B, A), songsOf(playlistId()!!))
        assertEquals(NOTHING, news())
    }

    @Test fun playlists_come_before_their_songs() = runBlocking<Unit> {
        val want = mapOf(member(A, 1), member(B, 2), item("order", UID, listOf(B, A)), item("playlist", UID, mapOf("name" to "New", "createdAt" to 7, "logoTint" to true)))
        val r = answer(library(), want)
        assertEquals(listOf("member", "member", "order", "playlist"), r.ops.map { it.item.kind })
        on.sync.apply(r, library(), emptyMap())
        assertEquals(want, library().items)
    }

    @Test fun a_copy_in_another_key_order_is_no_edit() = runBlocking<Unit> {
        db.notes().put(SongNoteEntity(A, "n", 5)); synced()
        val set = """[{"value": {"text" : "n", "other": null, "editedAt": 5}, "key": "$A", "kind": "note"}]"""
        on.sync.apply(parseReply("""{"state":"apply","syncId":"s2","ops":[],"copy":{"gone":[{"kind":"note","key":"$A"}],"set":$set},"assign":{},"songs":[],"want":[]}"""), library(), emptyMap())
        assertEquals(NOTHING, news())
    }

    @Test fun the_ops_fill_in_the_copy() {
        fun op(key: String, new: String) = """{"kind":"trim","key":"$key","old":null,"new":$new}"""
        val r = parseReply("""{"state":"apply","syncId":"s2","ops":[${op(A, "\"1,2\"")},${op(B, "\"3,4\"")},${op(C, "\"5,6\"")},${op(D, "null")}],
            "copy":{"set":[{"kind":"trim","key":"$B","value":"7,8"}],"gone":[{"kind":"trim","key":"$C"}]},"assign":{},"songs":[],"want":[]}""")
        assertEquals(mapOf(item("trim", A, "1,2"), item("trim", B, "7,8")), r.copySet)
        assertEquals(setOf(key("trim", C)), r.copyGone)
    }

    @Test fun a_first_sync_ignores_old_leftovers() = runBlocking<Unit> {
        db.notes().put(SongNoteEntity(A, "n", 5)); playlist(A); dao.clearListening("a".repeat(32), 1)
        synced()
        dao.agreed("s1", mapOf(item("note", B, "old")), emptySet(), mapOf(UID to 1), emptyList())
        sql("UPDATE sync_state SET syncId = NULL")
        val c = changes()
        assertTrue(c.first)
        assertEquals(library().items to emptySet<ItemKey>(), c.set to c.gone)
        assertEquals(listOf(0L, 0L, 0L), listOf("sync_copy", "sync_playlists", "sync_local").map { count(it) })
        assertEquals("the marker stays", marker('a', 1).second, c.set[CLEARED])
    }

    @Test fun starting_over_keeps_an_unfinished_record() = runBlocking<Unit> {
        crashed()
        dao.startOver()
        on.sync.finishLeftovers()
        val c = changes()
        assertEquals(outsideValues - key("saved", A), c.set)
        assertEquals(true to emptySet<ItemKey>(), c.first to c.gone)
    }

    @Test fun no_picture_is_read_inside_the_transaction() = runBlocking<Unit> {
        val id = playlist()
        File(covers, "c.jpg").writeBytes(JPEG)
        db.playlists().setCover(id, "c.jpg")
        // what the transaction uses for its snapshot
        suspend fun cover() = JSONObject(dao.snapshot(on.outside).second.items[key("playlist", UID)]!!).getString("cover")
        assertEquals("?", cover())
        library()
        assertEquals(hash(JPEG), cover())
    }

    @Test fun a_song_without_details_is_accepted() = runBlocking<Unit> {
        songs(A)
        fun note(song: String) = SyncOp(key("note", song), null, canonical(mapOf("text" to "n", "editedAt" to 1)))
        on.sync.apply(reply(listOf(note(A), note(B))), library(), emptyMap())
        assertEquals("Title $A", db.songs().get(A)!!.title)
        assertEquals(Song(B, B, "", 0, null), db.songs().get(B)!!.toSong())
        assertEquals("a placeholder isn't sent", listOf(A), changes().songs.map { it.id })
        val better = listOf(Song(A, "Other", "Other", 1, null), Song(B, "Real", "One", 5, "https://t.example"))
        on.sync.apply(reply(emptyList(), songs = better), library(), emptyMap())
        assertEquals("Title $A" to better[1], db.songs().get(A)!!.title to db.songs().get(B)!!.toSong())
    }

    // pairing

    private val desktopKey = ByteArray(32) { 1 }
    private val phoneKey = ByteArray(32) { 2 }
    private val syncTables = listOf("sync_state", "sync_copy", "sync_playlists", "sync_local", "sync_todo", "sync_cleared")
    /** Paired, with a row in every sync table and a sync that a crash cut short. */
    private suspend fun pairedAndCut() {
        load(emptyMap())
        on.sync.pair(desktopKey, phoneKey, "my-pc", "192.168.1.20")
        playlist(A, "local:5"); dao.clearListening("a".repeat(32), 1)
        crashed(keep = true)
        for (t in syncTables) assertTrue("$t has no row", count(t) > 0)
    }
    private suspend fun unpaired() {
        for (t in syncTables) assertEquals(t, 0L, count(t))
        assertEquals("the leftovers were finished first", "Sam", app.getString(Settings.NAME, null))
        assertEquals("the library stays", 1L, count("playlists"))
        assertNull(on.sync.paired(phoneKey))
    }

    @Test fun restored_database_without_the_key_is_unpaired() = runBlocking<Unit> {
        for (now in listOf(null, ByteArray(32) { 3 })) {
            pairedAndCut()
            assertEquals(desktopKey.toByteString(), on.sync.paired(phoneKey)?.toByteString())
            assertTrue(count("sync_copy") > 0)
            assertNull(on.sync.paired(now))
            unpaired()
            sql("DELETE FROM playlists")
        }
    }

    @Test fun unpairing_forgets_every_sync_row() = runBlocking<Unit> {
        pairedAndCut()
        on.sync.unpair()
        unpaired()
    }

    @Test fun pairing_again_starts_from_nothing() = runBlocking<Unit> {
        pairedAndCut()
        on.sync.pair(ByteArray(32) { 9 }, phoneKey, "other", "10.0.0.5")
        for (t in syncTables) assertEquals(t, if (t == "sync_state") 1L else 0L, count(t))
        assertEquals(ByteArray(32) { 9 }.toByteString(), on.sync.paired(phoneKey)?.toByteString())
        assertEquals(1L, count("sync_state WHERE name = 'other' AND address = '10.0.0.5' AND syncId IS NULL"))
        assertTrue(changes().first)
    }

    @Test fun a_phone_never_paired_keeps_its_clear() = runBlocking<Unit> {
        dao.clearListening("a".repeat(32), 1)
        assertNull(on.sync.paired(null)); assertNull(on.sync.paired(phoneKey))
        on.sync.pair(desktopKey, phoneKey, "my-pc", "10.0.0.5")
        assertEquals(1L, count("sync_cleared"))
    }
}
