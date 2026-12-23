package com.spotifry.music.data.db

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

@Database(
    entities = [SongEntity::class, PlaylistEntity::class, PlaylistSongEntity::class, HistoryEntity::class, PlayCountEntity::class, ListenEntity::class, SongYearEntity::class, SongNoteEntity::class, RelatedEntity::class],
    version = 9,
    exportSchema = true,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun songs(): SongDao
    abstract fun playlists(): PlaylistDao
    abstract fun history(): HistoryDao
    abstract fun plays(): PlayCountDao
    abstract fun listens(): ListenDao
    abstract fun backup(): BackupDao
    abstract fun songYears(): SongYearDao
    abstract fun notes(): SongNoteDao
    abstract fun related(): RelatedDao
    abstract fun sync(): SyncDao

    /** One upgrade as plain SQL, which the app wraps in the kind of migration its Room needs. */
    class Step(val from: Int, val to: Int, val sql: List<String>)

    companion object {
        val ADD_PLAYS = Step(1, 2, listOf("CREATE TABLE IF NOT EXISTS `plays` (`songId` TEXT NOT NULL, `count` INTEGER NOT NULL, `lastPlayedAt` INTEGER NOT NULL, PRIMARY KEY(`songId`))"))

        /** Songs already in playlists get their position as the added time, which keeps their order for "Recently added". */
        val ADD_ADDED_AT = Step(2, 3, listOf(
            "ALTER TABLE `playlist_songs` ADD COLUMN `addedAt` INTEGER NOT NULL DEFAULT 0",
            "UPDATE `playlist_songs` SET `addedAt` = `position`",
        ))

        /** The log starts empty: the app never kept seconds heard, so older listening can't be added. */
        val ADD_LISTENS = Step(3, 4, listOf("CREATE TABLE IF NOT EXISTS `listens` (`startedAt` INTEGER NOT NULL, `songId` TEXT NOT NULL, `secondsHeard` INTEGER NOT NULL, `skipped` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`startedAt`))"))

        val ADD_SONG_YEARS = Step(4, 5, listOf("CREATE TABLE IF NOT EXISTS `song_years` (`songId` TEXT NOT NULL, `year` INTEGER, `checkedAt` INTEGER NOT NULL, PRIMARY KEY(`songId`))"))

        val ADD_SONG_NOTES = Step(5, 6, listOf("CREATE TABLE IF NOT EXISTS `song_notes` (`songId` TEXT NOT NULL, `text` TEXT NOT NULL, `editedAt` INTEGER NOT NULL, PRIMARY KEY(`songId`))"))

        /** A playlist starts on the default cover (null); a chosen picture is kept as a file named here. */
        val ADD_PLAYLIST_COVER = Step(6, 7, listOf("ALTER TABLE `playlists` ADD COLUMN `cover` TEXT"))

        /** Each song's similar songs, kept for For you; starts empty. */
        val ADD_RELATED = Step(7, 8, listOf("CREATE TABLE IF NOT EXISTS `related` (`seedId` TEXT NOT NULL, `songId` TEXT NOT NULL, `position` INTEGER NOT NULL, `fetchedAt` INTEGER NOT NULL, PRIMARY KEY(`seedId`, `songId`))"))

        /** Every upgrade, oldest first. */
        val ADD_NAME_LOOK = Step(8, 9, listOf("nameStyle TEXT", "nameLogo TEXT", "logoTint INTEGER NOT NULL DEFAULT 1", "nameShow TEXT").map { "ALTER TABLE `playlists` ADD COLUMN $it" })

        val STEPS = listOf(ADD_PLAYS, ADD_ADDED_AT, ADD_LISTENS, ADD_SONG_YEARS, ADD_SONG_NOTES, ADD_PLAYLIST_COVER, ADD_RELATED, ADD_NAME_LOOK)

        /** What Wi-Fi sync remembers. Not entities, so the version and Room's own tables stay as they are and an older app still opens the file. */
        val SYNC_TABLES = listOf(
            "CREATE TABLE IF NOT EXISTS sync_state (id INTEGER NOT NULL PRIMARY KEY, desktop TEXT, phoneKey TEXT, name TEXT, address TEXT, syncId TEXT, lastAt INTEGER)",
            "CREATE TABLE IF NOT EXISTS sync_copy (kind TEXT NOT NULL, `key` TEXT NOT NULL, value TEXT NOT NULL, PRIMARY KEY(kind, `key`))",
            "CREATE TABLE IF NOT EXISTS sync_playlists (uid TEXT NOT NULL PRIMARY KEY, localId INTEGER NOT NULL)",
            "CREATE TABLE IF NOT EXISTS sync_local (uid TEXT NOT NULL PRIMARY KEY, count INTEGER NOT NULL)",
            "CREATE TABLE IF NOT EXISTS sync_todo (id INTEGER NOT NULL PRIMARY KEY, body TEXT NOT NULL)",
            "CREATE TABLE IF NOT EXISTS sync_cleared (id TEXT NOT NULL, at INTEGER NOT NULL)",
        )

        /** Every way of opening the database needs this callback, or [sync] has no tables. */
        val ADD_SYNC_TABLES = object : RoomDatabase.Callback() {
            override fun onOpen(connection: SQLiteConnection) = SYNC_TABLES.forEach(connection::execSQL)
        }
    }
}
