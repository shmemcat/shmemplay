package io.github.shmemcat.shmemplay.player

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioAttributes as AndroidAudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

enum class AudioOutputCategory(val key: String, val label: String) {
    SPEAKER("category:speaker", "Phone speaker"),
    WIRED("category:wired", "Wired / USB audio"),
    BLUETOOTH("category:bluetooth", "Bluetooth (default)"),
}

data class AudioOutputRoute(
    val key: String,
    val label: String,
    val category: AudioOutputCategory,
    val bluetoothDeviceName: String? = null,
) {
    val bluetoothProfileKey: String?
        get() = bluetoothDeviceName
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { "bt:${it.lowercase(Locale.ROOT)}" }
}

data class EqPreset(
    val name: String,
    val bandGainsDb: List<Float>,
    val preGainDb: Float,
    val isDevicePreset: Boolean = false,
)

data class EqProfile(
    val id: String,
    val label: String,
    val presetName: String = "Flat",
    val bandGainsDb: List<Float> = FLAT_BANDS,
    val preGainDb: Float = 0f,
) {
    fun normalized(): EqProfile {
        val padded = List(EQ_BAND_FREQUENCIES_HZ.size) { index ->
            bandGainsDb.getOrElse(index) { 0f }.coerceIn(MIN_BAND_DB, MAX_BAND_DB)
        }
        return copy(
            bandGainsDb = padded,
            preGainDb = preGainDb.coerceIn(MIN_BAND_DB, MAX_BAND_DB),
        )
    }

    companion object {
        val EQ_BAND_FREQUENCIES_HZ = listOf(31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000)
        val EQ_BAND_LABELS = listOf("31", "62", "125", "250", "500", "1k", "2k", "4k", "8k", "16k")
        const val MIN_BAND_DB = -12f
        const val MAX_BAND_DB = 12f
        val FLAT_BANDS = List(10) { 0f }

        val PRESET_LIST: List<EqPreset> = listOf(
            EqPreset("Flat", listOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f), preGainDb = 0f),
            EqPreset("Bass Boost", listOf(5.5f, 4.5f, 3.0f, 1.0f, 0f, 0f, 0f, 0.5f, 1.0f, 1.0f), preGainDb = -5.5f),
            EqPreset("Warm", listOf(2.5f, 2.0f, 1.5f, 0.5f, 0f, -0.5f, -1.0f, -1.5f, -2.0f, -2.5f), preGainDb = -2.5f),
            EqPreset("Vocal", listOf(-2.0f, -1.5f, -0.5f, 1.0f, 2.5f, 3.5f, 3.0f, 1.5f, 0f, -1.0f), preGainDb = -3.5f),
            EqPreset("Bright", listOf(-1.0f, -0.5f, 0f, 0f, 0.5f, 1.0f, 2.0f, 3.0f, 3.5f, 3.5f), preGainDb = -3.5f),
            EqPreset("V-Shape", listOf(4.0f, 3.0f, 1.5f, -1.0f, -2.0f, -1.5f, 0.5f, 2.5f, 3.5f, 4.0f), preGainDb = -4.0f),
            EqPreset("Phone Speaker", listOf(-4.0f, -2.0f, 0f, -1.5f, 0f, 1.5f, 2.5f, 1.5f, -1.0f, -2.0f), preGainDb = -2.5f),
            EqPreset(
                name = "Sony WH-1000XM5",
                bandGainsDb = listOf(0f, -1.5f, -4.0f, -3.5f, -0.5f, 1.5f, 3.5f, 2.0f, 2.5f, 3.5f),
                preGainDb = -4.0f,
                isDevicePreset = true,
            ),
            EqPreset(
                name = "AirPods Pro 2",
                bandGainsDb = listOf(1.5f, -0.5f, 0.5f, -1.0f, -1.5f, 0f, 1.0f, -0.5f, 1.0f, -1.5f),
                preGainDb = -1.5f,
                isDevicePreset = true,
            ),
            EqPreset(
                name = "Tribit XSound Go",
                bandGainsDb = listOf(-2.0f, 1.5f, 3.0f, -1.5f, -1.0f, 0f, 1.0f, 1.0f, -0.5f, -1.0f),
                preGainDb = -3.0f,
                isDevicePreset = true,
            ),
        )

        val SOUND_PRESETS: List<EqPreset> = PRESET_LIST.filterNot { it.isDevicePreset }
        val DEVICE_PRESETS: List<EqPreset> = PRESET_LIST.filter { it.isDevicePreset }

        val PRESETS: LinkedHashMap<String, List<Float>> = LinkedHashMap<String, List<Float>>().apply {
            PRESET_LIST.forEach { put(it.name, it.bandGainsDb) }
        }

        fun suggestedPresetForBluetoothName(deviceName: String): EqPreset? {
            val normalized = deviceName.lowercase(Locale.ROOT)
            return when {
                "wh-1000xm5" in normalized || "xm5" in normalized ->
                    PRESET_LIST.firstOrNull { it.name == "Sony WH-1000XM5" }
                "airpods pro" in normalized ->
                    PRESET_LIST.firstOrNull { it.name == "AirPods Pro 2" }
                "xsound go" in normalized ->
                    PRESET_LIST.firstOrNull { it.name == "Tribit XSound Go" }
                else -> null
            }
        }

        fun defaultFor(category: AudioOutputCategory): EqProfile = EqProfile(
            id = category.key,
            label = category.label,
        )
    }
}

data class AudioEqPreferences(
    val enabled: Boolean = false,
    val autoSwitchByOutput: Boolean = true,
    val manualProfileId: String = AudioOutputCategory.SPEAKER.key,
    val profiles: Map<String, EqProfile> = defaultProfiles(),
) {
    fun resolveProfileFor(route: AudioOutputRoute): EqProfile {
        if (!autoSwitchByOutput) {
            return profiles[manualProfileId] ?: defaultProfiles().getValue(AudioOutputCategory.SPEAKER.key)
        }
        val btKey = route.bluetoothProfileKey
        if (btKey != null) {
            profiles[btKey]?.let { return it }
        }
        return profiles[route.category.key] ?: EqProfile.defaultFor(route.category)
    }

    companion object {
        fun defaultProfiles(): Map<String, EqProfile> = linkedMapOf(
            AudioOutputCategory.SPEAKER.key to EqProfile.defaultFor(AudioOutputCategory.SPEAKER),
            AudioOutputCategory.WIRED.key to EqProfile.defaultFor(AudioOutputCategory.WIRED),
            AudioOutputCategory.BLUETOOTH.key to EqProfile.defaultFor(AudioOutputCategory.BLUETOOTH),
        )
    }
}

object AudioOutputRouteDetector {
    private val mutableCurrentRoute = MutableStateFlow(
        AudioOutputRoute(
            key = AudioOutputCategory.SPEAKER.key,
            label = AudioOutputCategory.SPEAKER.label,
            category = AudioOutputCategory.SPEAKER,
        ),
    )
    val currentRoute: StateFlow<AudioOutputRoute> = mutableCurrentRoute.asStateFlow()

    fun detect(audioManager: AudioManager): AudioOutputRoute {
        val activeSinks: Array<AudioDeviceInfo> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching {
                val attrs = AndroidAudioAttributes.Builder()
                    .setUsage(AndroidAudioAttributes.USAGE_MEDIA)
                    .setContentType(AndroidAudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
                audioManager.getAudioDevicesForAttributes(attrs).toTypedArray()
            }.getOrDefault(emptyArray())
        } else {
            emptyArray()
        }
        val sinks = if (activeSinks.isNotEmpty()) {
            activeSinks
        } else {
            runCatching { audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }
                .getOrDefault(emptyArray())
        }
        val route = classify(sinks)
        mutableCurrentRoute.value = route
        return route
    }

    internal fun classify(devices: Array<out AudioDeviceInfo>): AudioOutputRoute {
        val bluetoothSink = devices.firstOrNull { device ->
            device.isSink && (
                device.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    (
                        Build.VERSION.SDK_INT >= 31 &&
                            device.type in setOf(
                                AudioDeviceInfo.TYPE_BLE_HEADSET,
                                AudioDeviceInfo.TYPE_BLE_SPEAKER,
                            )
                        )
                )
        }
        if (bluetoothSink != null) {
            val rawName = runCatching { bluetoothSink.productName?.toString()?.trim() }.getOrNull()
                ?.takeIf { it.isNotEmpty() && !it.equals("android", ignoreCase = true) }
            val key = rawName?.let { "bt:${it.lowercase(Locale.ROOT)}" } ?: AudioOutputCategory.BLUETOOTH.key
            val label = rawName?.let { "Bluetooth: $it" } ?: AudioOutputCategory.BLUETOOTH.label
            return AudioOutputRoute(
                key = key,
                label = label,
                category = AudioOutputCategory.BLUETOOTH,
                bluetoothDeviceName = rawName,
            )
        }
        val wiredSink = devices.firstOrNull { device ->
            device.isSink && device.type in WIRED_TYPES
        }
        if (wiredSink != null) {
            return AudioOutputRoute(
                key = AudioOutputCategory.WIRED.key,
                label = AudioOutputCategory.WIRED.label,
                category = AudioOutputCategory.WIRED,
            )
        }
        return AudioOutputRoute(
            key = AudioOutputCategory.SPEAKER.key,
            label = AudioOutputCategory.SPEAKER.label,
            category = AudioOutputCategory.SPEAKER,
        )
    }

    private val WIRED_TYPES = setOf(
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_AUX_LINE,
    )
}

class AudioProfileSettings(context: Context) {
    private val preferences = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): AudioEqPreferences {
        val enabled = preferences.getBoolean(KEY_ENABLED, false)
        val autoSwitch = preferences.getBoolean(KEY_AUTO_SWITCH, true)
        val manualId = preferences.getString(KEY_MANUAL_ID, AudioOutputCategory.SPEAKER.key)
            ?: AudioOutputCategory.SPEAKER.key
        val profiles = AudioEqPreferences.defaultProfiles().toMutableMap()
        val rawProfiles = preferences.getString(KEY_PROFILES_JSON, null)
        if (!rawProfiles.isNullOrBlank()) {
            runCatching {
                val array = JSONArray(rawProfiles)
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    val id = obj.optString("id").takeIf { it.isNotBlank() } ?: continue
                    val label = obj.optString("label").ifBlank { id }
                    val presetName = obj.optString("presetName", "Custom")
                    val preGain = obj.optDouble("preGainDb", 0.0).toFloat()
                    val bandsJson = obj.optJSONArray("bands")
                    val bands = if (bandsJson != null) {
                        List(bandsJson.length()) { idx -> bandsJson.optDouble(idx, 0.0).toFloat() }
                    } else {
                        EqProfile.FLAT_BANDS
                    }
                    profiles[id] = EqProfile(id, label, presetName, bands, preGain).normalized()
                }
            }
        }
        return AudioEqPreferences(
            enabled = enabled,
            autoSwitchByOutput = autoSwitch,
            manualProfileId = if (manualId in profiles) manualId else AudioOutputCategory.SPEAKER.key,
            profiles = profiles,
        )
    }

    fun save(value: AudioEqPreferences) {
        val array = JSONArray()
        value.profiles.values.forEach { raw ->
            val p = raw.normalized()
            val bands = JSONArray().apply { p.bandGainsDb.forEach { put(it.toDouble()) } }
            array.put(
                JSONObject()
                    .put("id", p.id)
                    .put("label", p.label)
                    .put("presetName", p.presetName)
                    .put("preGainDb", p.preGainDb.toDouble())
                    .put("bands", bands),
            )
        }
        preferences.edit {
            putBoolean(KEY_ENABLED, value.enabled)
            putBoolean(KEY_AUTO_SWITCH, value.autoSwitchByOutput)
            putString(KEY_MANUAL_ID, value.manualProfileId)
            putString(KEY_PROFILES_JSON, array.toString())
        }
    }

    fun observe(onChange: (AudioEqPreferences) -> Unit): () -> Unit {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            onChange(load())
        }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        return { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    companion object {
        internal const val PREFS_NAME = "player-eq-profiles-v1"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_AUTO_SWITCH = "auto_switch"
        private const val KEY_MANUAL_ID = "manual_profile_id"
        private const val KEY_PROFILES_JSON = "profiles_json"
    }
}
