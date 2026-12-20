package io.github.shmemcat.shmemplay.persistence

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Entity(
    tableName = "track_skip_stats",
    indices = [
        Index(value = ["skip_count"]),
    ],
)
data class TrackSkipStatEntity(
    @PrimaryKey
    @ColumnInfo(name = "track_key")
    val trackKey: String,
    @ColumnInfo(name = "title")
    val title: String,
    @ColumnInfo(name = "artist")
    val artist: String,
    @ColumnInfo(name = "album")
    val album: String,
    @ColumnInfo(name = "skip_count")
    val skipCount: Int,
    @ColumnInfo(name = "last_skipped_at_epoch_ms")
    val lastSkippedAtEpochMs: Long,
)

@Entity(
    tableName = "track_monthly_plays",
    primaryKeys = ["year_month", "track_key"],
    indices = [
        Index(value = ["track_key"]),
    ],
)
data class TrackMonthlyPlayEntity(
    @ColumnInfo(name = "year_month")
    val yearMonth: Int,
    @ColumnInfo(name = "track_key")
    val trackKey: String,
    @ColumnInfo(name = "title")
    val title: String,
    @ColumnInfo(name = "artist")
    val artist: String,
    @ColumnInfo(name = "album")
    val album: String,
    @ColumnInfo(name = "play_count")
    val playCount: Int,
    @ColumnInfo(name = "listened_ms")
    val listenedMs: Long,
    @ColumnInfo(name = "last_played_at_epoch_ms")
    val lastPlayedAtEpochMs: Long,
)

data class TrackPlayTotalRow(
    @ColumnInfo(name = "track_key")
    val trackKey: String,
    @ColumnInfo(name = "play_count")
    val playCount: Int,
)

@Dao
interface ListeningStatsDao {
    @Query(
        """
        INSERT INTO track_skip_stats (
            track_key, title, artist, album, skip_count, last_skipped_at_epoch_ms
        ) VALUES (:trackKey, :title, :artist, :album, 1, :skippedAtEpochMs)
        ON CONFLICT(track_key) DO UPDATE SET
            skip_count = skip_count + 1,
            title = excluded.title,
            artist = excluded.artist,
            album = excluded.album,
            last_skipped_at_epoch_ms = excluded.last_skipped_at_epoch_ms
        """,
    )
    suspend fun recordSkip(
        trackKey: String,
        title: String,
        artist: String,
        album: String,
        skippedAtEpochMs: Long,
    )

    @Query(
        """
        INSERT INTO track_monthly_plays (
            year_month, track_key, title, artist, album, play_count, listened_ms, last_played_at_epoch_ms
        ) VALUES (:yearMonth, :trackKey, :title, :artist, :album, 1, :listenedMs, :playedAtEpochMs)
        ON CONFLICT(year_month, track_key) DO UPDATE SET
            play_count = play_count + 1,
            listened_ms = listened_ms + excluded.listened_ms,
            title = excluded.title,
            artist = excluded.artist,
            album = excluded.album,
            last_played_at_epoch_ms = excluded.last_played_at_epoch_ms
        """,
    )
    suspend fun recordPlay(
        yearMonth: Int,
        trackKey: String,
        title: String,
        artist: String,
        album: String,
        listenedMs: Long,
        playedAtEpochMs: Long,
    )

    @Query(
        """
        SELECT * FROM track_skip_stats
        WHERE skip_count > 0
        ORDER BY skip_count DESC, last_skipped_at_epoch_ms DESC
        """,
    )
    fun observeMostSkipped(): Flow<List<TrackSkipStatEntity>>

    @Query("SELECT DISTINCT year_month FROM track_monthly_plays WHERE play_count > 0 ORDER BY year_month DESC")
    fun observeAvailableMonths(): Flow<List<Int>>

    @Query(
        """
        SELECT * FROM track_monthly_plays
        WHERE year_month BETWEEN :startYearMonth AND :endYearMonth AND play_count > 0
        """,
    )
    fun observePlaysInRange(startYearMonth: Int, endYearMonth: Int): Flow<List<TrackMonthlyPlayEntity>>

    @Query("SELECT * FROM track_monthly_plays WHERE play_count > 0")
    fun observeAllPlays(): Flow<List<TrackMonthlyPlayEntity>>

    @Query(
        """
        SELECT track_key, SUM(play_count) AS play_count
        FROM track_monthly_plays
        WHERE play_count > 0
        GROUP BY track_key
        """,
    )
    fun observeAllTimePlayTotals(): Flow<List<TrackPlayTotalRow>>

    @Query("SELECT COALESCE(SUM(play_count), 0) FROM track_monthly_plays WHERE track_key = :trackKey")
    suspend fun getPlayCount(trackKey: String): Int

    @Query("SELECT COALESCE(skip_count, 0) FROM track_skip_stats WHERE track_key = :trackKey")
    suspend fun getSkipCount(trackKey: String): Int?

    @Query("DELETE FROM track_skip_stats")
    suspend fun resetAllSkips()

    @Query("DELETE FROM track_skip_stats WHERE track_key = :trackKey")
    suspend fun resetTrackSkips(trackKey: String)
}
