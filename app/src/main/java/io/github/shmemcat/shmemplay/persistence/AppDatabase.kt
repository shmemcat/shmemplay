package io.github.shmemcat.shmemplay.persistence

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        ApprovedAliasEntity::class,
        PlaylistOperationEntity::class,
        PlaylistOperationTargetEntity::class,
        TrackSkipStatEntity::class,
        TrackMonthlyPlayEntity::class,
    ],
    version = 5,
    exportSchema = true,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun approvedAliasDao(): ApprovedAliasDao
    abstract fun playlistOperationDao(): PlaylistOperationDao
    abstract fun listeningStatsDao(): ListeningStatsDao

    companion object {
        @Volatile
        private var instance: AppDatabase? = null

        fun get(context: Context): AppDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    // This filename is a persistence key; changing it would disconnect aliases and recovery journals.
                    "shmemplaylist.db",
                ).addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5)
                    .build()
                    .also { instance = it }
            }

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `playlist_operation` (
                        `operation_id` TEXT NOT NULL,
                        `action` TEXT NOT NULL,
                        `state` TEXT NOT NULL,
                        `created_at_epoch_ms` INTEGER NOT NULL,
                        `updated_at_epoch_ms` INTEGER NOT NULL,
                        `track_identity_redacted` TEXT NOT NULL,
                        `approval_source` TEXT NOT NULL,
                        `parser_contract` TEXT NOT NULL,
                        `writer_contract` TEXT NOT NULL,
                        `profile_contract` TEXT NOT NULL,
                        `error_code` TEXT,
                        `undo_of_operation_id` TEXT,
                        PRIMARY KEY(`operation_id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `playlist_operation_target` (
                        `target_id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `operation_id` TEXT NOT NULL,
                        `target_order` INTEGER NOT NULL,
                        `document_identity` TEXT NOT NULL,
                        `display_name` TEXT NOT NULL,
                        `state` TEXT NOT NULL,
                        `original_existed` INTEGER NOT NULL,
                        `original_byte_sha256` TEXT NOT NULL,
                        `original_semantic_sha256` TEXT NOT NULL,
                        `expected_byte_sha256` TEXT NOT NULL,
                        `expected_semantic_sha256` TEXT NOT NULL,
                        `backup_name` TEXT,
                        `backup_sha256` TEXT,
                        `generated_path` TEXT NOT NULL,
                        `original_occurrence_indexes` TEXT NOT NULL,
                        `original_occurrence_count` INTEGER NOT NULL,
                        `expected_occurrence_count` INTEGER NOT NULL,
                        `error_code` TEXT,
                        FOREIGN KEY(`operation_id`) REFERENCES `playlist_operation`(`operation_id`)
                            ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_playlist_operation_target_operation_id` " +
                        "ON `playlist_operation_target` (`operation_id`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_playlist_operation_target_state` " +
                        "ON `playlist_operation_target` (`state`)",
                )
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS " +
                        "`index_playlist_operation_target_operation_id_target_order` " +
                        "ON `playlist_operation_target` (`operation_id`, `target_order`)",
                )
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `track_skip_stats` (
                        `track_key` TEXT NOT NULL,
                        `title` TEXT NOT NULL,
                        `artist` TEXT NOT NULL,
                        `album` TEXT NOT NULL,
                        `skip_count` INTEGER NOT NULL,
                        `last_skipped_at_epoch_ms` INTEGER NOT NULL,
                        PRIMARY KEY(`track_key`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_track_skip_stats_skip_count` " +
                        "ON `track_skip_stats` (`skip_count`)",
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `track_monthly_plays` (
                        `year_month` INTEGER NOT NULL,
                        `track_key` TEXT NOT NULL,
                        `title` TEXT NOT NULL,
                        `artist` TEXT NOT NULL,
                        `album` TEXT NOT NULL,
                        `play_count` INTEGER NOT NULL,
                        `listened_ms` INTEGER NOT NULL,
                        `last_played_at_epoch_ms` INTEGER NOT NULL,
                        PRIMARY KEY(`year_month`, `track_key`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_track_monthly_plays_track_key` " +
                        "ON `track_monthly_plays` (`track_key`)",
                )
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE `track_skip_stats` ADD COLUMN `first_half_skip_count` INTEGER NOT NULL DEFAULT 0",
                )
                db.execSQL(
                    "UPDATE `track_skip_stats` SET `first_half_skip_count` = `skip_count`",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_track_skip_stats_first_half_skip_count` " +
                        "ON `track_skip_stats` (`first_half_skip_count`)",
                )
            }
        }
    }
}
