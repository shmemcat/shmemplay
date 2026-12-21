package io.github.shmemcat.shmemplay.player

import android.app.PendingIntent
import android.content.Intent
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingSimpleBasePlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import io.github.shmemcat.shmemplay.MainActivity
import io.github.shmemcat.shmemplay.domain.AudioTextTags
import io.github.shmemcat.shmemplay.domain.ReplayGainCalculator
import io.github.shmemcat.shmemplay.domain.ReplayGainData
import android.content.Context
import android.net.Uri
import android.util.LruCache
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.FileNotFoundException
import java.util.concurrent.atomic.AtomicBoolean

@androidx.annotation.OptIn(UnstableApi::class)
class PlaybackService : MediaLibraryService(), PlaybackEngine {
    private lateinit var exo: ExoPlayer
    private lateinit var repository: PlayerRepository
    private var session: MediaLibrarySession? = null
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var tickerJob: Job? = null
    private var loadedQueueId: String? = null
    private var loadedTrackId: String? = null
    private val reconnect = DisconnectResumeGuard()
    private lateinit var headset: HeadsetSettings
    private var unregisterHeadsetObserver: (() -> Unit)? = null
    private lateinit var replayGainSettings: ReplayGainSettings
    private var unregisterReplayGainObserver: (() -> Unit)? = null
    private lateinit var eqSettings: AudioProfileSettings
    private var unregisterEqObserver: (() -> Unit)? = null
    private val replayGainProcessor = ReplayGainAudioProcessor()
    private val replayGainCache = LruCache<String, ReplayGainData>(512)
    private var replayGainJob: Job? = null
    private val eqController = AudioEqController()
    private lateinit var audioManager: AudioManager
    private lateinit var baseDataSourceFactory: DefaultDataSource.Factory
    private val handler = Handler(Looper.getMainLooper())
    private var clicks = 0
    private val clickAction = Runnable {
        val action = when (clicks) {
            1 -> "Play / pause"
            2 -> headset.load().doublePress
            3 -> headset.load().triplePress
            else -> "Forward"
        }
        clicks = 0
        when (action) {
            "Next" -> repository.next()
            "Previous" -> repository.previous()
            "Play / pause" -> repository.playPause()
            "Forward" -> repository.seekBy(10_000L)
        }
    }
    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            refreshOutputAudioProfile()
            val bluetooth = addedDevices.any {
                it.isSink && (
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                        (
                            Build.VERSION.SDK_INT >= 31 &&
                                it.type in setOf(
                                    AudioDeviceInfo.TYPE_BLE_HEADSET,
                                    AudioDeviceInfo.TYPE_BLE_SPEAKER,
                                )
                            )
                    )
            }
            val wired = addedDevices.any {
                it.isSink && it.type in WIRED_SINK_TYPES
            }
            if (!bluetooth && !wired) return
            val options = headset.load()
            val enabledForRoute = (bluetooth && options.resumeBluetooth) || (wired && options.resumeWired)
            if (!enabledForRoute) return
            val q = repository.state.value.book.active
            if (reconnect.consume(q?.id, q?.currentId, enabled = true)) {
                repository.resumeActiveFromReconnect(q!!.id)
            }
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            refreshOutputAudioProfile()
        }
    }

    override val positionMs: Long get() = exo.currentPosition.coerceAtLeast(0)
    override val playing: Boolean get() = exo.playWhenReady

    private fun startTicker() {
        if (tickerJob?.isActive == true) return
        tickerJob = serviceScope.launch {
            var tick = 0
            while (isActive) {
                delay(500)
                repository.tick()
                if (++tick % 10 == 0) repository.checkpoint()
            }
        }
    }

    private fun stopTicker() {
        tickerJob?.cancel()
        tickerJob = null
    }

    override fun onCreate() {
        super.onCreate()
        repository = PlayerRepository.get(this)
        headset = HeadsetSettings(this)
        replayGainSettings = ReplayGainSettings(this)
        eqSettings = AudioProfileSettings(this)
        audioManager = getSystemService(AudioManager::class.java)
        baseDataSourceFactory = DefaultDataSource.Factory(this)
        val renderersFactory = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): AudioSink {
                @Suppress("DEPRECATION")
                return DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioProcessors(arrayOf(replayGainProcessor))
                    .build()
            }
        }
        exo = ExoPlayer.Builder(this, renderersFactory)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                true,
            )
            .setHandleAudioBecomingNoisy(headset.load().pauseOnDisconnect)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .setSeekBackIncrementMs(10_000)
            .setSeekForwardIncrementMs(10_000)
            .build()
        exo.addListener(object : Player.Listener {
            override fun onAudioSessionIdChanged(audioSessionId: Int) {
                refreshOutputAudioProfile()
            }
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    stopTicker()
                    repository.next(manual = false)
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) startTicker() else stopTicker()
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY) {
                    val q = repository.state.value.book.active
                    reconnect.disconnected(q?.id, q?.currentId)
                } else if (
                    reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST ||
                    reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS
                ) {
                    reconnect.invalidate()
                }
                repository.onEnginePlaybackChanged(playWhenReady)
                if (!playWhenReady) {
                    stopTicker()
                    repository.checkpoint()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                stopTicker()
                exo.pause()
                val mediaId = exo.currentMediaItem?.mediaId
                if (mediaId != null && isMissingOrMismatchedMedia(error)) {
                    repository.markUnavailable(
                        entry = mediaId,
                        errorMessage = "This saved song could not be played. Its queue entry is retained. ${error.errorCodeName}",
                        pauseIfActive = true,
                    )
                } else {
                    repository.reportError("Playback failed (${error.errorCodeName}). You can retry playing this song.")
                }
            }
        })
        val transport = object : ForwardingSimpleBasePlayer(exo) {
            override fun getState(): State {
                val state = super.getState()
                return state.buildUpon().setAvailableCommands(
                    state.availableCommands.buildUpon()
                        .add(Player.COMMAND_SEEK_TO_NEXT).add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                        .add(Player.COMMAND_SEEK_TO_PREVIOUS).add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                        .remove(Player.COMMAND_CHANGE_MEDIA_ITEMS).add(Player.COMMAND_SET_MEDIA_ITEM)
                        .remove(Player.COMMAND_SET_REPEAT_MODE).remove(Player.COMMAND_SET_SHUFFLE_MODE)
                        .build(),
                ).build()
            }

            override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
                reconnect.invalidate()
                return serviceScope.future { repository.setPlayingFromController(playWhenReady) }
            }

            override fun handleSetMediaItems(
                mediaItems: List<MediaItem>,
                startIndex: Int,
                startPositionMs: Long,
            ): ListenableFuture<*> = serviceScope.future {
                require(mediaItems.size == 1 && (startIndex == 0 || startIndex == C.INDEX_UNSET))
                val selection = QueueMediaLibrary.selection(mediaItems.single().mediaId)
                    ?: error("Unknown saved queue item")
                repository.selectFromController(selection, startPositionMs.takeUnless { it == C.TIME_UNSET })
            }

            override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
                reconnect.invalidate()
                return when (seekCommand) {
                    Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM ->
                        serviceScope.future { repository.nextFromController() }
                    Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM ->
                        serviceScope.future { repository.previousFromController() }
                    else -> super.handleSeek(mediaItemIndex, positionMs, seekCommand).also { future ->
                        future.addListener({ repository.syncExternalSeek() }, MoreExecutors.directExecutor())
                    }
                }
            }
        }
        val openIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val open = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val callback = object : QueueLibraryCallback(repository, serviceScope, headset, packageName) {
            override fun onMediaButtonEvent(
                session: MediaSession,
                controllerInfo: MediaSession.ControllerInfo,
                intent: Intent,
            ): Boolean {
                @Suppress("DEPRECATION")
                val event = intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT) ?: return false
                if (event.keyCode != KeyEvent.KEYCODE_HEADSETHOOK) return false
                if (!canControl(session, controllerInfo)) return true
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    reconnect.invalidate()
                    clicks++
                    handler.removeCallbacks(clickAction)
                    handler.postDelayed(clickAction, 400)
                }
                return true
            }
        }
        val bitmapLoader = ArtworkBitmapLoader(
            context = applicationContext,
            executor = DataSourceBitmapLoader.DEFAULT_EXECUTOR_SERVICE.get(),
            fallback = DataSourceBitmapLoader.Builder(this).build(),
        )
        session = MediaLibrarySession.Builder(this, transport, callback)
            .setSessionActivity(open)
            .setBitmapLoader(bitmapLoader)
            .build()
        addSession(session!!)
        repository.attach(this)
        unregisterHeadsetObserver = headset.observe { prefs ->
            handler.post {
                if (session != null) {
                    exo.setHandleAudioBecomingNoisy(prefs.pauseOnDisconnect)
                    session?.let(callback::refreshControllerCommands)
                }
            }
        }
        unregisterReplayGainObserver = replayGainSettings.observe {
            handler.post { updateReplayGainForActiveQueue() }
        }
        unregisterEqObserver = eqSettings.observe {
            handler.post { refreshOutputAudioProfile() }
        }
        serviceScope.launch {
            repository.state
                .map { Triple(it.book.revision, it.book.activeId, it.book.active?.currentId) }
                .distinctUntilChanged()
                .collectLatest {
                    session?.let { activeSession ->
                        callback.notifyQueueChanges(activeSession, repository.state.value.book)
                    }
                }
        }
        audioManager.registerAudioDeviceCallback(devices, handler)
        refreshOutputAudioProfile()
        updateReplayGainForActiveQueue()
    }

    private fun refreshOutputAudioProfile() {
        val route = AudioOutputRouteDetector.detect(audioManager)
        val prefs = eqSettings.load()
        val sessionId = runCatching { exo.audioSessionId }.getOrDefault(0)
        eqController.apply(sessionId, prefs.enabled, prefs.resolveProfileFor(route))
    }

    private fun updateReplayGainForActiveQueue(queueOverride: MusicQueue? = null) {
        replayGainJob?.cancel()
        val prefs = replayGainSettings.load()
        if (!prefs.enabled) {
            replayGainProcessor.setGain(1.0f)
            return
        }
        val queue = queueOverride ?: repository.state.value.book.active
        val current = queue?.current
        if (queue == null || current == null) {
            replayGainProcessor.setGain(1.0f)
            return
        }
        val isAlbumContext = isInAlbumContext(queue, current)
        val cached = replayGainCache.get(current.id)
        if (cached != null) {
            val gain = ReplayGainCalculator.computeLinearGain(
                enabled = true,
                data = cached.takeIf { it.hasAny },
                mode = prefs.mode,
                isAlbumContext = isAlbumContext,
                preampDb = prefs.preampDb,
                fallbackGainDb = prefs.fallbackGainDb,
                preventClipping = prefs.preventClipping,
            )
            replayGainProcessor.setGain(gain)
            return
        }
        // Reset immediately to neutral/fallback so the previous track's gain never bleeds into the new song
        replayGainProcessor.setGain(
            ReplayGainCalculator.computeLinearGain(
                enabled = true,
                data = null,
                mode = prefs.mode,
                isAlbumContext = isAlbumContext,
                preampDb = prefs.preampDb,
                fallbackGainDb = prefs.fallbackGainDb,
                preventClipping = prefs.preventClipping,
            ),
        )
        val expectedQueueId = queue.id
        val expectedTrackId = current.id
        replayGainJob = serviceScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openInputStream(Uri.parse(current.uri))?.use { stream ->
                        AudioTextTags.read(stream).replayGain
                    }
                }.getOrNull() ?: ReplayGainData()
            }
            replayGainCache.put(expectedTrackId, loaded)
            if (loadedQueueId != expectedQueueId || loadedTrackId != expectedTrackId) {
                return@launch
            }
            val latestPrefs = replayGainSettings.load()
            val gain = ReplayGainCalculator.computeLinearGain(
                enabled = latestPrefs.enabled,
                data = loaded.takeIf { it.hasAny },
                mode = latestPrefs.mode,
                isAlbumContext = isAlbumContext,
                preampDb = latestPrefs.preampDb,
                fallbackGainDb = latestPrefs.fallbackGainDb,
                preventClipping = latestPrefs.preventClipping,
            )
            replayGainProcessor.setGain(gain)
        }
    }

    private fun isInAlbumContext(queue: MusicQueue, current: QueueTrack): Boolean {
        if (queue.policy.shuffle) return false
        val album = current.album.trim()
        if (album.isEmpty() || album.equals("Unknown album", ignoreCase = true)) return false
        val idx = queue.entries.indexOfFirst { it.id == current.id }
        if (idx < 0) return false
        val prevSame = idx > 0 && queue.entries[idx - 1].album.equals(album, ignoreCase = true)
        val nextSame = idx + 1 < queue.entries.size && queue.entries[idx + 1].album.equals(album, ignoreCase = true)
        return prevSame || nextSame
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = session

    override fun releaseActiveMedia() {
        stopTicker()
        replayGainJob?.cancel()
        exo.pause()
        exo.clearMediaItems()
        loadedQueueId = null
        loadedTrackId = null
    }

    override fun apply(book: QueueBook, play: Boolean?, seek: Boolean) {
        val q = book.active
        val current = q?.current
        if (current == null) {
            releaseActiveMedia()
            return
        }
        val changed = loadedQueueId != q.id || loadedTrackId != current.id || exo.currentMediaItem?.mediaId != current.id
        if (changed || seek || play != null) reconnect.invalidate()
        if (changed) {
            val continuePlaying = play ?: exo.playWhenReady
            val item = current.mediaItem(artworkAuthority = "$packageName.artwork")
            val verifiedForLoad = AtomicBoolean(false)
            val dataSources = DataSource.Factory {
                IdentityCheckedDataSource(
                    context = applicationContext,
                    expected = current,
                    delegate = baseDataSourceFactory.createDataSource(),
                    verifiedForLoad = verifiedForLoad,
                )
            }
            val source = DefaultMediaSourceFactory(dataSources).createMediaSource(item)
            exo.setMediaSource(source, q.positionMs)
            loadedQueueId = q.id
            loadedTrackId = current.id
            updateReplayGainForActiveQueue(q)
            refreshOutputAudioProfile()
            exo.prepare()
            exo.playWhenReady = continuePlaying
        } else {
            updateReplayGainForActiveQueue(q)
            if (seek) exo.seekTo(q.positionMs)
            if (play != null) {
                if (play && (exo.playbackState == Player.STATE_IDLE || exo.playbackState == Player.STATE_ENDED)) {
                    if (exo.playbackState == Player.STATE_ENDED) exo.seekTo(0)
                    exo.prepare()
                }
                exo.playWhenReady = play
            }
        }
    }

    override fun onDestroy() {
        stopTicker()
        replayGainJob?.cancel()
        unregisterHeadsetObserver?.invoke()
        unregisterHeadsetObserver = null
        unregisterReplayGainObserver?.invoke()
        unregisterReplayGainObserver = null
        unregisterEqObserver?.invoke()
        unregisterEqObserver = null
        eqController.release()
        audioManager.unregisterAudioDeviceCallback(devices)
        handler.removeCallbacks(clickAction)
        repository.detach(this)
        serviceScope.cancel()
        session?.release()
        session = null
        exo.release()
        super.onDestroy()
    }

    companion object {
        private val WIRED_SINK_TYPES = setOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_AUX_LINE,
        )

        internal fun isMissingOrMismatchedMedia(error: Throwable?): Boolean {
            var current: Throwable? = error
            val seen = hashSetOf<Throwable>()
            while (current != null && seen.add(current)) {
                if (current is MediaIdentityMismatchException || current is FileNotFoundException) {
                    return true
                }
                current = current.cause
            }
            return false
        }
    }
}
