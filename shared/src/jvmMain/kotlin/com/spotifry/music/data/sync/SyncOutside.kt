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
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/** In both settings files once they have synced. A file without it was lost or replaced, so what it lacks was not removed. */
const val SYNC_STAMP = "sync_stamp"

/** The part of the library kept outside music.db. Stored text is read raw, so values from a newer app survive. */
class SyncOutside(private val app: Prefs, private val trims: Prefs, internal val playlistCovers: File, internal val playlistLogos: File, private val artistLogos: File) {
    private val hashes = ConcurrentHashMap<String, String>()

    val stamped: Boolean get() = app.contains(SYNC_STAMP) && trims.contains(SYNC_STAMP)

    fun items(): Items = read().items

    internal fun read() = FoundItems().apply {
        trims.all.forEach { (song, v) -> if (song != SYNC_STAMP) putStored("trim", song, v as? String) }
        val stored = app.all
        for (key in listOf(Settings.NAME, Settings.BIO, Settings.FRAME)) {
            val v = stored[key] ?: continue
            if (v is String) put("profile", key, v) else unread += "profile"
        }
        lines("artist", stored[Settings.ARTISTS], 3).forEach { (name, url, thumb) ->
            put("artist", PickedArtist(name, url, null).key, mapOf("name" to name, "url" to url, "thumbnailUrl" to thumb.ifEmpty { null }))
        }
        // one line per key before looking at pictures: a second line's missing logo says nothing about the first
        lines("artistName", stored[Settings.ARTIST_NAMES], 5).distinctBy { it[0] }.forEach { (key, show, style, logo, tint) ->
            put("artistName", key, mapOf(
                "show" to show.ifEmpty { null }, "style" to style,
                "logoFile" to picture(ItemKey("artistName", key), "logoFile", artistLogos, logo),
                "tint" to when (tint) { "1" -> true; "0" -> false; else -> null },
            ))
        }
        when (val v = stored["not_suggested"]) {
            null -> {}
            is Set<*> -> v.forEach { put("notSuggested", it as String, true) }
            else -> unread += "notSuggested"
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
        if (stored != null && stored !is String) unread += kind
        val (good, bad) = (stored as? String).orEmpty().lines().filter { it.isNotBlank() }.map { it.split('\t') }
            .partition { it.size == size && it[0].isNotBlank() }
        if (bad.isNotEmpty()) unread += kind
        return good
    }

    private fun FoundItems.objects(kind: String, stored: Any?, read: (JSONObject) -> Pair<String, Any>?) {
        if (stored == null || stored is String && stored.isBlank()) return
        val list = (stored as? String)?.let { runCatching { JSONArray(it) }.getOrNull() }
        if (list == null) { unread += kind; return }
        for (i in 0 until list.length()) {
            // canonical fails on NaN, which Android's parser lets through
            val entry = runCatching { list.optJSONObject(i)?.let(read)?.also { canonical(it.second) } }.getOrNull()
            if (entry == null) unread += kind else put(kind, entry.first, entry.second)
        }
    }

    /** The hash of [name] in [dir]; one that can't be sent is null and noted as missing. */
    internal fun FoundItems.picture(item: ItemKey, field: String, dir: File, name: String?): String? {
        if (name.isNullOrEmpty()) return null
        return name.takeIf(::isPlainFileName)?.let { pictureHash(File(dir, it)) }.also { if (it == null) missing += item to field }
    }

    /** Null for a file that is missing or can't be sent. Reads the file the first time, so never call it inside a transaction. */
    fun pictureHash(file: File): String? {
        val size = file.length()
        if (!file.isFile || size > MAX_COVER_BYTES) return null
        val id = "${file.path}|$size|${file.lastModified()}"
        hashes[id]?.let { return it }
        val bytes = try { file.readBytes().toByteString() } catch (e: IOException) { return null }
        if (!(if (file.parentFile == playlistCovers) isJpeg(bytes) else isPng(bytes))) return null
        return bytes.sha256().hex().also { hashes[id] = it }
    }
}
