package com.absreader.audio

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.absreader.R
import com.absreader.audio.car.CarAccess
import com.absreader.audio.car.CarControllerPolicy
import com.absreader.audio.car.CarCovers
import com.absreader.audio.car.CarEntry
import com.absreader.audio.car.CarJumps
import com.absreader.audio.car.CarLibrary
import com.absreader.audio.car.CarNode
import com.absreader.audio.car.CarSpeeds
import com.absreader.audio.car.CarTree
import com.absreader.data.AccountRepository
import com.absreader.data.db.AudioDownloadDao
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import javax.inject.Inject
import kotlin.math.abs

/**
 * Keeps an audiobook playing in the background with a media notification and lock-screen
 * controls, and serves the library to car screens (Android Auto, Android Automotive): a browse tree
 * ([CarLibrary]), search, books started by a tap or by voice, and buttons to jump back, jump forward
 * and change the speed.
 *
 * The session lives as long as the service, so car screens stay connected while books come and go;
 * [AudioPlayerController] gives it the loaded book's player, or an idle one. Books always start
 * through the controller, which opens the server session, plays the download when there is one and
 * keeps every sync as it is on the phone. Who may browse is decided by [CarControllerPolicy].
 */
@OptIn(UnstableApi::class)
@kotlin.OptIn(ExperimentalCoroutinesApi::class)
@AndroidEntryPoint
class AudioPlaybackService : MediaLibraryService() {
    @Inject lateinit var audio: AudioPlayerController
    @Inject lateinit var library: CarLibrary
    @Inject lateinit var accounts: AccountRepository
    @Inject lateinit var listening: ListeningRepository
    @Inject lateinit var downloadDao: AudioDownloadDao

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var session: MediaLibrarySession? = null
    private var lastListeningRefresh = 0L

    override fun onCreate() {
        super.onCreate()
        val settings = audio.listeningSettings.value
        val created = MediaLibrarySession.Builder(this, audio.sessionPlayer(), Callback())
            .setId(SESSION_ID)
            .setSessionActivity(audio.sessionActivity())
            .setMediaButtonPreferences(buttons(audio.state.value.speed, settings.jumpBackSeconds, settings.jumpForwardSeconds))
            .build()
        session = created
        audio.attachSession(created)
        // The notification shows once a book plays, whether or not anything has bound to the service.
        addSession(created)

        // The buttons follow the speed and the jump times in Settings.
        scope.launch {
            combine(
                audio.state.map { it.speed }.distinctUntilChanged(),
                audio.listeningSettings.map { it.jumpBackSeconds to it.jumpForwardSeconds }.distinctUntilChanged(),
            ) { speed, jumps -> buttons(speed, jumps.first, jumps.second) }
                .drop(1)
                .collect { created.setMediaButtonPreferences(it) }
        }
        // Another account means another library.
        scope.launch {
            accounts.activeAccount.map { it?.id }.distinctUntilChanged().drop(1).collect {
                library.clearCache()
                (listOf(CarNode.Root) + CarTree.root().map { it.node }).forEach(::notifyChanged)
            }
        }
        // Lists kept on the device change while listening and downloading.
        scope.launch {
            accounts.activeAccount.flatMapLatest { account ->
                if (account == null) flowOf(emptyList()) else listening.observeContinueListening(account.id).map { rows -> rows.map { it.itemId } }
            }.distinctUntilChanged().drop(1).collect { notifyChanged(CarNode.ContinueListening) }
        }
        scope.launch {
            accounts.activeAccount.flatMapLatest { account ->
                if (account == null) {
                    flowOf(emptyList())
                } else {
                    downloadDao.observeAll(account.id).map { rows -> rows.filter { it.completedAt != null }.map { it.itemId } }
                }
            }.distinctUntilChanged().drop(1).collect {
                // Book entries elsewhere show whether they're downloaded.
                library.clearCache()
                notifyChanged(CarNode.Downloads)
            }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = session

    /**
     * The widget's play button starts this as a foreground service, which Android closes the app for
     * unless a notification follows within seconds. When Android has closed the app since the widget
     * was drawn there is no book to show one for: show a placeholder and open the last book.
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != Intent.ACTION_MEDIA_BUTTON) return super.onStartCommand(intent, flags, startId)
        if (audio.hasBook) {
            // Play will be refused, so no notification follows from it.
            if (!audio.state.value.playing && audio.streamingBlocked) {
                showPlaceholder()
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            }
            return super.onStartCommand(intent, flags, startId)
        }
        showPlaceholder()
        if (audio.opening) return super.onStartCommand(intent, flags, startId)
        val key = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)?.keyCode
        val pressedPause = intent.getBooleanExtra(EXTRA_PAUSE, false) || key !in PLAY_KEYS
        scope.launch {
            val target = if (pressedPause) null else resumeTarget()
            if (target != null) audio.play(target)
            if (target == null || !audio.awaitOpened()) {
                // Nothing plays: the widget shows it, and its play button opens the app from now on.
                audio.refreshWidget()
                ServiceCompat.stopForeground(this@AudioPlaybackService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
            }
        }
        return super.onStartCommand(null, flags, startId)
    }

    private fun showPlaceholder() {
        val channel = DefaultMediaNotificationProvider.DEFAULT_CHANNEL_ID
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(channel, getString(DefaultMediaNotificationProvider.DEFAULT_CHANNEL_NAME_RESOURCE_ID), NotificationManager.IMPORTANCE_LOW),
        )
        val notification = NotificationCompat.Builder(this, channel)
            .setSmallIcon(R.drawable.ic_widget_play)
            .setContentTitle("Opening audiobook\u2026")
            .setContentIntent(audio.sessionActivity())
            .setSilent(true)
            .build()
        try {
            ServiceCompat.startForeground(this, PLACEHOLDER_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } catch (_: IllegalStateException) {
            // Started as an ordinary service from the background: no notification is due.
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiping the app away while paused ends listening (the position is saved); while playing, keep going.
        if (!audio.state.value.playing) {
            audio.stop()
            stopSelf()
        }
    }

    override fun onDestroy() {
        scope.cancel()
        session?.let { created ->
            audio.detachSession(created)
            // The players belong to the controller; releasing the session leaves them alone.
            created.release()
        }
        session = null
        super.onDestroy()
    }

    private fun notifyChanged(node: CarNode) {
        session?.notifyChildrenChanged(CarNode.encode(node), Int.MAX_VALUE, null)
    }

    private fun access(controller: MediaSession.ControllerInfo): CarAccess =
        CarControllerPolicy.access(
            controller.packageName,
            packageName,
            controller.isTrusted,
            controller.isPackageNameVerified || ownsPackage(controller.uid, controller.packageName),
        )

    /**
     * Whether Android's uid for the caller belongs to [packageName]. Before Android 13 Media3 can't
     * vouch for the package name a platform controller gives, but the uid comes from Android itself.
     */
    private fun ownsPackage(uid: Int, packageName: String): Boolean =
        runCatching { packageManager.getPackagesForUid(uid)?.contains(packageName) == true }.getOrDefault(false)

    /** Brings "Continue listening" up to date with the server when a car connects, at most once a minute. */
    private fun refreshListeningSoon() {
        val now = System.currentTimeMillis()
        if (now - lastListeningRefresh < LISTENING_REFRESH_MS) return
        lastListeningRefresh = now
        scope.launch { library.refreshListening() }
    }

    /**
     * Starts what a car asked for: a book from the browse tree, the book behind a voice search, or
     * (an empty search, "play ABS Reader") the book listened to last.
     */
    private fun start(controller: MediaSession.ControllerInfo, item: MediaItem?) {
        if (item == null || access(controller) != CarAccess.Full) return
        val mediaId = item.mediaId.takeIf { it != MediaItem.DEFAULT_MEDIA_ID }
        val query = item.requestMetadata.searchQuery
        // After the session's own call has returned: starting a book changes the session's player.
        scope.launch(Dispatchers.Main) {
            val itemId = CarNode.bookItemId(mediaId)
            when {
                itemId != null -> audio.play(itemId)
                query == null -> Unit
                query.isBlank() -> resumeLatest()
                else -> {
                    val found = library.search(query)
                    val hit = CarTree.firstBook(found)
                    if (hit != null) audio.play(hit) else audio.showIdleMessage(CarTree.searchFailure(found, query))
                }
            }
        }
    }

    /** The book the play button resumes: the one loaded (perhaps after an error), else the latest one listened to. */
    private suspend fun resumeTarget(): String? = audio.state.value.takeIf { it.active }?.itemId ?: library.mostRecent()

    /** Plays the latest book, or says why there is none. */
    private suspend fun resumeLatest() {
        val target = resumeTarget()
        if (target != null) audio.play(target) else audio.showIdleMessage(library.nothingToResume().text)
    }

    private fun <T : Any> future(block: suspend () -> T): ListenableFuture<T> {
        val future = SettableFuture.create<T>()
        scope.launch {
            try {
                future.set(block())
            } catch (e: CancellationException) {
                future.cancel(false)
                throw e
            } catch (e: Exception) {
                future.setException(e)
            }
        }
        return future
    }

    private fun mediaItem(entry: CarEntry, browser: MediaSession.ControllerInfo): MediaItem {
        val extras = Bundle()
        if (entry.browsable) {
            extras.putInt(
                MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE,
                if (entry.childrenAsGrid) MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM else MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM,
            )
            extras.putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM)
        }
        val progress = entry.progress
        if (entry.finished) {
            extras.putInt(MediaConstants.EXTRAS_KEY_COMPLETION_STATUS, MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_FULLY_PLAYED)
        } else if (progress != null) {
            extras.putInt(MediaConstants.EXTRAS_KEY_COMPLETION_STATUS, MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_PARTIALLY_PLAYED)
            extras.putDouble(MediaConstants.EXTRAS_KEY_COMPLETION_PERCENTAGE, progress)
        }
        if (entry.downloaded) extras.putLong(MediaConstants.EXTRAS_KEY_DOWNLOAD_STATUS, MediaConstants.EXTRAS_VALUE_STATUS_DOWNLOADED)
        val artwork: Uri? = entry.coverItemId?.let { itemId ->
            accounts.activeAccount.value?.id?.let { accountId ->
                CarCovers.uri(accountId, itemId).also { CarCovers.grant(this, browser.packageName, it) }
            }
        }
        val metadata = MediaMetadata.Builder()
            .setTitle(entry.title)
            .setArtist(entry.subtitle)
            .setIsBrowsable(entry.browsable)
            .setIsPlayable(entry.playable)
            .setMediaType(
                when {
                    entry.playable -> MediaMetadata.MEDIA_TYPE_AUDIO_BOOK
                    entry.browsable -> MediaMetadata.MEDIA_TYPE_FOLDER_AUDIO_BOOKS
                    else -> MediaMetadata.MEDIA_TYPE_MIXED
                }
            )
            .setArtworkUri(artwork)
            .setExtras(extras)
            .build()
        return MediaItem.Builder().setMediaId(entry.id).setMediaMetadata(metadata).build()
    }

    /** Jump back and forward in the places of previous and next, and the speed in the overflow. */
    private fun buttons(speed: Float, backSeconds: Int, forwardSeconds: Int): List<CommandButton> = listOf(
        CommandButton.Builder(
            when (CarJumps.numbered(backSeconds)) {
                5 -> CommandButton.ICON_SKIP_BACK_5
                10 -> CommandButton.ICON_SKIP_BACK_10
                15 -> CommandButton.ICON_SKIP_BACK_15
                30 -> CommandButton.ICON_SKIP_BACK_30
                else -> CommandButton.ICON_SKIP_BACK
            }
        )
            .setDisplayName("Back $backSeconds seconds")
            .setSessionCommand(JUMP_BACK)
            .setSlots(CommandButton.SLOT_BACK)
            .build(),
        CommandButton.Builder(
            when (CarJumps.numbered(forwardSeconds)) {
                5 -> CommandButton.ICON_SKIP_FORWARD_5
                10 -> CommandButton.ICON_SKIP_FORWARD_10
                15 -> CommandButton.ICON_SKIP_FORWARD_15
                30 -> CommandButton.ICON_SKIP_FORWARD_30
                else -> CommandButton.ICON_SKIP_FORWARD
            }
        )
            .setDisplayName("Forward $forwardSeconds seconds")
            .setSessionCommand(JUMP_FORWARD)
            .setSlots(CommandButton.SLOT_FORWARD)
            .build(),
        CommandButton.Builder(speedIcon(speed))
            .setDisplayName("Speed ${CarSpeeds.label(speed)}")
            .setSessionCommand(SPEED)
            .setSlots(CommandButton.SLOT_OVERFLOW)
            .build(),
    )

    private fun speedIcon(speed: Float): Int =
        SPEED_ICONS.entries.firstOrNull { abs(it.key - speed) < 0.01f }?.value ?: CommandButton.ICON_PLAYBACK_SPEED

    private inner class Callback : MediaLibrarySession.Callback {
        override fun onConnectAsync(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): ListenableFuture<MediaSession.ConnectionResult> {
            val result = when (access(controller)) {
                CarAccess.Full -> MediaSession.ConnectionResult.AcceptedResultBuilder(session, controller)
                    .setAvailableSessionCommands(withButtons(MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS))
                    .setAvailablePlayerCommands(MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS)
                    .build()
                CarAccess.ReadOnly -> MediaSession.ConnectionResult.AcceptedResultBuilder(session, controller)
                    .setAvailableSessionCommands(MediaSession.ConnectionResult.DEFAULT_UNTRUSTED_SESSION_COMMANDS)
                    .setAvailablePlayerCommands(MediaSession.ConnectionResult.DEFAULT_UNTRUSTED_PLAYER_COMMANDS)
                    .build()
            }
            return Futures.immediateFuture(result)
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<MediaItem>> {
            if (access(browser) != CarAccess.Full) return Futures.immediateFuture(LibraryResult.ofError<MediaItem>(SessionError.ERROR_PERMISSION_DENIED))
            // A "recent" root is System UI's playback resumption, which this app doesn't offer.
            if (params?.isRecent == true) return Futures.immediateFuture(LibraryResult.ofError<MediaItem>(SessionError.ERROR_NOT_SUPPORTED))
            refreshListeningSoon()
            val style = Bundle().apply {
                putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM)
                putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM)
            }
            val root = mediaItem(CarEntry(CarNode.Root, "ABS Reader"), browser)
            return Futures.immediateFuture(LibraryResult.ofItem(root, LibraryParams.Builder().setExtras(style).build()))
        }

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            if (access(browser) != CarAccess.Full) {
                return Futures.immediateFuture(LibraryResult.ofError<ImmutableList<MediaItem>>(SessionError.ERROR_PERMISSION_DENIED))
            }
            val node = CarNode.parse(parentId)
                ?: return Futures.immediateFuture(LibraryResult.ofError<ImmutableList<MediaItem>>(SessionError.ERROR_BAD_VALUE))
            return future {
                val entries = library.children(node)
                LibraryResult.ofItemList(CarTree.slice(entries, page, pageSize).map { mediaItem(it, browser) }, null)
            }
        }

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String,
        ): ListenableFuture<LibraryResult<MediaItem>> {
            if (access(browser) != CarAccess.Full) return Futures.immediateFuture(LibraryResult.ofError<MediaItem>(SessionError.ERROR_PERMISSION_DENIED))
            val node = CarNode.parse(mediaId) ?: return Futures.immediateFuture(LibraryResult.ofError<MediaItem>(SessionError.ERROR_BAD_VALUE))
            return future {
                val entry = library.item(node)
                if (entry == null) LibraryResult.ofError<MediaItem>(SessionError.ERROR_BAD_VALUE) else LibraryResult.ofItem(mediaItem(entry, browser), null)
            }
        }

        override fun onSearch(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<Void>> {
            if (access(browser) != CarAccess.Full) return Futures.immediateFuture(LibraryResult.ofError<Void>(SessionError.ERROR_PERMISSION_DENIED))
            return future {
                val results = library.search(query)
                session.notifySearchResultChanged(browser, query, results.size, params)
                LibraryResult.ofVoid()
            }
        }

        override fun onGetSearchResult(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            if (access(browser) != CarAccess.Full) {
                return Futures.immediateFuture(LibraryResult.ofError<ImmutableList<MediaItem>>(SessionError.ERROR_PERMISSION_DENIED))
            }
            return future {
                LibraryResult.ofItemList(CarTree.slice(library.search(query), page, pageSize).map { mediaItem(it, browser) }, null)
            }
        }

        // A book picked in the car (or found by voice) starts through the controller, which hands
        // the session the book's player. The request itself is declined, so the session doesn't
        // also put the car's bare items on a player; car hosts ignore a declined request.
        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: List<MediaItem>,
            startIndex: Int,
            startPositionMs: Long,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            start(controller, mediaItems.getOrNull(startIndex.takeIf { it in mediaItems.indices } ?: 0))
            return Futures.immediateFailedFuture(UnsupportedOperationException(HANDLED))
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: List<MediaItem>,
        ): ListenableFuture<List<MediaItem>> {
            start(controller, mediaItems.firstOrNull())
            return Futures.immediateFailedFuture(UnsupportedOperationException(HANDLED))
        }

        // The play button with no book loaded (a car that just connected): resume the latest book.
        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            isForPlayback: Boolean,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            if (isForPlayback && access(controller) == CarAccess.Full && !audio.opening) {
                scope.launch(Dispatchers.Main) { resumeLatest() }
            }
            return Futures.immediateFailedFuture(UnsupportedOperationException(HANDLED))
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle,
        ): ListenableFuture<SessionResult> {
            when (customCommand.customAction) {
                ACTION_JUMP_BACK -> audio.jumpBack()
                ACTION_JUMP_FORWARD -> audio.jumpForward()
                ACTION_SPEED -> audio.setSpeed(CarSpeeds.next(audio.state.value.speed))
                else -> return Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
            }
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }
    }

    companion object {
        /** On the widget's pause button: with no book loaded, there is nothing to start. */
        const val EXTRA_PAUSE = "com.absreader.audio.PAUSE"
        /** Not the media notification's id, which then takes this one's place. */
        private const val PLACEHOLDER_ID = 1002

        private val PLAY_KEYS = setOf(KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK)

        private const val SESSION_ID = "audiobook"
        private const val HANDLED = "Started by AudioPlayerController."
        private const val LISTENING_REFRESH_MS = 60_000L

        private const val ACTION_JUMP_BACK = "com.absreader.audio.JUMP_BACK"
        private const val ACTION_JUMP_FORWARD = "com.absreader.audio.JUMP_FORWARD"
        private const val ACTION_SPEED = "com.absreader.audio.SPEED"
        private val JUMP_BACK = SessionCommand(ACTION_JUMP_BACK, Bundle.EMPTY)
        private val JUMP_FORWARD = SessionCommand(ACTION_JUMP_FORWARD, Bundle.EMPTY)
        private val SPEED = SessionCommand(ACTION_SPEED, Bundle.EMPTY)

        private fun withButtons(commands: androidx.media3.session.SessionCommands): androidx.media3.session.SessionCommands =
            commands.buildUpon().add(JUMP_BACK).add(JUMP_FORWARD).add(SPEED).build()

        private val SPEED_ICONS = mapOf(
            0.5f to CommandButton.ICON_PLAYBACK_SPEED_0_5,
            0.8f to CommandButton.ICON_PLAYBACK_SPEED_0_8,
            1.0f to CommandButton.ICON_PLAYBACK_SPEED_1_0,
            1.2f to CommandButton.ICON_PLAYBACK_SPEED_1_2,
            1.5f to CommandButton.ICON_PLAYBACK_SPEED_1_5,
            1.8f to CommandButton.ICON_PLAYBACK_SPEED_1_8,
            2.0f to CommandButton.ICON_PLAYBACK_SPEED_2_0,
        )
    }
}
