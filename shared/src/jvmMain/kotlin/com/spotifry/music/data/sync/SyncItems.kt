package com.spotifry.music.data.sync

import com.spotifry.music.data.LOCAL_PREFIX
import com.spotifry.music.data.Settings
import com.spotifry.music.data.source.Song
import com.spotifry.music.data.source.isPathSafeId
import okio.utf8Size
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal

data class ItemKey(val kind: String, val key: String)

/** Everything that syncs, one row each. The value is [canonical] JSON, so equal values are equal text. */
typealias Items = Map<ItemKey, String>

internal const val MAX_TEXT = 16 * 1024
private const val MAX_PROFILE_TEXT = 4 * 1024
internal fun maxText(k: ItemKey) = if (k.kind == "profile" && (k.key == Settings.NAME || k.key == Settings.BIO)) MAX_PROFILE_TEXT else MAX_TEXT
/** Kinds whose key is a song id. */
internal val SONG_KEYED = setOf("saved", "note", "trim", "play", "history", "notSuggested", "lyricsShift", "lyricsPick")
internal val LISTENING = setOf("play", "listen", "history")
internal val CLEARED = ItemKey("cleared", "listening")

/** The year 2100, in milliseconds. */
private const val MAX_TIME = 4_102_444_800_000
/** The field that holds a kind's time; a `listen` has it as its key. */
private val TIME_FIELD = mapOf(
    "playlist" to "createdAt", "member" to "addedAt", "saved" to "savedAt", "note" to "editedAt", "play" to "lastPlayedAt", "history" to "playedAt", "cleared" to "at",
)
/** The numbers the other side takes only from 0 up. */
private val COUNT_FIELD = mapOf("play" to "count", "listen" to "secondsHeard")
internal fun isTime(v: Any?) = (v is Int || v is Long) && (v as Number).toLong() in 0..MAX_TIME
/** True for a kind without a time. [field] reads the value. */
internal fun timeFits(k: ItemKey, field: (String) -> Any?) = if (k.kind == "listen") isTime(k.key.toLongOrNull()) else TIME_FIELD[k.kind]?.let { isTime(field(it)) } ?: true

/** Clears are compared by this only: the two devices may hold another time for the same one. */
internal fun clearId(marker: String?) = marker?.let { JSONObject(it).getString("id") }

internal fun JSONObject.fields(): Map<String, Any?> = keys().asSequence().associateWith { opt(it) }
internal fun JSONArray.list(): List<Any?> = List(length()) { opt(it) }

/** JSON with sorted keys and without null fields: an absent field equals null. */
fun canonical(value: Any?): String = when (value) {
    null, JSONObject.NULL -> "null"
    is JSONObject -> canonical(value.fields())
    is JSONArray -> canonical(value.list())
    is Map<*, *> -> value.entries.filter { it.value != null && it.value != JSONObject.NULL }.sortedBy { it.key as String }
        .joinToString(",", "{", "}") { (k, v) -> "${JSONObject.quote(k as String)}:${canonical(v)}" }
    is Iterable<*> -> value.joinToString(",", "[", "]") { canonical(it) }
    // 100, 100.0 and 1e2 are one number; a huge exponent stays an exponent
    is Number -> BigDecimal(value.toString()).stripTrailingZeros().let { if (it.scale() in -18..0) it.toPlainString() else it.toString() }
    is Boolean -> value.toString()
    else -> JSONObject.quote(value as String)
}

internal fun fits(value: Any?, max: Int = MAX_TEXT): Boolean = when (value) {
    is String -> value.utf8Size() <= max
    is JSONObject -> fits(value.fields(), max)
    is JSONArray -> fits(value.list(), max)
    is Map<*, *> -> value.all { (k, v) -> fits(k, max) && fits(v, max) }
    is Iterable<*> -> value.all { fits(it, max) }
    else -> true
}

/** False for `local:` ids too: those never sync. */
internal fun isSyncId(id: String) = isPathSafeId(id) && fits(id)

/** Stored for a song id that arrived without details; real details replace it later. */
internal fun isPlaceholder(s: Song) = s.title == s.id && s.artist.isEmpty() && s.durationSec == 0L && s.thumbnailUrl == null

/** The desktop keeps a length in 32 bits; any other becomes unknown instead of refusing the message. */
internal fun syncSeconds(s: Long) = if (s in 0..4_294_967_295) s else 0

/** Only details worth sending: the receiver copes with an id that has none. */
internal fun hasSyncDetails(s: Song) = !isPlaceholder(s) && fits(listOf(s.title, s.artist, s.thumbnailUrl))

/** The library as items. [localCounts]: playlist uid to the number of `local:` songs in it. */
class SyncLibrary(
    val items: Items,
    val localCounts: Map<String, Int>,
    /** Items here that fail the format's checks: neither sent nor reported gone. A playlist here covers its members and order. */
    val leftOut: Set<ItemKey> = emptySet(),
    /** Kinds with an entry that can't be read, so an item missing from them may still be there. */
    val unread: Set<String> = emptySet(),
) {
    internal fun leavesOut(k: ItemKey) = k in leftOut ||
        (k.kind == "member" || k.kind == "order") && ItemKey("playlist", k.key.substringBefore('/')) in leftOut
}

/** [first]: there is no shared copy, so syncId is sent as null. [library]: what they were read from, for [SyncApply.apply]; reading it again could miss an edit. */
class SyncChanges(val set: Items, val gone: Set<ItemKey>, val keep: Set<String>, val songs: List<Song>, val first: Boolean, val library: SyncLibrary)

/** Without [SyncChanges.songs] and [SyncChanges.first], which only the database knows. */
fun differences(copy: Items, now: SyncLibrary, localBefore: Map<String, Int>): SyncChanges {
    val cleared = clearId(now.items[CLEARED]).let { it != null && it != clearId(copy[CLEARED]) }
    val set = now.items.filter { (k, v) ->
        when (k.kind) {
            "saved" -> k !in copy // each device stamps its own download time
            CLEARED.kind -> cleared
            in LISTENING -> cleared || copy[k] != v // after a clear, one that isn't listed counts as gone
            else -> copy[k] != v
        }
    }
    val gone = copy.keys.filterTo(HashSet()) {
        it.kind != "saved" && it.kind !in LISTENING && it != CLEARED && it !in now.items && !now.leavesOut(it) && it.kind !in now.unread
    }
    val keep = now.localCounts.filter { (uid, n) -> n > (localBefore[uid] ?: 0) && !uid.startsWith(NEW_PLAYLIST) }.keys
    return SyncChanges(set, gone, keep, emptyList(), false, now)
}

/** Before the id of a playlist the desktop hasn't given a uid yet. */
internal const val NEW_PLAYLIST = "new:"

/** The song ids an item names. */
internal fun songIds(k: ItemKey, value: String): List<String> = when (k.kind) {
    "member" -> listOf(k.key.substringAfter('/'))
    "listen" -> listOf(JSONObject(value).getString("songId"))
    "order" -> JSONArray(value).list().map { it as String }
    in SONG_KEYED -> listOf(k.key)
    else -> emptyList()
}

/** Collects items as they are read. */
internal class FoundItems {
    val items = LinkedHashMap<ItemKey, String>()
    val leftOut = HashSet<ItemKey>()
    val unread = HashSet<String>()
    /** Kinds kept in one list that can't be read at all, so nothing can be added to it either. */
    val closed = HashSet<String>()
    /** Items with a picture that can't be sent, and the field it belongs in. */
    val missing = ArrayList<Pair<ItemKey, String>>()

    /** The first item under a key counts. [song]: the song id it names, when that isn't the key. */
    fun put(kind: String, key: String, value: Any?, song: String? = key.takeIf { kind in SONG_KEYED }) {
        val k = ItemKey(kind, key)
        if (k in items || k in leftOut) return
        val fits = (song == null || isSyncId(song)) && fits(key) && fits(value, maxText(k)) && timeFits(k) { (value as Map<*, *>)[it] } &&
            COUNT_FIELD[kind]?.let { (value as Map<*, *>)[it] as Int >= 0 } ?: true
        if (fits) items[k] = canonical(value) else leftOut += k
    }

    /** A setting of its own: [value] is null when it has the wrong type. */
    fun putStored(kind: String, key: String, value: Any?) {
        // a local: song never syncs, so it can't hold removals back
        if (value != null) put(kind, key, value) else if (!key.startsWith(LOCAL_PREFIX)) { unread += kind; leftOut += ItemKey(kind, key) }
    }

    /** A missing picture file is not a removal: the hash both devices last agreed on stays. */
    fun fillMissing(copy: Items) = missing.forEach { (k, field) ->
        val before = copy[k]?.let { JSONObject(it).opt(field) as? String }
        items[k]?.let { if (before != null) items[k] = canonical(JSONObject(it).put(field, before)) }
    }
}
