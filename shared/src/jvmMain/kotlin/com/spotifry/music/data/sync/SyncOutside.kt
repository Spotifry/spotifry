package com.spotifry.music.data.sync

import com.spotifry.music.data.MAX_COVER_BYTES
import com.spotifry.music.data.PickedArtist
import com.spotifry.music.data.Prefs
import com.spotifry.music.data.Settings
import com.spotifry.music.data.isJpeg
import com.spotifry.music.data.isPlainFileName
import com.spotifry.music.data.isPng
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/** What a picture not hashed before counts as where files can't be read: equal to no hash, so what it belongs to is left alone. */
private const val NOT_READ = "?"

/** In both settings files since the last first sync was made. A file without it was lost or replaced, so what it lacks was not removed. */
const val SYNC_STAMP = "sync_stamp"

private val SYNC_SETTINGS = setOf(
    Settings.NAME, Settings.BIO, Settings.FRAME, Settings.ARTISTS, Settings.ARTIST_NAMES, Settings.NOT_SUGGESTED, Settings.ADD_ONS, Settings.RADIO_FAVOURITES,
)
/** Whether [SyncOutside.read] looks at this key of the "app" settings. */
fun isSyncSetting(key: String) = key in SYNC_SETTINGS || key.startsWith(Settings.LYRICS_SHIFT) || key.startsWith(Settings.LYRICS_PICK)

/** The part of the library kept outside music.db. Stored text is read raw, so values from a newer app survive. */
class SyncOutside(private val app: Prefs, private val trims: Prefs, internal val playlistCovers: File, internal val playlistLogos: File, internal val artistLogos: File) {
    private val hashes = ConcurrentHashMap<String, String>()

    val stamped: Boolean get() = app.contains(SYNC_STAMP) && trims.contains(SYNC_STAMP)

    /** Only for a first sync: later it would hide a lost file. */
    internal fun stamp() = listOf(app, trims).forEach { check(it.edit().putString(SYNC_STAMP, "1").commit()) { "stamp not written" } }

    fun items(): Items = read().items

    /** [hash]: how a picture's hash is found; [knownHash] where files can't be read. */
    internal fun read(hash: (File) -> String? = ::pictureHash) = FoundItems().apply {
        trims.all.forEach { (song, v) -> if (song != SYNC_STAMP) putStored("trim", song, v as? String) }
        val stored = app.all
        for (key in listOf(Settings.NAME, Settings.BIO, Settings.FRAME)) {
            val v = stored[key] ?: continue
            putStored("profile", key, v as? String)
        }
        lines("artist", stored[Settings.ARTISTS], 3).forEach { (name, url, thumb) ->
            put("artist", PickedArtist(name, url, null).key, mapOf("name" to name, "url" to url, "thumbnailUrl" to thumb.ifEmpty { null }))
        }
        // one line per key before looking at pictures: a second line's missing logo says nothing about the first
        lines("artistName", stored[Settings.ARTIST_NAMES], 5).distinctBy { it[0] }.forEach { (key, show, style, logo, tint) ->
            put("artistName", key, mapOf(
                "show" to show.ifEmpty { null }, "style" to style,
                "logoFile" to picture(ItemKey("artistName", key), "logoFile", artistLogos, logo, hash),
                "tint" to when (tint) { "1" -> true; "0" -> false; else -> null },
            ))
        }
        when (val v = stored[Settings.NOT_SUGGESTED]) {
            null -> {}
            is Set<*> -> v.forEach { put("notSuggested", it as String, true) }
            else -> { unread += "notSuggested"; closed += "notSuggested" }
        }
        objects("addOn", stored[Settings.ADD_ONS]) { o ->
            val base = o.opt("base") as? String
            val name = o.opt("name") as? String
            if (base != null && name != null) base to mapOf("name" to name, "base" to base) else null
        }
        objects("station", stored[Settings.RADIO_FAVOURITES]) { o -> (o.opt("stationuuid") as? String)?.let { it to o } }
        stored.forEach { (key, v) ->
            if (key.startsWith(Settings.LYRICS_SHIFT)) putStored("lyricsShift", key.removePrefix(Settings.LYRICS_SHIFT), v as? Int)
            if (key.startsWith(Settings.LYRICS_PICK)) putStored("lyricsPick", key.removePrefix(Settings.LYRICS_PICK), v as? String)
        }
    }

    /** Tab-separated lines of [size] fields with a name in the first; blank lines hold nothing. */
    private fun FoundItems.lines(kind: String, stored: Any?, size: Int): List<List<String>> {
        if (stored != null && stored !is String) { unread += kind; closed += kind }
        val (good, bad) = (stored as? String).orEmpty().lines().filter { it.isNotBlank() }.map { it.split('\t') }
            .partition { it.size == size && it[0].isNotBlank() }
        if (bad.isNotEmpty()) unread += kind
        return good
    }

    private fun FoundItems.objects(kind: String, stored: Any?, read: (JSONObject) -> Pair<String, Any>?) {
        if (stored == null || stored is String && stored.isBlank()) return
        val list = (stored as? String)?.let { runCatching { JSONArray(it) }.getOrNull() }
        if (list == null) { unread += kind; closed += kind; return }
        for (i in 0 until list.length()) {
            // canonical fails on NaN, which Android's parser lets through
            val entry = runCatching { list.optJSONObject(i)?.let(read)?.also { canonical(it.second) } }.getOrNull()
            if (entry == null) unread += kind else put(kind, entry.first, entry.second)
        }
    }

    /** The hash of [name] in [dir]; one that can't be sent is null and noted as missing. */
    internal fun FoundItems.picture(item: ItemKey, field: String, dir: File, name: String?, hash: (File) -> String?): String? {
        if (name.isNullOrEmpty()) return null
        return name.takeIf(::isPlainFileName)?.let { hash(File(dir, it)) }.also { if (it == null) missing += item to field }
    }

    /** Null for a file that is missing or can't be sent. Reads the file the first time, so never call it inside a transaction. */
    fun pictureHash(file: File): String? = pictureHash(file, read = true)

    /** The same without reading: a file nobody hashed yet gives [NOT_READ]. */
    internal fun knownHash(file: File): String? = pictureHash(file, read = false)

    private fun pictureHash(file: File, read: Boolean): String? {
        val size = file.length()
        if (!file.isFile || size > MAX_COVER_BYTES) return null
        val id = "${file.path}|$size|${file.lastModified()}"
        // "" for a file that can't be sent: it must not look like one nobody examined
        val hash = hashes[id] ?: if (!read) return NOT_READ else {
            val bytes = try { file.readBytes().toByteString() } catch (e: IOException) { null }
            val usable = bytes != null && if (file.parentFile == playlistCovers) isJpeg(bytes) else isPng(bytes)
            (if (usable) bytes!!.sha256().hex() else "").also { hashes[id] = it }
        }
        return hash.ifEmpty { null }
    }

    /** A picture on this phone with that hash. */
    fun pictureFile(hash: String): File? =
        listOf(playlistCovers, playlistLogos, artistLogos).firstNotNullOfOrNull { dir -> dir.listFiles()?.firstOrNull { pictureHash(it) == hash } }

    /** The file names in the artist looks. */
    internal fun artistLogoNames(): List<String> = (app.all[Settings.ARTIST_NAMES] as? String).orEmpty().lines().mapNotNull { it.split('\t').getOrNull(3) }.filter { it.isNotEmpty() && isPlainFileName(it) }

    /** Writes trims that sync brought, already checked against what is here. Trims are read from the file each time, so nothing else needs to know. */
    internal fun applySynced(ops: List<SyncOp>) {
        val e = trims.edit()
        for (op in ops) if (op.new == null) e.remove(op.item.key) else e.putString(op.item.key, JSONTokener(op.new).nextValue() as String)
        check(e.commit()) { "trims not written" }
    }
}

/** [stored] lines with the one that [isIt] replaced by what [change] makes of it, removed (null), or added last. The other lines stay as they are. */
internal fun editLines(stored: String, isIt: (List<String>) -> Boolean, change: (List<String>?) -> List<String>?): String {
    val lines = stored.lines().filterTo(ArrayList()) { it.isNotBlank() }
    val at = lines.indexOfFirst { isIt(it.split('\t')) }
    val new = change(lines.getOrNull(at)?.split('\t'))?.joinToString("\t")
    when {
        new == null -> lines.removeAll { isIt(it.split('\t')) } // a second line with this key would take its place
        at < 0 -> lines += new
        else -> lines[at] = new
    }
    return lines.joinToString("\n")
}

/** The same for a JSON list of objects, found by [field]. A new one goes first or last. */
internal fun editObjects(stored: String, field: String, key: String, newFirst: Boolean, change: (JSONObject?) -> JSONObject?): String =
    editObjects(stored) { editObject(it, field, key, newFirst, change) }

/** Reads and writes the list once, for any number of [edits]. */
internal fun editObjects(stored: String, edits: (MutableList<Any?>) -> Unit): String =
    JSONArray((if (stored.isBlank()) ArrayList() else JSONArray(stored).list().toMutableList()).also(edits)).toString()

internal fun editObject(all: MutableList<Any?>, field: String, key: String, newFirst: Boolean, change: (JSONObject?) -> JSONObject?) {
    fun isIt(o: Any?) = (o as? JSONObject)?.opt(field) == key
    val at = all.indexOfFirst(::isIt)
    val new = change(all.getOrNull(at) as? JSONObject)
    when {
        new == null -> all.removeAll(::isIt)
        at >= 0 -> all[at] = new
        newFirst -> all.add(0, new)
        else -> all.add(new)
    }
}
