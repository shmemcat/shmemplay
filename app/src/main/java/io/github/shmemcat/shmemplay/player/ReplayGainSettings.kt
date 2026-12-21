package io.github.shmemcat.shmemplay.player

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import io.github.shmemcat.shmemplay.domain.ReplayGainMode

data class ReplayGainPreferences(
    val enabled: Boolean = false,
    val mode: ReplayGainMode = ReplayGainMode.TRACK,
    val preampDb: Float = 0f,
    val fallbackGainDb: Float = 0f,
    val preventClipping: Boolean = true,
)

class ReplayGainSettings(context: Context) {
    private val preferences = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): ReplayGainPreferences = ReplayGainPreferences(
        enabled = preferences.getBoolean(KEY_ENABLED, false),
        mode = runCatching {
            ReplayGainMode.valueOf(preferences.getString(KEY_MODE, ReplayGainMode.TRACK.name) ?: ReplayGainMode.TRACK.name)
        }.getOrDefault(ReplayGainMode.TRACK),
        preampDb = preferences.getFloat(KEY_PREAMP_DB, 0f).coerceIn(-12f, 12f),
        fallbackGainDb = preferences.getFloat(KEY_FALLBACK_DB, 0f).coerceIn(-12f, 6f),
        preventClipping = preferences.getBoolean(KEY_PREVENT_CLIPPING, true),
    )

    fun save(value: ReplayGainPreferences) {
        preferences.edit {
            putBoolean(KEY_ENABLED, value.enabled)
            putString(KEY_MODE, value.mode.name)
            putFloat(KEY_PREAMP_DB, value.preampDb.coerceIn(-12f, 12f))
            putFloat(KEY_FALLBACK_DB, value.fallbackGainDb.coerceIn(-12f, 6f))
            putBoolean(KEY_PREVENT_CLIPPING, value.preventClipping)
        }
    }

    fun observe(onChange: (ReplayGainPreferences) -> Unit): () -> Unit {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            onChange(load())
        }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        return { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    companion object {
        internal const val PREFS_NAME = "player-replaygain-v1"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_MODE = "mode"
        private const val KEY_PREAMP_DB = "preamp_db"
        private const val KEY_FALLBACK_DB = "fallback_db"
        private const val KEY_PREVENT_CLIPPING = "prevent_clipping"
    }
}
