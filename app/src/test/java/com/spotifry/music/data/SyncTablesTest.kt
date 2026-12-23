package com.spotifry.music.data

import android.content.Context
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.spotifry.music.data.db.AppDatabase
import com.spotifry.music.data.db.create
import com.spotifry.music.data.sync.ItemKey
import com.spotifry.music.data.sync.SyncApply
import com.spotifry.music.data.sync.SyncOutside
import com.spotifry.music.data.sync.parseReply
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SyncTablesTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test fun tables_work_in_androids_own_database() = runBlocking<Unit> {
        val before = AppDatabase.create(context)
        val id = before.playlists().create("Kept")
        // as the app before sync left the file
        before.openHelper.writableDatabase.let { sql -> listOf("state", "copy", "playlists", "local", "todo", "cleared").forEach { sql.execSQL("DROP TABLE sync_$it") } }
        before.close()

        val db = AppDatabase.create(context)
        try {
            val sql = db.openHelper.writableDatabase
            assertEquals(9, sql.version)
            assertEquals("Kept", db.playlists().byId(id)?.name)
            val failed = runCatching {
                db.withTransaction {
                    db.playlists().create("Half")
                    sql.execSQL("INSERT INTO sync_copy (kind, `key`, value) VALUES ('note', 'a', '1')")
                    error("stop")
                }
            }
            assertEquals("stop", failed.exceptionOrNull()?.message)
            assertEquals(listOf("Kept"), db.backup().playlists().map { it.name })
            sql.query("SELECT COUNT(*) FROM sync_copy").use { it.moveToFirst(); assertEquals(0, it.getInt(0)) }

            val prefs = context.getSharedPreferences("app", Context.MODE_PRIVATE).asPrefs()
            val changes = db.sync().changes(SyncOutside(prefs, prefs, context.filesDir, context.filesDir, context.filesDir))
            assertTrue(changes.first)
            assertEquals(setOf(ItemKey("playlist", "new:$id"), ItemKey("order", "new:$id")), changes.set.keys)

            db.plays().count("a", 1)
            sql.execSQL("CREATE TRIGGER stop BEFORE DELETE ON listens BEGIN SELECT RAISE(ABORT, 'stop'); END")
            db.listens().insert(com.spotifry.music.data.db.ListenEntity(1, "a", 40))
            assertTrue(runCatching { db.sync().clearListening("a".repeat(32), 1) }.isFailure)
            assertEquals(1, db.backup().plays().size)
        } finally { db.close() }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun a_sync_is_applied_in_androids_own_database() = runBlocking<Unit> {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val db = AppDatabase.create(context)
        try {
            val app = context.getSharedPreferences("app", Context.MODE_PRIVATE); val trims = context.getSharedPreferences("trims", Context.MODE_PRIVATE)
            val outside = SyncOutside(app.asPrefs(), trims.asPrefs(), context.filesDir, context.filesDir, context.filesDir)
            val settings = Settings(app)
            val sync = SyncApply(db, outside, RestoreQueue(app, db.songs(), {}, { false }), settings, RadioFavourites(app.asPrefs()))
            val uid = "1".repeat(32)
            val ops = listOf(
                """"kind":"artist","key":"x","new":{"name":"X","url":"u"}""", """"kind":"member","key":"$uid/a","new":{"addedAt":5}""", """"kind":"notSuggested","key":"a","new":true""", """"kind":"order","key":"$uid","new":["a"]""",
                """"kind":"playlist","key":"$uid","new":{"name":"P","createdAt":1,"logoTint":true}""", """"kind":"trim","key":"a","new":"1,2"""",
            )
            val reply = parseReply("""{"syncId":"s1","ops":[${ops.joinToString { "{$it}" }}],"copy":{"set":[${ops.joinToString { "{${it.replace("\"new\"", "\"value\"")}}" }}],"gone":[]},"assign":{},"songs":[],"want":[]}""")
            val sent = db.sync().changes(outside).library
            val sql = db.openHelper.writableDatabase
            sql.execSQL("CREATE TRIGGER stop BEFORE UPDATE ON sync_state BEGIN SELECT RAISE(ABORT, 'stop'); END")
            assertTrue(runCatching { sync.apply(reply, sent, emptyMap()) }.isFailure)
            assertEquals(0, db.sync().library(outside).items.size)
            sql.execSQL("DROP TRIGGER stop")
            sync.apply(reply, sent, emptyMap())
            assertEquals(ops.size, db.sync().library(outside).items.size)
            assertEquals(listOf("X"), settings.artists.value.map { it.name })
            val changes = db.sync().changes(outside)
            assertEquals(Triple(false, 0, 0), Triple(changes.first, changes.set.size, changes.gone.size))
        } finally { db.close(); Dispatchers.resetMain() }
    }
}
