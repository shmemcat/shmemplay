package io.github.shmemcat.shmemplay.player

import android.content.Context
import io.github.shmemcat.shmemplay.persistence.AppDatabase
import io.github.shmemcat.shmemplay.persistence.ListeningStatsDao
import io.github.shmemcat.shmemplay.persistence.TrackMonthlyPlayEntity
import io.github.shmemcat.shmemplay.persistence.TrackSkipStatEntity
import io.github.shmemcat.shmemplay.tracks.LibraryTrack
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId

fun LibraryTrack.listeningTrackKey(): String =
    ListeningTrackKey.fromParts(identity.volumeName, relativePath, displayName, stableId)

interface ListeningStatsRecorder {
    suspend fun recordPlay(track: QueueTrack, listenedMs: Long, nowEpochMs: Long = System.currentTimeMillis())
    suspend fun recordSkip(
        track: QueueTrack,
        withinEarlyThreshold: Boolean = true,
        withinFirstHalf: Boolean = true,
        nowEpochMs: Long = System.currentTimeMillis(),
    )
}

object NoOpListeningStatsRecorder : ListeningStatsRecorder {
    override suspend fun recordPlay(track: QueueTrack, listenedMs: Long, nowEpochMs: Long) = Unit
    override suspend fun recordSkip(
        track: QueueTrack,
        withinEarlyThreshold: Boolean,
        withinFirstHalf: Boolean,
        nowEpochMs: Long,
    ) = Unit
}

data class TrackListeningCounts(
    val playCount: Int,
    val skipCount: Int,
    val firstHalfSkipCount: Int = skipCount,
)

data class ListeningStatsBackupSnapshot(
    val monthlyPlays: List<TrackMonthlyPlayEntity>,
    val skips: List<TrackSkipStatEntity>,
    val skipCounterSinceEpochMs: Long?,
)

class ListeningStatsRepository internal constructor(
    private val dao: ListeningStatsDao,
    context: Context,
    private val zoneId: () -> ZoneId = ZoneId::systemDefault,
) : ListeningStatsRecorder {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val mutableSkipCounterSince = MutableStateFlow(loadSkipCounterSince())
    val skipCounterSinceEpochMs: StateFlow<Long?> = mutableSkipCounterSince.asStateFlow()

    private fun loadSkipCounterSince(): Long? =
        prefs.getLong(KEY_SKIP_COUNTER_SINCE, -1L).takeIf { it > 0L }

    private fun ensureSkipCounterSince(nowEpochMs: Long) {
        if (mutableSkipCounterSince.value == null) {
            prefs.edit().putLong(KEY_SKIP_COUNTER_SINCE, nowEpochMs).apply()
            mutableSkipCounterSince.value = nowEpochMs
        }
    }

    override suspend fun recordPlay(track: QueueTrack, listenedMs: Long, nowEpochMs: Long) {
        val ym = YearMonth.from(Instant.ofEpochMilli(nowEpochMs).atZone(zoneId()))
        val yearMonthCode = ym.year * 100 + ym.monthValue
        dao.recordPlay(
            yearMonth = yearMonthCode,
            trackKey = ListeningTrackKey.fromQueueTrack(track),
            title = track.title,
            artist = track.artist,
            album = track.album,
            listenedMs = listenedMs.coerceAtLeast(0L),
            playedAtEpochMs = nowEpochMs,
        )
    }

    override suspend fun recordSkip(
        track: QueueTrack,
        withinEarlyThreshold: Boolean,
        withinFirstHalf: Boolean,
        nowEpochMs: Long,
    ) {
        if (!withinEarlyThreshold && !withinFirstHalf) return
        dao.recordSkip(
            trackKey = ListeningTrackKey.fromQueueTrack(track),
            title = track.title,
            artist = track.artist,
            album = track.album,
            skippedAtEpochMs = nowEpochMs,
            withinEarlyThreshold = withinEarlyThreshold,
            withinFirstHalf = withinFirstHalf || withinEarlyThreshold,
        )
        ensureSkipCounterSince(nowEpochMs)
    }

    fun observeMostSkipped(): Flow<List<TrackSkipStatEntity>> = dao.observeMostSkipped()

    fun observeAvailableMonths(): Flow<List<Int>> = dao.observeAvailableMonths()

    fun observePlaysInRange(startYearMonth: Int, endYearMonth: Int): Flow<List<MonthlyPlayRecord>> =
        dao.observePlaysInRange(startYearMonth, endYearMonth).map { rows -> rows.map(TrackMonthlyPlayEntity::toDomain) }

    fun observeAllPlays(): Flow<List<MonthlyPlayRecord>> =
        dao.observeAllPlays().map { rows -> rows.map(TrackMonthlyPlayEntity::toDomain) }

    fun observeAllTimePlayTotals(): Flow<Map<String, Int>> =
        dao.observeAllTimePlayTotals().map { rows -> rows.associate { it.trackKey to it.playCount } }

    suspend fun getTrackCounts(track: LibraryTrack): TrackListeningCounts {
        val key = track.listeningTrackKey()
        val skipStat = dao.getSkipStat(key)
        return TrackListeningCounts(
            playCount = dao.getPlayCount(key),
            skipCount = skipStat?.skipCount ?: 0,
            firstHalfSkipCount = skipStat?.firstHalfSkipCount ?: 0,
        )
    }

    suspend fun resetAllSkips(nowEpochMs: Long = System.currentTimeMillis()) {
        dao.resetAllSkips()
        prefs.edit().putLong(KEY_SKIP_COUNTER_SINCE, nowEpochMs).apply()
        mutableSkipCounterSince.value = nowEpochMs
    }

    suspend fun resetTrackSkips(trackKey: String) {
        dao.resetTrackSkips(trackKey)
    }

    suspend fun exportSnapshot(): ListeningStatsBackupSnapshot = ListeningStatsBackupSnapshot(
        monthlyPlays = dao.getAllMonthlyPlays(),
        skips = dao.getAllSkips(),
        skipCounterSinceEpochMs = loadSkipCounterSince(),
    )

    suspend fun restoreSnapshot(snapshot: ListeningStatsBackupSnapshot) {
        dao.replaceAll(snapshot.monthlyPlays, snapshot.skips)
        val editor = prefs.edit()
        if (snapshot.skipCounterSinceEpochMs != null && snapshot.skipCounterSinceEpochMs > 0L) {
            editor.putLong(KEY_SKIP_COUNTER_SINCE, snapshot.skipCounterSinceEpochMs)
        } else {
            editor.remove(KEY_SKIP_COUNTER_SINCE)
        }
        editor.apply()
        mutableSkipCounterSince.value = snapshot.skipCounterSinceEpochMs?.takeIf { it > 0L }
    }

    companion object {
        private const val PREFS_NAME = "shmemplay_listening_stats"
        private const val KEY_SKIP_COUNTER_SINCE = "skip_counter_since_epoch_ms"

        @Volatile
        private var instance: ListeningStatsRepository? = null

        fun get(context: Context): ListeningStatsRepository =
            instance ?: synchronized(this) {
                instance ?: ListeningStatsRepository(
                    AppDatabase.get(context).listeningStatsDao(),
                    context.applicationContext,
                ).also { instance = it }
            }
    }
}

private fun TrackMonthlyPlayEntity.toDomain(): MonthlyPlayRecord = MonthlyPlayRecord(
    yearMonth = yearMonth,
    trackKey = trackKey,
    title = title,
    artist = artist,
    album = album,
    playCount = playCount,
    listenedMs = listenedMs,
    lastPlayedAtEpochMs = lastPlayedAtEpochMs,
)
