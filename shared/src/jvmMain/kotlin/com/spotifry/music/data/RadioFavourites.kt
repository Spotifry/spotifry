package com.spotifry.music.data

import com.spotifry.music.data.source.RadioStation
import com.spotifry.music.data.source.parseStations
import com.spotifry.music.data.source.toJson
import com.spotifry.music.data.sync.SyncOp
import com.spotifry.music.data.sync.editObject
import com.spotifry.music.data.sync.editObjects
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

/** The stations the listener starred, newest first; kept in [prefs], so a backup carries them. */
class RadioFavourites(private val prefs: Prefs) {
    private val _stations = MutableStateFlow(read())
    val stations: StateFlow<List<RadioStation>> = _stations

    private fun read() = prefs.getString(Settings.RADIO_FAVOURITES, null)?.let { runCatching { parseStations(it) }.getOrNull() }.orEmpty()

    fun toggle(s: RadioStation) {
        val now = _stations.value
        val next = if (now.any { it.uuid == s.uuid }) now.filterNot { it.uuid == s.uuid } else listOf(s) + now
        _stations.value = next
        prefs.edit().putString(Settings.RADIO_FAVOURITES, JSONArray(next.map { it.toJson() }).toString()).apply()
    }

    /** Stations that sync brought, already checked against what is here: stored as received, new ones first. Main thread only, like [toggle]. */
    fun applySynced(ops: List<SyncOp>) {
        if (ops.isEmpty()) return
        val stored = editObjects(prefs.getString(Settings.RADIO_FAVOURITES, null).orEmpty()) { all ->
            for (op in ops) editObject(all, "stationuuid", op.item.key, newFirst = true) { op.new?.let(::JSONObject) }
        }
        val written = prefs.edit().putString(Settings.RADIO_FAVOURITES, stored).commit()
        _stations.value = read()
        check(written) { "stations not written" }
    }
}

/** The station played last, for Home's Radio tile; kept in [prefs]. Null until a station has been played. */
class LastStation(private val prefs: Prefs) {
    private val _station = MutableStateFlow(prefs.getString(Settings.RADIO_LAST, null)?.let { runCatching { parseStations("[$it]").firstOrNull() }.getOrNull() })
    val station: StateFlow<RadioStation?> = _station

    fun remember(s: RadioStation) {
        if (_station.value == s) return
        _station.value = s
        prefs.edit().putString(Settings.RADIO_LAST, s.toJson().toString()).apply()
    }
}
