package io.github.shmemcat.shmemplay.persistence

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Entity(
    tableName = "track_skip_stats",
    indices = [
        Index(value = ["skip_count"]),
        Index(value = ["first_half_skip_count"]),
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
    @ColumnInfo(name = "first_half_skip_count", defaultValue = "0")
    val firstHalfSkipCount: Int = skipCount,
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
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertSkipIgnore(entity: TrackSkipStatEntity): Long

    @Query(
        """
        UPDATE track_skip_stats SET
            skip_count = skip_count + :earlyIncrement,
            first_half_skip_count = first_half_skip_count + :firstHalfIncrement,
            title = :title,
            artist = :artist,
            album = :album,
            last_skipped_at_epoch_ms = :skippedAtEpochMs
        WHERE track_key = :trackKey
        """,
    )
    suspend fun incrementSkip(
        trackKey: String,
        title: String,
        artist: String,
        album: String,
        earlyIncrement: Int,
        firstHalfIncrement: Int,
        skippedAtEpochMs: Long,
    ): Int

    @Transaction
    suspend fun recordSkip(
        trackKey: String,
        title: String,
        artist: String,
        album: String,
        skippedAtEpochMs: Long,
        withinEarlyThreshold: Boolean = true,
        withinFirstHalf: Boolean = true,
    ) {
        val earlyInc = if (withinEarlyThreshold) 1 else 0
        val firstHalfInc = if (withinFirstHalf || withinEarlyThreshold) 1 else 0
        if (earlyInc == 0 && firstHalfInc == 0) return
        val inserted = insertSkipIgnore(
            TrackSkipStatEntity(
                trackKey = trackKey,
                title = title,
                artist = artist,
                album = album,
                skipCount = earlyInc,
                firstHalfSkipCount = firstHalfInc,
                lastSkippedAtEpochMs = skippedAtEpochMs,
            ),
        )
        if (inserted == -1L) {
            incrementSkip(
                trackKey = trackKey,
                title = title,
                artist = artist,
                album = album,
                earlyIncrement = earlyInc,
                firstHalfIncrement = firstHalfInc,
                skippedAtEpochMs = skippedAtEpochMs,
            )
        }
    }

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertMonthlyPlayIgnore(entity: TrackMonthlyPlayEntity): Long

    @Query(
        """
        UPDATE track_monthly_plays SET
            play_count = play_count + 1,
            listened_ms = listened_ms + :listenedMs,
            title = :title,
            artist = :artist,
            album = :album,
            last_played_at_epoch_ms = :playedAtEpochMs
        WHERE year_month = :yearMonth AND track_key = :trackKey
        """,
    )
    suspend fun incrementMonthlyPlay(
        yearMonth: Int,
        trackKey: String,
        title: String,
        artist: String,
        album: String,
        listenedMs: Long,
        playedAtEpochMs: Long,
    ): Int

    @Transaction
    suspend fun recordPlay(
        yearMonth: Int,
        trackKey: String,
        title: String,
        artist: String,
        album: String,
        listenedMs: Long,
        playedAtEpochMs: Long,
    ) {
        val inserted = insertMonthlyPlayIgnore(
            TrackMonthlyPlayEntity(
                yearMonth = yearMonth,
                trackKey = trackKey,
                title = title,
                artist = artist,
                album = album,
                playCount = 1,
                listenedMs = listenedMs,
                lastPlayedAtEpochMs = playedAtEpochMs,
            ),
        )
        if (inserted == -1L) {
            incrementMonthlyPlay(yearMonth, trackKey, title, artist, album, listenedMs, playedAtEpochMs)
        }
    }

    @Query(
        """
        SELECT * FROM track_skip_stats
        WHERE first_half_skip_count > 0 OR skip_count > 0
        ORDER BY first_half_skip_count DESC, skip_count DESC, last_skipped_at_epoch_ms DESC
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

    @Query("SELECT * FROM track_skip_stats WHERE track_key = :trackKey LIMIT 1")
    suspend fun getSkipStat(trackKey: String): TrackSkipStatEntity?

    @Query("DELETE FROM track_skip_stats")
    suspend fun resetAllSkips()

    @Query("DELETE FROM track_skip_stats WHERE track_key = :trackKey")
    suspend fun resetTrackSkips(trackKey: String)

    @Query("SELECT * FROM track_skip_stats")
    suspend fun getAllSkips(): List<TrackSkipStatEntity>

    @Query("SELECT * FROM track_monthly_plays")
    suspend fun getAllMonthlyPlays(): List<TrackMonthlyPlayEntity>

    @Query("DELETE FROM track_monthly_plays")
    suspend fun deleteAllMonthlyPlays()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSkips(entities: List<TrackSkipStatEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMonthlyPlays(entities: List<TrackMonthlyPlayEntity>)

    @Transaction
    suspend fun replaceAll(
        monthlyPlays: List<TrackMonthlyPlayEntity>,
        skips: List<TrackSkipStatEntity>,
    ) {
        deleteAllMonthlyPlays()
        resetAllSkips()
        if (monthlyPlays.isNotEmpty()) insertMonthlyPlays(monthlyPlays)
        if (skips.isNotEmpty()) insertSkips(skips)
    }
}
