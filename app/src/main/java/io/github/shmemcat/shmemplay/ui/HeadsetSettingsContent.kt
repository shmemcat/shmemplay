package io.github.shmemcat.shmemplay.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import io.github.shmemcat.shmemplay.player.HeadsetPreferences
import io.github.shmemcat.shmemplay.player.HeadsetSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun HeadsetSettingsContent() {
    val context = LocalContext.current
    val store = remember(context) { HeadsetSettings(context.applicationContext) }
    val scope = rememberCoroutineScope()
    var settings by remember { mutableStateOf(HeadsetPreferences()) }
    LaunchedEffect(store) {
        settings = withContext(Dispatchers.IO) { store.load() }
    }
    DisposableEffect(store) {
        val unregister = store.observe { updated -> settings = updated }
        onDispose(unregister)
    }
    fun save(value: HeadsetPreferences) {
        settings = value
        scope.launch(Dispatchers.IO) { store.save(value) }
    }
    Text("Headset, Bluetooth and speakers", style = MaterialTheme.typography.titleMedium)
    CheckOption("Pause on disconnect", settings.pauseOnDisconnect) { save(settings.copy(pauseOnDisconnect = it)) }
    CheckOption("Resume on Bluetooth reconnect", settings.resumeBluetooth) { save(settings.copy(resumeBluetooth = it)) }
    CheckOption("Resume on wired reconnect", settings.resumeWired) { save(settings.copy(resumeWired = it)) }
    Text(
        "Reconnect resumes only the song paused by a disconnection. A manual pause or queue switch cancels it.",
        style = MaterialTheme.typography.bodySmall,
    )
    CheckOption("Block unsolicited external play commands", settings.preventAutoplay) {
        save(settings.copy(preventAutoplay = it))
    }
    Text(
        "Android Auto, Android media controls, and trusted music widgets remain available. Android Auto chooses which app to resume; play Shmemplay in the car to make it your most recently used player.",
        style = MaterialTheme.typography.bodySmall,
    )
    val actions = listOf("Next", "Previous", "Play / pause", "None")
    TextButton(
        modifier = Modifier.fillMaxWidth(),
        onClick = { save(settings.copy(doublePress = actions[(actions.indexOf(settings.doublePress) + 1) % actions.size])) },
    ) { Text("Double press: " + settings.doublePress) }
    TextButton(
        modifier = Modifier.fillMaxWidth(),
        onClick = { save(settings.copy(triplePress = actions[(actions.indexOf(settings.triplePress) + 1) % actions.size])) },
    ) { Text("Triple press: " + settings.triplePress) }
    Text(
        "Raw headset clicks within 400 ms are grouped. Four or more clicks seek forward 10 seconds. Devices that send Next/Previous commands use those commands directly.",
        style = MaterialTheme.typography.bodySmall,
    )
}
