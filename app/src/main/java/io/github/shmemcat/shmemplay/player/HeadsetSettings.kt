package io.github.shmemcat.shmemplay.player

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

data class HeadsetPreferences(
    val pauseOnDisconnect: Boolean = true,
    val resumeBluetooth: Boolean = false,
    val resumeWired: Boolean = false,
    val preventAutoplay: Boolean = true,
    val doublePress: String = "Next",
    val triplePress: String = "Previous",
)

class HeadsetSettings(context: Context) {
    private val preferences = context.applicationContext
        .getSharedPreferences("player-headset-v1", Context.MODE_PRIVATE)

    fun load(): HeadsetPreferences = HeadsetPreferences(
        pauseOnDisconnect = preferences.getBoolean("pause", true),
        resumeBluetooth = preferences.getBoolean("bluetooth", false),
        resumeWired = preferences.getBoolean("wired", false),
        preventAutoplay = preferences.getBoolean("preventAutoplay", true),
        doublePress = preferences.getString("double", "Next") ?: "Next",
        triplePress = preferences.getString("triple", "Previous") ?: "Previous",
    )

    fun save(value: HeadsetPreferences) {
        preferences.edit {
            putBoolean("pause", value.pauseOnDisconnect)
            putBoolean("bluetooth", value.resumeBluetooth)
            putBoolean("wired", value.resumeWired)
            putBoolean("preventAutoplay", value.preventAutoplay)
            putString("double", value.doublePress)
            putString("triple", value.triplePress)
        }
    }

    fun observe(onChange: (HeadsetPreferences) -> Unit): () -> Unit {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            onChange(load())
        }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        return { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }
}
