package com.spotifry.music.data.sync

import com.spotifry.music.data.MAX_COVER_BYTES
import com.spotifry.music.data.source.read
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.CipherSuite
import okhttp3.ConnectionPool
import okhttp3.ConnectionSpec
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.TlsVersion
import okio.Buffer
import okio.ByteString
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString
import okio.utf8Size
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

const val SYNC_PORT = 47821
private const val VERSION = 1
private const val MAX_BODY = 32L * 1024 * 1024
/** For the short messages, so an address that accepts and then says nothing doesn't hold up the next one. */
private const val SHORT_CALL_S = 15L
/** For the rest, so a slow stranger at the desktop's address can't hold up syncing for good. */
private const val CALL_S = 600L
/** The desktop may plan or apply a whole library before it answers. */
private const val PATIENT_READ_S = 180L
private const val MAX_NAME = 200
/** Anyone on the Wi-Fi can answer the search, and each address is tried in turn. */
private const val MAX_FOUND = 5
private val JSON = "application/json".toMediaType()

/** This device's key. [id] is the SHA-256 of the public key. */
class SyncKey(val certificate: X509Certificate, val privateKey: PrivateKey) {
    val id: ByteArray = keyId(certificate)
}

private fun keyId(c: X509Certificate) = c.publicKey.encoded.toByteString().sha256().toByteArray()

// pairing

enum class PairState { WAITING, PAIRED, REFUSED }

/** What the desktop's QR code or copied text holds. */
class PairCode(val hosts: List<String>, val port: Int, val desktop: ByteArray, val secret: ByteArray)

private val PAIR_CODE = Regex("spotifry-sync:1\\?h=([0-9.,]+)&p=([0-9]{1,5})&k=([A-Za-z0-9_-]{43})&s=([A-Za-z0-9_-]{43})")

/** Null for anything else, also when one address isn't on a home network. */
fun parsePairCode(text: String): PairCode? {
    val (h, p, k, s) = PAIR_CODE.matchEntire(text.trim())?.destructured ?: return null
    val hosts = h.split(',')
    val port = p.toInt()
    if (port !in 1..65535 || !hosts.all(::isHomeAddress)) return null
    return PairCode(hosts, port, k.decodeBase64()!!.toByteArray(), s.decodeBase64()!!.toByteArray())
}

internal fun isHomeAddress(a: InetAddress) = a is Inet4Address && isHomeAddress(a.hostAddress)

/** Read from the digits: InetAddress could ask a name server. */
private fun isHomeAddress(host: String): Boolean {
    val n = host.split('.').map { part -> part.toIntOrNull()?.takeIf { it in 0..255 && it.toString() == part } ?: return false }
    if (n.size != 4) return false
    return n[0] == 10 || n[0] == 172 && n[1] in 16..31 || n[0] == 192 && n[1] == 168 || n[0] == 169 && n[1] == 254
}

/** The 6 digits both screens show, from the two key ids and the code's secret. */
fun pairDigits(desktop: ByteArray, phone: ByteArray, secret: ByteArray): String {
    val hash = Buffer().writeUtf8("spotifry-sync-1").write(desktop).write(phone).write(secret).sha256()
    return ((Buffer().write(hash).readInt().toLong() and 0xFFFFFFFFL) % 1_000_000).toString().padStart(6, '0')
}

/**
 * Asks the network where desktops are, for [waitMs]. Blocks. Anyone can answer, so only home addresses count, and only the
 * key check in [SyncClient] tells who it is. [bind] ties the socket to the Wi-Fi.
 */
fun findDesktops(bind: (DatagramSocket) -> Unit, waitMs: Int = 2_000): List<InetAddress> =
    askNetwork(bind, waitMs, InetSocketAddress(InetAddress.getByName("239.255.71.82"), SYNC_PORT))

/** [target] and [from] are here for the tests, whose fake desktop is on this computer. */
internal fun askNetwork(
    bind: (DatagramSocket) -> Unit, waitMs: Int, target: InetSocketAddress, from: (InetAddress) -> Boolean = ::isHomeAddress,
): List<InetAddress> = DatagramSocket().use { socket ->
    bind(socket)
    val ask = "SPOTIFRY-SYNC 1?".toByteArray()
    // twice: Wi-Fi loses packets, and an address counts once anyway
    repeat(2) { socket.send(DatagramPacket(ask, ask.size, target)) }
    val found = LinkedHashSet<InetAddress>()
    val until = System.nanoTime() + waitMs * 1_000_000L
    while (found.size < MAX_FOUND) {
        val left = (until - System.nanoTime()) / 1_000_000
        if (left <= 0) break
        socket.soTimeout = left.toInt()
        val p = DatagramPacket(ByteArray(64), 64)
        try { socket.receive(p) } catch (e: SocketTimeoutException) { break }
        if (String(p.data, 0, p.length) == "SPOTIFRY-SYNC 1 $SYNC_PORT" && from(p.address)) found += p.address
    }
    found.toList()
}

// the connection

/** The desktop answered with something other than 200, so nothing was applied. For [SyncClient.picture], 404 means it doesn't have it. */
class SyncFailed(val code: Int) : IOException("the desktop answered $code")

/** The two apps speak different versions; [desktop] tells which one is the older. */
class UpdateNeeded(val desktop: Boolean) : IOException("the ${if (desktop) "desktop" else "phone"} app is too old to sync")

/** The answer is over the format's limit, so nothing was applied. */
class AnswerTooBig : IOException("the answer is too big")

/** [changed]: the desktop has news. */
class Hello(val syncId: String?, val changed: Boolean)

sealed interface SyncAnswer {
    object Same : SyncAnswer
    object Restart : SyncAnswer
    /** The desktop is asking its user. */
    object Waiting : SyncAnswer
    class Apply(val reply: SyncReply) : SyncAnswer
    /** This phone would lose this much; the next [SyncClient.sync] brings the listener's answer with [token]. */
    class Ask(val token: String, val songs: Int, val playlists: Int, val notes: Int) : SyncAnswer
}

/**
 * Talks to the one desktop whose key id is [desktop], for one sync or one pairing. Throws [IOException] when that fails, and
 * [BadReply] for an answer that makes no sense; neither message holds a key, an address or anything from the library.
 */
class SyncClient(key: SyncKey, desktop: ByteArray, sockets: SocketFactory, private val port: Int = SYNC_PORT) : Closeable {
    /** Internal, so the tests can read the time limits of a running call. */
    internal val client: OkHttpClient
    /** Set once the desktop there has said hello. */
    @Volatile private var greeted: String? = null
    @Volatile private var pairing: String? = null
    private val patient: OkHttpClient
    /** A late first request after a second one could bring back what was removed, so the next waits until the last connection is closed. */
    private val one = Mutex()

    init {
        val trust = OnlyKey(desktop)
        // its own context, so no earlier connection is resumed without checking the key
        val tls = SSLContext.getInstance("TLS").apply { init(arrayOf(OneKey(key)), arrayOf(trust), null) }
        client = OkHttpClient.Builder().socketFactory(sockets).sslSocketFactory(tls.socketFactory, trust)
            .hostnameVerifier { _, _ -> true } // the exact key is checked; names mean nothing here
            .connectionSpecs(listOf(ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS).tlsVersions(TlsVersion.TLS_1_3, TlsVersion.TLS_1_2).cipherSuites(
                CipherSuite.TLS_AES_128_GCM_SHA256, CipherSuite.TLS_AES_256_GCM_SHA384, CipherSuite.TLS_CHACHA20_POLY1305_SHA256,
                CipherSuite.TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256, CipherSuite.TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384, CipherSuite.TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256,
            ).build()))
            .protocols(listOf(Protocol.HTTP_1_1)).proxy(Proxy.NO_PROXY).followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            // OkHttp repeats a request by itself when a busy server says "retry now"
            .addNetworkInterceptor { it.proceed(it.request()).newBuilder().removeHeader("Retry-After").build() }
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            // a code can name addresses the phone can't reach, and each is tried in turn; a big library needs the longer ones
            .connectTimeout(3, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).writeTimeout(60, TimeUnit.SECONDS)
            .callTimeout(CALL_S, TimeUnit.SECONDS).build()
        patient = client.newBuilder().readTimeout(PATIENT_READ_S, TimeUnit.SECONDS).build()
    }

    /** The first call of a sync: until it has worked, nothing from the library can be sent. */
    suspend fun hello(host: String): Hello {
        greeted = null
        val text = call(host, "GET", "hello", short = true).utf8()
        return readAnswer(text) { o ->
            checkVersion(o.getInt("v"))
            val syncId = o.opt("syncId").takeIf { it != JSONObject.NULL }
            if (syncId != null && syncId !is String) throw BadReply("bad syncId in the answer")
            Hello(syncId as String?, o.getBoolean("changed"))
        }.also { greeted = host }
    }

    /** [answer]: the token of a [SyncAnswer.Ask], and whether to remove. */
    suspend fun sync(syncId: String?, changes: SyncChanges, answer: Pair<String, Boolean>? = null): SyncAnswer = withContext(Dispatchers.IO) {
        val text = call(greetedHost(), "POST", "sync", message(syncId, changes, answer).toRequestBody(JSON), on = patient).utf8()
        readAnswer(text) { o ->
            when (o.opt("state")) {
                "same" -> SyncAnswer.Same
                "restart" -> SyncAnswer.Restart
                "waiting" -> SyncAnswer.Waiting
                "apply" -> SyncAnswer.Apply(readReply(o))
                "ask" -> SyncAnswer.Ask(o.text("token"), o.getInt("songs"), o.getInt("playlists"), o.getInt("notes"))
                else -> throw BadReply("bad state in the answer")
            }
        }
    }

    /** Throws [SyncFailed] with 404 when the desktop doesn't have it. The caller checks the bytes. */
    suspend fun picture(hash: String): ByteString = call(greetedHost(), "GET", "picture/$hash", limit = MAX_COVER_BYTES.toLong())

    suspend fun sendPicture(hash: String, bytes: ByteString) { call(greetedHost(), "PUT", "picture/$hash", bytes.toRequestBody()) }

    /** Everything is applied here, so the desktop can apply its side. */
    suspend fun done(syncId: String) { call(greetedHost(), "POST", "done", json("syncId" to syncId), on = patient) }

    /** The desktop's name. Only after this may the digits be shown. */
    suspend fun pair(host: String, secret: ByteArray, phoneName: String): String {
        pairing = null
        val body = json("v" to VERSION, "secret" to secret.toByteString().base64Url().trimEnd('='), "name" to allowedName(phoneName))
        return readAnswer(call(host, "POST", "pair", body, short = true).utf8()) { o ->
            o.text("name").also { if (it.isEmpty() || it.utf8Size() > MAX_NAME || it.any(Char::isISOControl)) throw BadReply("bad name in the answer") }
        }.also { pairing = host }
    }

    suspend fun pairState(): PairState = readAnswer(call(checkNotNull(pairing) { "pair first" }, "GET", "pair", short = true).utf8()) { o ->
        when (o.opt("state")) {
            "waiting" -> PairState.WAITING
            "paired" -> PairState.PAIRED
            "refused" -> PairState.REFUSED
            else -> throw BadReply("bad state in the answer")
        }
    }

    override fun close() {
        client.dispatcher.cancelAll()
        client.dispatcher.executorService.shutdown()
    }

    private fun greetedHost() = checkNotNull(greeted) { "nothing is sent before hello" }

    private suspend fun call(host: String, method: String, path: String, body: RequestBody? = null, limit: Long = MAX_BODY, short: Boolean = false, on: OkHttpClient = client): ByteString {
        val url = try {
            HttpUrl.Builder().scheme("https").host(host).port(port).addPathSegments("v1/$path").build()
        } catch (e: IllegalArgumentException) {
            throw IOException("the address can't be used")
        }
        val call = on.newCall(Request.Builder().url(url).method(method, body).build())
        if (short) call.timeout().timeout(SHORT_CALL_S, TimeUnit.SECONDS)
        return try {
            one.withLock { call.read { answer -> answer.use { r ->
                if (r.code != 200 && r.code != 426) throw SyncFailed(r.code)
                val source = r.body!!.source()
                // counted as it is read: an announced length can be wrong or missing
                if (source.request(limit + 1)) throw AnswerTooBig()
                val bytes = source.readByteString()
                if (r.code == 426) {
                    try { readAnswer(bytes.utf8()) { checkVersion(it.getInt("v")) } } catch (e: BadReply) { /* it doesn't say which */ }
                    throw SyncFailed(426)
                }
                bytes
            } } }
        } catch (e: IOException) {
            // only the kind of failure: the message and the cause can name the address or quote the answer
            throw if (e is SyncFailed || e is UpdateNeeded || e is AnswerTooBig) e else IOException("talking to the desktop failed: ${e.javaClass.simpleName}")
        }
    }
}

private fun checkVersion(desktop: Int) { if (desktop != VERSION) throw UpdateNeeded(desktop = desktop < VERSION) }

private fun JSONObject.text(name: String) = (opt(name) as? String)?.takeIf { fits(it) } ?: throw BadReply("bad $name in the answer")

/** [name] as the format allows it, cut between characters. */
private fun allowedName(name: String): String {
    val clean = name.filterNot(Char::isISOControl).trim()
    var end = 0
    while (end < clean.length) {
        val next = end + Character.charCount(clean.codePointAt(end))
        if (clean.utf8Size(0, next) > MAX_NAME) break
        end = next
    }
    return clean.substring(0, end).ifEmpty { "Phone" }
}

private fun json(vararg fields: Pair<String, Any>) = JSONObject(fields.toMap()).toString().toRequestBody(JSON)

/** Written piece by piece: the values are JSON already, and a whole library is too much to parse again. */
private fun message(syncId: String?, c: SyncChanges, answer: Pair<String, Boolean>?): ByteString {
    val out = Buffer()
    fun <T> list(name: String, all: Iterable<T>, one: (T) -> String) {
        out.writeUtf8(",\"$name\":[")
        all.forEachIndexed { i, v -> if (i > 0) out.writeUtf8(","); out.writeUtf8(one(v)) }
        out.writeUtf8("]")
    }
    fun name(k: ItemKey) = "\"kind\":${JSONObject.quote(k.kind)},\"key\":${JSONObject.quote(k.key)}"
    out.writeUtf8("{\"v\":$VERSION,\"syncId\":${syncId?.let(JSONObject::quote)}")
    list("set", c.set.entries) { (k, v) -> "{${name(k)},\"value\":$v}" }
    list("gone", c.gone) { "{${name(it)}}" }
    list("keep", c.keep, JSONObject::quote)
    list("songs", c.songs) { s ->
        JSONObject().put("id", s.id).put("title", s.title).put("artist", s.artist).put("durationSec", syncSeconds(s.durationSec)).put("thumbnailUrl", s.thumbnailUrl ?: JSONObject.NULL).toString()
    }
    if (answer != null) out.writeUtf8(",\"answer\":{\"token\":${JSONObject.quote(answer.first)},\"remove\":${answer.second}}")
    return out.writeUtf8("}").readByteString()
}

/** Trusts one public key, whatever name, date or signer its certificate has. */
private class OnlyKey(private val desktop: ByteArray) : X509TrustManager {
    override fun checkServerTrusted(chain: Array<out X509Certificate>, type: String?) {
        if (chain.isEmpty() || !keyId(chain[0]).contentEquals(desktop)) throw CertificateException("not the paired desktop")
    }
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, type: String?) = throw CertificateException("this side only connects")
    override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
}

/** Always offers [key]: the desktop's list of signers never names it. */
private class OneKey(private val key: SyncKey) : X509ExtendedKeyManager() {
    override fun chooseClientAlias(types: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = "sync"
    override fun getClientAliases(type: String?, issuers: Array<out Principal>?) = arrayOf("sync")
    override fun getCertificateChain(alias: String?) = arrayOf(key.certificate)
    override fun getPrivateKey(alias: String?) = key.privateKey
    override fun getServerAliases(type: String?, issuers: Array<out Principal>?): Array<String>? = null
    override fun chooseServerAlias(type: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null
}
