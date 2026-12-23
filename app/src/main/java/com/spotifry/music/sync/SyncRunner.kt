package com.spotifry.music.sync

import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.spotifry.music.data.BadgeSeen
import com.spotifry.music.data.Log
import com.spotifry.music.data.RadioFavourites
import com.spotifry.music.data.RestoreQueue
import com.spotifry.music.data.Settings
import com.spotifry.music.data.db.AppDatabase
import com.spotifry.music.data.sync.AnswerTooBig
import com.spotifry.music.data.sync.Hello
import com.spotifry.music.data.sync.PairCode
import com.spotifry.music.data.sync.PairState
import com.spotifry.music.data.sync.SYNC_PORT
import com.spotifry.music.data.sync.SYNC_STAMP
import com.spotifry.music.data.sync.SyncAnswer
import com.spotifry.music.data.sync.SyncApply
import com.spotifry.music.data.sync.SyncChanges
import com.spotifry.music.data.sync.SyncClient
import com.spotifry.music.data.sync.SyncFailed
import com.spotifry.music.data.sync.SyncOp
import com.spotifry.music.data.sync.SyncOutside
import com.spotifry.music.data.sync.SyncReply
import com.spotifry.music.data.sync.UpdateNeeded
import com.spotifry.music.data.sync.findDesktops
import com.spotifry.music.data.sync.isSyncSetting
import com.spotifry.music.data.sync.pairDigits
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.IOException
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.SocketFactory

private const val SETTLE_MS = 5_000L
private const val CHECK_MS = 60_000L
private const val POLL_MS = 1_000L
/** Android names the network a moment after it is asked, and Wi-Fi can go for a moment. */
private const val FIND_WIFI_MS = 3_000L
/** The desktop gives its user 120 s and keeps the outcome for 2 more minutes: a little longer than the first still gets it. */
private const val LOST_MS = 130_000L
private val WAIT_AFTER_FAILURE_MS = listOf(1L, 2L, 5L, 10L).map { it * 60_000 }
private const val LISTENS = "listens"
private val TABLES = arrayOf("songs", "playlists", "playlist_songs", "history", "plays", LISTENS, "song_notes")

sealed interface SyncStatus {
    /** Nothing has been read yet since the app started. */
    data object Loading : SyncStatus
    data object NotPaired : SyncStatus
    data object Idle : SyncStatus
    data object Syncing : SyncStatus
    /** The desktop is asking its user. */
    data object WaitingForDesktop : SyncStatus
    data object NoWifi : SyncStatus
    data object CantConnect : SyncStatus
    /** It failed for another reason than reaching the desktop. */
    data object NotFinished : SyncStatus
    /** [desktop]: the desktop app is the old one, otherwise this one. */
    data class UpdateNeeded(val desktop: Boolean) : SyncStatus
}

/** [desktop]: its name. [asking]: what this phone would lose, until [SyncRunner.answer]. [newAddOns]: names of add-ons sync brought since the app started that are still off. */
data class SyncView(
    val status: SyncStatus = SyncStatus.Loading, val desktop: String? = null, val lastAt: Long? = null,
    val asking: SyncAnswer.Ask? = null, val newAddOns: List<String> = emptyList(),
)

sealed interface PairResult {
    data object Paired : PairResult
    /** The desktop's user said no, or didn't answer in time. */
    data object Refused : PairResult
    /** The code was used, is too old, or is wrong. */
    data object CodeExpired : PairResult
    data object CantConnect : PairResult
    /** [desktop]: as in [SyncStatus.UpdateNeeded]. */
    data class UpdateNeeded(val desktop: Boolean) : PairResult
}

/** Ties connections to one Wi-Fi network, so neither mobile data nor a VPN can carry them. */
class Wifi(val sockets: SocketFactory, val bind: (DatagramSocket) -> Unit)

/** Uses whichever Wi-Fi [now] gives: after a drop the same Wi-Fi is another network to Android. */
private class CurrentWifi(private val now: () -> Wifi?) : SocketFactory() {
    private val real get() = (now() ?: throw IOException("no Wi-Fi")).sockets
    override fun createSocket(): Socket = real.createSocket()
    override fun createSocket(host: String?, port: Int): Socket = real.createSocket(host, port)
    override fun createSocket(host: String?, port: Int, from: InetAddress?, fromPort: Int): Socket = real.createSocket(host, port, from, fromPort)
    override fun createSocket(host: InetAddress?, port: Int): Socket = real.createSocket(host, port)
    override fun createSocket(host: InetAddress?, port: Int, from: InetAddress?, fromPort: Int): Socket = real.createSocket(host, port, from, fromPort)
}

/** The Wi-Fi the phone is on, null for none. A request leaves out VPNs by itself, also one that runs over Wi-Fi. */
fun ConnectivityManager.wifi(): Flow<Wifi?> = callbackFlow<Network?> {
    trySend(null)
    val here = LinkedHashSet<Network>()
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { here += network; trySend(here.last()) }
        override fun onLost(network: Network) { here -= network; trySend(here.lastOrNull()) }
    }
    val registered = try {
        registerNetworkCallback(NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), callback)
        true
    } catch (e: RuntimeException) { false } // Android can refuse, for example after too many requests: then there is no Wi-Fi
    awaitClose { if (registered) unregisterNetworkCallback(callback) }
}.distinctUntilChanged().map { n -> n?.let { Wifi(it.socketFactory) { socket -> it.bindSocket(socket) } } }

/** Syncs with the paired desktop while the app is on screen. [lock] is shared with the backups: a restore and a sync never overlap. */
class SyncRunner(
    private val db: AppDatabase, private val outside: SyncOutside, waiting: RestoreQueue, private val settings: Settings, radio: RadioFavourites,
    private val app: SharedPreferences, private val trims: SharedPreferences, private val lock: Mutex, private val wifi: Flow<Wifi?>,
    private val keys: PhoneKey = SyncKeys, private val phoneName: () -> String,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO), private val now: () -> Long = System::currentTimeMillis,
    private val port: Int = SYNC_PORT, private val find: (Wifi) -> List<String> = { w -> findDesktops(w.bind).mapNotNull { it.hostAddress } },
) {
    private enum class Next { CHECK, WAITING, FAILED, NO_WIFI, STOPPED }

    private val dao = db.sync()
    private val applier = SyncApply(db, outside, waiting, settings, radio)
    private val _view = MutableStateFlow(SyncView())
    val view: StateFlow<SyncView> = _view

    /** A reason to sync now, whatever the wait. */
    private val wake = Channel<Unit>(Channel.CONFLATED)
    /** Something was edited, and nothing more for [SETTLE_MS]. */
    private val edited = Channel<Unit>(Channel.CONFLATED)
    /** Something may differ from the shared copy. Applying a sync sets it too: only comparing tells an edit from that. */
    private val touched = AtomicBoolean()
    private val holds = MutableStateFlow(0)
    private val network = MutableStateFlow<Wifi?>(null)
    @Volatile private var running: Job? = null
    /** The listener's answer until the desktop has replied to it. In memory only: it belongs to the question just asked. */
    @Volatile private var answer: Pair<String, Boolean>? = null
    /** Held while [answer] and the question shown change together. */
    private val asked = Any()
    /** True while looking for the desktop. */
    @Volatile private var reaching = false
    /** Links of the add-ons sync brought. */
    @Volatile private var arrived = emptySet<String>()

    fun syncNow() { wake.trySend(Unit) }

    /** [token]: of the question that was read. An answer to any other than the current one does nothing. */
    fun answer(token: String, remove: Boolean) {
        synchronized(asked) {
            if (_view.value.asking?.token != token) return
            answer = token to remove
            _view.update { it.copy(asking = null) }
        }
        syncNow()
    }

    /** Nothing is applied until this is closed. */
    fun hold(): AutoCloseable {
        holds.update { it + 1 }
        val held = AtomicBoolean(true)
        return AutoCloseable { if (held.getAndSet(false)) holds.update { it - 1 } }
    }

    /** Runs until cancelled. */
    @OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
    suspend fun whileOnScreen(): Unit = coroutineScope {
        _view.update { if (it.status == SyncStatus.NoWifi) it.copy(status = SyncStatus.Loading) else it } // that was then
        launch { wifi.collect { network.value = it; syncNow() } }
        launch { edits().debounce(SETTLE_MS).collect { edited.trySend(Unit) } }
        launch { settings.addOns.collect { showNewAddOns() } }
        wake.receive() // the network is known now
        var all = true
        var failures = 0
        while (true) {
            var next = Next.STOPPED
            val job = launch { next = sync(all) }
            running = job
            job.join()
            failures = if (next == Next.FAILED) failures + 1 else 0
            all = when (next) {
                Next.CHECK -> select { wake.onReceive { true }; edited.onReceive { false }; onTimeout(CHECK_MS) { false } }
                Next.WAITING -> { withTimeoutOrNull(CHECK_MS) { wake.receive() }; true }
                Next.FAILED -> { withTimeoutOrNull(WAIT_AFTER_FAILURE_MS[minOf(failures, WAIT_AFTER_FAILURE_MS.size) - 1]) { wake.receive() }; true }
                Next.NO_WIFI -> {
                    if (withTimeoutOrNull(FIND_WIFI_MS) { network.filterNotNull().first() } == null) {
                        _view.update { if (it.status == SyncStatus.NotPaired) it else it.copy(status = SyncStatus.NoWifi) } // unpaired meanwhile
                    }
                    wake.receive() // its return is one
                    true
                }
                Next.STOPPED -> { wake.receive(); true }
            }
        }
    }

    private fun edits(): Flow<Any> = merge(
        // a playing song updates its line every 10 s: that alone waits for the light check
        db.invalidationTracker.createFlow(*TABLES, emitInitialState = false).onEach { touched.set(true) }.filter { it != setOf(LISTENS) },
        app.edits(::isSyncSetting).onEach { touched.set(true) },
        trims.edits { it != SYNC_STAMP }.onEach { touched.set(true) },
    )

    private fun SharedPreferences.edits(counts: (String) -> Boolean): Flow<Unit> = callbackFlow {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key -> if (key == null || counts(key)) trySend(Unit) }
        registerOnSharedPreferenceChangeListener(listener)
        awaitClose { unregisterOnSharedPreferenceChangeListener(listener) }
    }

    private fun status(s: SyncStatus) = _view.update { it.copy(status = s) }
    private fun showNewAddOns() = _view.update { v -> v.copy(newAddOns = settings.addOns.value.filter { !it.on && it.base in arrived }.map { it.name }) }

    /** Not [all]: only if something changed here or on the desktop. */
    private suspend fun sync(all: Boolean): Next = withContext(Dispatchers.IO) {
        lock.withLock {
            try { attempt(all) } catch (e: CancellationException) { throw e } catch (e: Exception) { failed(e) } catch (e: OutOfMemoryError) {
                failed(e) // a big library or its pictures can be too much for this phone
            }
        }
    }

    private fun failed(e: Throwable): Next {
        logBug(e)
        if (e !is UpdateNeeded && network.value == null) return Next.NO_WIFI
        status(if (e is UpdateNeeded) SyncStatus.UpdateNeeded(e.desktop) else if (reaching) SyncStatus.CantConnect else SyncStatus.NotFinished)
        return Next.FAILED
    }

    /** Only the kind: the error log is pasted into public bug reports. */
    private fun logBug(e: Throwable) { if (e !is IOException || e is AnswerTooBig) Log.w("sync", e.javaClass.name) }

    private suspend fun attempt(all: Boolean): Next {
        reaching = false
        applier.finishLeftovers()
        val row = dao.pair()
        val key = row?.let { keys.get() }
        val desktop = row?.let { applier.paired(key?.id) }
        if (row == null || key == null || desktop == null) { unpaired(); return Next.STOPPED }
        _view.update { it.copy(desktop = row.name, lastAt = row.lastAt) }
        val wifi = network.value ?: return Next.NO_WIFI
        val changes = if (!all && touched.get()) read().takeIf { it.first || it.set.isNotEmpty() || it.gone.isNotEmpty() || it.keep.isNotEmpty() } else null
        if (all || changes != null) status(SyncStatus.Syncing)
        SyncClient(key, desktop, wifi.sockets, port).use { client ->
            reaching = true
            val hello = greet(client, wifi, row.address)
            reaching = false
            if (all || changes != null || hello.changed) {
                status(SyncStatus.Syncing)
                exchange(client, changes ?: read())?.let { return it }
            }
        }
        val at = now()
        dao.putLastAt(at)
        _view.update { it.copy(status = SyncStatus.Idle, lastAt = at) }
        return Next.CHECK
    }

    private suspend fun read(): SyncChanges { touched.set(false); return dao.changes(outside) }

    private fun unpaired() {
        answer = null
        _view.update { SyncView(SyncStatus.NotPaired, newAddOns = it.newAddOns) }
    }

    /** The last address first: asking the network takes 2 s. */
    private suspend fun greet(client: SyncClient, wifi: Wifi, last: String?): Hello {
        for (host in sequence { yield(last); yieldAll(find(wifi)) }.filterNotNull().distinct()) {
            val hello = try { client.hello(host) } catch (e: IOException) {
                if (e is SyncFailed || e is UpdateNeeded) throw e // that was the desktop
                continue
            }
            if (host != last) dao.putAddress(host)
            return hello
        }
        throw IOException("no desktop found")
    }

    /** Null when both devices hold the same. */
    private suspend fun exchange(client: SyncClient, first: SyncChanges): Next? {
        var changes = first
        var restarted = false
        while (true) {
            val sent = answer
            val reply = client.sync(if (changes.first) null else dao.pair()?.syncId, changes, sent)
            synchronized(asked) {
                val ask = reply as? SyncAnswer.Ask
                // one given meanwhile goes with the next sync, but never for another question
                if (answer === sent || ask != null && ask.token != answer?.first) answer = null
                _view.update { v -> v.copy(asking = ask.takeIf { answer == null }) }
            }
            when (reply) {
                SyncAnswer.Same -> { dao.same(changes.library.localCounts); return null }
                SyncAnswer.Waiting -> { status(SyncStatus.WaitingForDesktop); return Next.WAITING }
                is SyncAnswer.Ask -> { status(SyncStatus.Idle); return Next.STOPPED }
                SyncAnswer.Restart -> {
                    if (restarted) throw IOException("the desktop keeps starting over")
                    restarted = true
                    applier.finishLeftovers()
                    dao.startOver()
                    changes = read()
                }
                is SyncAnswer.Apply -> { take(client, reply.reply, changes); return null }
            }
        }
    }

    private suspend fun take(client: SyncClient, reply: SyncReply, changes: SyncChanges) {
        val pictures = HashMap<String, ByteString>()
        for (hash in reply.ops.flatMapTo(LinkedHashSet(), ::picturesIn)) if (outside.pictureFile(hash) == null) {
            try { pictures[hash] = client.picture(hash) } catch (e: SyncFailed) { if (e.code != 404) throw e }
        }
        for (hash in reply.want) outside.pictureFile(hash)?.let { client.sendPicture(hash, it.readBytes().toByteString()) }
        holds.first { it == 0 }
        // together: leaving the screen just after the applying must not skip what belongs to it
        withContext(NonCancellable) {
            applier.apply(reply, changes.library, pictures)
            if (changes.first) settings.setBadgesSeen(BadgeSeen.ALL) // badges earned by the other device's listening are not news
            arrived = arrived + reply.ops.filter { it.item.kind == "addOn" && it.old == null && it.new != null }.map { it.item.key }
            showNewAddOns()
        }
        client.done(reply.syncId)
    }

    private fun picturesIn(op: SyncOp): List<String> {
        val new = op.new?.takeIf { op.item.kind == "playlist" || op.item.kind == "artistName" }?.let(::JSONObject) ?: return emptyList()
        return listOf("cover", "nameLogo", "logoFile").mapNotNull { new.opt(it) as? String }
    }

    // pairing

    /** [onDigits] gets the 6 digits once the desktop has accepted the code. Cancelling saves nothing. */
    suspend fun pair(code: PairCode, onDigits: (String) -> Unit): PairResult = try {
        coroutineScope {
            val network = MutableStateFlow<Wifi?>(null)
            val follow = launch { wifi.collect { network.value = it } }
            try { pair(code, network, onDigits) } finally { follow.cancel() }
        }
    } catch (e: CancellationException) { throw e } catch (e: Exception) {
        logBug(e)
        if (e is UpdateNeeded) PairResult.UpdateNeeded(e.desktop) else PairResult.CantConnect
    }

    private suspend fun pair(code: PairCode, network: StateFlow<Wifi?>, onDigits: (String) -> Unit): PairResult {
        val key = withContext(Dispatchers.IO) { keys.get() ?: keys.create() }
        withTimeoutOrNull(FIND_WIFI_MS) { network.filterNotNull().first() } ?: throw IOException("no Wi-Fi")
        withContext(Dispatchers.IO) { SyncClient(key, code.desktop, CurrentWifi { network.value }, code.port) }.use { client ->
            val (host, name) = try { meet(client, code) } catch (e: SyncFailed) { if (e.code == 403) return PairResult.CodeExpired else throw e }
            onDigits(pairDigits(code.desktop, key.id, code.secret))
            val paired = try { verdict(client) } catch (e: SyncFailed) { if (e.code == 403) PairState.REFUSED else throw e }
            if (paired == PairState.PAIRED) save(code, key.id, name, host)
            return if (paired == PairState.PAIRED) PairResult.Paired else PairResult.Refused
        }
    }

    /** What the desktop's user said, however long that takes: the desktop ends it. A dropped connection says nothing until [LOST_MS] have passed. */
    private suspend fun verdict(client: SyncClient): PairState = coroutineScope {
        val limit = launch { delay(LOST_MS) }
        var state = PairState.WAITING
        while (true) {
            try { state = client.pairState() } catch (e: IOException) { if (e is SyncFailed || e is UpdateNeeded || limit.isCompleted) throw e }
            if (state != PairState.WAITING) break
            delay(POLL_MS)
        }
        limit.cancel()
        state
    }

    /** The first address of the code that answers, and the desktop's name. */
    private suspend fun meet(client: SyncClient, code: PairCode): Pair<String, String> {
        for (host in code.hosts) try { return host to client.pair(host, code.secret, phoneName()) } catch (e: IOException) {
            if (e is SyncFailed || e is UpdateNeeded) throw e
        }
        throw IOException("no address of the code answered")
    }

    private suspend fun save(code: PairCode, phone: ByteArray, name: String, host: String) {
        try {
            running?.cancelAndJoin() // it may still be applying the old desktop's answer
            lock.withLock {
                currentCoroutineContext().ensureActive()
                applier.pair(code.desktop, phone, name, host)
                answer = null
                _view.update { SyncView(SyncStatus.Idle, name, newAddOns = it.newAddOns) }
            }
        } finally { syncNow() }
    }

    fun unpair() {
        scope.launch {
            running?.cancelAndJoin() // closes its connection too
            try {
                lock.withLock { applier.unpair(); unpaired(); keys.delete() }
            } catch (e: CancellationException) { throw e } catch (e: Exception) { logBug(e) }
            syncNow()
        }
    }
}
