package com.absreader.audio

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import com.absreader.BuildConfig
import com.absreader.MainActivity
import com.absreader.data.AccountRepository
import com.absreader.data.BookRepository
import com.absreader.data.db.AccountEntity
import com.absreader.data.prefs.ListeningSettings
import com.absreader.data.prefs.SettingsRepository
import com.absreader.di.ApplicationScope
import com.absreader.download.AudioDownloads
import com.absreader.net.withOwnConnections
import com.absreader.sync.abs.AbsClient
import com.absreader.sync.abs.AbsDeviceInfo
import com.absreader.sync.abs.AbsException
import com.absreader.sync.abs.AbsPlayRequest
import com.absreader.sync.abs.AbsPlaybackSession
import com.absreader.trackers.TrackerRepository
import com.absreader.tts.TtsController
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.time.ZonedDateTime
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs

/** What the player screen and the notification show. Positions are seconds over the whole book. */
data class AudioState(
    val active: Boolean = false,
    val loading: Boolean = false,
    /** The account the loaded book belongs to. */
    val accountId: String? = null,
    val itemId: String? = null,
    val title: String? = null,
    val author: String? = null,
    val coverUrl: String? = null,
    val playing: Boolean = false,
    val buffering: Boolean = false,
    val finished: Boolean = false,
    val position: Double = 0.0,
    val duration: Double = 0.0,
    val chapters: List<ChapterSpan> = emptyList(),
    val chapterIndex: Int = -1,
    val speed: Float = 1f,
    val sleepTimer: AudioSleepTimer = AudioSleepTimer.Off,
    val error: String? = null,
    /** Playing the downloaded files rather than streaming. */
    val local: Boolean = false,
) {
    val chapter: ChapterSpan? get() = chapters.getOrNull(chapterIndex)
}

/**
 * Plays audiobooks from Audiobookshelf. Plays the downloaded files when the book is on the device
 * ([AudioDownloads]), otherwise streams the server's files with the account's own HTTP client. A
 * playback session is opened on the server whenever it can be reached, and the position reported:
 * to the session while playing (every 15 seconds, or every minute on a metered network, see
 * [NetworkPolicy]) and on every pause, so the server saves it as progress; and to the local copy,
 * from which Hardcover is updated. Without a session (offline with a download) the position is
 * kept here and pushed later with a progress update.
 *
 * All player calls happen on the main thread.
 */
@OptIn(UnstableApi::class)
@kotlin.OptIn(ExperimentalCoroutinesApi::class)
@Singleton
class AudioPlayerController @Inject constructor(
    @ApplicationContext private val app: Context,
    private val accounts: AccountRepository,
    private val books: BookRepository,
    private val listening: ListeningRepository,
    private val trackers: TrackerRepository,
    private val tts: TtsController,
    private val downloads: AudioDownloads,
    private val settings: SettingsRepository,
    private val bookmarks: BookmarkRepository,
    @ApplicationScope private val background: CoroutineScope,
) {
    private val main = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val prefs = app.getSharedPreferences("audio_player", Context.MODE_PRIVATE)

    /** The player's settings: jump times, rewind after a pause, the sleep timer extras. */
    val listeningSettings: StateFlow<ListeningSettings> =
        settings.listeningSettings.stateIn(main, SharingStarted.Eagerly, ListeningSettings())

    private val shake = ShakeSensor(app, ::onShake)

    /** The timer that last paused playback, and when (wall clock), so a shake soon after can start it again. */
    private var endedTimer: AudioSleepTimer = AudioSleepTimer.Off
    private var endedTimerAt = 0L

    /** When the user last turned off an automatic sleep timer (epoch ms), so it stays off for the night. */
    private var autoSleepDismissedAt: Long? = prefs.getLong(KEY_SLEEP_DISMISSED, 0L).takeIf { it > 0 }
        set(value) {
            field = value
            // Android may close the app during the night.
            prefs.edit().putLong(KEY_SLEEP_DISMISSED, value ?: 0L).apply()
        }

    /** The running timer was picked in place of an automatic one, so turning it off also counts for the night. */
    private var replacedAutoSleep = false

    /** Whether streaming on metered networks is allowed (Settings). */
    private val streamOnMobileData: StateFlow<Boolean> =
        settings.streamOnMobileData.stateIn(main, SharingStarted.Eagerly, true)

    /** Wall clock of the last tick, to hold a minutes timer while paused. */
    private var lastTickAt = 0L

    private val _state = MutableStateFlow(AudioState(speed = prefs.getFloat(KEY_SPEED, 1f)))
    val state: StateFlow<AudioState> = _state.asStateFlow()

    /**
     * The media session of [AudioPlaybackService], which lives as long as the service: car screens
     * stay connected to it from one book to the next. It holds the loaded book's player, or
     * [idle] while there is none.
     */
    private var host: MediaSession? = null
    private var bookPlayer: Player? = null
    private val idle by lazy { IdlePlayer { play -> openPaused = !play } }

    /** Pause was pressed while a book was being opened: it opens paused. */
    private var openPaused = false

    /** The player the media session should hold now. Main thread. */
    fun sessionPlayer(): Player = bookPlayer ?: idle

    /** Called by the service once its session exists; the session follows the loaded book from then on. */
    fun attachSession(session: MediaSession) {
        host = session
        showOnSession(bookPlayer)
    }

    fun detachSession(session: MediaSession) {
        if (host === session) host = null
    }

    /** True while a book is being opened (before its player exists). */
    val opening: Boolean get() = openJob?.isActive == true

    /** True once a book has its player, playing or paused. */
    val hasBook: Boolean get() = loaded != null

    /** Waits for a book that is being opened. Returns whether one is in the player then. */
    suspend fun awaitOpened(): Boolean {
        openJob?.join()
        return loaded != null
    }

    /** True when the loaded book can't go on now because it would stream on mobile data. */
    val streamingBlocked: Boolean
        get() = loaded?.let { !it.local && !NetworkPolicy.mayStream(NetworkPolicy.isMetered(app), streamOnMobileData.value) } == true

    /** A line for car screens while no book is loaded, e.g. a voice search that found nothing. */
    fun showIdleMessage(message: String) {
        if (loaded == null && !opening) idle.showError(message)
    }

    private fun showOnSession(player: Player?) {
        bookPlayer = player
        val session = host ?: return
        val next = sessionPlayer()
        if (session.player !== next) session.player = next
    }

    /**
     * What is loaded: the account, the server session (null when playing a download offline) and
     * how the files map onto the book.
     */
    private class Loaded(
        val account: AccountEntity,
        val client: AbsClient,
        val itemId: String,
        val serverSession: AbsPlaybackSession?,
        val timeline: AudioTimeline,
        val player: ExoPlayer,
        /** Playing downloaded files. */
        val local: Boolean,
    ) {
        /** Wall-clock time listened since the last sync that went through, in ms. */
        var unsyncedListenedMs = 0L
        var playingSince: Long? = null
        var lastSyncAt = 0L
        val reporter = serverSession?.let { SessionReporter(client, it.id) }
        /** False once the server has dropped the session (e.g. it restarted): positions go by progress instead. */
        var sessionOpen = serverSession != null
        /** When the listener paused (elapsed realtime), for the rewind on resume; null while playing. */
        var pausedAt: Long? = null
        /**
         * When playback stopped here (elapsed realtime), by a pause or an error; null while playing
         * and once the listener has picked a place to go on from. Someone may have listened on
         * another device since.
         */
        var stoppedAt: Long? = null
        /** The position last saved, so closing the book doesn't save it again over a newer one. */
        var savedPosition: Double? = null
        /** When this device last moved or saved the position (elapsed realtime), so its own echo from the server isn't taken as news. */
        var lastLocalChangeAt = 0L
        /**
         * Another device finished the book while it was paused here: closing it without playing or
         * moving it leaves the server's record alone instead of saving the old position over it.
         */
        var remoteFinished = false
    }

    private var loaded: Loaded? = null
    /** The last release's close and save, which the next load waits for. */
    private var releaseJob: Job? = null
    private var openJob: Job? = null
    /** Asking the server for a newer position before playing on after a pause. */
    private var resumeJob: Job? = null
    private var ticker: Job? = null
    private val syncMutex = Mutex()

    init {
        main.launch { listening.remoteChanges.collect(::onRemoteChange) }
        // The home-screen widget follows the book, playing or paused, and its progress by the percent.
        main.launch {
            state.map { WidgetKey(if (it.active) it.itemId else null, it.title, it.playing, it.loading, it.error != null, it.percent()) }
                .distinctUntilChanged()
                .drop(1)
                .collect { com.absreader.widget.AudiobookWidget.refreshSoon(app, background) }
        }
        // With nothing loaded the widget shows the book last listened to, on any device, of this account.
        main.launch {
            accounts.activeAccount.map { it?.id }.distinctUntilChanged().flatMapLatest { id ->
                if (id == null) flowOf(null)
                else listening.observeContinueListening(id, limit = 1).map { rows -> rows.firstOrNull()?.let { Triple(id, it.itemId, (it.progress * 100).toInt()) } }
            }.distinctUntilChanged().drop(1).collect { refreshWidget() }
        }
        main.launch { streamOnMobileData.collect { checkStreaming(NetworkPolicy.isMetered(app)) } }
        // A sleep timer started before the setting was turned off stops listening for shakes.
        main.launch { listeningSettings.collect { updateShakeSensor() } }
    }

    /** Redraws the home-screen widget soon. Main thread. */
    fun refreshWidget() = com.absreader.widget.AudiobookWidget.refreshSoon(app, background)

    private data class WidgetKey(val itemId: String?, val title: String?, val playing: Boolean, val loading: Boolean, val error: Boolean, val percent: Int)

    private fun AudioState.percent(): Int = if (duration > 0) (position / duration * 100).toInt() else 0

    /** The loaded book was stopped to save mobile data: it's still there to look at, and to play on once that's allowed. */
    private val stoppedForMobileData: Boolean get() = loaded != null && _state.value.error == MOBILE_DATA_OFF

    /** Plays [itemId], opening it first unless it's what is already loaded. */
    fun play(itemId: String) {
        val current = loaded
        if (current != null && current.itemId == itemId && (_state.value.error == null || stoppedForMobileData)) {
            if (_state.value.finished) seekTo(0.0)
            resume(current)
            return
        }
        open(itemId, playWhenReady = true)
    }

    /** Loads [itemId] for the player screen. Starts playing only when [playWhenReady]. */
    fun open(itemId: String, playWhenReady: Boolean) {
        if (loaded?.itemId == itemId && (_state.value.error == null || stoppedForMobileData && !playWhenReady)) return
        if (openJob?.isActive == true && _state.value.itemId == itemId) return
        openJob?.cancel()
        openJob = main.launch { load(itemId, playWhenReady) }
    }

    private suspend fun load(itemId: String, playWhenReady: Boolean) {
        // One thing speaks at a time: read-aloud stops when an audiobook starts.
        if (tts.state.value.active) tts.stop()
        openPaused = false
        // Before the last book's player goes: the session keeps something that's about to play, so
        // the notification and the foreground service stay from one book to the next.
        if (playWhenReady) idle.showOpening() else idle.showError(null)
        release(closeOnServer = true)
        _state.value = AudioState(active = true, loading = true, itemId = itemId, speed = _state.value.speed, sleepTimer = carriedSleepTimer())
        // Let the last book's position reach the server (and the local copy) before asking where
        // to start: reopening it right after Stop or an error would otherwise start up to a sync early.
        releaseJob?.let { job -> withTimeoutOrNull(RELEASE_WAIT_MS) { job.join() } }
        val (account, client) = accounts.activeClient() ?: return fail(itemId, "Sign in to listen.")
        val okHttp = accounts.okHttp(account).newBuilder().addInterceptor(AbsBearerInterceptor(client)).build()
        val download = downloads.playable(account.id, itemId)
        // A position saved here and not sent yet may be older than one saved on another device.
        val settled = background.async {
            if (listening.get(account.id, itemId)?.dirty == true) {
                withTimeoutOrNull(LOCAL_SESSION_TIMEOUT_MS) { runCatching { listening.refresh(account.id, client, itemId) } }
            }
        }
        val cover = background.async {
            download?.cover?.let { file -> runCatching { file.readBytes() }.getOrNull() }
                ?: runCatching { fetchCover(okHttp, client.coverUrl(itemId)) }.getOrNull()
        }
        val serverSession: AbsPlaybackSession? = if (download != null) {
            // Downloaded: play from the device either way. A session, when the server answers soon,
            // keeps the position synced live; otherwise it's saved here and pushed later.
            withTimeoutOrNull(LOCAL_SESSION_TIMEOUT_MS) {
                try {
                    client.startPlayback(itemId, playRequest(forceDirectPlay = true))
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            }
        } else {
            if (!NetworkPolicy.mayStream(NetworkPolicy.isMetered(app), settings.streamOnMobileData.first())) {
                return fail(itemId, MOBILE_DATA_OFF)
            }
            val session = try {
                client.startPlayback(itemId, playRequest(forceDirectPlay = false))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return fail(itemId, e.message ?: "Couldn't start the audiobook.")
            }
            session
        }
        // Until the player takes the session over, close it on the server if loading stops here
        // (another book opened, Stop, an error), or it stays open there, transcoding for no one.
        var handedOver = false
        try {
            settled.await()
            handedOver = startPlayer(itemId, account, client, okHttp, cover, serverSession, download, playWhenReady)
        } finally {
            if (!handedOver && serverSession != null) background.launch { runCatching { client.closeSession(serverSession.id, null) } }
        }
    }

    /** Returns true once [loaded] owns [serverSession]. */
    private suspend fun startPlayer(
        itemId: String,
        account: AccountEntity,
        client: AbsClient,
        okHttp: OkHttpClient,
        cover: kotlinx.coroutines.Deferred<ByteArray?>,
        serverSession: AbsPlaybackSession?,
        download: com.absreader.download.LocalAudiobook?,
        playWhenReady: Boolean,
    ): Boolean {
        if (download == null && serverSession!!.audioTracks.isEmpty()) {
            fail(itemId, "This item has no audio files.")
            return false
        }
        val title = serverSession?.displayTitle ?: download?.title
        val author = serverSession?.displayAuthor ?: download?.author
        val timeline: AudioTimeline
        val uris: List<Pair<Uri, String?>>
        if (download != null) {
            val chapters = download.chapters.ifEmpty { serverSession?.chapters?.map { ChapterSpan(it.start, it.end, it.title) }.orEmpty() }
            timeline = AudioTimeline(download.tracks.map { TrackSpan(it.startOffset, it.duration) }, chapters, download.duration)
            uris = download.tracks.sortedBy { it.startOffset }.map { Uri.fromFile(it.file) to null }
        } else {
            val tracks = serverSession!!.audioTracks.sortedBy { it.startOffset }
            timeline = AudioTimeline(
                tracks.map { TrackSpan(it.startOffset, it.duration) },
                serverSession.chapters.map { ChapterSpan(it.start, it.end, it.title) },
                serverSession.duration,
            )
            uris = tracks.map { track ->
                Uri.parse(client.baseUrl + track.contentUrl) to
                    MimeTypes.APPLICATION_M3U8.takeIf { track.mimeType?.contains("mpegurl", ignoreCase = true) == true }
            }
        }
        // A position saved here and still not sent (listened offline) is newer than the server's.
        val saved = listening.get(account.id, itemId)
        // The server restarts a finished item from 0, but its one finished flag may be the ebook's:
        // then ask for the record, whose listening position still counts.
        val remote = if (serverSession != null && ListeningMerge.mayHaveRestarted(serverSession.currentTime, saved)) {
            runCatching { client.progress(itemId) }.getOrNull()
        } else {
            null
        }
        val start = when {
            saved != null && saved.dirty && !saved.isFinished -> saved.currentTime
            serverSession != null -> ListeningMerge.resumeAt(serverSession.currentTime, remote, saved)
            saved != null && !saved.isFinished -> saved.currentTime
            else -> 0.0
        }
        val artwork = cover.await()

        val player = buildPlayer(okHttp.withOwnConnections(), local = download != null)
        val metadata = MediaMetadata.Builder()
            .setTitle(title)
            .setArtist(author)
            .setAlbumTitle(title)
            .setMediaType(MediaMetadata.MEDIA_TYPE_AUDIO_BOOK)
            .apply { if (artwork != null) setArtworkData(artwork, MediaMetadata.PICTURE_TYPE_FRONT_COVER) }
            .build()
        val items = uris.mapIndexed { index, (uri, mimeType) ->
            MediaItem.Builder()
                .setUri(uri)
                .setMediaId("$itemId#$index")
                .apply { if (mimeType != null) setMimeType(mimeType) }
                .setMediaMetadata(metadata)
                .build()
        }
        val (index, offsetMs) = timeline.locate(start)
        player.setMediaItems(items, index, offsetMs)
        player.setPlaybackSpeed(_state.value.speed)
        player.prepare()
        val playNow = playWhenReady && !openPaused
        player.playWhenReady = playNow

        val current = Loaded(account, client, itemId, serverSession, timeline, player, local = download != null)
        loaded = current
        current.lastLocalChangeAt = SystemClock.elapsedRealtime()
        // Closed without having played, there's nothing new to save.
        current.savedPosition = start
        if (!playNow) current.stoppedAt = current.lastLocalChangeAt
        player.addListener(listenerFor(current))
        showOnSession(SkipPlayer(player, this))
        idle.showError(null)
        if (!current.local) watchNetwork()
        _state.update {
            it.copy(
                loading = false,
                accountId = account.id,
                local = download != null,
                title = title,
                author = author,
                coverUrl = client.coverUrl(itemId),
                position = start,
                duration = timeline.duration,
                chapters = timeline.chapters,
                chapterIndex = timeline.chapterIndexAt(start),
            )
        }
        // Started from a widget with the app in the background, Android may refuse; playback goes on
        // (the widget shows it and can pause it), and the next play from the app starts the service.
        ensureService()
        if (playNow) onPlaybackStarted(current)
        lastTickAt = System.currentTimeMillis()
        ticker = main.launch {
            while (isActive) {
                // Faster while the sound fades out before the sleep timer pauses.
                delay(if (fading) 250 else 1_000)
                tick(current)
            }
        }
        // The book's bookmarks from other devices, and any made here offline.
        background.launch { runCatching { bookmarks.refresh(account.id, client) } }
        // Match the book on Hardcover now, so listening reaches it without opening the ebook first.
        background.launch {
            runCatching {
                if (books.get(account.id, itemId) == null) books.cache(account.id, client.item(itemId))
                trackers.autoMatch(account.id, itemId)
            }
        }
        return true
    }

    /**
     * Starts [AudioPlaybackService], which shows the notification. Android 8+ refuses to start a
     * service while the app is in the background; returns false then.
     */
    private fun ensureService(): Boolean = try {
        app.startService(Intent(app, AudioPlaybackService::class.java))
        true
    } catch (_: IllegalStateException) {
        false
    }

    private suspend fun fail(itemId: String, message: String) {
        // Car screens show it on the now-playing page.
        idle.showError(message)
        // Still say which book it is, when it's known here.
        val active = accounts.activeClient()
        val book = active?.let { (account, _) -> books.get(account.id, itemId) }
        _state.update {
            AudioState(
                active = true, itemId = itemId, error = message, speed = it.speed, sleepTimer = carriedSleepTimer(),
                title = book?.title, author = book?.author, coverUrl = active?.second?.coverUrl(itemId),
            )
        }
    }

    fun togglePlay() {
        val current = loaded ?: return
        val player = current.player
        if (resumeJob?.isActive == true || player.isPlaying || player.playWhenReady && player.playbackState == Player.STATE_BUFFERING) {
            pause()
        } else {
            if (player.playbackState == Player.STATE_ENDED) seekTo(0.0)
            resume(current)
        }
    }

    fun pause() {
        resumeJob?.cancel()
        loaded?.player?.pause()
    }

    /**
     * Plays the loaded book on. After more than a short stop the server is asked first, briefly,
     * whether someone listened further on another device: the live connection that would have said
     * so is closed while the app is in the background.
     */
    private fun resume(current: Loaded) {
        if (streamingBlocked) return blockStreaming(current)
        if (resumeJob?.isActive == true) return
        val stoppedAt = current.stoppedAt
        if (stoppedAt == null || SystemClock.elapsedRealtime() - stoppedAt < RECHECK_AFTER_MS) return playOn(current)
        _state.update { it.copy(buffering = true, error = null) }
        resumeJob = main.launch {
            try {
                val moved = withTimeoutOrNull(RECHECK_TIMEOUT_MS) {
                    try {
                        listening.refresh(current.account.id, current.client, current.itemId)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Offline: this device's position is the best there is.
                        null
                    }
                }
                if (loaded !== current) return@launch
                moved?.let { onRemoteChange(RemoteListeningChange(current.account.id, current.itemId, it.currentTime, it.isFinished)) }
                playOn(current)
            } finally {
                if (loaded === current) _state.update { it.copy(buffering = current.player.playbackState == Player.STATE_BUFFERING) }
            }
        }
    }

    private fun playOn(current: Loaded) {
        // After a playback error the player is idle until prepared again: pressing play retries.
        if (current.player.playbackState == Player.STATE_IDLE) current.player.prepare()
        _state.update { it.copy(error = null) }
        ensureService()
        current.player.play()
    }

    /** Play from the notification, a headset or the car. */
    private fun resumeLoaded() {
        loaded?.let(::resume)
    }

    /** Stops a stream that would use mobile data against the setting. */
    private fun blockStreaming(current: Loaded) {
        resumeJob?.cancel()
        current.player.pause()
        _state.update { it.copy(playing = false, buffering = false, error = MOBILE_DATA_OFF) }
    }

    /** The network or the setting changed while a book may be streaming. */
    private fun checkStreaming(metered: Boolean) {
        val current = loaded ?: return
        if (current.local || !current.player.playWhenReady) return
        if (!NetworkPolicy.mayStream(metered, streamOnMobileData.value)) blockStreaming(current)
    }

    private val connectivity by lazy { app.getSystemService(ConnectivityManager::class.java) }
    private var watchingNetwork = false
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) =
            checkStreaming(metered = !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
    }

    /** Follows the network while a book streams, e.g. leaving Wi-Fi for mobile data. */
    private fun watchNetwork() {
        if (watchingNetwork) return
        watchingNetwork = runCatching { connectivity?.registerDefaultNetworkCallback(networkCallback, Handler(Looper.getMainLooper())) }.getOrNull() != null
    }

    private fun unwatchNetwork() {
        if (!watchingNetwork) return
        watchingNetwork = false
        runCatching { connectivity?.unregisterNetworkCallback(networkCallback) }
    }

    /** Seeks to [seconds] into the book. */
    fun seekTo(seconds: Double) {
        val current = loaded ?: return
        current.lastLocalChangeAt = SystemClock.elapsedRealtime()
        current.remoteFinished = false
        // Going somewhere on purpose: play from there, neither rewound nor moved by another device.
        current.pausedAt = null
        current.stoppedAt = null
        val (index, offsetMs) = current.timeline.locate(seconds)
        current.player.seekTo(index, offsetMs)
        val target = current.timeline.positionOf(index, offsetMs)
        _state.update {
            it.copy(
                position = target,
                chapterIndex = current.timeline.chapterIndexAt(target),
                finished = false,
                sleepTimer = it.sleepTimer.afterSeek(target, current.timeline),
            )
        }
    }

    fun jump(deltaSeconds: Double) = seekTo(position() + deltaSeconds)

    /** Back by the jump back time in Settings (the player, the notification and the headset). */
    fun jumpBack() = jump(-listeningSettings.value.jumpBackSeconds.toDouble())

    /** Forward by the jump forward time in Settings. */
    fun jumpForward() = jump(listeningSettings.value.jumpForwardSeconds.toDouble())

    fun previousChapter() {
        val current = loaded ?: return
        seekTo(current.timeline.previousChapterStart(position()))
    }

    fun nextChapter() {
        val current = loaded ?: return
        current.timeline.nextChapterStart(position())?.let(::seekTo)
    }

    fun setSpeed(speed: Float) {
        val s = speed.coerceIn(0.5f, 3f)
        prefs.edit().putFloat(KEY_SPEED, s).apply()
        loaded?.player?.setPlaybackSpeed(s)
        _state.update { it.copy(speed = s) }
    }

    /**
     * Minutes of listening from now, or the end of the current chapter; [AudioSleepTimer.Off]
     * cancels it. A minutes timer only counts down while playing.
     */
    fun setSleepTimer(minutes: Int?, endOfChapter: Boolean = false, now: Long = System.currentTimeMillis()) {
        val current = loaded
        val old = _state.value.sleepTimer
        val timer = when {
            endOfChapter && current != null -> AudioSleepTimer.EndOfChapter(current.timeline.chapterEnd(position()))
            minutes != null && minutes > 0 -> AudioSleepTimer.At(now + minutes * 60_000L, lengthMs = minutes * 60_000L)
            else -> AudioSleepTimer.Off
        }
        // Turning off the automatic timer keeps it off for the rest of the night.
        val auto = old is AudioSleepTimer.At && old.auto || old != AudioSleepTimer.Off && replacedAutoSleep
        replacedAutoSleep = auto && timer != AudioSleepTimer.Off
        if (auto && timer == AudioSleepTimer.Off) autoSleepDismissedAt = now
        // The time before it was set isn't time to hold it for.
        lastTickAt = now
        endedTimer = AudioSleepTimer.Off
        fading = false
        current?.player?.volume = 1f
        _state.update { it.copy(sleepTimer = timer) }
        updateShakeSensor(now)
    }

    /** A minutes timer carries over to the next book (an end-of-chapter one belongs to its book). */
    private fun carriedSleepTimer(): AudioSleepTimer = _state.value.sleepTimer.takeIf { it is AudioSleepTimer.At } ?: AudioSleepTimer.Off

    /** True while the sound fades out before the sleep timer pauses. */
    private var fading = false

    /**
     * A shake while the sleep timer runs starts it again from its full length (an end-of-chapter
     * timer in its last minute moves to the end of the next chapter). A shake within a minute of the
     * timer pausing playback plays on with the timer started again.
     */
    private fun onShake() {
        val current = loaded ?: return
        if (!listeningSettings.value.shakeToResetSleep) return
        val now = System.currentTimeMillis()
        val timer = _state.value.sleepTimer
        val restarted: AudioSleepTimer = when {
            timer is AudioSleepTimer.At && timer.lengthMs > 0 -> timer.copy(endsAtMs = now + timer.lengthMs)
            timer is AudioSleepTimer.EndOfChapter -> {
                val remaining = timer.remainingSeconds(now, position(), _state.value.speed) ?: 0.0
                if (remaining > SHAKE_EXTEND_WINDOW_S) return
                val next = current.timeline.chapterEnd(timer.endsAt + 0.5)
                if (next <= timer.endsAt) return
                AudioSleepTimer.EndOfChapter(next)
            }
            timer == AudioSleepTimer.Off && endedTimer != AudioSleepTimer.Off && now - endedTimerAt <= SHAKE_GRACE_MS -> {
                when (val ended = endedTimer) {
                    is AudioSleepTimer.At -> ended.copy(endsAtMs = now + ended.lengthMs)
                    is AudioSleepTimer.EndOfChapter -> AudioSleepTimer.EndOfChapter(current.timeline.chapterEnd(position() + 1.0))
                    AudioSleepTimer.Off -> return
                }
            }
            else -> return
        }
        val playOn = timer == AudioSleepTimer.Off
        endedTimer = AudioSleepTimer.Off
        fading = false
        current.player.volume = 1f
        _state.update { it.copy(sleepTimer = restarted) }
        shake.buzz()
        lastTickAt = now
        if (playOn) resume(current)
        updateShakeSensor(now)
    }

    /**
     * The accelerometer is on only while a sleep timer runs during playback, or just after one
     * paused it; not while the listener has paused, so it isn't left on for hours.
     */
    private fun updateShakeSensor(now: Long = System.currentTimeMillis()) {
        val playing = loaded?.player?.playWhenReady == true
        val wanted = loaded != null && listeningSettings.value.shakeToResetSleep && (
            _state.value.sleepTimer != AudioSleepTimer.Off && playing ||
                endedTimer != AudioSleepTimer.Off && now - endedTimerAt <= SHAKE_GRACE_MS
            )
        if (wanted) shake.start() else shake.stop()
    }

    /** Playback started (or resumed): rewind after a pause, and the automatic sleep timer. */
    private fun onPlaybackStarted(current: Loaded) {
        val nowElapsed = SystemClock.elapsedRealtime()
        val pausedAt = current.pausedAt
        current.pausedAt = null
        current.stoppedAt = null
        // Playing again: a shake no longer brings back the timer that paused it.
        endedTimer = AudioSleepTimer.Off
        // A minutes timer holds while paused. Ticks see to that, but not while the phone sleeps.
        val resumedAt = System.currentTimeMillis()
        if (lastTickAt > 0) _state.update { it.copy(sleepTimer = it.sleepTimer.heldFor(resumedAt - lastTickAt)) }
        lastTickAt = resumedAt
        // Listening here again: this device's position counts from now on.
        current.remoteFinished = false
        listening.setPlaying(current.account.id, current.itemId)
        // A fade cut short by a pause doesn't carry on into the next play.
        if (!fading && current.player.volume != 1f) current.player.volume = 1f
        val s = listeningSettings.value
        if (s.autoRewind && pausedAt != null && current.player.playbackState != Player.STATE_ENDED) {
            val back = AutoRewind.seconds(nowElapsed - pausedAt)
            if (back > 0) seekTo((position() - back).coerceAtLeast(0.0))
        }
        val now = System.currentTimeMillis()
        val window = SleepWindow(s.autoSleepStartMinute, s.autoSleepEndMinute)
        val timerActive = _state.value.sleepTimer != AudioSleepTimer.Off
        if (AutoSleep.shouldStart(s.autoSleep, window, ZonedDateTime.now(), timerActive, autoSleepDismissedAt)) {
            val length = s.autoSleepMinutes.coerceAtLeast(1) * 60_000L
            replacedAutoSleep = false
            _state.update { it.copy(sleepTimer = AudioSleepTimer.At(now + length, lengthMs = length, auto = true)) }
        }
        updateShakeSensor(now)
    }

    /** Playback paused by the listener (or the sleep timer), not a stall while buffering. */
    private fun onPlaybackPaused(current: Loaded) {
        current.pausedAt = SystemClock.elapsedRealtime()
        current.stoppedAt = current.pausedAt
        listening.setPlaying(current.account.id, null)
    }

    /**
     * Another device saved a position for the book that's loaded here. While it's paused here, the
     * player moves there, so listening on one device and then picking up this one carries on where
     * the other left off. While it plays here, nothing changes: this device's position wins.
     */
    private fun onRemoteChange(change: RemoteListeningChange) {
        val current = loaded ?: return
        if (current.account.id != change.accountId || current.itemId != change.itemId) return
        // After an error the player still means to play, but it has stopped: it follows as when paused.
        val stopped = !current.player.playWhenReady || current.player.playbackState == Player.STATE_IDLE
        if (!stopped || openJob?.isActive == true) return
        val since = SystemClock.elapsedRealtime() - current.lastLocalChangeAt
        when (RemotePickup.decide(change.finished, since, abs(change.currentTime - position()))) {
            RemotePickup.Action.None -> Unit
            RemotePickup.Action.KeepRemote -> current.remoteFinished = true
            // As any seek, this isn't resuming after a pause here: no rewind.
            RemotePickup.Action.Seek -> {
                seekTo(change.currentTime)
                // Nor is it a place picked here: ask again before playing on much later, and don't
                // save it as this device's own when the book is closed.
                current.stoppedAt = SystemClock.elapsedRealtime()
                current.savedPosition = change.currentTime
            }
        }
    }

    /** Stops playback, saves the position and closes the session on the server. */
    fun stop() {
        main.launch { stopNow() }
    }

    /** [stop]'s work, on the main thread. */
    private fun stopNow() {
        openJob?.cancel()
        release(closeOnServer = true)
        idle.showError(null)
        _state.value = AudioState(speed = _state.value.speed)
        app.stopService(Intent(app, AudioPlaybackService::class.java))
    }

    /** Stops playback when the download being played was removed. */
    fun onDownloadRemoved(itemId: String) {
        val current = loaded ?: return
        if (current.itemId == itemId && current.local) stop()
    }

    /**
     * Stops playback of an account that is signing out (or a book of it still loading), and waits
     * a few seconds at most for its last position to be saved, so it's pushed before the account's
     * data is deleted rather than saved after it.
     */
    suspend fun stopForAccount(accountId: String) {
        val stopped = withContext(Dispatchers.Main.immediate) {
            val loading = loaded == null && openJob?.isActive == true && accounts.activeAccount.value?.id == accountId
            (loaded?.account?.id == accountId || loading).also { if (it) stopNow() }
        }
        if (stopped) releaseJob?.let { job -> withTimeoutOrNull(RELEASE_WAIT_MS) { job.join() } }
    }

    private fun position(): Double = loaded?.let(::positionOf) ?: _state.value.position

    /** Where [current]'s player is, in book seconds. Only while it's [loaded]: after that it's released. */
    private fun positionOf(current: Loaded): Double =
        current.timeline.positionOf(current.player.currentMediaItemIndex, current.player.currentPosition)

    private fun tick(current: Loaded) {
        if (loaded !== current) return
        val pos = position()
        val now = System.currentTimeMillis()
        val sinceLastTick = (now - lastTickAt).coerceAtLeast(0L)
        lastTickAt = now
        val stored = _state.value.sleepTimer
        // A minutes timer counts listening time: it holds while paused.
        val timer: AudioSleepTimer = if (stored is AudioSleepTimer.At && !current.player.isPlaying && sinceLastTick > 0) {
            val held = stored.heldFor(sinceLastTick)
            _state.update { it.copy(sleepTimer = held) }
            held
        } else {
            stored
        }
        if (current.player.isPlaying && timer.due(now, pos)) {
            // The volume comes back on the next tick, once the pause has taken effect.
            current.player.pause()
            fading = false
            endedTimer = timer
            endedTimerAt = now
            _state.update { it.copy(sleepTimer = AudioSleepTimer.Off) }
        } else if (current.player.isPlaying) {
            val remaining = timer.remainingSeconds(now, pos, current.player.playbackParameters.speed)
            val volume = if (remaining != null && listeningSettings.value.sleepFadeOut) SleepFade.volume(remaining) else 1f
            fading = volume < 1f || remaining != null && remaining < SleepFade.FADE_SECONDS + 1
            if (current.player.volume != volume) current.player.volume = volume
        } else if (fading || current.player.volume != 1f) {
            // Paused by hand while fading: the next play starts at full volume.
            fading = false
            current.player.volume = 1f
        }
        updateShakeSensor(now)
        _state.update { it.copy(position = pos, chapterIndex = current.timeline.chapterIndexAt(pos)) }
        if (current.player.isPlaying) {
            val elapsed = SystemClock.elapsedRealtime() - current.lastSyncAt
            // The network is only looked at once the shorter interval is up.
            if (elapsed >= NetworkPolicy.SYNC_UNMETERED_MS && elapsed >= NetworkPolicy.sessionSyncIntervalMs(NetworkPolicy.isMetered(app))) {
                current.lastSyncAt = SystemClock.elapsedRealtime()
                main.launch { sync(current, finished = false) }
            }
        }
    }

    private fun listenerFor(current: Loaded) = object : Player.Listener {
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (loaded !== current) return
            if (playWhenReady) onPlaybackStarted(current) else onPlaybackPaused(current)
        }

        override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
            if (loaded !== current) return
            // A call or another app took the sound for a while: rewind like after a pause when it gives it back.
            if (playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS) {
                current.pausedAt = SystemClock.elapsedRealtime()
            } else if (playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE && current.player.playWhenReady && current.pausedAt != null) {
                onPlaybackStarted(current)
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (loaded !== current) return
            val now = SystemClock.elapsedRealtime()
            if (isPlaying) {
                // Also after an error or the end, when play-when-ready was on all along.
                listening.setPlaying(current.account.id, current.itemId)
                current.stoppedAt = null
                current.playingSince = now
                current.lastSyncAt = now
                _state.update { it.copy(error = null) }
            } else {
                current.playingSince?.let { current.unsyncedListenedMs += now - it }
                current.playingSince = null
                // Save the position as soon as playback stops, so another device picks up here.
                if (current.player.playbackState != Player.STATE_ENDED) main.launch { sync(current, finished = false) }
            }
            _state.update { it.copy(playing = isPlaying, position = position()) }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (loaded !== current) return
            _state.update { it.copy(buffering = playbackState == Player.STATE_BUFFERING) }
            if (playbackState == Player.STATE_ENDED) {
                // Before the save, so it reaches Hardcover.
                listening.setPlaying(current.account.id, null)
                _state.update { it.copy(finished = true, playing = false, position = current.timeline.duration) }
                main.launch { sync(current, finished = true) }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            if (loaded !== current) return
            listening.setPlaying(current.account.id, null)
            current.stoppedAt = SystemClock.elapsedRealtime()
            _state.update { it.copy(playing = false, error = playbackError(error)) }
            main.launch { sync(current, finished = false) }
        }
    }

    /**
     * Saves the position: to the open session when it can (the server saves it as progress), and
     * here, so it's pushed later when the server can't be reached. A finished book is saved as a
     * progress update so the server marks it finished.
     */
    private suspend fun sync(current: Loaded, finished: Boolean) = syncMutex.withLock {
        // Waited behind another sync while this book was closed: the release saves its last position,
        // and the player (or the next book's) mustn't be read for it.
        if (loaded !== current) return@withLock
        current.lastLocalChangeAt = SystemClock.elapsedRealtime()
        val pos = if (finished) current.timeline.duration else positionOf(current)
        val duration = current.timeline.duration
        val now = SystemClock.elapsedRealtime()
        val listenedMs = current.unsyncedListenedMs + (current.playingSince?.let { now - it } ?: 0L)
        current.playingSince?.let { current.playingSince = now }
        current.unsyncedListenedMs = listenedMs
        var onServer = false
        val reporter = current.reporter
        if (reporter != null && current.sessionOpen && !finished) {
            try {
                reporter.sync(pos, listenedMs, duration)
                // Time listened while the request was out is kept for the next sync.
                current.unsyncedListenedMs = (current.unsyncedListenedMs - listenedMs).coerceAtLeast(0)
                onServer = true
            } catch (e: CancellationException) {
                throw e
            } catch (_: AbsException.NotFound) {
                current.sessionOpen = false
            } catch (_: Exception) {
                // Offline or a server error: the local copy is pushed later.
            }
        }
        listening.save(current.account.id, current.itemId, pos, duration, finished, onServer)
        current.savedPosition = pos
    }

    /** Releases the player. With [closeOnServer], the session is closed with the final position. */
    private fun release(closeOnServer: Boolean) {
        val current = loaded ?: return
        val pos = positionOf(current)
        loaded = null
        resumeJob?.cancel()
        unwatchNetwork()
        ticker?.cancel()
        ticker = null
        fading = false
        shake.stop()
        listening.setPlaying(current.account.id, null)
        val finished = current.player.playbackState == Player.STATE_ENDED
        val wasPlaying = current.playingSince != null
        val playingMs = current.playingSince?.let { SystemClock.elapsedRealtime() - it } ?: 0L
        // The session lets go of the player before it's released.
        showOnSession(null)
        current.player.release()
        // Finish on the application scope: closing the player screen mustn't lose the last position.
        // After any sync still out, so its older position can't land after this one.
        val keepRemote = current.remoteFinished && !finished
        releaseJob = background.launch {
            syncMutex.withLock {
                if (keepRemote) closeKeepingRemote(current, closeOnServer)
                else closeAndSave(current, closeOnServer, pos, finished, current.unsyncedListenedMs + playingMs, wasPlaying)
            }
        }
    }

    /** Closes the session without a position, so what another device saved stays (see [Loaded.remoteFinished]). */
    private suspend fun closeKeepingRemote(current: Loaded, closeOnServer: Boolean) {
        val session = current.serverSession
        if (closeOnServer && session != null && current.sessionOpen) runCatching { current.client.closeSession(session.id, null) }
    }

    private suspend fun closeAndSave(current: Loaded, closeOnServer: Boolean, pos: Double, finished: Boolean, listenedMs: Long, wasPlaying: Boolean) {
        val end = if (finished) current.timeline.duration else pos
        // Paused, and saved then: saving again could only undo what was listened to elsewhere since.
        // Unless the server missed the last save, which it can have now if nothing newer is there.
        if (!wasPlaying && current.savedPosition?.let { abs(it - end) < 0.5 } == true) {
            val nothingToSend = listenedMs < 1_000 ||
                runCatching { listening.refresh(current.account.id, current.client, current.itemId) }.getOrNull() != null
            if (nothingToSend) return closeKeepingRemote(current, closeOnServer)
        }
        var onServer = false
        val reporter = current.reporter
        if (closeOnServer && reporter != null && current.sessionOpen) {
            onServer = runCatching {
                reporter.close(pos, listenedMs, current.timeline.duration)
            }.isSuccess && !finished
        }
        listening.save(current.account.id, current.itemId, end, current.timeline.duration, finished, onServer)
    }

    private fun buildPlayer(okHttp: OkHttpClient, local: Boolean): ExoPlayer =
        ExoPlayer.Builder(app)
            // Local files through the file data source, everything else through the account's client.
            .setMediaSourceFactory(DefaultMediaSourceFactory(DefaultDataSource.Factory(app, OkHttpDataSource.Factory(okHttp))))
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(),
                /* handleAudioFocus = */ true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(if (local) C.WAKE_MODE_LOCAL else C.WAKE_MODE_NETWORK)
            .setSeekBackIncrementMs(listeningSettings.value.jumpBackSeconds.coerceAtLeast(1) * 1000L)
            .setSeekForwardIncrementMs(listeningSettings.value.jumpForwardSeconds.coerceAtLeast(1) * 1000L)
            .build()

    /** [forceDirectPlay] when the files are on the device: the session is only for syncing, so nothing is transcoded. */
    private fun playRequest(forceDirectPlay: Boolean) = AbsPlayRequest(
        deviceInfo = AbsDeviceInfo(
            deviceId = deviceId(),
            clientName = "ABS Reader",
            clientVersion = BuildConfig.VERSION_NAME,
            manufacturer = Build.MANUFACTURER,
            model = Build.MODEL,
            sdkVersion = Build.VERSION.SDK_INT,
        ),
        forceDirectPlay = forceDirectPlay,
        forceTranscode = false,
        supportedMimeTypes = SUPPORTED_MIME_TYPES,
        mediaPlayer = "exoplayer",
    )

    /** Stable per install, so the server closes this device's own older sessions and no one else's. */
    private fun deviceId(): String = prefs.getString(KEY_DEVICE_ID, null) ?: UUID.randomUUID().toString().also {
        prefs.edit().putString(KEY_DEVICE_ID, it).apply()
    }

    /** Opens the app from the notification, the lock screen and car screens. */
    fun sessionActivity(): PendingIntent = PendingIntent.getActivity(
        app, 0,
        Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private suspend fun fetchCover(okHttp: OkHttpClient, url: String): ByteArray? = withContext(Dispatchers.IO) {
        okHttp.newCall(Request.Builder().url(url).build()).execute().use { response ->
            if (!response.isSuccessful) null else response.body.bytes().takeIf { it.size in 1..MAX_COVER_BYTES }
        }
    }

    private fun playbackError(error: PlaybackException): String = when (error.errorCode) {
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> "Can't reach the server. Check your connection and press play."
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> "The server didn't send the audio file."
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED -> "This audio format can't be played on this device."
        else -> "Playback stopped: ${error.errorCodeName}."
    }

    /**
     * The notification's and headset's next and previous buttons jump within the book instead of
     * moving between its files, which mean nothing to the listener.
     */
    private class SkipPlayer(player: Player, private val controller: AudioPlayerController) : ForwardingPlayer(player) {
        // Pressed anywhere, play goes through the same checks.
        override fun play() = controller.resumeLoaded()
        override fun pause() = controller.pause()
        override fun setPlayWhenReady(playWhenReady: Boolean) = if (playWhenReady) play() else pause()

        override fun seekToNext() = seekForward()
        override fun seekToPrevious() = seekBack()
        override fun seekToNextMediaItem() = seekForward()
        override fun seekToPreviousMediaItem() = seekBack()
        override fun hasNextMediaItem() = true
        override fun hasPreviousMediaItem() = true

        // Play on a finished book (from the notification, a headset or the widget) starts the book
        // again, not the last of its files.
        override fun seekToDefaultPosition() = controller.seekTo(0.0)

        // The jump times from Settings, over the whole book rather than within one file.
        override fun seekBack() = controller.jumpBack()
        override fun seekForward() = controller.jumpForward()
        override fun getSeekBackIncrement(): Long = controller.listeningSettings.value.jumpBackSeconds * 1000L
        override fun getSeekForwardIncrement(): Long = controller.listeningSettings.value.jumpForwardSeconds * 1000L

        override fun isCommandAvailable(command: Int): Boolean =
            command in SKIP_COMMANDS || super.isCommandAvailable(command)

        override fun getAvailableCommands(): Player.Commands =
            super.getAvailableCommands().buildUpon().addAll(*SKIP_COMMANDS.toIntArray()).build()

        private companion object {
            val SKIP_COMMANDS = listOf(
                Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_PREVIOUS,
                Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            )
        }
    }

    companion object {
        /** A shake this soon after the sleep timer paused plays on (ms). */
        private const val SHAKE_GRACE_MS = 60_000L
        /** An end-of-chapter timer moves to the next chapter's end when shaken in its last minute (seconds). */
        private const val SHAKE_EXTEND_WINDOW_S = 60.0
        /** How long a downloaded book waits for the server's session before playing without one. */
        private const val LOCAL_SESSION_TIMEOUT_MS = 4_000L
        private const val MAX_COVER_BYTES = 2 * 1024 * 1024
        /** How long opening a book waits for the previous one's last save. */
        private const val RELEASE_WAIT_MS = 5_000L
        /** Stopped for longer than this, playing on first asks the server for a newer position (ms). */
        private const val RECHECK_AFTER_MS = 60_000L
        /** How long that may hold up playback (ms). */
        private const val RECHECK_TIMEOUT_MS = 1_500L
        private const val MOBILE_DATA_OFF = "Streaming on mobile data is off in Settings. Connect to Wi-Fi, or download the audiobook first."
        private const val KEY_SPEED = "speed"
        private const val KEY_SLEEP_DISMISSED = "auto_sleep_dismissed_at"
        private const val KEY_DEVICE_ID = "device_id"

        /** What ExoPlayer decodes; the server transcodes anything else to HLS. */
        val SUPPORTED_MIME_TYPES = listOf("audio/flac", "audio/mpeg", "audio/mp4", "audio/ogg", "audio/aac", "audio/webm")
    }
}
