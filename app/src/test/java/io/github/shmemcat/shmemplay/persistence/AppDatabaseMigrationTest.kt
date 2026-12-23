package io.github.shmemcat.shmemplay.persistence

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.sqlite.db.SupportSQLiteOpenHelper
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AppDatabaseMigrationTest {
    @Test
    fun migrationOneToTwoPreservesApprovedAliasesAndCreatesJournal() = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        val name = "migration-${System.nanoTime()}.db"
        val fingerprint = byteArrayOf(1, 2, 3, 4)
        val configuration = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(name)
            .callback(
                object : SupportSQLiteOpenHelper.Callback(1) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL(
                            """
                            CREATE TABLE IF NOT EXISTS `approved_alias` (
                                `alias_id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                                `evidence_fingerprint` BLOB NOT NULL,
                                `target_volume_name` TEXT NOT NULL,
                                `target_media_id` INTEGER NOT NULL,
                                `target_display_name` TEXT NOT NULL,
                                `target_size_bytes` INTEGER,
                                `target_duration_ms` INTEGER,
                                `created_at_epoch_ms` INTEGER NOT NULL,
                                `last_validated_at_epoch_ms` INTEGER
                            )
                            """.trimIndent(),
                        )
                        db.execSQL(
                            "CREATE UNIQUE INDEX IF NOT EXISTS `index_approved_alias_evidence_fingerprint` " +
                                "ON `approved_alias` (`evidence_fingerprint`)",
                        )
                        db.execSQL(
                            "CREATE INDEX IF NOT EXISTS `index_approved_alias_target_volume_name_target_media_id` " +
                                "ON `approved_alias` (`target_volume_name`, `target_media_id`)",
                        )
                    }

                    override fun onUpgrade(
                        db: SupportSQLiteDatabase,
                        oldVersion: Int,
                        newVersion: Int,
                    ) = Unit
                },
            )
            .build()
        FrameworkSQLiteOpenHelperFactory().create(configuration).use { helper ->
            helper.writableDatabase.execSQL(
                """
                INSERT INTO approved_alias (
                    evidence_fingerprint, target_volume_name, target_media_id,
                    target_display_name, created_at_epoch_ms
                ) VALUES (?, ?, ?, ?, ?)
                """.trimIndent(),
                arrayOf(fingerprint, "external_primary", 42L, "song.mp3", 1000L),
            )
        }

        val database = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(AppDatabase.MIGRATION_1_2, AppDatabase.MIGRATION_2_3, AppDatabase.MIGRATION_3_4, AppDatabase.MIGRATION_4_5)
            .build()
        try {
            val alias = database.approvedAliasDao().all().single()
            assertArrayEquals(fingerprint, alias.evidenceFingerprint)
            assertEquals(42L, alias.targetMediaId)
            assertEquals(0, database.playlistOperationDao().blockingCount())
        } finally {
            database.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun migrationTwoToThreePreservesJournalAndEnforcesTargetOrder() = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        val name = "migration-${System.nanoTime()}.db"
        val configuration = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(name)
            .callback(
                object : SupportSQLiteOpenHelper.Callback(2) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL(
                            """
                            CREATE TABLE `approved_alias` (
                                `alias_id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                                `evidence_fingerprint` BLOB NOT NULL,
                                `target_volume_name` TEXT NOT NULL,
                                `target_media_id` INTEGER NOT NULL,
                                `target_display_name` TEXT NOT NULL,
                                `target_size_bytes` INTEGER,
                                `target_duration_ms` INTEGER,
                                `created_at_epoch_ms` INTEGER NOT NULL,
                                `last_validated_at_epoch_ms` INTEGER
                            )
                            """.trimIndent(),
                        )
                        db.execSQL(
                            "CREATE UNIQUE INDEX `index_approved_alias_evidence_fingerprint` " +
                                "ON `approved_alias` (`evidence_fingerprint`)",
                        )
                        db.execSQL(
                            "CREATE INDEX `index_approved_alias_target_volume_name_target_media_id` " +
                                "ON `approved_alias` (`target_volume_name`, `target_media_id`)",
                        )
                        AppDatabase.MIGRATION_1_2.migrate(db)
                    }

                    override fun onUpgrade(
                        db: SupportSQLiteDatabase,
                        oldVersion: Int,
                        newVersion: Int,
                    ) = Unit
                },
            )
            .build()
        FrameworkSQLiteOpenHelperFactory().create(configuration).use { helper ->
            val db = helper.writableDatabase
            db.execSQL(
                """
                INSERT INTO playlist_operation (
                    operation_id, action, state, created_at_epoch_ms, updated_at_epoch_ms,
                    track_identity_redacted, approval_source, parser_contract, writer_contract,
                    profile_contract
                ) VALUES ('op', 'ADD_ONE', 'SUCCEEDED', 1, 2, 'track', 'MANUAL',
                    'm3u-parser-v1', 'm3u-writer-v1', 'canonical-gonemad-profile-v1')
                """.trimIndent(),
            )
            fun insert(order: Int, identity: String) = db.execSQL(
                """
                INSERT INTO playlist_operation_target (
                    operation_id, target_order, document_identity, display_name, state,
                    original_existed, original_byte_sha256, original_semantic_sha256,
                    expected_byte_sha256, expected_semantic_sha256, generated_path,
                    original_occurrence_indexes, original_occurrence_count,
                    expected_occurrence_count
                ) VALUES ('op', $order, '$identity', '$identity.m3u', 'SUCCEEDED', 1,
                    'a', 'b', 'c', 'd', '/storage/emulated/0/Music/song.mp3', '', 0, 1)
                """.trimIndent(),
            )
            insert(0, "first")
            insert(1, "second")
        }

        val database = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(AppDatabase.MIGRATION_2_3, AppDatabase.MIGRATION_3_4, AppDatabase.MIGRATION_4_5)
            .build()
        try {
            val row = database.playlistOperationDao().get("op")!!
            assertEquals(2, row.targets.size)
            val duplicateRejected = runCatching {
                database.openHelper.writableDatabase.execSQL(
                    """
                    INSERT INTO playlist_operation_target (
                        operation_id, target_order, document_identity, display_name, state,
                        original_existed, original_byte_sha256, original_semantic_sha256,
                        expected_byte_sha256, expected_semantic_sha256, generated_path,
                        original_occurrence_indexes, original_occurrence_count,
                        expected_occurrence_count
                    ) VALUES ('op', 1, 'third', 'third.m3u', 'SUCCEEDED', 1,
                        'a', 'b', 'c', 'd', '/storage/emulated/0/Music/song.mp3', '', 0, 1)
                    """.trimIndent(),
                )
            }
            assertEquals(true, duplicateRejected.isFailure)
        } finally {
            database.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun migrationThreeToFourPreservesDataAndSupportsPlaysAndResettableSkips() = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        val name = "migration-${System.nanoTime()}.db"
        val configuration = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(name)
            .callback(
                object : SupportSQLiteOpenHelper.Callback(3) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL(
                            """
                            CREATE TABLE `approved_alias` (
                                `alias_id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                                `evidence_fingerprint` BLOB NOT NULL,
                                `target_volume_name` TEXT NOT NULL,
                                `target_media_id` INTEGER NOT NULL,
                                `target_display_name` TEXT NOT NULL,
                                `target_size_bytes` INTEGER,
                                `target_duration_ms` INTEGER,
                                `created_at_epoch_ms` INTEGER NOT NULL,
                                `last_validated_at_epoch_ms` INTEGER
                            )
                            """.trimIndent(),
                        )
                        db.execSQL(
                            "CREATE UNIQUE INDEX `index_approved_alias_evidence_fingerprint` " +
                                "ON `approved_alias` (`evidence_fingerprint`)",
                        )
                        db.execSQL(
                            "CREATE INDEX `index_approved_alias_target_volume_name_target_media_id` " +
                                "ON `approved_alias` (`target_volume_name`, `target_media_id`)",
                        )
                        AppDatabase.MIGRATION_1_2.migrate(db)
                        AppDatabase.MIGRATION_2_3.migrate(db)
                    }

                    override fun onUpgrade(
                        db: SupportSQLiteDatabase,
                        oldVersion: Int,
                        newVersion: Int,
                    ) = Unit
                },
            )
            .build()
        FrameworkSQLiteOpenHelperFactory().create(configuration).use { helper ->
            helper.writableDatabase.execSQL(
                """
                INSERT INTO approved_alias (
                    evidence_fingerprint, target_volume_name, target_media_id,
                    target_display_name, created_at_epoch_ms
                ) VALUES (?, ?, ?, ?, ?)
                """.trimIndent(),
                arrayOf(byteArrayOf(7, 8), "external_primary", 99L, "keep.mp3", 1234L),
            )
        }

        val database = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(AppDatabase.MIGRATION_3_4, AppDatabase.MIGRATION_4_5)
            .build()
        try {
            assertEquals(99L, database.approvedAliasDao().all().single().targetMediaId)

            val dao = database.listeningStatsDao()
            dao.recordSkip("path:Music/a.mp3", "Song A", "Artist A", "Album A", 1000L)
            dao.recordSkip("path:Music/a.mp3", "Song A", "Artist A", "Album A", 2000L)
            dao.recordSkip("path:Music/b.mp3", "Song B", "Artist B", "Album B", 3000L)

            dao.recordPlay(202611, "path:Music/a.mp3", "Song A", "Artist A", "Album A", 180_000L, 4000L)
            dao.recordPlay(202612, "path:Music/a.mp3", "Song A", "Artist A", "Album A", 180_000L, 5000L)
            dao.recordPlay(202612, "path:Music/a.mp3", "Song A", "Artist A", "Album A", 180_000L, 6000L)

            val mostSkipped = dao.observeMostSkipped().first()
            assertEquals(listOf("path:Music/a.mp3", "path:Music/b.mp3"), mostSkipped.map { it.trackKey })
            assertEquals(listOf(2, 1), mostSkipped.map { it.skipCount })

            assertEquals(listOf(202612, 202611), dao.observeAvailableMonths().first())
            assertEquals(1, dao.observePlaysInRange(202611, 202611).first().single().playCount)
            assertEquals(2, dao.observePlaysInRange(202612, 202612).first().single().playCount)
            assertEquals(3, dao.getPlayCount("path:Music/a.mp3"))

            // Resetting a single track's skips removes only that track.
            dao.resetTrackSkips("path:Music/b.mp3")
            assertEquals(listOf("path:Music/a.mp3"), dao.observeMostSkipped().first().map { it.trackKey })

            // Resetting all skips clears the odometer without touching play history.
            dao.resetAllSkips()
            assertEquals(0, dao.observeMostSkipped().first().size)
            assertEquals(3, dao.getPlayCount("path:Music/a.mp3"))
        } finally {
            database.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun migrationFourToFiveBackfillsFirstHalfSkipsAndTracksBothCounters() = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        val name = "migration-${System.nanoTime()}.db"
        val configuration = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(name)
            .callback(
                object : SupportSQLiteOpenHelper.Callback(4) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL(
                            """
                            CREATE TABLE `approved_alias` (
                                `alias_id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                                `evidence_fingerprint` BLOB NOT NULL,
                                `target_volume_name` TEXT NOT NULL,
                                `target_media_id` INTEGER NOT NULL,
                                `target_display_name` TEXT NOT NULL,
                                `target_size_bytes` INTEGER,
                                `target_duration_ms` INTEGER,
                                `created_at_epoch_ms` INTEGER NOT NULL,
                                `last_validated_at_epoch_ms` INTEGER
                            )
                            """.trimIndent(),
                        )
                        db.execSQL(
                            "CREATE UNIQUE INDEX `index_approved_alias_evidence_fingerprint` " +
                                "ON `approved_alias` (`evidence_fingerprint`)",
                        )
                        db.execSQL(
                            "CREATE INDEX `index_approved_alias_target_volume_name_target_media_id` " +
                                "ON `approved_alias` (`target_volume_name`, `target_media_id`)",
                        )
                        AppDatabase.MIGRATION_1_2.migrate(db)
                        AppDatabase.MIGRATION_2_3.migrate(db)
                        AppDatabase.MIGRATION_3_4.migrate(db)
                    }

                    override fun onUpgrade(
                        db: SupportSQLiteDatabase,
                        oldVersion: Int,
                        newVersion: Int,
                    ) = Unit
                },
            )
            .build()
        FrameworkSQLiteOpenHelperFactory().create(configuration).use { helper ->
            helper.writableDatabase.execSQL(
                """
                INSERT INTO track_skip_stats (
                    track_key, title, artist, album, skip_count, last_skipped_at_epoch_ms
                ) VALUES ('path:Music/legacy.mp3', 'Legacy', 'Artist', 'Album', 4, 1000)
                """.trimIndent(),
            )
        }

        val database = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(AppDatabase.MIGRATION_4_5)
            .build()
        try {
            val dao = database.listeningStatsDao()
            val migrated = dao.getSkipStat("path:Music/legacy.mp3")!!
            assertEquals(4, migrated.skipCount)
            assertEquals(4, migrated.firstHalfSkipCount)

            // First-half-only skip increments only firstHalfSkipCount.
            dao.recordSkip(
                trackKey = "path:Music/legacy.mp3",
                title = "Legacy",
                artist = "Artist",
                album = "Album",
                skippedAtEpochMs = 2000L,
                withinEarlyThreshold = false,
                withinFirstHalf = true,
            )
            val afterFirstHalf = dao.getSkipStat("path:Music/legacy.mp3")!!
            assertEquals(4, afterFirstHalf.skipCount)
            assertEquals(5, afterFirstHalf.firstHalfSkipCount)

            // New track with first-half-only skip appears in observeMostSkipped() with skipCount = 0.
            dao.recordSkip(
                trackKey = "path:Music/half-only.mp3",
                title = "Half Only",
                artist = "Artist B",
                album = "Album B",
                skippedAtEpochMs = 3000L,
                withinEarlyThreshold = false,
                withinFirstHalf = true,
            )
            val halfOnly = dao.getSkipStat("path:Music/half-only.mp3")!!
            assertEquals(0, halfOnly.skipCount)
            assertEquals(1, halfOnly.firstHalfSkipCount)
            assertEquals(
                listOf("path:Music/legacy.mp3", "path:Music/half-only.mp3"),
                dao.observeMostSkipped().first().map { it.trackKey },
            )
        } finally {
            database.close()
            context.deleteDatabase(name)
        }
    }
}
