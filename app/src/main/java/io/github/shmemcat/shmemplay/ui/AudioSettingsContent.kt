package io.github.shmemcat.shmemplay.ui

import android.media.AudioManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.shmemcat.shmemplay.domain.ReplayGainMode
import io.github.shmemcat.shmemplay.player.AppearancePreferences
import io.github.shmemcat.shmemplay.player.AppearanceSettings
import io.github.shmemcat.shmemplay.player.AudioEqPreferences
import io.github.shmemcat.shmemplay.player.AudioOutputCategory
import io.github.shmemcat.shmemplay.player.AudioOutputRouteDetector
import io.github.shmemcat.shmemplay.player.AudioProfileSettings
import io.github.shmemcat.shmemplay.player.EqProfile
import io.github.shmemcat.shmemplay.player.ReplayGainPreferences
import io.github.shmemcat.shmemplay.player.ReplayGainSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.roundToInt

@Composable
internal fun ReplayGainSettingsContent() {
    val context = LocalContext.current
    val store = remember(context) { ReplayGainSettings(context.applicationContext) }
    var settings by remember { mutableStateOf(ReplayGainPreferences()) }
    LaunchedEffect(store) {
        settings = withContext(Dispatchers.IO) { store.load() }
    }
    DisposableEffect(store) {
        val unregister = store.observe { updated -> settings = updated }
        onDispose(unregister)
    }
    fun save(value: ReplayGainPreferences) {
        if (value == settings) return
        settings = value
        store.save(value)
    }

    Text("ReplayGain loudness normalization", style = MaterialTheme.typography.titleMedium)
    CheckOption("Enable ReplayGain", settings.enabled) { save(settings.copy(enabled = it)) }
    Text(
        "Reads embedded MP3, FLAC, and Ogg/Opus ReplayGain tags to keep volume consistent across tracks and albums.",
        style = MaterialTheme.typography.bodySmall,
    )
    if (settings.enabled) {
        Spacer(Modifier.height(8.dp))
        var modeExpanded by remember { mutableStateOf(false) }
        Box {
            OutlinedButton(onClick = { modeExpanded = true }, modifier = Modifier.fillMaxWidth()) {
                Text("Mode: ${settings.mode.label}")
            }
            DropdownMenu(expanded = modeExpanded, onDismissRequest = { modeExpanded = false }) {
                ReplayGainMode.entries.forEach { mode ->
                    DropdownMenuItem(
                        text = { Text(mode.label) },
                        onClick = {
                            modeExpanded = false
                            save(settings.copy(mode = mode))
                        },
                    )
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            String.format(Locale.US, "Preamp: %+.1f dB", settings.preampDb),
            style = MaterialTheme.typography.bodySmall,
        )
        Slider(
            value = settings.preampDb,
            onValueChange = { raw ->
                val snapped = (raw * 2f).roundToInt() / 2f
                save(settings.copy(preampDb = snapped))
            },
            valueRange = -12f..12f,
        )
        Text(
            String.format(Locale.US, "Untagged track fallback: %+.1f dB", settings.fallbackGainDb),
            style = MaterialTheme.typography.bodySmall,
        )
        Slider(
            value = settings.fallbackGainDb,
            onValueChange = { raw ->
                val snapped = (raw * 2f).roundToInt() / 2f
                save(settings.copy(fallbackGainDb = snapped))
            },
            valueRange = -12f..6f,
        )
        CheckOption("Prevent clipping using peak tags", settings.preventClipping) {
            save(settings.copy(preventClipping = it))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun EqualizerSettingsContent() {
    val context = LocalContext.current
    val store = remember(context) { AudioProfileSettings(context.applicationContext) }
    var settings by remember { mutableStateOf(AudioEqPreferences()) }
    val activeRoute by AudioOutputRouteDetector.currentRoute.collectAsState()
    var selectedProfileId by rememberSaveable { mutableStateOf(AudioOutputCategory.SPEAKER.key) }
    var showBands by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(store) {
        val loaded = withContext(Dispatchers.IO) { store.load() }
        val audioManager = context.getSystemService(AudioManager::class.java)
        val detected = if (audioManager != null) AudioOutputRouteDetector.detect(audioManager) else activeRoute
        settings = loaded
        selectedProfileId = loaded.resolveProfileFor(detected).id
    }
    DisposableEffect(store) {
        val unregister = store.observe { updated -> settings = updated }
        onDispose(unregister)
    }

    fun save(value: AudioEqPreferences) {
        if (value == settings) return
        settings = value
        store.save(value)
    }

    Text("Equalizer & per-output audio profiles", style = MaterialTheme.typography.titleMedium)
    CheckOption("Enable equalizer & audio profiles", settings.enabled) {
        save(settings.copy(enabled = it))
    }
    Text(
        "Current audio output: ${activeRoute.label}",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (settings.enabled) {
        CheckOption("Auto-switch profile by output device", settings.autoSwitchByOutput) { auto ->
            val currentEditingId = if (selectedProfileId in settings.profiles) {
                selectedProfileId
            } else {
                AudioOutputCategory.SPEAKER.key
            }
            save(
                settings.copy(
                    autoSwitchByOutput = auto,
                    manualProfileId = if (auto) settings.manualProfileId else currentEditingId,
                ),
            )
        }
        val btKey = activeRoute.bluetoothProfileKey
        val btName = activeRoute.bluetoothDeviceName
        if (btKey != null && btName != null && btKey !in settings.profiles) {
            val matchedPreset = EqProfile.suggestedPresetForBluetoothName(btName)
            OutlinedButton(
                onClick = {
                    val base = settings.profiles[AudioOutputCategory.BLUETOOTH.key]
                        ?: EqProfile.defaultFor(AudioOutputCategory.BLUETOOTH)
                    val newProfile = if (matchedPreset != null) {
                        EqProfile(
                            id = btKey,
                            label = "Bluetooth: $btName",
                            presetName = matchedPreset.name,
                            bandGainsDb = matchedPreset.bandGainsDb,
                            preGainDb = matchedPreset.preGainDb,
                        )
                    } else {
                        base.copy(id = btKey, label = "Bluetooth: $btName")
                    }
                    val next = settings.copy(
                        profiles = settings.profiles + (btKey to newProfile),
                        manualProfileId = if (settings.autoSwitchByOutput) settings.manualProfileId else btKey,
                    )
                    selectedProfileId = btKey
                    save(next)
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    if (matchedPreset != null) {
                        "Create profile for $btName (${matchedPreset.name})"
                    } else {
                        "Create profile for $btName"
                    },
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        val effectiveProfileId = if (selectedProfileId in settings.profiles) {
            selectedProfileId
        } else {
            AudioOutputCategory.SPEAKER.key
        }
        val editingProfile = settings.profiles[effectiveProfileId]
            ?: EqProfile.defaultFor(AudioOutputCategory.SPEAKER)
        var profileMenu by remember { mutableStateOf(false) }
        Box {
            OutlinedButton(onClick = { profileMenu = true }, modifier = Modifier.fillMaxWidth()) {
                Text("Editing profile: ${editingProfile.label} (${editingProfile.presetName})")
            }
            DropdownMenu(expanded = profileMenu, onDismissRequest = { profileMenu = false }) {
                settings.profiles.values.forEach { profile ->
                    DropdownMenuItem(
                        text = { Text("${profile.label} — ${profile.presetName}") },
                        onClick = {
                            profileMenu = false
                            selectedProfileId = profile.id
                            if (!settings.autoSwitchByOutput) {
                                save(settings.copy(manualProfileId = profile.id))
                            }
                        },
                    )
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            "Sound presets",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            EqProfile.SOUND_PRESETS.forEach { preset ->
                FilterChip(
                    selected = editingProfile.presetName == preset.name,
                    onClick = {
                        val updated = editingProfile.copy(
                            presetName = preset.name,
                            bandGainsDb = preset.bandGainsDb,
                            preGainDb = preset.preGainDb,
                        )
                        save(settings.copy(profiles = settings.profiles + (updated.id to updated)))
                    },
                    label = { Text(preset.name) },
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            "Device presets",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            EqProfile.DEVICE_PRESETS.forEach { preset ->
                FilterChip(
                    selected = editingProfile.presetName == preset.name,
                    onClick = {
                        val updated = editingProfile.copy(
                            presetName = preset.name,
                            bandGainsDb = preset.bandGainsDb,
                            preGainDb = preset.preGainDb,
                        )
                        save(settings.copy(profiles = settings.profiles + (updated.id to updated)))
                    },
                    label = { Text(preset.name) },
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            String.format(Locale.US, "Profile preamp: %+.1f dB", editingProfile.preGainDb),
            style = MaterialTheme.typography.bodySmall,
        )
        Slider(
            value = editingProfile.preGainDb,
            onValueChange = { raw ->
                val snapped = (raw * 2f).roundToInt() / 2f
                val updated = editingProfile.copy(preGainDb = snapped)
                save(settings.copy(profiles = settings.profiles + (updated.id to updated)))
            },
            valueRange = EqProfile.MIN_BAND_DB..EqProfile.MAX_BAND_DB,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = { showBands = !showBands }) {
                Text(if (showBands) "Hide 10-band EQ" else "Customize 10-band EQ")
            }
            if (editingProfile.id.startsWith("bt:")) {
                TextButton(
                    onClick = {
                        val remaining = settings.profiles - editingProfile.id
                        val fallbackId = AudioOutputCategory.BLUETOOTH.key
                        selectedProfileId = fallbackId
                        save(
                            settings.copy(
                                profiles = remaining,
                                manualProfileId = if (settings.manualProfileId == editingProfile.id) fallbackId else settings.manualProfileId,
                            ),
                        )
                    },
                ) {
                    Text("Remove device profile")
                }
            }
        }
        if (showBands) {
            Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                EqProfile.EQ_BAND_LABELS.forEachIndexed { index, freqLabel ->
                    val gain = editingProfile.bandGainsDb.getOrElse(index) { 0f }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "$freqLabel Hz",
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.weight(0.22f),
                        )
                        Slider(
                            value = gain,
                            onValueChange = { raw ->
                                val snapped = (raw * 2f).roundToInt() / 2f
                                val nextBands = editingProfile.bandGainsDb.toMutableList().apply {
                                    while (size <= index) add(0f)
                                    this[index] = snapped
                                }
                                val updated = editingProfile.copy(
                                    presetName = "Custom",
                                    bandGainsDb = nextBands,
                                )
                                save(settings.copy(profiles = settings.profiles + (updated.id to updated)))
                            },
                            valueRange = EqProfile.MIN_BAND_DB..EqProfile.MAX_BAND_DB,
                            modifier = Modifier.weight(0.60f),
                        )
                        Text(
                            String.format(Locale.US, "%+.1f", gain),
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.weight(0.18f),
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun AppearanceSettingsContent() {
    val context = LocalContext.current
    val store = remember(context) { AppearanceSettings(context.applicationContext) }
    var settings by remember { mutableStateOf(AppearancePreferences()) }
    LaunchedEffect(store) {
        settings = withContext(Dispatchers.IO) { store.load() }
    }
    DisposableEffect(store) {
        val unregister = store.observe { updated -> settings = updated }
        onDispose(unregister)
    }
    fun save(value: AppearancePreferences) {
        if (value == settings) return
        settings = value
        store.save(value)
    }

    Text("Now Playing appearance", style = MaterialTheme.typography.titleMedium)
    CheckOption("Subtle album-art surface tint on Now Playing", settings.tintNowPlayingFromArtwork) {
        save(settings.copy(tintNowPlayingFromArtwork = it))
    }
    Text(
        "Gently tints the Now Playing background from the current cover art while keeping text contrast clear.",
        style = MaterialTheme.typography.bodySmall,
    )
}
