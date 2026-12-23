package com.spotifry.music.data.sync

import com.spotifry.music.data.source.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.TlsVersion
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import okio.ByteString.Companion.decodeHex
import okio.ByteString.Companion.encodeUtf8
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.logging.Level
import java.util.logging.Logger
import javax.net.SocketFactory
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.concurrent.thread

private const val HELLO = """{"v":1,"syncId":"s1","changed":true}"""
/** One address, as in a real pair code: "localhost" can be two. */
private const val HOST = "127.0.0.1"
private const val SECRET_TEXT = "private words"
private val HASH = "a".repeat(64)

class SyncClientTest {
    private val desktop = HeldCertificate.Builder().ecdsa256().build()
    private val phone = HeldCertificate.Builder().ecdsa256().build()
    private val key = SyncKey(phone.certificate, phone.keyPair.private)
    private val desktopId = desktop.certificate.publicKey.encoded.toByteString().sha256().toByteArray()
    private val server = MockWebServer()
    private val clients = ArrayList<SyncClient>()
    private val sockets = Watched()

    // it warns about each connection the client refuses, which is what many of these tests are for
    private val log = Logger.getLogger(MockWebServer::class.java.name)
    private val logLevel = log.level

    @Before fun quiet() { log.level = Level.OFF }
    @After fun stop() { clients.forEach { it.close() }; server.shutdown(); log.level = logLevel }

    /** A desktop that lets only [phone] in. */
    private fun start(vararg tls: TlsVersion = arrayOf(TlsVersion.TLS_1_3, TlsVersion.TLS_1_2), ciphers: List<String>? = null) {
        val certificates = HandshakeCertificates.Builder().heldCertificate(desktop).addTrustedCertificate(phone.certificate).build()
        server.useHttps(OnlyTls(certificates.sslSocketFactory(), tls.map { it.javaName }, ciphers), false)
        server.requireClientAuth()
        server.start(InetAddress.getByName(HOST), 0)
    }
    private fun client(desktop: ByteArray = desktopId, key: SyncKey = this.key) = SyncClient(key, desktop, sockets, server.port).also { clients += it }
    private fun answer(text: String, code: Int = 200) = server.enqueue(MockResponse().setResponseCode(code).setBody(text))
    private fun next(): RecordedRequest = server.takeRequest(5, TimeUnit.SECONDS)!!
    private suspend fun greeted(): SyncClient { answer(HELLO); return client().also { it.hello(HOST); next() } }
    private suspend fun failure(block: suspend () -> Unit): Throwable = runCatching { block() }.exceptionOrNull() ?: throw AssertionError("it went through")

    private val changes = SyncChanges(
        mapOf(ItemKey("note", "aaaaaaaaaaa") to """{"editedAt":1,"text":"say \"hi\""}""", ItemKey("lyricsShift", "aaaaaaaaaaa") to "-250"),
        setOf(ItemKey("trim", "bbbbbbbbbbb")), setOf("1".repeat(32)), listOf(Song("aaaaaaaaaaa", "T", "A", 100, null)), false, SyncLibrary(emptyMap(), emptyMap()),
    )

    private suspend fun SyncClient.hello(): Hello { answer(HELLO); return hello(HOST) }

    @Test fun right_key_gets_in() = runBlocking<Unit> {
        for (tls in listOf(TlsVersion.TLS_1_3, TlsVersion.TLS_1_2)) {
            val one = SyncClientTest()
            try {
                one.start(tls)
                val hello = with(one) { client().hello() }
                assertEquals("s1" to true, hello.syncId to hello.changed)
                val got = one.next()
                assertEquals(tls, got.handshake!!.tlsVersion)
                assertEquals(one.phone.certificate, got.handshake!!.peerCertificates.single())
                assertEquals("GET /v1/hello HTTP/1.1", got.requestLine)
            } finally { one.stop() }
        }
    }

    @Test fun a_weaker_cipher_is_refused() = runBlocking<Unit> {
        start(TlsVersion.TLS_1_2, ciphers = listOf("TLS_ECDHE_ECDSA_WITH_AES_128_CBC_SHA256"))
        answer(HELLO)
        assertTrue(failure { client().hello(HOST) } is IOException)
        assertEquals(0, server.requestCount)
    }

    @Test fun wrong_server_key_sends_nothing() = runBlocking<Unit> {
        start()
        answer(HELLO); answer("{}")
        val other = desktopId.copyOf().also { it[31] = (it[31] + 1).toByte() }
        assertTrue(failure { client(other).hello(HOST) } is IOException)
        assertTrue(failure { client(other).pair(HOST, ByteArray(32), "Pixel 8") } is IOException)
        assertEquals(0, server.requestCount)
    }

    @Test fun unknown_phone_is_refused() = runBlocking<Unit> {
        start()
        answer(HELLO)
        val stranger = HeldCertificate.Builder().ecdsa256().build()
        assertTrue(failure { client(key = SyncKey(stranger.certificate, stranger.keyPair.private)).hello(HOST) } is IOException)
        assertEquals(0, server.requestCount)
    }

    @Test fun library_is_never_sent_before_hello() = runBlocking<Unit> {
        start()
        val c = client()
        suspend fun allRefused() {
            for (send in listOf<suspend () -> Unit>({ c.sync(null, changes) }, { c.picture(HASH) }, { c.sendPicture(HASH, "x".encodeUtf8()) }, { c.done("s2") })) {
                assertTrue(failure { send() } is IllegalStateException)
            }
        }
        allRefused()
        assertEquals(0, server.requestCount)
        // pairing is not a hello, and neither is one that failed, also after one that worked
        answer("""{"name":"my-pc"}"""); c.pair(HOST, ByteArray(32), "Pixel 8")
        allRefused()
        c.hello()
        answer("", 403); failure { c.hello(HOST) }
        allRefused()
        assertEquals(3, server.requestCount)
    }

    @Test fun redirect_is_not_followed() = runBlocking<Unit> {
        start()
        val c = greeted()
        server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", "/v1/elsewhere"))
        assertEquals(307, (failure { c.sync("s1", changes) } as SyncFailed).code)
        assertEquals(2, server.requestCount)
    }

    @Test fun too_big_an_answer_is_cut_off() = runBlocking<Unit> {
        start()
        val c = greeted()
        fun zeros(size: Int) = Buffer().write(ByteArray(size))
        // chunked: no length is announced
        server.enqueue(MockResponse().setChunkedBody(zeros(32 * 1024 * 1024 + 1), 1 shl 20))
        assertTrue(failure { c.sync("s1", changes) } is IOException)
        server.enqueue(MockResponse().setChunkedBody(zeros(4 * 1024 * 1024 + 1), 1 shl 20))
        assertTrue(failure { c.picture(HASH) } is IOException)
        server.enqueue(MockResponse().setChunkedBody(zeros(4 * 1024 * 1024), 1 shl 20))
        assertEquals(4 * 1024 * 1024, c.picture(HASH).size)
        // exactly 32 MB is read, and then found not to be an answer
        server.enqueue(MockResponse().setChunkedBody(zeros(32 * 1024 * 1024), 1 shl 20))
        assertTrue(failure { c.sync("s1", changes) } is BadReply)
    }

    @Test fun anything_but_200_is_a_failure() = runBlocking<Unit> {
        start()
        val c = greeted()
        for (code in listOf(201, 204, 403, 413, 500)) {
            answer(if (code == 204) "" else SECRET_TEXT, code)
            assertEquals(code, (failure { c.sync("s1", changes) } as SyncFailed).code)
            answer(if (code == 204) "" else SECRET_TEXT, code)
            assertEquals(code, (failure { c.done("s2") } as SyncFailed).code)
        }
        answer("""{"v":2}""", 426)
        assertFalse((failure { c.sync("s1", changes) } as UpdateNeeded).desktop)
        answer("""{"v":0}""", 426)
        assertTrue((failure { c.sync("s1", changes) } as UpdateNeeded).desktop)
        // no version, or this one: nobody can say which app is old
        for (body in listOf("", SECRET_TEXT, """{"v":1}""")) { answer(body, 426); assertEquals(426, (failure { c.sync("s1", changes) } as SyncFailed).code) }
        // hello sends no version, so the desktop's own is checked
        answer("""{"v":2,"changed":false}""")
        assertFalse((failure { c.hello(HOST) } as UpdateNeeded).desktop)
    }

    @Test fun a_missing_picture_is_told_apart() = runBlocking<Unit> {
        start()
        val c = greeted()
        answer("", 404); assertEquals(404, (failure { c.picture(HASH) } as SyncFailed).code)
        answer("", 500); assertEquals(500, (failure { c.picture(HASH) } as SyncFailed).code)
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        assertFalse(failure { c.picture(HASH) } is SyncFailed)
        assertEquals("not tried twice", 4, server.requestCount)
    }

    @Test fun messages_match_the_format() = runBlocking<Unit> {
        start()
        val c = greeted()
        fun sent(line: String): String = next().let { assertEquals("$line HTTP/1.1", it.requestLine); it.body.readUtf8() }
        fun same(want: String, got: String) = assertEquals(canonical(JSONObject(want)), canonical(JSONObject(got)))
        val body = """"v":1,"set":[{"kind":"note","key":"aaaaaaaaaaa","value":{"text":"say \"hi\"","editedAt":1}},{"kind":"lyricsShift","key":"aaaaaaaaaaa","value":-250}],
            "gone":[{"kind":"trim","key":"bbbbbbbbbbb"}],"keep":["${"1".repeat(32)}"],"songs":[{"id":"aaaaaaaaaaa","title":"T","artist":"A","durationSec":100,"thumbnailUrl":null}]"""

        answer("""{"state":"same"}"""); assertEquals(SyncAnswer.Same, c.sync("s1", changes))
        same("""{$body,"syncId":"s1"}""", sent("POST /v1/sync"))
        answer("""{"state":"same"}""")
        c.sync("s1", SyncChanges(emptyMap(), emptySet(), emptySet(), listOf(-5L, 4_294_967_295, 4_294_967_296).map { Song("aaaaaaaaaaa", "T", "A", it, null) }, false, changes.library))
        assertEquals(listOf(0L, 4_294_967_295, 0L), JSONObject(sent("POST /v1/sync")).getJSONArray("songs").let { a -> List(a.length()) { a.getJSONObject(it).getLong("durationSec") } })
        answer("""{"state":"restart"}"""); assertEquals(SyncAnswer.Restart, c.sync(null, changes))
        sent("POST /v1/sync").let { same("{$body}", it); assertTrue(JSONObject(it).isNull("syncId") && JSONObject(it).has("syncId")) }
        answer("""{"state":"waiting"}"""); assertEquals(SyncAnswer.Waiting, c.sync("s1", changes, "t" to false))
        same("""{$body,"syncId":"s1","answer":{"token":"t","remove":false}}""", sent("POST /v1/sync"))
        answer("""{"state":"ask","token":"t2","songs":61,"playlists":2,"notes":3}""")
        (c.sync("s1", changes) as SyncAnswer.Ask).let { assertEquals("t2" to listOf(61, 2, 3), it.token to listOf(it.songs, it.playlists, it.notes)) }
        next()
        answer("""{"state":"apply","syncId":"s2","ops":[],"copy":{"set":[],"gone":[]},"assign":{},"songs":[],"want":["$HASH"]}""")
        assertEquals("s2" to listOf(HASH), (c.sync("s1", changes) as SyncAnswer.Apply).reply.let { it.syncId to it.want })
        next()

        answer("jpeg"); assertEquals("jpeg".encodeUtf8(), c.picture(HASH)); sent("GET /v1/picture/$HASH")
        answer(""); c.sendPicture(HASH, "png".encodeUtf8()); assertEquals("png", sent("PUT /v1/picture/$HASH"))
        answer(""); c.done("s2"); same("""{"syncId":"s2"}""", sent("POST /v1/done"))
    }

    @Test fun an_answer_over_the_limit_is_named() = runBlocking<Unit> {
        start()
        val c = client()
        answer(HELLO); c.hello(HOST)
        fun big(size: Int) = server.enqueue(MockResponse().setBody(Buffer().writeUtf8("""{"state":"same"}""").write(ByteArray(size - 16) { ' '.code.toByte() })))
        val changes = SyncChanges(emptyMap(), emptySet(), emptySet(), emptyList(), true, SyncLibrary(emptyMap(), emptyMap()))
        big(32 * 1024 * 1024); assertEquals(SyncAnswer.Same, c.sync(null, changes))
        big(32 * 1024 * 1024 + 1); assertTrue(failure { c.sync(null, changes) } is AnswerTooBig)
    }

    @Test fun pairing_talks_to_the_desktop() = runBlocking<Unit> {
        start()
        val c = client()
        assertTrue(failure { c.pairState() } is IllegalStateException)
        val sample = JSONObject(javaClass.getResource("/sync/pairing.json")!!.readText())
        answer("", 403); assertEquals(403, (failure { c.pair(HOST, ByteArray(32), "Pixel 8") } as SyncFailed).code); next()
        answer("""{"name":"my-pc"}""")
        assertEquals("my-pc", c.pair(HOST, sample.getString("secret").decodeHex().toByteArray(), "Pixel 8"))
        next().let {
            assertEquals("POST /v1/pair HTTP/1.1", it.requestLine)
            assertEquals(canonical(JSONObject("""{"v":1,"secret":"${sample.getString("code").substringAfter("&s=")}","name":"Pixel 8"}""")), canonical(JSONObject(it.body.readUtf8())))
        }
        for ((word, state) in listOf("waiting" to PairState.WAITING, "paired" to PairState.PAIRED, "refused" to PairState.REFUSED)) {
            answer("""{"state":"$word"}"""); assertEquals(state, c.pairState())
            assertEquals("GET /v1/pair HTTP/1.1", next().requestLine)
        }
        answer("""{"state":"PAIRED"}"""); assertTrue(failure { c.pairState() } is BadReply)
    }

    @Test fun an_unreadable_answer_is_not_quoted() = runBlocking<Unit> {
        start()
        val c = greeted()
        for (body in listOf(SECRET_TEXT, """{"state":"$SECRET_TEXT"}""", """{"state":["$SECRET_TEXT"]}""", """{"state":"ask","token":"t","songs":"$SECRET_TEXT","playlists":0,"notes":0}""", "[".repeat(100_000))) {
            answer(body)
            val e = failure { c.sync("s1", changes) }
            assertTrue("$e", e is BadReply)
            assertFalse(e.stackTraceToString().contains(SECRET_TEXT))
        }
        for (body in listOf(SECRET_TEXT, """{"v":1,"changed":"$SECRET_TEXT"}""", """{"v":1,"syncId":7,"changed":true}""")) {
            answer(body)
            assertTrue(failure { c.hello(HOST) }.let { it is BadReply && SECRET_TEXT !in it.stackTraceToString() })
        }
        c.hello()
        server.enqueue(MockResponse().setStatus(SECRET_TEXT))
        assertFalse(failure { c.sync("s1", changes) }.stackTraceToString().contains(SECRET_TEXT))
    }

    @Test fun a_stopped_request_leaves_no_connection() = runBlocking<Unit> {
        start()
        val c = greeted()
        fun silence() = server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        // cancelled
        silence()
        val running = async(Dispatchers.IO) { c.sync("s1", changes) }
        next()
        withTimeout(2_000) { running.cancelAndJoin() }
        assertEquals(0, sockets.open())
        // timed out
        silence()
        sockets.patienceMs = 2_000
        failure { c.sync("s1", changes) }.let { assertTrue(it.stackTraceToString(), "SocketTimeoutException" in "$it") }
        next()
        assertEquals(0, sockets.open())
        sockets.patienceMs = 0
        assertEquals("each was sent once", 3, server.requestCount)
        // closed, and nothing goes out after that
        silence()
        val last = async(Dispatchers.IO) { failure { c.sync("s1", changes) } }
        next()
        c.close()
        assertEquals(0, sockets.open())
        assertTrue(withTimeout(2_000) { last.await() } is IOException)
        assertTrue(failure { c.sync("s1", changes) } is IOException)
        assertEquals(4, server.requestCount)
    }

    @Test fun one_request_at_a_time() = runBlocking<Unit> {
        start()
        val c = greeted()
        repeat(3) { server.enqueue(MockResponse().setBody("""{"state":"same"}""").setHeadersDelay(300, TimeUnit.MILLISECONDS)) }
        List(3) { async(Dispatchers.IO) { c.sync("s1", changes) } }.awaitAll()
        assertEquals(4, server.requestCount)
        assertEquals("a connection was opened before the last one closed", 1, sockets.most)
        // none is kept, so one the desktop closed while the phone was applying is never used for `done`
        assertEquals(listOf(0, 0, 0), List(3) { next().sequenceNumber })
        // also after an answer that isn't read to its end
        answer("x".repeat(100_000), 500); answer("""{"state":"same"}""")
        failure { c.sync("s1", changes) }; c.sync("s1", changes)
        assertEquals(1, sockets.most)
    }

    @Test fun a_busy_desktop_is_not_asked_again() = runBlocking<Unit> {
        start()
        val c = greeted()
        repeat(2) { server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0")) }
        assertEquals(503, (failure { c.sync("s1", changes) } as SyncFailed).code)
        assertEquals(2, server.requestCount)
    }

    @Test fun a_host_that_cannot_be_used_is_an_ordinary_failure() = runBlocking<Unit> {
        start()
        for (host in listOf("fe80::1%wlan0", "a b", "")) {
            assertTrue(host, failure { client().hello(host) } is IOException)
            assertTrue(host, failure { client().pair(host, ByteArray(32), "Pixel 8") } is IOException)
        }
    }

    @Test fun a_failure_never_names_the_address() = runBlocking<Unit> {
        start()
        val c = greeted()
        val port = server.port.toString()
        fun quiet(e: Throwable) { val text = e.stackTraceToString(); assertTrue(text, e is IOException); assertFalse(text, HOST in text || port in text) }
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        quiet(failure { c.sync("s1", changes) })
        val gone = client()
        server.shutdown()
        quiet(failure { gone.hello(HOST) })
        quiet(failure { gone.pair(HOST, ByteArray(32), "Pixel 8") })
        quiet(failure { gone.hello("fe80::1%$HOST") })
    }

    @Test fun each_call_has_its_time_limits() = runBlocking<Unit> {
        start()
        val c = greeted()
        answer("""{"name":"my-pc"}"""); c.pair(HOST, ByteArray(32), "Pixel 8"); next()
        // seconds in total, and milliseconds for one read
        val usual = 600L to 60_000; val patient = 600L to 180_000; val short = 15L to 60_000
        // hello last: once it is stopped, nothing else may be sent
        for ((name, want, send) in listOf<Triple<String, Pair<Long, Int>, suspend () -> Unit>>(
            Triple("sync", patient) { c.sync("s1", changes) }, Triple("done", patient) { c.done("s2") },
            Triple("picture", usual) { c.picture(HASH) }, Triple("sendPicture", usual) { c.sendPicture(HASH, "x".encodeUtf8()) },
            Triple("pairState", short) { c.pairState() }, Triple("pair", short) { c.pair(HOST, ByteArray(32), "Pixel 8") }, Triple("hello", short) { c.hello(HOST) },
        )) {
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val running = async(Dispatchers.IO) { send() }
            next()
            val total = TimeUnit.NANOSECONDS.toSeconds(c.client.dispatcher.runningCalls().single().timeout().timeoutNanos())
            assertEquals(name, want, total to sockets.longestWait)
            running.cancelAndJoin()
        }
    }

    @Test fun names_keep_to_the_limits() = runBlocking<Unit> {
        start()
        val c = client()
        val emoji = "\uD83C\uDFB5" // 4 bytes
        suspend fun sent(name: String): String { answer("""{"name":"my-pc"}"""); c.pair(HOST, ByteArray(32), name); return JSONObject(next().body.readUtf8()).getString("name") }
        assertEquals("Pixel 8", sent("Pixel 8"))
        assertEquals("a".repeat(200), sent("a".repeat(201)))
        assertEquals("a".repeat(196) + emoji, sent("a".repeat(196) + emoji + "b"))
        for (n in 197..199) assertEquals("a".repeat(n), sent("a".repeat(n) + emoji))
        assertEquals("Mybig phone", sent(" \tMy\nbig phone\u0085\u007F "))
        for (nothing in listOf("", "  ", "\n\u0000")) assertEquals("Phone", sent(nothing))

        for (good in listOf("x", "x".repeat(200), emoji.repeat(50))) { answer(JSONObject().put("name", good).toString()); assertEquals(good, c.pair(HOST, ByteArray(32), "P")) }
        for (bad in listOf("", "x".repeat(201), emoji.repeat(51), "my\npc", "pc\u007F", "\u0085pc")) {
            answer(JSONObject().put("name", bad).toString())
            assertTrue(failure { c.pair(HOST, ByteArray(32), "P") } is BadReply)
            assertTrue("not paired with", failure { c.pairState() } is IllegalStateException)
        }
    }

    @Test fun digits_match_the_desktop() {
        val o = JSONObject(javaClass.getResource("/sync/pairing.json")!!.readText())
        fun bytes(name: String) = o.getString(name).decodeHex().toByteArray()
        assertEquals(o.getString("digits"), pairDigits(bytes("desktop"), bytes("phone"), bytes("secret")))
        // short numbers keep their zeros
        assertTrue((0..50).map { pairDigits(bytes("desktop"), bytes("phone"), ByteArray(32) { _ -> it.toByte() }) }.let { all -> all.all { it.length == 6 } && all.any { it.startsWith("0") } })
    }

    @Test fun pair_code_reads_back() {
        val o = JSONObject(javaClass.getResource("/sync/pairing.json")!!.readText())
        val text = o.getString("code")
        val code = parsePairCode(" \n$text\r\n")!!
        assertEquals(listOf("192.168.1.20", "10.0.0.5") to 47821, code.hosts to code.port)
        assertArrayEquals(o.getString("desktop").decodeHex().toByteArray(), code.desktop)
        assertArrayEquals(o.getString("secret").decodeHex().toByteArray(), code.secret)
        assertFalse(code.toString().contains("192.168") || code.toString().contains(text.substringAfter("&s=")))

        fun hosts(h: String) = parsePairCode(text.replace("192.168.1.20,10.0.0.5", h))
        for (h in listOf("10.0.0.0", "10.255.255.255", "172.16.0.1", "172.31.255.255", "192.168.0.1", "169.254.7.7")) assertNotNull(h, hosts(h))
        for (h in listOf(
            "8.8.8.8", "10.0.0.5,8.8.8.8", "9.255.255.255", "11.0.0.1", "172.15.0.1", "172.32.0.1", "192.167.1.1", "192.169.1.1", "169.253.1.1", "169.255.1.1", "127.0.0.1", "100.64.0.1", "0.0.0.0",
            "fe80::1", "[fe80::1]", "my-pc.local", "10.0.0.256", "10.0.0", "10.0.0.1.2", "10.0.0.05", "10.0.0.", "10.1", "", ",", "10.0.0.5,", "10.0.0.99999999999",
        )) assertNull(h, hosts(h))
        for (bad in listOf(
            "", "https://example.com/?h=10.0.0.5", "WIFI:S:home;T:WPA;P:secret;;", text.replace("sync:1", "sync:2"), text.dropLast(1), text + "A", "$text&x=1", "x$text",
            text.replace(Regex("k=[^&]+"), "k=" + ByteArray(31).toByteString().base64Url().trimEnd('=')), text.replace(Regex("s=.+"), "s=" + ByteArray(33).toByteString().base64Url().trimEnd('=')),
            text.replace("47821", "0"), text.replace("47821", "65536"), text.replace("47821", "-1"), text.replace("47821", ""),
        )) assertNull(bad, parsePairCode(bad))
    }

    @Test fun find_ignores_wrong_replies() {
        val home = InetAddress.getLoopbackAddress()
        fun find(vararg replies: String): List<InetAddress> = DatagramSocket(0, home).use { fake ->
            fake.soTimeout = 5_000
            val answering = thread {
                val p = DatagramPacket(ByteArray(64), 64)
                fake.receive(p)
                if (String(p.data, 0, p.length) != "SPOTIFRY-SYNC 1?") return@thread
                for (r in replies) fake.send(DatagramPacket(r.toByteArray(), r.length, p.socketAddress))
            }
            var bound = false
            askNetwork({ bound = true }, 400, InetSocketAddress(home, fake.localPort)) { true }.also { assertTrue(bound); answering.join() }
        }
        val wrong = arrayOf("", "SPOTIFRY-SYNC 1?", "SPOTIFRY-SYNC 2 47821", "SPOTIFRY-SYNC 1 1234", "SPOTIFRY-SYNC 1 47821 and more", "x".repeat(2_000))
        assertEquals(emptyList<InetAddress>(), find(*wrong))
        assertEquals(listOf(home), find(*wrong, "SPOTIFRY-SYNC 1 47821", "SPOTIFRY-SYNC 1 47821"))
    }

    @Test fun only_the_first_five_addresses_count() {
        // a Mac has only 127.0.0.1 unless the others are added by hand
        assumeTrue(System.getProperty("os.name") == "Linux")
        val all = (1..7).map { InetAddress.getByName("127.0.0.$it") }
        val fakes = all.map { DatagramSocket(0, it) }
        try {
            fakes[0].soTimeout = 5_000
            val answering = thread {
                val p = DatagramPacket(ByteArray(64), 64)
                fakes[0].receive(p)
                val reply = "SPOTIFRY-SYNC 1 47821".toByteArray()
                for (f in fakes) repeat(2) { f.send(DatagramPacket(reply, reply.size, p.socketAddress)) }
            }
            assertEquals(all.take(5), askNetwork({}, 400, InetSocketAddress(all[0], fakes[0].localPort)) { true })
            answering.join()
        } finally { fakes.forEach { it.close() } }
    }

    @Test fun only_home_addresses_are_found() {
        for (a in listOf("10.0.0.5", "172.16.0.1", "172.31.255.255", "192.168.1.20", "169.254.7.7")) assertTrue(a, isHomeAddress(InetAddress.getByName(a)))
        for (a in listOf("127.0.0.1", "8.8.8.8", "100.64.0.1", "172.15.0.1", "172.32.0.1", "::1", "fe80::1", "fd00::1")) assertFalse(a, isHomeAddress(InetAddress.getByName(a)))
    }

    @Test fun the_search_drops_a_good_reply_from_elsewhere() {
        val here = InetAddress.getLoopbackAddress()
        DatagramSocket(0, here).use { fake ->
            fake.soTimeout = 5_000
            val answering = thread {
                val p = DatagramPacket(ByteArray(64), 64)
                fake.receive(p)
                "SPOTIFRY-SYNC 1 47821".toByteArray().let { fake.send(DatagramPacket(it, it.size, p.socketAddress)) }
            }
            assertEquals(emptyList<InetAddress>(), askNetwork({}, 400, InetSocketAddress(here, fake.localPort)))
            answering.join()
        }
    }
}

/** The server's sockets, on [versions] and [ciphers] only. */
private class OnlyTls(private val real: SSLSocketFactory, private val versions: List<String>, private val ciphers: List<String>?) : SSLSocketFactory() {
    override fun createSocket(s: Socket, host: String?, port: Int, autoClose: Boolean): Socket =
        (real.createSocket(s, host, port, autoClose) as SSLSocket).apply { enabledProtocols = versions.toTypedArray(); ciphers?.let { enabledCipherSuites = it.toTypedArray() } }
    override fun getDefaultCipherSuites(): Array<String> = real.defaultCipherSuites
    override fun getSupportedCipherSuites(): Array<String> = real.supportedCipherSuites
    override fun createSocket(host: String?, port: Int) = throw UnsupportedOperationException()
    override fun createSocket(host: String?, port: Int, local: InetAddress?, localPort: Int) = throw UnsupportedOperationException()
    override fun createSocket(host: InetAddress?, port: Int) = throw UnsupportedOperationException()
    override fun createSocket(host: InetAddress?, port: Int, local: InetAddress?, localPort: Int) = throw UnsupportedOperationException()
}

/** The phone's sockets, counted. [patienceMs] shortens the wait for an answer. */
private class Watched : SocketFactory() {
    private val all = CopyOnWriteArrayList<Socket>()
    @Volatile var patienceMs = 0
    @Volatile var most = 0
    /** The longest wait set on the newest socket, in milliseconds. */
    @Volatile var longestWait = 0
    fun open() = all.count { !it.isClosed }
    override fun createSocket(): Socket = object : Socket() {
        override fun setSoTimeout(ms: Int) { longestWait = maxOf(longestWait, ms); super.setSoTimeout(if (patienceMs > 0) patienceMs else ms) }
    }.also { synchronized(this) { longestWait = 0; all += it; most = maxOf(most, open()) } }
    override fun createSocket(host: String?, port: Int) = throw UnsupportedOperationException()
    override fun createSocket(host: String?, port: Int, local: InetAddress?, localPort: Int) = throw UnsupportedOperationException()
    override fun createSocket(host: InetAddress?, port: Int) = throw UnsupportedOperationException()
    override fun createSocket(host: InetAddress?, port: Int, local: InetAddress?, localPort: Int) = throw UnsupportedOperationException()
}
