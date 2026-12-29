package com.absreader.audio

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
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
import com.absreader.data.prefs.SettingsRepository
import com.absreader.di.ApplicationScope
import com.absreader.download.AudioDownloads
import com.absreader.sync.abs.AbsClient
import com.absreader.sync.abs.AbsDeviceInfo
import com.absreader.sync.abs.AbsException
import com.absreader.sync.abs.AbsPlayRequest
import com.absreader.sync.abs.AbsPlaybackSession
import com.absreader.sync.abs.AbsSessionSync
import com.absreader.trackers.TrackerRepository
import com.absreader.tts.TtsController
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** What the player screen and the notification show. Positions are seconds over the whole book. */
data class AudioState(
    val active: Boolean = false,
    val loading: Boolean = false,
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
    @ApplicationScope private val background: CoroutineScope,
) {
    private val main = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val prefs = app.getSharedPreferences("audio_player", Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(AudioState(speed = prefs.getFloat(KEY_SPEED, 1f)))
    val state: StateFlow<AudioState> = _state.asStateFlow()

    private val _session = MutableStateFlow<MediaSession?>(null)
    /** The current media session, for [AudioPlaybackService]. */
    val sessionFlow: StateFlow<MediaSession?> = _session.asStateFlow()
    val session: MediaSession? get() = _session.value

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
        /** False once the server has dropped the session (e.g. it restarted): positions go by progress instead. */
        var sessionOpen = serverSession != null
    }

    private var loaded: Loaded? = null
    /** The last release's close and save, which the next load waits for. */
    private var releaseJob: Job? = null
    private var openJob: Job? = null
    private var ticker: Job? = null
    private val syncMutex = Mutex()

    /** Plays [itemId], opening it first unless it's what is already loaded. */
    fun play(itemId: String) {
        val current = loaded
        if (current != null && current.itemId == itemId && _state.value.error == null) {
            if (_state.value.finished) seekTo(0.0)
            if (current.player.playbackState == Player.STATE_IDLE) current.player.prepare()
            if (!ensureService()) return
            current.player.play()
            return
        }
        open(itemId, playWhenReady = true)
    }

    /** Loads [itemId] for the player screen. Starts playing only when [playWhenReady]. */
    fun open(itemId: String, playWhenReady: Boolean) {
        if (loaded?.itemId == itemId && _state.value.error == null) return
        if (openJob?.isActive == true && _state.value.itemId == itemId) return
        openJob?.cancel()
        openJob = main.launch { load(itemId, playWhenReady) }
    }

    private suspend fun load(itemId: String, playWhenReady: Boolean) {
        // One thing speaks at a time: read-aloud stops when an audiobook starts.
        if (tts.state.value.active) tts.stop()
        release(closeOnServer = true)
        _state.value = AudioState(active = true, loading = true, itemId = itemId, speed = _state.value.speed)
        // Let the last book's position reach the server (and the local copy) before asking where
        // to start: reopening it right after Stop or an error would otherwise start up to a sync early.
        releaseJob?.let { job -> withTimeoutOrNull(RELEASE_WAIT_MS) { job.join() } }
        val (account, client) = accounts.activeClient() ?: return fail(itemId, "Sign in to listen.")
        val okHttp = accounts.okHttp(account).newBuilder().addInterceptor(AbsBearerInterceptor(client)).build()
        val download = downloads.playable(account.id, itemId)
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
                return fail(itemId, "Streaming on mobile data is off in Settings. Connect to Wi-Fi, or download the audiobook first.")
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
        // A position saved here and not yet sent (listened offline) is newer than the server's.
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

        val player = buildPlayer(okHttp, local = download != null)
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
        player.playWhenReady = playWhenReady

        val current = Loaded(account, client, itemId, serverSession, timeline, player, local = download != null)
        loaded = current
        player.addListener(listenerFor(current))
        _session.value = MediaSession.Builder(app, SkipPlayer(player))
            .setId("audio-$itemId-${System.nanoTime()}")
            .setSessionActivity(sessionActivity())
            .build()
        _state.update {
            it.copy(
                loading = false,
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
        // Started in the background (the app left while this loaded), the service can't start: don't
        // play without a notification to stop it; the play button starts it once the app is back.
        if (!ensureService()) player.playWhenReady = false
        ticker = main.launch {
            while (isActive) {
                delay(1_000)
                tick(current)
            }
        }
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

    private fun fail(itemId: String, message: String) {
        _state.update { AudioState(active = true, itemId = itemId, error = message, speed = it.speed) }
    }

    fun togglePlay() {
        val player = loaded?.player ?: return
        if (player.isPlaying || player.playWhenReady && player.playbackState == Player.STATE_BUFFERING) {
            player.pause()
        } else {
            if (player.playbackState == Player.STATE_ENDED) seekTo(0.0)
            // After a playback error the player is idle until prepared again: pressing play retries.
            if (player.playbackState == Player.STATE_IDLE) player.prepare()
            _state.update { it.copy(error = null) }
            if (!ensureService()) return
            player.play()
        }
    }

    fun pause() = loaded?.player?.pause()

    /** Seeks to [seconds] into the book. */
    fun seekTo(seconds: Double) {
        val current = loaded ?: return
        val (index, offsetMs) = current.timeline.locate(seconds)
        current.player.seekTo(index, offsetMs)
        val target = current.timeline.positionOf(index, offsetMs)
        _state.update { it.copy(position = target, chapterIndex = current.timeline.chapterIndexAt(target), finished = false) }
    }

    fun jump(deltaSeconds: Double) = seekTo(position() + deltaSeconds)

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

    /** Minutes from now, or the end of the current chapter; [AudioSleepTimer.Off] cancels it. */
    fun setSleepTimer(minutes: Int?, endOfChapter: Boolean = false, now: Long = System.currentTimeMillis()) {
        val current = loaded
        val timer = when {
            endOfChapter && current != null -> AudioSleepTimer.EndOfChapter(current.timeline.chapterEnd(position()))
            minutes != null && minutes > 0 -> AudioSleepTimer.At(now + minutes * 60_000L)
            else -> AudioSleepTimer.Off
        }
        _state.update { it.copy(sleepTimer = timer) }
    }

    /** Stops playback, saves the position and closes the session on the server. */
    fun stop() {
        main.launch { stopNow() }
    }

    /** [stop]'s work, on the main thread. */
    private fun stopNow() {
        openJob?.cancel()
        release(closeOnServer = true)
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
        val timer = _state.value.sleepTimer
        if (current.player.isPlaying && timer.due(System.currentTimeMillis(), pos)) {
            current.player.pause()
            _state.update { it.copy(sleepTimer = AudioSleepTimer.Off) }
        }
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
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (loaded !== current) return
            val now = SystemClock.elapsedRealtime()
            if (isPlaying) {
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
                _state.update { it.copy(finished = true, playing = false, position = current.timeline.duration) }
                main.launch { sync(current, finished = true) }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            if (loaded !== current) return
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
        val pos = if (finished) current.timeline.duration else positionOf(current)
        val duration = current.timeline.duration
        val now = SystemClock.elapsedRealtime()
        val listenedMs = current.unsyncedListenedMs + (current.playingSince?.let { now - it } ?: 0L)
        current.playingSince?.let { current.playingSince = now }
        current.unsyncedListenedMs = listenedMs
        var onServer = false
        val session = current.serverSession
        if (session != null && current.sessionOpen && !finished) {
            try {
                current.client.syncSession(session.id, AbsSessionSync(pos, listenedMs / 1000.0, duration))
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
    }

    /** Releases the player. With [closeOnServer], the session is closed with the final position. */
    private fun release(closeOnServer: Boolean) {
        val current = loaded ?: return
        val pos = positionOf(current)
        loaded = null
        ticker?.cancel()
        ticker = null
        val finished = current.player.playbackState == Player.STATE_ENDED
        val playingMs = current.playingSince?.let { SystemClock.elapsedRealtime() - it } ?: 0L
        val old = _session.value
        _session.value = null
        old?.release()
        current.player.release()
        // Finish on the application scope: closing the player screen mustn't lose the last position.
        // After any sync still out, so its older position can't land after this one.
        releaseJob = background.launch {
            syncMutex.withLock { closeAndSave(current, closeOnServer, pos, finished, current.unsyncedListenedMs + playingMs) }
        }
    }

    private suspend fun closeAndSave(current: Loaded, closeOnServer: Boolean, pos: Double, finished: Boolean, listenedMs: Long) {
        var onServer = false
        val session = current.serverSession
        if (closeOnServer && session != null && current.sessionOpen) {
            onServer = runCatching {
                current.client.closeSession(session.id, AbsSessionSync(pos, listenedMs / 1000.0, current.timeline.duration))
            }.isSuccess && !finished
        }
        listening.save(current.account.id, current.itemId, if (finished) current.timeline.duration else pos, current.timeline.duration, finished, onServer)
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
            .setSeekBackIncrementMs(JUMP_BACK_MS)
            .setSeekForwardIncrementMs(JUMP_FORWARD_MS)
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

    private fun sessionActivity(): PendingIntent = PendingIntent.getActivity(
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
    private class SkipPlayer(player: Player) : ForwardingPlayer(player) {
        override fun seekToNext() = seekForward()
        override fun seekToPrevious() = seekBack()
        override fun seekToNextMediaItem() = seekForward()
        override fun seekToPreviousMediaItem() = seekBack()
        override fun hasNextMediaItem() = true
        override fun hasPreviousMediaItem() = true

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
        /** How long a downloaded book waits for the server's session before playing without one. */
        private const val LOCAL_SESSION_TIMEOUT_MS = 4_000L
        const val JUMP_BACK_MS = 10_000L
        const val JUMP_FORWARD_MS = 30_000L
        private const val MAX_COVER_BYTES = 2 * 1024 * 1024
        /** How long opening a book waits for the previous one's last save. */
        private const val RELEASE_WAIT_MS = 5_000L
        private const val KEY_SPEED = "speed"
        private const val KEY_DEVICE_ID = "device_id"

        /** What ExoPlayer decodes; the server transcodes anything else to HLS. */
        val SUPPORTED_MIME_TYPES = listOf("audio/flac", "audio/mpeg", "audio/mp4", "audio/ogg", "audio/aac", "audio/webm")
    }
}
