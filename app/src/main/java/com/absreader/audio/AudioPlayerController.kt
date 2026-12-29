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
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import com.absreader.BuildConfig
import com.absreader.MainActivity
import com.absreader.cast.CastBridge
import com.absreader.cast.CastHandover
import com.absreader.cast.CastUrls
import com.absreader.data.AccountRepository
import com.absreader.data.BookRepository
import com.absreader.data.db.AccountEntity
import com.absreader.data.prefs.ListeningSettings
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
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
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
import kotlin.math.abs
import javax.inject.Inject
import javax.inject.Singleton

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
    /** The Cast device the book plays on, or null while it plays on the phone. */
    val castDevice: String? = null,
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
    private val bookmarks: BookmarkRepository,
    private val cast: CastBridge,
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
    private var autoSleepDismissedAt: Long? = null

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
    private val idle by lazy { IdlePlayer() }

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
        /** The phone's own player. */
        val localPlayer: ExoPlayer,
        /** Playing downloaded files. */
        val local: Boolean,
        val title: String?,
        val author: String?,
    ) {
        /** The player that plays the book now: [localPlayer], or the Cast receiver's while casting. */
        var player: Player = localPlayer
        /** How the receiver's files map onto the book while casting; null while on the phone. */
        var castTimeline: AudioTimeline? = null
        val casting: Boolean get() = castTimeline != null
        /** How the playing player's files map onto the book. */
        val tracks: AudioTimeline get() = castTimeline ?: timeline
        /**
         * While the receiver is still loading the book (it reports no position yet): where it
         * starts, or where it was asked to seek to since.
         */
        var castPending: Double? = null
        /** Where the receiver was asked to start (book seconds), to tell a later seek from the start. */
        var castStart = 0.0
        /** When the receiver was asked to load the book (elapsed realtime). */
        var castLoadAt = 0L
        /** The receiver's last known position, for when it no longer reports one (stopped or finished). */
        var lastCastPosition = 0.0
        /** Listens to the receiver's player while casting. */
        var castListener: Player.Listener? = null
        /** Wall-clock time listened since the last sync that went through, in ms. */
        var unsyncedListenedMs = 0L
        var playingSince: Long? = null
        var lastSyncAt = 0L
        /** False once the server has dropped the session (e.g. it restarted): positions go by progress instead. */
        var sessionOpen = serverSession != null
        /** When the listener paused (elapsed realtime), for the rewind on resume; null while playing. */
        var pausedAt: Long? = null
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
        // A sleep timer started before the setting was turned off stops listening for shakes.
        main.launch { listeningSettings.collect { updateShakeSensor() } }
        // A Cast session takes the book to the receiver, and its end brings it back to the phone.
        cast.setSessionListener(::onCastSessionChanged)
        main.launch {
            cast.device.collect { device ->
                if (loaded?.casting == true && device != null) _state.update { it.copy(castDevice = device) }
            }
        }
    }

    /** Redraws the home-screen widget soon. Main thread. */
    fun refreshWidget() = com.absreader.widget.AudiobookWidget.refreshSoon(app, background)

    private data class WidgetKey(val itemId: String?, val title: String?, val playing: Boolean, val loading: Boolean, val error: Boolean, val percent: Int)

    private fun AudioState.percent(): Int = if (duration > 0) (position / duration * 100).toInt() else 0

    /** Plays [itemId], opening it first unless it's what is already loaded. */
    fun play(itemId: String) {
        val current = loaded
        if (current != null && current.itemId == itemId && _state.value.error == null) {
            if (castIdle(current)) {
                recast(current, if (_state.value.finished) 0.0 else position(), play = true)
                return
            }
            if (_state.value.finished) seekTo(0.0)
            if (!current.casting && current.player.playbackState == Player.STATE_IDLE) current.player.prepare()
            ensureService()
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
        idle.showError(null)
        _state.value = AudioState(active = true, loading = true, itemId = itemId, speed = _state.value.speed, sleepTimer = carriedSleepTimer())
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
        val remoteProgress = if (serverSession != null && ListeningMerge.mayHaveRestarted(serverSession.currentTime, saved)) {
            runCatching { client.progress(itemId) }.getOrNull()
        } else {
            null
        }
        val start = when {
            saved != null && saved.dirty && !saved.isFinished -> saved.currentTime
            serverSession != null -> ListeningMerge.resumeAt(serverSession.currentTime, remoteProgress, saved)
            saved != null && !saved.isFinished -> saved.currentTime
            else -> 0.0
        }
        val artwork = cover.await()
        // With a Cast session up, the book starts on the receiver. Its token is read before the player
        // is built: nothing may suspend between building the player and handing it to [loaded], or a
        // load cancelled there (another book opened, Stop) would leak the player.
        val castError = castBlocker(serverSession)
        val castToken = if (cast.remotePlayer() != null && castError == null) castToken(client) else null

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

        val current = Loaded(account, client, itemId, serverSession, timeline, player, local = download != null, title = title, author = author)
        // Looked up again: the session may have ended while the token was read. While casting, the
        // phone's player waits, unprepared.
        val remote = cast.remotePlayer()
        // Connected to a Cast device that can't play this book: don't start on the phone's speaker instead.
        val blocked = if (remote != null) castError else null
        val toCast = remote != null && castError == null
        if (!toCast) {
            player.prepare()
            player.playWhenReady = playWhenReady && blocked == null
        }
        loaded = current
        current.lastLocalChangeAt = SystemClock.elapsedRealtime()
        player.addListener(listenerFor(current, player))
        if (remote != null && toCast) castTo(current, remote, start, playWhenReady, castToken) else showOnSession(SkipPlayer(player, this))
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
                castDevice = if (current.casting) cast.device.value else null,
                error = blocked,
            )
        }
        // Started from a widget with the app in the background, Android may refuse; playback goes on
        // (the widget shows it and can pause it), and the next play from the app starts the service.
        ensureService()
        if (playWhenReady && blocked == null) onPlaybackStarted(current)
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

    private fun fail(itemId: String, message: String) {
        // Car screens show it on the now-playing page.
        idle.showError(message)
        _state.update { AudioState(active = true, itemId = itemId, error = message, speed = it.speed, sleepTimer = carriedSleepTimer()) }
    }

    fun togglePlay() {
        val current = loaded ?: return
        val player = current.player
        if (player.isPlaying || player.playWhenReady && player.playbackState == Player.STATE_BUFFERING) {
            player.pause()
        } else if (castIdle(current)) {
            // The receiver stopped (or finished the book): load the book on it again.
            recast(current, if (_state.value.finished) 0.0 else position(), play = true)
        } else {
            if (player.playbackState == Player.STATE_ENDED) seekTo(0.0)
            // After a playback error the player is idle until prepared again: pressing play retries.
            if (!current.casting && player.playbackState == Player.STATE_IDLE) player.prepare()
            _state.update { it.copy(error = null) }
            ensureService()
            player.play()
        }
    }

    fun pause() = loaded?.player?.pause()

    /** Seeks to [seconds] into the book. */
    fun seekTo(seconds: Double) {
        val current = loaded ?: return
        current.lastLocalChangeAt = SystemClock.elapsedRealtime()
        current.remoteFinished = false
        val (index, offsetMs) = current.tracks.locate(seconds)
        val target = current.tracks.positionOf(index, offsetMs)
        when {
            // The receiver is still loading: it seeks there once it plays.
            current.castPending != null -> current.castPending = target
            castIdle(current) -> recast(current, target, play = false)
            else -> current.player.seekTo(index, offsetMs)
        }
        if (current.casting) current.lastCastPosition = target
        _state.update { it.copy(position = target, chapterIndex = current.timeline.chapterIndexAt(target), finished = false) }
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
        // A receiver plays at most 2x (Media3 limits the Cast speed); the setting keeps what was chosen.
        loaded?.let { it.player.setPlaybackSpeed(if (it.casting) CastHandover.speed(s) else s) }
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
        if (timer == AudioSleepTimer.Off && old is AudioSleepTimer.At && old.auto) autoSleepDismissedAt = now
        endedTimer = AudioSleepTimer.Off
        fading = false
        current?.let(::fullVolume)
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
        val resume = timer == AudioSleepTimer.Off
        endedTimer = AudioSleepTimer.Off
        fading = false
        fullVolume(current)
        _state.update { it.copy(sleepTimer = restarted) }
        shake.buzz()
        if (resume) current.player.play()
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
        // Listening here again: this device's position counts from now on.
        current.remoteFinished = false
        listening.setPlaying(current.account.id, current.itemId)
        // A fade cut short by a pause doesn't carry on into the next play.
        if (!fading) fullVolume(current)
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
            endedTimer = AudioSleepTimer.Off
            _state.update { it.copy(sleepTimer = AudioSleepTimer.At(now + length, lengthMs = length, auto = true)) }
        }
        updateShakeSensor(now)
    }

    /** Playback paused by the listener (or the sleep timer), not a stall while buffering. */
    private fun onPlaybackPaused(current: Loaded) {
        current.pausedAt = SystemClock.elapsedRealtime()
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
        if (current.player.playWhenReady || openJob?.isActive == true) return
        val since = SystemClock.elapsedRealtime() - current.lastLocalChangeAt
        when (RemotePickup.decide(change.finished, since, abs(change.currentTime - position()))) {
            RemotePickup.Action.None -> Unit
            RemotePickup.Action.KeepRemote -> current.remoteFinished = true
            RemotePickup.Action.Seek -> {
                seekTo(change.currentTime)
                // Picking up from another device isn't resuming after a pause here.
                current.pausedAt = null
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

    private fun position(): Double {
        val current = loaded ?: return _state.value.position
        return positionOf(current)
    }

    /** Where [current] is in the book, read from whichever player plays it. */
    private fun positionOf(current: Loaded): Double {
        current.castPending?.let { return it }
        val player = current.player
        // A receiver that stopped (or finished) may forget its queue or its place: it was last where it last reported.
        if (current.casting && (player.currentTimeline.isEmpty || player.playbackState == Player.STATE_IDLE)) return current.lastCastPosition
        val pos = current.tracks.positionOf(player.currentMediaItemIndex, player.currentPosition)
        if (current.casting) current.lastCastPosition = pos
        return pos
    }

    /** Back to full volume after a fade. Only the phone fades: a receiver's volume is the TV's, not the book's. */
    private fun fullVolume(current: Loaded) {
        if (current.localPlayer.volume != 1f) current.localPlayer.volume = 1f
    }

    private fun tick(current: Loaded) {
        if (loaded !== current) return
        val pos = position()
        val now = System.currentTimeMillis()
        val sinceLastTick = (now - lastTickAt).coerceAtLeast(0L)
        lastTickAt = now
        val stored = _state.value.sleepTimer
        // A minutes timer counts listening time: it holds while paused.
        val timer: AudioSleepTimer = if (stored is AudioSleepTimer.At && !current.player.isPlaying && sinceLastTick > 0) {
            val held = stored.copy(endsAtMs = stored.endsAtMs + sinceLastTick)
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
        } else if (current.player.isPlaying && !current.casting) {
            val remaining = timer.remainingSeconds(now, pos, current.player.playbackParameters.speed)
            val volume = if (remaining != null && listeningSettings.value.sleepFadeOut) SleepFade.volume(remaining) else 1f
            fading = volume < 1f || remaining != null && remaining < SleepFade.FADE_SECONDS + 1
            if (current.localPlayer.volume != volume) current.localPlayer.volume = volume
        } else if (fading || current.localPlayer.volume != 1f) {
            // Paused by hand while fading (or casting now): the next play starts at full volume.
            fading = false
            fullVolume(current)
        }
        checkCastLoad(current)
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

    /** Follows [source], one of [current]'s players, while it is the one playing the book. */
    private fun listenerFor(current: Loaded, source: Player) = object : Player.Listener {
        private fun active() = loaded === current && current.player === source

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (!active()) return
            if (playWhenReady) onPlaybackStarted(current) else onPlaybackPaused(current)
        }

        override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
            if (!active()) return
            // A call or another app took the sound for a while: rewind like after a pause when it gives it back.
            if (playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS) {
                current.pausedAt = SystemClock.elapsedRealtime()
            } else if (playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE && current.player.playWhenReady && current.pausedAt != null) {
                onPlaybackStarted(current)
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (!active()) return
            val now = SystemClock.elapsedRealtime()
            if (isPlaying) {
                current.playingSince = now
                current.lastSyncAt = now
                _state.update { it.copy(error = null) }
            } else {
                current.playingSince?.let { current.unsyncedListenedMs += now - it }
                current.playingSince = null
                // Save the position as soon as playback stops, so another device picks up here.
                if (current.player.playbackState != Player.STATE_ENDED && !_state.value.finished) main.launch { sync(current, finished = false) }
            }
            _state.update { it.copy(playing = isPlaying, position = position()) }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (!active()) return
            _state.update { it.copy(buffering = playbackState == Player.STATE_BUFFERING || current.castPending != null) }
            if (current.casting) onCastPlaybackState(current, playbackState)
            if (playbackState == Player.STATE_ENDED) onFinished(current)
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (active() && current.casting && playbackStateReady(source)) onCastPlaybackState(current, source.playbackState)
        }

        override fun onPlayerError(error: PlaybackException) {
            if (!active()) return
            _state.update { it.copy(playing = false, error = playbackError(error)) }
            main.launch { sync(current, finished = false) }
        }
    }

    private fun playbackStateReady(player: Player) = player.playbackState == Player.STATE_READY || player.playbackState == Player.STATE_BUFFERING

    /** The book played to its end. */
    private fun onFinished(current: Loaded) {
        if (current.casting) current.lastCastPosition = current.timeline.duration
        _state.update { it.copy(finished = true, playing = false, buffering = false, position = current.timeline.duration) }
        main.launch { sync(current, finished = true) }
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
        loaded = null
        ticker?.cancel()
        ticker = null
        fading = false
        shake.stop()
        listening.setPlaying(current.account.id, null)
        val pos = positionOf(current)
        val finished = current.player.playbackState == Player.STATE_ENDED || current.casting && _state.value.finished
        val playingMs = current.playingSince?.let { SystemClock.elapsedRealtime() - it } ?: 0L
        // The session lets go of the player before it's released.
        showOnSession(null)
        if (current.casting) {
            // The receiver stops the book but stays connected, ready for the next one.
            current.castListener?.let(current.player::removeListener)
            current.player.stop()
            current.player.clearMediaItems()
        }
        current.localPlayer.release()
        // Finish on the application scope: closing the player screen mustn't lose the last position.
        // After any sync still out, so its older position can't land after this one.
        val keepRemote = current.remoteFinished && !finished
        releaseJob = background.launch {
            syncMutex.withLock {
                if (keepRemote) closeKeepingRemote(current, closeOnServer)
                else closeAndSave(current, closeOnServer, pos, finished, current.unsyncedListenedMs + playingMs)
            }
        }
    }

    /** Closes the session without a position, so the finish another device saved stays (see [Loaded.remoteFinished]). */
    private suspend fun closeKeepingRemote(current: Loaded, closeOnServer: Boolean) {
        val session = current.serverSession
        if (closeOnServer && session != null && current.sessionOpen) runCatching { current.client.closeSession(session.id, null) }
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

    // Casting. The book plays on one player at a time: the phone's [Loaded.localPlayer], or the Cast
    // receiver's while a Cast session is up. The media session follows whichever plays, as it does
    // from book to book, so the notification, lock screen and car screens control the receiver too.
    // Positions, chapters, syncing, the sleep timer and bookmarks all go through the same code; only
    // the fade before the sleep timer pauses is left out (the receiver's volume is the TV's).

    private fun onCastSessionChanged(available: Boolean) {
        val current = loaded ?: return
        if (available && !current.casting) {
            startCasting(current)
        } else if (!available && current.casting) {
            backToPhone(current, error = null)
        }
    }

    /** Why [current] can't play on a receiver, or null when it can. */
    private fun castBlocker(session: AbsPlaybackSession?): String? {
        return when {
            session == null -> "Can't cast this book now: the server didn't open a playback session. Check the connection and try again."
            session.audioTracks.isEmpty() -> "Can't cast this book: the server sent no audio files for it."
            else -> null
        }
    }

    /** The token for receiver addresses that need one, see [CastUrls]. */
    private suspend fun castToken(client: AbsClient): String? = try {
        client.accessToken()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    /** A Cast session started while [current] was loaded: move it to the receiver where it is. */
    private fun startCasting(current: Loaded) {
        castBlocker(current.serverSession)?.let { message ->
            _state.update { it.copy(error = message) }
            // Leave the phone's speaker quiet while the user expects the TV.
            current.player.pause()
            return
        }
        // After the Cast player's own session callback has finished bringing its state up to date.
        main.launch(Dispatchers.Main) {
            val token = castToken(current.client)
            if (loaded !== current || current.casting) return@launch
            val remote = cast.remotePlayer() ?: return@launch
            // A session that resumed (after a network blip) may still be playing this book: carry on with it.
            val resumed = remote.playbackState != Player.STATE_IDLE &&
                remote.currentMediaItem?.mediaId?.startsWith("${current.itemId}#") == true
            castTo(current, remote, position(), current.player.playWhenReady, token, load = !resumed)
        }
    }

    /**
     * Hands [current] to [remote] at [position] (book seconds), playing when [play]. Without [load],
     * the receiver already plays the book and is only taken over.
     */
    private fun castTo(current: Loaded, remote: Player, position: Double, play: Boolean, token: String?, load: Boolean = true) {
        val session = current.serverSession ?: return
        val tracks = session.audioTracks.sortedBy { it.startOffset }
        if (tracks.isEmpty()) return
        val castTimeline = AudioTimeline(tracks.map { TrackSpan(it.startOffset, it.duration) }, current.timeline.chapters, current.timeline.duration)
        // Listening time so far was on the phone.
        stopListeningClock(current)
        current.castListener?.let(remote::removeListener)
        current.castTimeline = castTimeline
        current.player = remote
        current.localPlayer.pause()
        fullVolume(current)
        fading = false
        if (!load) {
            current.castPending = null
            current.castListener = listenerFor(current, remote).also(remote::addListener)
            showOnSession(SkipPlayer(remote, this))
            val now = positionOf(current)
            if (remote.isPlaying) current.playingSince = SystemClock.elapsedRealtime()
            _state.update { it.copy(castDevice = cast.device.value, position = now, playing = remote.isPlaying, buffering = false, error = null) }
            return
        }
        val items = castItems(current, session, tracks, token)
        val target = CastHandover.at(position, castTimeline)
        current.castPending = target.position
        current.castStart = target.position
        current.lastCastPosition = target.position
        current.castLoadAt = SystemClock.elapsedRealtime()
        // Before the queue loads: the receiver starts playing (or not) with it.
        remote.playWhenReady = play
        val listener = listenerFor(current, remote)
        current.castListener = listener
        remote.addListener(listener)
        remote.setMediaItems(items, target.index, target.offsetMs)
        remote.prepare()
        showOnSession(SkipPlayer(remote, this))
        _state.update {
            it.copy(
                castDevice = cast.device.value,
                position = target.position,
                playing = false,
                buffering = true,
                finished = false,
                error = null,
            )
        }
    }

    /** Loads the book on the receiver again, at [position]: after the receiver stopped or finished. */
    private fun recast(current: Loaded, position: Double, play: Boolean) {
        val remote = current.player
        main.launch {
            val token = castToken(current.client)
            if (loaded !== current || !current.casting || current.player !== remote) return@launch
            castTo(current, remote, position, play, token)
            if (play) onPlaybackStarted(current)
        }
    }

    /** Play pressed (in the notification, on a car screen) while the receiver has stopped: load the book on it again. */
    private fun playOnIdleReceiver(): Boolean {
        val current = loaded ?: return false
        if (!castIdle(current)) return false
        recast(current, if (_state.value.finished) 0.0 else position(), play = true)
        return true
    }

    /** The receiver has stopped: nothing is loaded on it now (it never reports "ended"). */
    private fun castIdle(current: Loaded): Boolean =
        current.casting && current.castPending == null && current.player.playbackState == Player.STATE_IDLE

    /** The book's files as the receiver plays them: addresses with their own access, and what the TV shows. */
    private fun castItems(current: Loaded, session: AbsPlaybackSession, tracks: List<com.absreader.sync.abs.AbsAudioTrack>, token: String?): List<MediaItem> {
        val version = current.account.serverVersion
        // Never with the token: the session shows this artwork address to other apps.
        val cover = CastUrls.cover(current.client.coverUrl(current.itemId, width = CAST_COVER_WIDTH), version)?.let(Uri::parse)
        val metadata = MediaMetadata.Builder()
            .setTitle(current.title)
            .setArtist(current.author)
            .setAlbumTitle(current.title)
            // The Default Media Receiver shows a music track's title, artist and cover; it has no audiobook layout.
            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
            .apply { if (cover != null) setArtworkUri(cover) }
            .build()
        return tracks.mapIndexed { index, track ->
            MediaItem.Builder()
                .setUri(CastUrls.track(current.client.baseUrl, track, session.id, current.sessionOpen, version, token))
                .setMediaId("${current.itemId}#$index")
                .setMimeType(CastUrls.mimeType(track))
                .setMediaMetadata(metadata)
                .build()
        }
    }

    /** What the receiver's player reports while casting. */
    private fun onCastPlaybackState(current: Loaded, playbackState: Int) {
        val remote = current.player
        val pending = current.castPending
        if (pending != null) {
            // Loaded once it plays the book's files; then the speed (a load doesn't carry it) and any seek made meanwhile.
            val ours = remote.currentMediaItem?.mediaId?.startsWith("${current.itemId}#") == true
            if (playbackState == Player.STATE_READY && ours) {
                current.castPending = null
                remote.setPlaybackSpeed(CastHandover.speed(_state.value.speed))
                if (abs(pending - current.castStart) > CAST_SEEK_SLACK_S) {
                    val target = CastHandover.at(pending, current.tracks)
                    remote.seekTo(target.index, target.offsetMs)
                }
                _state.update { it.copy(buffering = false, position = pending) }
            }
            return
        }
        if (playbackState == Player.STATE_IDLE && CastHandover.finished(current.lastCastPosition, current.timeline.duration)) {
            onFinished(current)
        }
    }

    /** A receiver that hasn't started the book in a while couldn't load it. */
    private fun checkCastLoad(current: Loaded) {
        if (!current.casting || current.castPending == null) return
        if (SystemClock.elapsedRealtime() - current.castLoadAt < CAST_LOAD_TIMEOUT_MS) return
        if (current.player.playbackState == Player.STATE_READY || current.player.playbackState == Player.STATE_BUFFERING) return
        backToPhone(
            current,
            error = "The Cast device couldn't play this book. It needs to reach the server at ${current.client.baseUrl} itself.",
        )
    }

    /** The Cast session ended (or the receiver failed): the phone takes over, paused, where the receiver was. */
    private fun backToPhone(current: Loaded, error: String?) {
        val remote = current.player
        if (!current.casting) return
        val position = positionOf(current)
        stopListeningClock(current)
        current.castListener?.let(remote::removeListener)
        current.castListener = null
        if (error != null) {
            // The session is still up: stop what the receiver was trying.
            remote.stop()
            remote.clearMediaItems()
        }
        current.player = current.localPlayer
        current.castTimeline = null
        current.castPending = null
        val local = current.localPlayer
        val target = CastHandover.at(position, current.timeline)
        local.playWhenReady = false
        local.seekTo(target.index, target.offsetMs)
        if (local.playbackState == Player.STATE_IDLE) local.prepare()
        local.setPlaybackSpeed(_state.value.speed)
        current.lastLocalChangeAt = SystemClock.elapsedRealtime()
        current.pausedAt = null
        showOnSession(SkipPlayer(local, this))
        val finished = _state.value.finished
        _state.update {
            it.copy(
                castDevice = null,
                playing = false,
                buffering = false,
                position = if (finished) current.timeline.duration else target.position,
                chapterIndex = current.timeline.chapterIndexAt(target.position),
                error = error,
            )
        }
        listening.setPlaying(current.account.id, null)
        updateShakeSensor()
        if (!finished) main.launch { sync(current, finished = false) }
    }

    /** Counts the listening time up to now and stops the clock, when one player hands over to the other. */
    private fun stopListeningClock(current: Loaded) {
        val now = SystemClock.elapsedRealtime()
        current.playingSince?.let { current.unsyncedListenedMs += now - it }
        // The player taking over starts the clock again once it plays.
        current.playingSince = null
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
        override fun seekToNext() = seekForward()
        override fun seekToPrevious() = seekBack()
        override fun seekToNextMediaItem() = seekForward()
        override fun seekToPreviousMediaItem() = seekBack()
        override fun hasNextMediaItem() = true
        override fun hasPreviousMediaItem() = true

        // A Cast receiver that stopped has nothing to resume: the book is loaded on it again.
        override fun play() {
            if (!controller.playOnIdleReceiver()) super.play()
        }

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
        /** How long a receiver may take to start a book before the phone takes it back (ms). */
        private const val CAST_LOAD_TIMEOUT_MS = 30_000L
        /** A seek made while the receiver loaded is applied when it's further than this from the start (seconds). */
        private const val CAST_SEEK_SLACK_S = 1.0
        private const val CAST_COVER_WIDTH = 800
        private const val KEY_SPEED = "speed"
        private const val KEY_DEVICE_ID = "device_id"

        /** What ExoPlayer decodes; the server transcodes anything else to HLS. */
        val SUPPORTED_MIME_TYPES = listOf("audio/flac", "audio/mpeg", "audio/mp4", "audio/ogg", "audio/aac", "audio/webm")
    }
}
