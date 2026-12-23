package com.spotifry.music.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkRequest
import android.os.Looper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.spotifry.music.data.BackupFile
import com.spotifry.music.data.Backups
import com.spotifry.music.data.BadgeSeen
import com.spotifry.music.data.Prefs
import com.spotifry.music.data.RadioFavourites
import com.spotifry.music.data.RestoreQueue
import com.spotifry.music.data.Settings
import com.spotifry.music.data.asPrefs
import com.spotifry.music.data.db.AppDatabase
import com.spotifry.music.data.db.ListenEntity
import com.spotifry.music.data.db.toEntity
import com.spotifry.music.data.source.Song
import com.spotifry.music.data.sync.PairCode
import com.spotifry.music.data.sync.SyncKey
import com.spotifry.music.data.sync.SyncOutside
import com.spotifry.music.data.sync.pairDigits
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowConnectivityManager
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.logging.Level
import java.util.logging.Logger
import javax.net.SocketFactory

private const val HOST = "127.0.0.1"
private const val SAME = """{"state":"same"}"""
private const val WAITING = """{"state":"waiting"}"""
private const val RESTART = """{"state":"restart"}"""
private fun ask(token: String) = """{"state":"ask","token":"$token","songs":61,"playlists":0,"notes":0}"""
private val UID = "1".repeat(32)
private val COVER = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2)
private val OWN_COVER = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 3, 4)
private fun hash(b: ByteArray) = b.toByteString().sha256().hex()

private fun op(kind: String, key: String, new: String?, old: String? = null) = """{"kind":"$kind","key":"$key","old":$old,"new":$new}"""
/** The desktop's plan: [ops], and a copy that holds what they bring. */
private fun plan(vararg ops: String, want: List<String> = emptyList(), assign: String = "{}", id: String = "s2"): String {
    val parsed = ops.map(::JSONObject)
    val set = parsed.filter { !it.isNull("new") }.joinToString { """{"kind":"${it["kind"]}","key":"${it["key"]}","value":${JSONObject.wrap(it["new"]).let { v -> if (v is String) JSONObject.quote(v) else "$v" }}}""" }
    val gone = parsed.filter { it.isNull("new") }.joinToString { """{"kind":"${it["kind"]}","key":"${it["key"]}"}""" }
    return """{"state":"apply","syncId":"$id","ops":[${ops.joinToString()}],"copy":{"set":[$set],"gone":[$gone]},"assign":$assign,"songs":[],"want":[${want.joinToString { "\"$it\"" }}]}"""
}
private fun playlist(name: String, cover: String? = null) = """{"name":"$name","createdAt":1,"logoTint":true${cover?.let { ""","cover":"$it"""" }.orEmpty()}}"""

/** Android refuses to tell about the network, for example to an app that asked too often. */
@Implements(ConnectivityManager::class)
class RefusingConnectivity : ShadowConnectivityManager() {
    @Implementation override fun registerNetworkCallback(request: NetworkRequest?, callback: ConnectivityManager.NetworkCallback?) { throw refusal }
    /** What Android does for a callback it doesn't know. */
    @Implementation override fun unregisterNetworkCallback(callback: ConnectivityManager.NetworkCallback?) { throw IllegalArgumentException("not registered") }
    companion object { var refusal: RuntimeException = SecurityException() }
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SyncRunnerTest {
    @get:Rule val tmp = TemporaryFolder()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val time = TestCoroutineScheduler()
    private val screen = CoroutineScope(SupervisorJob() + StandardTestDispatcher(time))
    private val phones = ArrayList<Phone>()
    private val desktops = ArrayList<Desktop>()
    private val phoneCert = HeldCertificate.Builder().ecdsa256().build()
    private val phoneKey = SyncKey(phoneCert.certificate, phoneCert.keyPair.private)
    private val log = Logger.getLogger(MockWebServer::class.java.name)
    private val logLevel = log.level

    @Before fun start() { log.level = Level.OFF; Dispatchers.setMain(UnconfinedTestDispatcher(time)) }
    @After fun stop() {
        val jobs = listOf(screen.coroutineContext[Job]!!) + phones.map { it.background.coroutineContext[Job]!! }
        jobs.forEach { it.cancel() }
        until("all work stopped") { jobs.all { it.isCompleted } }
        phones.forEach { it.db.close() }
        desktops.forEach { it.server.shutdown() }
        Dispatchers.resetMain()
        log.level = logLevel
    }

    /** Network and database work in real time; only the runner's waits use [time]. */
    private fun settle() { time.runCurrent(); shadowOf(Looper.getMainLooper()).idle() }
    private fun until(what: String, ok: () -> Boolean) {
        val end = System.nanoTime() + 20_000_000_000
        while (true) {
            settle()
            if (ok()) return
            if (System.nanoTime() > end) throw AssertionError("never: $what; ${phones.map { it.runner.view.value.status }} ${desktops.map { it.log }}")
            Thread.sleep(5)
        }
    }
    /** Long enough for anything that wrongly started to show. */
    private fun quiet() = repeat(60) { settle(); Thread.sleep(5) }
    private fun pass(ms: Long) { quiet(); time.advanceTimeBy(ms); quiet() }

    private inner class Desktop {
        val cert = HeldCertificate.Builder().ecdsa256().build()
        val id = cert.certificate.publicKey.encoded.toByteString().sha256().toByteArray()
        val log = CopyOnWriteArrayList<String>()
        val asked = CopyOnWriteArrayList<JSONObject>()
        val got = CopyOnWriteArrayList<String>()
        val pictures = HashMap<String, ByteArray>()
        @Volatile var changed = false
        /** Closes every connection before TLS. */
        @Volatile var closed = false
        @Volatile var plan: (JSONObject) -> String = { SAME }
        /** Answers in place of the usual one, by "METHOD path". */
        @Volatile var instead: (String) -> MockResponse? = { null }
        val syncs get() = asked.size
        val server = MockWebServer().apply {
            val tls = HandshakeCertificates.Builder().heldCertificate(cert).addTrustedCertificate(phoneCert.certificate).build()
            useHttps(tls.sslSocketFactory(), false)
            requireClientAuth()
            dispatcher = object : Dispatcher() {
                // no path: a connection it only counts, closed before TLS
                override fun dispatch(request: RecordedRequest) = if (request.path == null) MockResponse() else answer(request)
                override fun peek() = MockResponse().setSocketPolicy(if (closed) SocketPolicy.DISCONNECT_AT_START else SocketPolicy.KEEP_OPEN)
            }
            start(InetAddress.getByName(HOST), 0)
        }
        init { desktops += this }

        private fun answer(r: RecordedRequest): MockResponse {
            val what = "${r.method} ${r.path!!.removePrefix("/v1/")}"
            log += what
            if (what == "POST sync") asked += JSONObject(r.body.clone().readUtf8())
            instead(what)?.let { return it }
            fun ok(text: String) = MockResponse().setBody(text)
            return when {
                what == "GET hello" -> ok("""{"v":1,"syncId":"s1","changed":$changed}""")
                what == "POST sync" -> ok(plan(asked.last()))
                what == "POST done" -> ok("")
                what == "POST pair" -> ok("""{"name":"my-pc"}""")
                what.startsWith("PUT") -> { got += what.substringAfter("picture/"); ok("") }
                what.startsWith("GET picture/") -> pictures[what.substringAfter("picture/")]?.let { MockResponse().setBody(Buffer().write(it)) } ?: MockResponse().setResponseCode(404)
                else -> MockResponse().setResponseCode(404)
            }
        }
    }

    private inner class Keys(@Volatile var key: SyncKey?) : PhoneKey {
        @Volatile var broken = false
        override fun get(): SyncKey? { check(!broken) { "keystore" }; return key }
        override fun create() = phoneKey.also { key = it }
        override fun delete() { key = null }
    }

    private inner class Phone(val desktop: Desktop, paired: Boolean = true, network: Flow<Wifi?>? = null) {
        private val n = phones.size
        val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).addCallback(AppDatabase.ADD_SYNC_TABLES).build()
        val app = context.getSharedPreferences("app$n", 0)
        val trims = context.getSharedPreferences("trims$n", 0)
        /** The step that runs out of memory. */
        @Volatile var short: String? = null
        private fun need(step: String) { if (short == step) throw OutOfMemoryError() }
        val covers: File = object : File(tmp.newFolder("covers$n").path) {
            override fun listFiles(): Array<File>? { need("finding pictures"); return super.listFiles() }
            override fun mkdirs(): Boolean { if (list()!!.isNotEmpty()) need("saving the second picture"); return super.mkdirs() }
        }
        private val stored = trims.asPrefs()
        val outside = SyncOutside(app.asPrefs(), object : Prefs by stored { override val all get() = need("reading").let { stored.all } }, covers, tmp.newFolder("logos$n"), tmp.newFolder("artists$n"))
        val settings = Settings(app)
        val waiting = RestoreQueue(context.getSharedPreferences("waiting$n", 0), db.songs(), {}, { false })
        val lock = Mutex()
        val wifi = MutableStateFlow<Wifi?>(Wifi(SocketFactory.getDefault()) {})
        val keys = Keys(phoneKey.takeIf { paired })
        @Volatile var found: List<String> = emptyList()
        val runner = SyncRunner(db, outside, waiting, settings, RadioFavourites(app.asPrefs()), app, trims, lock, network ?: wifi, keys, { "Pixel 8" }, background, { 77L }, desktop.server.port) { found }
        val status get() = runner.view.value.status
        private var job: Job? = null

        init {
            phones += this
            if (paired) runBlocking { db.sync().putPair(desktop.id.toByteString().hex(), phoneKey.id.toByteString().hex(), "my-pc", HOST) }
        }
        fun open() { job = screen.launch { runner.whileOnScreen() } }
        fun leave() { val j = job!!; j.cancel(); until("the screen's work stopped") { j.isCompleted } }
        /** On screen, with the first sync done. */
        fun settled() = apply { open(); until("first sync") { desktop.syncs == 1 && status == SyncStatus.Idle }; quiet() }
        fun playlists() = runBlocking { db.backup().playlists() }
        fun row() = runBlocking { db.sync().pair() }
        fun library() = runBlocking { db.sync().library(outside).items.map { (k, v) -> "$k $v" }.toSet() }
        fun count(table: String) = db.openHelper.writableDatabase.query("SELECT COUNT(*) FROM $table").use { it.moveToFirst(); it.getInt(0) }
    }
    private fun Desktop.kinds(at: Int) = asked[at].getJSONArray("set").let { a -> List(a.length()) { a.getJSONObject(it).getString("kind") + " " + a.getJSONObject(it).getString("key") } }
    private fun failing(code: Int) = MockResponse().setResponseCode(code)

    @Test fun leftovers_finish_before_anything_is_sent() {
        val d = Desktop(); val p = Phone(d)
        p.db.openHelper.writableDatabase.execSQL("INSERT INTO sync_todo (body) VALUES (?)", arrayOf("""{"kind":"profile","key":"user_name","new":"\"Left over\""}"""))
        var atHello: String? = null
        d.instead = { if (it == "GET hello" && atHello == null) atHello = p.app.getString(Settings.NAME, ""); null }
        p.settled()
        assertEquals("Left over", atHello)
        assertEquals(0, p.count("sync_todo"))
        assertEquals(listOf("profile user_name"), d.kinds(0))
    }

    @Test fun cut_at_each_step() {
        val want = hash(OWN_COVER)
        fun run(cut: Int?): Set<String> {
            val d = Desktop(); val p = Phone(d)
            d.pictures[hash(COVER)] = COVER
            File(p.covers, "own.jpg").writeBytes(OWN_COVER)
            runBlocking { val id = p.db.playlists().create("Mine"); p.db.playlists().setCover(id, "own.jpg"); p.db.openHelper.writableDatabase.execSQL("UPDATE playlists SET createdAt = 5") }
            val mine = playlist("Mine", want).replace("\"createdAt\":1", "\"createdAt\":5")
            d.plan = {
                if (it.optString("syncId") == "s2") SAME
                else plan(op("playlist", UID, playlist("Theirs", hash(COVER))), op("play", "a", """{"count":3,"lastPlayedAt":9}"""), op("trim", "a", "\"1,2\""), want = listOf(want), assign = """{"new:1":"${"2".repeat(32)}"}""")
                    .replace("\"copy\":{\"set\":[", "\"copy\":{\"set\":[{\"kind\":\"playlist\",\"key\":\"${"2".repeat(32)}\",\"value\":$mine},{\"kind\":\"order\",\"key\":\"${"2".repeat(32)}\",\"value\":[]},")
            }
            var steps = 0
            d.instead = { if (steps++ == cut) MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) else null }
            p.open()
            if (cut != null) {
                until("the cut") { p.status == if (cut == 0) SyncStatus.CantConnect else SyncStatus.NotFinished }
                assertEquals(cut + 1, d.log.size)
                p.runner.syncNow()
            }
            until("done, cut $cut") { p.status == SyncStatus.Idle && p.row()?.lastAt == 77L }
            assertEquals("cut $cut", listOf("Mine", "Theirs"), p.playlists().map { it.name })
            assertEquals("cut $cut", listOf(want), d.got.distinct())
            assertEquals("cut $cut", "s2", p.row()!!.syncId)
            return p.library()
        }
        val whole = run(null)
        assertEquals(listOf("GET hello", "POST sync", "GET picture/${hash(COVER)}", "PUT picture/$want", "POST done"), desktops.single().log.toList())
        for (cut in 0..4) assertEquals("cut $cut", whole, run(cut))
    }

    @Test fun restart_drops_the_copy_and_sends_everything() {
        val d = Desktop(); val p = Phone(d)
        val id = runBlocking { p.db.playlists().create("Mine") }
        d.plan = { plan(assign = """{"new:$id":"$UID"}""") }
        p.settled()
        assertEquals(1, p.count("sync_playlists"))
        d.plan = { if (it.isNull("syncId")) SAME else RESTART }
        p.runner.syncNow()
        until("sent again") { d.syncs == 3 && p.status == SyncStatus.Idle }
        assertEquals("s2", d.asked[1].getString("syncId"))
        assertTrue(d.asked[2].isNull("syncId"))
        assertEquals(setOf("playlist new:$id", "order new:$id"), d.kinds(2).toSet())
        assertEquals(listOf("Mine"), p.playlists().map { it.name })
        // a desktop that never stops asking
        d.plan = { RESTART }
        p.runner.syncNow()
        until("it gives up") { p.status == SyncStatus.NotFinished }
        assertEquals(5, d.syncs)
    }

    @Test fun same_saves_the_local_songs_as_they_were_read() {
        val d = Desktop(); val p = Phone(d)
        val id = runBlocking { p.db.playlists().create("Mine") }
        d.plan = { plan(assign = """{"new:$id":"$UID"}""") }
        p.settled()
        runBlocking { p.db.playlists().addSong(id, "local:1") }
        d.plan = { if (d.syncs == 2) runBlocking { p.db.playlists().addSong(id, "local:2") }; SAME } // one more while it is asked
        repeat(3) { i ->
            p.runner.syncNow()
            until("sync ${i + 2}") { d.syncs == i + 2 && p.status == SyncStatus.Idle }
        }
        assertEquals(listOf(1, 1, 0), (1..3).map { d.asked[it].getJSONArray("keep").length() })
    }

    @Test fun a_picture_the_desktop_lacks_is_skipped() {
        val answer = plan(op("note", "a", """{"text":"hi","editedAt":1}"""), op("playlist", UID, playlist("Theirs", hash(COVER))))
        val d = Desktop(); val p = Phone(d)
        d.plan = { answer }
        p.settled()
        assertEquals("Theirs" to null, p.playlists().single().let { it.name to it.cover })
        assertTrue("POST done" in d.log)
        for (code in listOf(500, 403)) {
            val other = Desktop(); val q = Phone(other)
            other.plan = { answer }
            other.instead = { if (it.startsWith("GET picture")) failing(code) else null }
            q.open()
            until("failed") { q.status == SyncStatus.NotFinished }
            assertEquals(emptySet<String>(), q.library())
            assertFalse("POST done" in other.log)
        }
    }

    @Test fun a_picture_only_named_by_old_and_new_alike_is_fetched() {
        val d = Desktop(); val p = Phone(d)
        d.pictures[hash(COVER)] = COVER
        d.plan = { plan(op("playlist", UID, playlist("Mine", hash(COVER)), old = playlist("Mine", hash(COVER)))) }
        p.settled()
        assertTrue("GET picture/${hash(COVER)}" in d.log)
        // here already: not fetched again
        File(p.covers, "x.jpg").writeBytes(COVER)
        d.log.clear()
        p.runner.syncNow()
        until("again") { "POST done" in d.log }
        assertFalse(d.log.any { it.startsWith("GET picture") })
    }

    @Test fun wanted_pictures_go_up_before_done() {
        val answer = plan(want = listOf(hash(COVER), "f".repeat(64), hash(OWN_COVER)))
        val d = Desktop(); val p = Phone(d)
        fun fill(p: Phone) { File(p.covers, "a.jpg").writeBytes(COVER); File(p.covers, "b.jpg").writeBytes(OWN_COVER) }
        fill(p)
        d.plan = { answer }
        p.settled()
        assertEquals(listOf("GET hello", "POST sync", "PUT picture/${hash(COVER)}", "PUT picture/${hash(OWN_COVER)}", "POST done"), d.log.toList())
        val other = Desktop(); val q = Phone(other)
        fill(q)
        other.plan = { answer }
        other.instead = { if (it.startsWith("PUT")) failing(404) else null }
        q.open()
        until("failed") { q.status == SyncStatus.NotFinished }
        assertEquals(3, other.log.size)
    }

    @Test fun question_waits_and_sends_the_answer() {
        for (remove in listOf(true, false)) {
            val d = Desktop(); val p = Phone(d)
            runBlocking { p.db.playlists().create("Mine") }
            d.plan = { if (it.has("answer")) plan(op("note", "a", """{"text":"hi","editedAt":1}""")) else ask("t1") }
            p.open()
            until("the question") { p.runner.view.value.asking != null }
            assertEquals(61, p.runner.view.value.asking!!.songs)
            val before = p.library()
            pass(3_600_000)
            assertEquals(before, p.library())
            assertEquals(1, d.syncs)
            // made after the question: the read sent with the answer has it, and only that one may be compared with
            runBlocking { p.db.playlists().create("Later") }
            p.runner.answer("t1", remove)
            assertNull(p.runner.view.value.asking)
            until("answered") { "POST done" in d.log && p.status == SyncStatus.Idle }
            assertEquals("""{"token":"t1","remove":$remove}""".let(::JSONObject).toString(), d.asked[1].getJSONObject("answer").toString())
            assertEquals(2, d.kinds(1).count { it.startsWith("playlist") })
            assertEquals(1, runBlocking { p.db.backup().notes() }.size)
            p.leave()
        }
    }

    @Test fun a_second_question_is_asked_again() {
        val d = Desktop(); val p = Phone(d)
        d.plan = { ask("t${d.syncs}") }
        p.open()
        until("the question") { p.runner.view.value.asking?.token == "t1" }
        p.runner.answer("t1", true)
        until("asked again") { p.runner.view.value.asking?.token == "t2" }
        p.runner.syncNow()
        until("third") { p.runner.view.value.asking?.token == "t3" }
        assertEquals(listOf(false, true, false), d.asked.map { it.has("answer") })
    }

    @Test fun an_answer_that_did_not_arrive_is_sent_again() {
        val d = Desktop(); val p = Phone(d)
        d.plan = { if (it.has("answer")) SAME else ask("t1") }
        p.open()
        until("the question") { p.runner.view.value.asking != null }
        d.instead = { if (it == "GET hello") failing(500) else null }
        p.runner.answer("t1", true)
        until("failed") { p.status == SyncStatus.CantConnect }
        d.instead = { null }
        pass(60_000)
        until("sent") { d.syncs == 2 && p.status == SyncStatus.Idle }
        assertTrue(d.asked[1].getJSONObject("answer").getBoolean("remove"))
    }

    @Test fun an_answer_to_another_question_does_nothing() {
        val d = Desktop(); val p = Phone(d)
        d.plan = { if (it.has("answer")) SAME else ask("t${d.syncs}") }
        p.open()
        until("the question") { p.runner.view.value.asking?.token == "t1" }
        p.runner.syncNow()
        until("another") { p.runner.view.value.asking?.token == "t2" }
        p.runner.answer("t1", true)
        assertEquals("t2", p.runner.view.value.asking?.token)
        pass(3_600_000)
        assertEquals(2, d.syncs)
        p.runner.answer("t2", false)
        until("answered") { d.syncs == 3 && p.status == SyncStatus.Idle }
        p.runner.answer("t2", true) // no question now
        pass(1_000)
        assertEquals(listOf("t2"), d.asked.mapNotNull { it.optJSONObject("answer")?.getString("token") })
        assertFalse(d.asked[2].getJSONObject("answer").getBoolean("remove"))
    }

    /** Answers the first question while the next request is on its way, which then gets [reply]. */
    private fun answeredLate(reply: String, after: String): Pair<Desktop, Phone> {
        val d = Desktop(); val p = Phone(d)
        d.plan = { ask("t1") }
        p.open()
        until("the question") { p.runner.view.value.asking != null }
        val answered = CountDownLatch(1)
        d.plan = { if (d.syncs == 2) { answered.await(20, TimeUnit.SECONDS); reply } else after }
        p.runner.syncNow()
        until("on its way") { d.syncs == 2 }
        p.runner.answer("t1", true)
        answered.countDown()
        until("the one after") { d.syncs == 3 && p.status == SyncStatus.Idle }
        assertFalse(d.asked[1].has("answer"))
        return d to p
    }

    @Test fun an_answer_during_a_request_goes_with_the_next() {
        val (d, p) = answeredLate(ask("t1"), after = SAME)
        assertEquals("t1", d.asked[2].getJSONObject("answer").getString("token"))
        assertNull(p.runner.view.value.asking)
    }

    @Test fun a_late_answer_is_not_used_for_a_new_question() {
        val (d, p) = answeredLate(ask("t2"), after = ask("t2"))
        assertFalse(d.asked[2].has("answer"))
        assertEquals("t2", p.runner.view.value.asking!!.token)
    }

    @Test fun nothing_is_applied_while_reordering() {
        val d = Desktop(); val p = Phone(d)
        d.plan = { plan(op("note", "a", """{"text":"hi","editedAt":1}""")) }
        val held = p.runner.hold(); val other = p.runner.hold()
        p.open()
        until("the plan") { d.syncs == 1 }
        held.close(); held.close()
        quiet()
        assertEquals(emptySet<String>(), p.library())
        assertFalse("POST done" in d.log)
        other.close()
        until("applied") { "POST done" in d.log && p.status == SyncStatus.Idle }
        assertEquals(1, p.library().size)
        assertEquals(1, d.syncs)
    }

    @Test fun changes_in_a_row_make_one_sync() {
        val d = Desktop(); val p = Phone(d).settled()
        d.plan = { plan(assign = """{"new:1":"$UID"}""", id = "s3") }
        runBlocking { p.db.playlists().create("One") }
        pass(4_000)
        p.trims.edit().putString("a", "1,2").commit()
        pass(4_000)
        p.settings.setName("Ali")
        pass(4_900)
        assertEquals(1, d.syncs)
        pass(200)
        until("one sync") { d.syncs == 2 && p.status == SyncStatus.Idle }
        assertEquals(setOf("playlist new:1", "order new:1", "trim a", "profile user_name"), d.kinds(1).toSet())
        // nothing here syncs
        p.app.edit().putString("theme", "dark").putInt("pitch", 2).commit()
        val before = d.log.size
        pass(10_000)
        assertEquals(before, d.log.size)
        assertEquals(2, d.syncs)
    }

    @Test fun a_playing_song_waits_for_the_light_check() {
        val d = Desktop(); val p = Phone(d).settled()
        runBlocking { p.db.listens().insert(ListenEntity(1, "a", 1)) }
        repeat(5) { pass(10_000); runBlocking { p.db.listens().update(1, 10 * it, false) } }
        assertEquals(1, d.syncs)
        assertEquals(1, d.log.count { it == "GET hello" })
        pass(10_100)
        until("sent") { d.syncs == 2 }
        assertEquals(listOf("listen 1"), d.kinds(1))
    }

    @Test fun light_check_every_minute() {
        val d = Desktop(); val p = Phone(d).settled()
        pass(59_000)
        assertEquals(1, d.log.count { it == "GET hello" })
        pass(1_100)
        until("checked") { d.log.count { it == "GET hello" } == 2 }
        assertEquals(1, d.syncs)
        quiet()
        d.changed = true
        pass(60_100)
        until("news") { d.syncs == 2 && p.status == SyncStatus.Idle }
    }

    @Test fun waits_longer_after_each_failure() {
        val d = Desktop(); val p = Phone(d)
        d.instead = { failing(500) }
        p.open()
        until("failed") { p.status == SyncStatus.CantConnect }
        var tries = 1
        for (minutes in listOf(1L, 2L, 5L, 10L, 10L)) {
            pass(minutes * 60_000 - 1_000)
            assertEquals(tries, d.log.size)
            pass(1_100)
            until("try ${++tries}") { d.log.size == tries && p.status == SyncStatus.CantConnect }
        }
        p.runner.syncNow()
        until("at once") { d.log.size == tries + 1 && p.status == SyncStatus.CantConnect }
        d.instead = { null }
        p.runner.syncNow()
        until("works") { p.status == SyncStatus.Idle }
        d.instead = { failing(500) }
        p.runner.syncNow()
        until("failed") { p.status == SyncStatus.CantConnect }
        val before = d.log.size
        pass(60_100)
        until("from the start again") { d.log.size == before + 1 }
    }

    @Test fun running_out_of_memory_is_a_failure_like_another() {
        for (step in listOf("reading", "finding pictures", "saving the second picture")) {
            val d = Desktop(); val p = Phone(d)
            d.pictures[hash(COVER)] = COVER
            d.pictures[hash(OWN_COVER)] = OWN_COVER
            d.plan = { plan(op("playlist", UID, playlist("One", hash(COVER))), op("playlist", "2".repeat(32), playlist("Two", hash(OWN_COVER)))) }
            p.short = step
            p.open()
            until("failed at $step") { p.status == SyncStatus.NotFinished }
            assertFalse(step, p.lock.isLocked)
            assertEquals(step, emptyList<String>(), p.playlists().map { it.name })
            assertEquals(step, emptyList<String>(), p.covers.list()!!.toList())
            p.short = null
            pass(60_100)
            until("synced after $step") { p.status == SyncStatus.Idle && "POST done" in d.log }
            assertEquals(step, setOf("One", "Two"), p.playlists().map { it.name }.toSet())
            assertEquals(step, 2, p.covers.list()!!.size)
        }
    }

    @Test fun a_desktop_that_asks_its_user_is_tried_at_the_next_check() {
        val d = Desktop(); val p = Phone(d)
        d.plan = { WAITING }
        p.open()
        until("waiting") { p.status == SyncStatus.WaitingForDesktop }
        pass(59_000)
        assertEquals(1, d.syncs)
        d.plan = { SAME }
        pass(1_100)
        until("synced") { d.syncs == 2 && p.status == SyncStatus.Idle }
    }

    @Test fun stops_when_the_app_leaves_the_screen() {
        val d = Desktop(); val p = Phone(d).settled()
        p.leave()
        runBlocking { p.db.playlists().create("One") }
        p.runner.syncNow()
        pass(3_600_000)
        assertEquals(2, d.log.size)
        p.open()
        until("open again") { d.syncs == 2 }
        until("idle") { p.status == SyncStatus.Idle }
        // in the middle of a sync
        val reached = CountDownLatch(1)
        d.plan = { plan(op("note", "a", """{"text":"hi","editedAt":1}""")) }
        d.instead = { if (it == "POST sync") { reached.countDown(); MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE) } else null }
        p.runner.syncNow()
        until("sent") { reached.count == 0L }
        p.leave()
        assertFalse(p.lock.isLocked)
        assertEquals(0, p.count("song_notes"))
    }

    @Test fun leaving_during_the_apply_finishes_it() {
        // the part outside the database waits for the main thread, so the apply can be caught halfway
        Dispatchers.setMain(StandardTestDispatcher(time))
        val d = Desktop(); val p = Phone(d)
        d.plan = { plan(op("artist", "x", """{"name":"X","url":"u"}"""), op("note", "a", """{"text":"hi","editedAt":1}""")) }
        val job = screen.launch { p.runner.whileOnScreen() }
        time.runCurrent()
        val end = System.nanoTime() + 20_000_000_000
        while (p.count("sync_todo") == 0 && System.nanoTime() < end) Thread.sleep(5)
        assertEquals(1, p.count("sync_todo"))
        job.cancel()
        assertFalse(job.isCompleted)
        assertTrue(p.lock.isLocked)
        until("left") { job.isCompleted }
        assertFalse(p.lock.isLocked)
        assertEquals(0, p.count("sync_todo"))
        assertEquals(listOf("X"), p.settings.artists.value.map { it.name })
        assertEquals(1, p.count("song_notes"))
        assertEquals(BadgeSeen.ALL, p.settings.badgesSeen.value)
        assertFalse("POST done" in d.log)
        d.plan = { SAME }
        p.open()
        until("the next sync") { d.syncs == 2 && p.status == SyncStatus.Idle }
        assertEquals("s2", d.asked[1].getString("syncId"))
        assertEquals(emptyList<String>(), d.kinds(1))
    }

    @Test fun applying_does_not_start_another_sync() {
        val d = Desktop(); val p = Phone(d)
        d.pictures[hash(COVER)] = COVER
        d.plan = {
            plan(op("artist", "x", """{"name":"X","url":"u"}"""), op("member", "$UID/a", """{"addedAt":5}"""), op("order", UID, """["a"]"""), op("play", "a", """{"count":3,"lastPlayedAt":9}"""),
                op("playlist", UID, playlist("P", hash(COVER))), op("profile", "user_name", "\"Ali\""), op("trim", "a", "\"1,2\""))
        }
        p.settled()
        pass(5_100)
        assertEquals(2, d.log.count { it == "GET hello" }) // the applying was noticed, compared, and nothing found
        pass(120_000)
        assertEquals(1, d.syncs)
    }

    @Test fun an_edit_during_a_sync_starts_the_next_one() {
        val d = Desktop(); val p = Phone(d)
        d.plan = { plan(op("note", "a", """{"text":"hi","editedAt":1}""")) }
        val held = p.runner.hold()
        p.open()
        until("the plan") { d.syncs == 1 }
        runBlocking { p.db.playlists().create("Meanwhile") }
        pass(6_000)
        held.close()
        d.plan = { SAME }
        until("sent") { d.syncs == 2 }
        assertEquals(setOf("playlist new:1", "order new:1"), d.kinds(1).toSet())
    }

    @Test fun an_edit_while_the_plan_waits_is_kept() {
        val d = Desktop(); val p = Phone(d)
        val id = runBlocking { p.db.playlists().create("Mine") }
        d.plan = { plan(assign = """{"new:$id":"$UID"}""") }
        p.settled()
        d.log.clear()
        d.plan = { plan(op("playlist", UID, null, old = playlist("Mine"))) }
        val held = p.runner.hold()
        p.runner.syncNow()
        until("the plan") { d.syncs == 2 }
        quiet()
        runBlocking { p.db.playlists().rename(id, "Renamed") }
        held.close()
        until("done") { "POST done" in d.log }
        assertEquals(listOf("Renamed"), p.playlists().map { it.name })
    }

    @Test fun a_restore_and_a_sync_never_overlap() {
        val d = Desktop(); val p = Phone(d)
        val backups = Backups(p.db.backup(), p.app, p.trims, p.waiting, "1", lock = p.lock)
        val file = BackupFile("1", 1, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), mapOf(Settings.NAME to "Restored"), emptyMap())
        d.plan = { plan() }
        val held = p.runner.hold()
        p.open()
        until("the plan") { d.syncs == 1 }
        val restore = p.background.async { backups.restore(file) }
        quiet()
        assertFalse(restore.isCompleted)
        assertNull(p.app.getString(Settings.NAME, null))
        held.close()
        until("restored") { restore.isCompleted }
        assertEquals("Restored", p.app.getString(Settings.NAME, null))
        until("idle") { p.status == SyncStatus.Idle }
        quiet()
        // and the other way round: whoever has the lock keeps a sync from starting
        runBlocking { p.lock.lock() }
        val before = d.log.size
        p.runner.syncNow()
        quiet()
        assertEquals(before, d.log.size)
        p.lock.unlock()
        until("goes on") { d.log.size > before }
    }

    @Test fun first_sync_marks_badges_seen() {
        val d = Desktop(); val p = Phone(d)
        d.plan = { plan(op("listen", "5", """{"songId":"a","secondsHeard":40,"skipped":false}""")) }
        p.settled()
        assertEquals(BadgeSeen.ALL, p.settings.badgesSeen.value)
        p.settings.setBadgesSeen("FIRST_NOTE")
        d.plan = { plan(id = "s3") }
        p.runner.syncNow()
        until("second") { p.row()?.syncId == "s3" }
        quiet()
        assertEquals("FIRST_NOTE", p.settings.badgesSeen.value)
    }

    @Test fun new_add_ons_are_shown_until_they_are_on() {
        val d = Desktop(); val p = Phone(d)
        val link = "https://example.com/a"
        d.plan = { plan(op("addOn", link, """{"name":"Extra","base":"$link"}""")) }
        p.settled()
        assertEquals(listOf("Extra"), p.runner.view.value.newAddOns)
        p.settings.setAddOn(p.settings.addOns.value.single().copy(on = true))
        until("gone from the list") { p.runner.view.value.newAddOns.isEmpty() }
    }

    @Test fun no_wifi_means_no_attempt() {
        val d = Desktop(); val p = Phone(d)
        val wifi = p.wifi.value
        p.wifi.value = null
        p.open()
        pass(3_100)
        until("no wifi") { p.status == SyncStatus.NoWifi }
        assertEquals("my-pc", p.runner.view.value.desktop)
        p.runner.syncNow()
        pass(3_600_000)
        assertEquals(0, d.log.size)
        p.wifi.value = wifi
        until("synced") { p.status == SyncStatus.Idle && d.syncs == 1 }
    }

    @Config(shadows = [RefusingConnectivity::class])
    @Test fun a_refused_network_callback_counts_as_no_wifi() {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        for (refusal in listOf(SecurityException(), RuntimeException("too many requests"))) {
            RefusingConnectivity.refusal = refusal
            val seen = ArrayList<Wifi?>()
            val collecting = screen.async { connectivity.wifi().collect { seen += it } }
            quiet()
            assertEquals(listOf<Wifi?>(null), seen)
            assertNull(collecting.takeIf { it.isCompleted }?.getCompletionExceptionOrNull())
            collecting.cancel()
            until("closed") { collecting.isCompleted }
            assertTrue("${collecting.getCompletionExceptionOrNull()}", collecting.getCompletionExceptionOrNull() is CancellationException)

            val d = Desktop(); val p = Phone(d, network = connectivity.wifi())
            p.open()
            pass(3_100)
            until("no wifi") { p.status == SyncStatus.NoWifi }
            p.leave()
            val pairing = screen.async { p.runner.pair(code(d)) {} }
            pass(3_100)
            until("pairing ended") { pairing.isCompleted }
            assertEquals(PairResult.CantConnect, pairing.getCompleted())
        }
    }

    private fun Phone.statuses() = CopyOnWriteArrayList<SyncStatus>().also { all -> background.launch(Dispatchers.Unconfined) { runner.view.collect { all.addIfAbsent(it.status) } } }

    @Test fun opening_shows_no_false_status() {
        val d = Desktop(); val p = Phone(d)
        val wifi = p.wifi.value
        // Android names the network a moment after it is asked
        p.wifi.value = null
        val first = p.statuses()
        p.open()
        pass(1_000)
        assertEquals("my-pc", p.runner.view.value.desktop)
        p.wifi.value = wifi
        until("synced") { p.status == SyncStatus.Idle }
        assertEquals(listOf(SyncStatus.Loading, SyncStatus.Syncing, SyncStatus.Idle), first.toList())
        // Wi-Fi goes for a moment, then for longer
        p.wifi.value = null
        pass(2_900)
        assertFalse(SyncStatus.NoWifi in first)
        pass(200)
        until("no wifi") { p.status == SyncStatus.NoWifi }
        // back later: what was true then isn't shown again
        p.leave()
        p.wifi.value = wifi
        p.open()
        settle()
        val again = p.statuses()
        until("synced again") { d.syncs == 2 && p.status == SyncStatus.Idle }
        assertFalse("$again", SyncStatus.NoWifi in again)

        val q = Phone(d, paired = false)
        val other = q.statuses()
        q.open()
        until("read") { q.status == SyncStatus.NotPaired }
        assertEquals(listOf(SyncStatus.Loading, SyncStatus.NotPaired), other.toList())
    }

    @Test fun unpairing_without_wifi_shows_no_false_status() {
        val d = Desktop(); val p = Phone(d)
        p.wifi.value = null
        val all = p.statuses()
        p.open()
        until("read") { p.runner.view.value.desktop == "my-pc" }
        p.runner.unpair()
        until("unpaired") { p.status == SyncStatus.NotPaired && p.keys.key == null }
        pass(3_100)
        assertEquals(listOf(SyncStatus.Loading, SyncStatus.NotPaired), all.toList())
    }

    @Test fun the_last_address_first_then_the_ones_found() {
        val d = Desktop(); val p = Phone(d)
        runBlocking { p.db.sync().putAddress("127.0.0.2") }
        p.found = listOf("127.0.0.3", HOST)
        p.settled()
        assertEquals(HOST, p.row()!!.address)
        assertEquals(77L, p.runner.view.value.lastAt)
        p.found = emptyList()
        p.runner.syncNow()
        until("again") { d.syncs == 2 }
    }

    @Test fun a_keystore_error_does_not_unpair() {
        val d = Desktop(); val p = Phone(d)
        p.keys.broken = true
        p.open()
        until("failed") { p.status == SyncStatus.NotFinished }
        assertNotNull(p.row())
        p.keys.broken = false
        pass(60_100)
        until("synced") { p.status == SyncStatus.Idle }
        p.keys.key = null
        p.runner.syncNow()
        until("unpaired") { p.status == SyncStatus.NotPaired }
        assertNull(p.row())
    }

    @Test fun another_version_is_told_apart() {
        val d = Desktop(); val p = Phone(d)
        d.instead = { MockResponse().setBody("""{"v":2,"syncId":null,"changed":false}""") }
        p.open()
        until("this phone is old") { p.status == SyncStatus.UpdateNeeded(desktop = false) }
        assertEquals(0, d.syncs)
    }

    @Test fun unpair_deletes_key_and_copy() {
        val d = Desktop(); val p = Phone(d)
        runBlocking { p.db.songs().upsert(Song("a", "A", "B", 1, null).toEntity()); p.db.playlists().create("Mine") }
        d.plan = { plan(op("note", "a", """{"text":"hi","editedAt":1}"""), assign = """{"new:1":"$UID"}""") }
        p.settled()
        // a sync is running
        val held = p.runner.hold()
        p.runner.syncNow()
        until("running") { d.syncs == 2 && p.status == SyncStatus.Syncing }
        quiet()
        p.runner.unpair()
        until("unpaired") { p.status == SyncStatus.NotPaired && p.keys.key == null }
        held.close()
        for (t in listOf("state", "copy", "playlists", "local", "todo", "cleared")) assertEquals(t, 0, p.count("sync_$t"))
        assertEquals(listOf("Mine"), p.playlists().map { it.name })
        assertEquals(1, p.count("song_notes"))
        val before = d.log.size
        p.runner.syncNow()
        pass(3_600_000)
        assertEquals(before, d.log.size)
        assertNull(p.runner.view.value.desktop)
    }

    // pairing

    private val secret = ByteArray(32) { 7 }
    private fun code(d: Desktop) = PairCode(listOf("127.0.0.2", HOST), d.server.port, d.id, secret)
    private fun states(vararg all: String): (String) -> MockResponse? {
        val left = ArrayDeque(all.toList())
        return { if (it == "GET pair") MockResponse().setBody("""{"state":"${if (left.size > 1) left.removeFirst() else left.first()}"}""") else null }
    }

    @Test fun pairing_saves_only_when_both_said_yes() {
        val d = Desktop(); val p = Phone(d, paired = false)
        p.open()
        d.instead = states("waiting", "waiting", "paired")
        val digits = ArrayList<String>()
        val result = screen.async { p.runner.pair(code(d)) { digits += it } }
        until("the digits") { digits.isNotEmpty() && d.log.count { it == "GET pair" } == 1 }
        assertEquals(listOf(pairDigits(d.id, phoneKey.id, secret)), digits)
        assertNull(p.row())
        pass(900)
        assertEquals(1, d.log.count { it == "GET pair" })
        pass(200)
        assertNull(p.row())
        pass(1_000)
        until("paired") { result.isCompleted }
        assertEquals(PairResult.Paired, result.getCompleted())
        assertEquals("my-pc" to HOST, p.row()!!.let { it.name to it.address })
        until("the first sync") { d.syncs == 1 && p.status == SyncStatus.Idle }
        assertEquals("my-pc", p.runner.view.value.desktop)
    }

    /** The Wi-Fi of before a drop: nothing goes through it any more. */
    private class Gone(private val now: () -> Boolean) : SocketFactory() {
        private fun real(): SocketFactory { if (now()) throw IOException("gone"); return getDefault() }
        override fun createSocket(): Socket = real().createSocket()
        override fun createSocket(host: String?, port: Int): Socket = real().createSocket(host, port)
        override fun createSocket(host: String?, port: Int, from: InetAddress?, fromPort: Int): Socket = real().createSocket(host, port, from, fromPort)
        override fun createSocket(host: InetAddress?, port: Int): Socket = real().createSocket(host, port)
        override fun createSocket(host: InetAddress?, port: Int, from: InetAddress?, fromPort: Int): Socket = real().createSocket(host, port, from, fromPort)
    }

    @Test fun pairing_survives_a_short_drop() {
        val drops = listOf<(Desktop, Phone, Boolean) -> Unit>(
            { d, _, on -> d.instead = if (on) ({ if (it == "GET pair") MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) else null }) else states("paired") },
            { d, _, on -> d.closed = on; if (!on) d.instead = states("paired") },
            // Android gives the same Wi-Fi a new network when it comes back
            { d, p, on -> if (on) p.wifi.value = null else { d.instead = states("paired"); p.wifi.value = Wifi(SocketFactory.getDefault()) {} } },
        )
        drops.forEachIndexed { i, drop ->
            val d = Desktop(); val p = Phone(d, paired = false)
            var gone = false
            p.wifi.value = Wifi(Gone { gone }) {}
            d.instead = states("waiting")
            var digits = 0
            val result = screen.async { p.runner.pair(code(d)) { digits++ } }
            until("the first poll") { d.log.count { it == "GET pair" } == 1 }
            quiet()
            gone = i == 2
            drop(d, p, true)
            pass(1_100)
            assertFalse("drop $i", result.isCompleted)
            drop(d, p, false)
            pass(1_100)
            until("paired, drop $i") { result.isCompleted }
            assertEquals("drop $i", PairResult.Paired, result.getCompleted())
            assertEquals("my-pc", p.row()!!.name)
            assertEquals(1, digits)
        }
    }

    /** Second by second, with room for a poll in each. */
    private fun seconds(n: Int) { repeat(n) { settle(); time.advanceTimeBy(1_000); repeat(3) { settle(); Thread.sleep(5) } }; quiet() }

    @Test fun pairing_waits_as_long_as_the_desktop_does() {
        for ((state, expected) in listOf("paired" to PairResult.Paired, "refused" to PairResult.Refused)) {
            val d = Desktop(); val p = Phone(d, paired = false)
            d.instead = states("waiting")
            var digits = 0
            val result = screen.async { p.runner.pair(code(d)) { digits++ } }
            until("the digits") { digits == 1 }
            seconds(140)
            assertFalse(state, result.isCompleted)
            d.instead = states(state)
            pass(1_100)
            until(state) { result.isCompleted }
            assertEquals(expected, result.getCompleted())
            assertEquals("my-pc".takeIf { state == "paired" }, p.row()?.name)
        }
    }

    @Test fun pairing_gives_up_on_a_lost_desktop() {
        val d = Desktop(); val p = Phone(d, paired = false)
        d.instead = states("waiting")
        var digits = 0
        val result = screen.async { p.runner.pair(code(d)) { digits++ } }
        until("the digits") { digits == 1 }
        quiet()
        d.closed = true
        seconds(125)
        assertFalse(result.isCompleted)
        seconds(8)
        until("given up") { result.isCompleted }
        assertEquals(PairResult.CantConnect, result.getCompleted())
        assertNull(p.row())
    }

    @Test fun refused_or_stopped_pairing_saves_nothing() {
        val d = Desktop(); val p = Phone(d, paired = false)
        fun result(): PairResult { val r = screen.async { p.runner.pair(code(d)) {} }; until("an answer") { r.isCompleted }; return r.getCompleted() }
        d.instead = states("refused")
        assertEquals(PairResult.Refused, result())
        d.instead = { if (it == "GET pair") failing(403) else null }
        assertEquals(PairResult.Refused, result())
        d.instead = { if (it == "GET pair") failing(500) else null }
        assertEquals(PairResult.CantConnect, result())
        d.instead = states("nonsense")
        assertEquals(PairResult.CantConnect, result())
        for (step in listOf("POST pair", "GET pair")) for (desktop in listOf(true, false)) {
            d.instead = { if (it == step) failing(426).setBody("""{"v":${if (desktop) 0 else 2}}""") else null }
            assertEquals(PairResult.UpdateNeeded(desktop), result())
        }
        var digits = 0
        d.instead = { if (it == "POST pair") failing(403) else null }
        val r = screen.async { p.runner.pair(code(d)) { digits++ } }
        until("refused") { r.isCompleted }
        assertEquals(PairResult.CodeExpired to 0, r.getCompleted() to digits)
        d.instead = { failing(500) }
        assertEquals(PairResult.CantConnect, result())
        p.keys.broken = true
        assertEquals(PairResult.CantConnect, result())
        p.keys.broken = false
        d.instead = states("waiting")
        val stopped = screen.async { p.runner.pair(code(d)) { digits++ } }
        until("the digits") { digits == 1 }
        stopped.cancel()
        until("stopped") { stopped.isCompleted }
        d.instead = states("paired")
        val before = d.log.size
        pass(10_000)
        assertEquals(before, d.log.size)
        p.wifi.value = null
        val none = screen.async { p.runner.pair(code(d)) {} }
        pass(3_100)
        until("no wifi") { none.isCompleted }
        assertEquals(PairResult.CantConnect, none.getCompleted())
        assertNull(p.row())
    }
}
