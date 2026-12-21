package io.github.shmemcat.shmemplay.player

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

data class AppearancePreferences(
    val tintNowPlayingFromArtwork: Boolean = false,
)

class AppearanceSettings(context: Context) {
    private val preferences = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): AppearancePreferences = AppearancePreferences(
        tintNowPlayingFromArtwork = preferences.getBoolean(KEY_TINT_NOW_PLAYING, false),
    )

    fun save(value: AppearancePreferences) {
        preferences.edit {
            putBoolean(KEY_TINT_NOW_PLAYING, value.tintNowPlayingFromArtwork)
        }
    }

    fun observe(onChange: (AppearancePreferences) -> Unit): () -> Unit {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            onChange(load())
        }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        return { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    companion object {
        internal const val PREFS_NAME = "player-appearance-v1"
        private const val KEY_TINT_NOW_PLAYING = "tint_now_playing_artwork"
    }
}
