package com.absreader.widget

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.ColorFilter
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalContext
import androidx.glance.LocalSize
import androidx.glance.action.Action
import androidx.glance.action.ActionParameters
import androidx.glance.action.actionParametersOf
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.LinearProgressIndicator
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.action.actionStartService
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.updateAll
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.ContentScale
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxHeight
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.semantics.contentDescription
import androidx.glance.semantics.semantics
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.PlaybackPendingIntentBuilder
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.toBitmap
import com.absreader.MainActivity
import com.absreader.R
import com.absreader.audio.AudioPlaybackService
import com.absreader.audio.AudioPlayerController
import com.absreader.audio.AudioState
import com.absreader.audio.ListeningRepository
import com.absreader.data.AccountRepository
import com.absreader.data.db.ListeningWithBook
import com.absreader.sync.abs.AbsClient
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the audiobook widget shows. [loaded] when the book is in the player, so its buttons act on it. */
internal data class WidgetAudio(
    val itemId: String,
    val title: String,
    val author: String?,
    val coverUrl: String?,
    val playing: Boolean,
    val loaded: Boolean,
    /** 0..1, to the percent, so the widget isn't redrawn every second. */
    val progress: Float,
) {
    companion object {
        /** The book in the player; otherwise the one last listened to ([fallback]). */
        fun of(state: AudioState, fallback: ListeningWithBook?, client: AbsClient?): WidgetAudio? {
            val itemId = state.itemId
            if (state.active && itemId != null) {
                val fraction = if (state.duration > 0) state.position / state.duration else fallback?.takeIf { it.itemId == itemId }?.progress ?: 0.0
                return WidgetAudio(
                    itemId = itemId,
                    title = state.title ?: fallback?.takeIf { it.itemId == itemId }?.title ?: "",
                    author = state.author,
                    coverUrl = state.coverUrl ?: client?.coverUrl(itemId, 300),
                    playing = state.playing,
                    loaded = !state.loading && state.error == null,
                    progress = percent(fraction),
                )
            }
            fallback ?: return null
            return WidgetAudio(
                itemId = fallback.itemId,
                title = fallback.title,
                author = fallback.author,
                coverUrl = client?.coverUrl(fallback.itemId, 300),
                playing = false,
                loaded = false,
                progress = percent(fallback.progress),
            )
        }

        private fun percent(fraction: Double): Float = (fraction.coerceIn(0.0, 1.0) * 100).toInt() / 100f
    }
}

/**
 * Home-screen controls for the audiobook: the cover and title (a tap opens the player), play and
 * pause, and the jump back and forward buttons. Shows the book in the player, or the one last
 * listened to when nothing is loaded; play then opens the app and starts it.
 */
class AudiobookWidget : GlanceAppWidget() {
    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Deps {
        fun accounts(): AccountRepository
        fun listening(): ListeningRepository
        fun player(): AudioPlayerController
    }

    override val sizeMode = SizeMode.Responsive(setOf(SMALL, WIDE))

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val deps = EntryPointAccessors.fromApplication(context.applicationContext, Deps::class.java)
        val account = deps.accounts().awaitActiveAccount()
        val client = account?.let { deps.accounts().client(it) }
        val fallback = account?.let { a -> runCatching { deps.listening().observeContinueListening(a.id, limit = 1).first().firstOrNull() }.getOrNull() }
        val player = deps.player()
        val initial = WidgetAudio.of(player.state.value, fallback, client)
        val initialCover = initial?.coverUrl?.let { loadCover(context, it) }
        provideContent {
            // Follows the player while the widget's session lives; a refresh starts a new one after.
            val flow = remember { player.state.map { WidgetAudio.of(it, fallback, client) }.distinctUntilChanged() }
            val audio by flow.collectAsState(initial)
            val coverUrl = audio?.coverUrl
            val cover by produceState(initialCover.takeIf { coverUrl == initial?.coverUrl }, coverUrl) {
                if (coverUrl != null && coverUrl != initial?.coverUrl) value = loadCover(context, coverUrl)
            }
            GlanceTheme { Content(audio, cover, signedIn = account != null) }
        }
    }

    private suspend fun loadCover(context: Context, url: String): Bitmap? = runCatching {
        val result = SingletonImageLoader.get(context).execute(
            ImageRequest.Builder(context).data(url).size(240, 240).allowHardware(false).build(),
        )
        result.image?.toBitmap()
    }.getOrNull()

    @Composable
    private fun Content(audio: WidgetAudio?, cover: Bitmap?, signedIn: Boolean) {
        val context = LocalContext.current
        val root = GlanceModifier.fillMaxSize().background(GlanceTheme.colors.widgetBackground).cornerRadius(16.dp).padding(10.dp)
        if (audio == null) {
            Box(root.clickable(actionStartActivity(Intent(context, MainActivity::class.java))), contentAlignment = Alignment.Center) {
                Text(
                    if (signedIn) "Start an audiobook in ABS Reader and it'll show up here." else "Sign in to ABS Reader.",
                    style = TextStyle(color = GlanceTheme.colors.onSurface, fontSize = 13.sp),
                )
            }
            return
        }
        val open = actionStartActivity(MainActivity.playerIntent(context, audio.itemId, play = false))
        val wide = LocalSize.current.width >= WIDE.width
        if (wide) {
            Row(root, verticalAlignment = Alignment.CenterVertically) {
                Cover(audio, cover, GlanceModifier.width(84.dp).fillMaxHeight().clickable(open))
                Spacer(GlanceModifier.width(10.dp))
                Column(GlanceModifier.defaultWeight().fillMaxHeight().clickable(open)) {
                    Text(
                        audio.title,
                        maxLines = 2,
                        style = TextStyle(color = GlanceTheme.colors.onSurface, fontWeight = FontWeight.Medium, fontSize = 14.sp),
                    )
                    audio.author?.let {
                        Text(it, maxLines = 1, style = TextStyle(color = GlanceTheme.colors.onSurfaceVariant, fontSize = 12.sp))
                    }
                    Spacer(GlanceModifier.defaultWeight())
                    Progress(audio)
                    Spacer(GlanceModifier.height(4.dp))
                    Buttons(audio)
                }
            }
        } else {
            Column(root, horizontalAlignment = Alignment.CenterHorizontally) {
                Cover(audio, cover, GlanceModifier.defaultWeight().fillMaxWidth().clickable(open))
                Spacer(GlanceModifier.height(4.dp))
                Progress(audio)
                Buttons(audio)
            }
        }
    }

    @Composable
    private fun Cover(audio: WidgetAudio, cover: Bitmap?, modifier: GlanceModifier) {
        if (cover != null) {
            Image(
                ImageProvider(cover),
                contentDescription = "Open ${audio.title} in the player",
                contentScale = ContentScale.Fit,
                modifier = modifier.cornerRadius(6.dp),
            )
        } else {
            Box(
                modifier.background(GlanceTheme.colors.secondaryContainer).cornerRadius(6.dp).padding(4.dp)
                    .semantics { contentDescription = "Open ${audio.title} in the player" },
                contentAlignment = Alignment.Center,
            ) {
                Text(audio.title, maxLines = 3, style = TextStyle(color = GlanceTheme.colors.onSecondaryContainer, fontSize = 12.sp))
            }
        }
    }

    @Composable
    private fun Progress(audio: WidgetAudio) {
        LinearProgressIndicator(
            progress = audio.progress,
            modifier = GlanceModifier.fillMaxWidth().height(3.dp),
            color = GlanceTheme.colors.primary,
            backgroundColor = GlanceTheme.colors.surfaceVariant,
        )
    }

    @Composable
    private fun Buttons(audio: WidgetAudio) {
        val context = LocalContext.current
        // Nothing loaded (the app was closed): play opens the app and starts the book; the jumps open the player.
        // Loaded, play and pause go to the playback service as a media button, the way the media
        // notification's button does: started as a foreground service from the widget, it may run in
        // the background (Android 12+ refuses an ordinary start there, and the book would play with
        // no notification and no foreground service).
        val toggle: Action = if (audio.loaded) actionStartService(playPauseIntent(context, pause = audio.playing), isForegroundService = !audio.playing)
        else actionStartActivity(MainActivity.playerIntent(context, audio.itemId, play = true))
        val back: Action = if (audio.loaded) callback(BACK, audio.itemId) else actionStartActivity(MainActivity.playerIntent(context, audio.itemId, play = false))
        val forward: Action = if (audio.loaded) callback(FORWARD, audio.itemId) else actionStartActivity(MainActivity.playerIntent(context, audio.itemId, play = false))
        Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalAlignment = Alignment.CenterHorizontally) {
            Button(R.drawable.ic_widget_replay, "Jump back", back, 32)
            Spacer(GlanceModifier.width(12.dp))
            Button(
                if (audio.playing) R.drawable.ic_widget_pause else R.drawable.ic_widget_play,
                if (audio.playing) "Pause" else "Play",
                toggle,
                40,
            )
            Spacer(GlanceModifier.width(12.dp))
            Button(R.drawable.ic_widget_forward, "Jump forward", forward, 32)
        }
    }

    @Composable
    private fun Button(icon: Int, label: String, action: Action, sizeDp: Int) {
        Image(
            ImageProvider(icon),
            contentDescription = label,
            colorFilter = ColorFilter.tint(GlanceTheme.colors.onSurface),
            modifier = GlanceModifier.size(sizeDp.dp).padding(2.dp).clickable(action),
        )
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun playPauseIntent(context: Context, pause: Boolean): Intent =
        // No session id: the service hands the media button to the player's current session.
        PlaybackPendingIntentBuilder.createMediaButtonIntent(context, Player.COMMAND_PLAY_PAUSE, null, null, AudioPlaybackService::class.java)
            .putExtra(AudioPlaybackService.EXTRA_PAUSE, pause)

    private fun callback(action: String, itemId: String): Action =
        actionRunCallback<AudiobookWidgetAction>(actionParametersOf(AudiobookWidgetAction.ActionKey to action, AudiobookWidgetAction.ItemKey to itemId))

    companion object {
        private val SMALL = DpSize(110.dp, 110.dp)
        private val WIDE = DpSize(220.dp, 110.dp)
        internal const val TOGGLE = "toggle"
        internal const val BACK = "back"
        internal const val FORWARD = "forward"

        private var pending: Job? = null

        /** Redraws placed widgets shortly, once a burst of player changes has settled. Main thread. */
        fun refreshSoon(context: Context, scope: CoroutineScope) {
            pending?.cancel()
            pending = scope.launch {
                delay(500)
                refresh(context)
            }
        }

        suspend fun refresh(context: Context) {
            runCatching { AudiobookWidget().updateAll(context) }
        }
    }
}

/** The widget's play, pause and jump buttons, for the book that's loaded in the player. */
class AudiobookWidgetAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val player = EntryPointAccessors.fromApplication(context.applicationContext, AudiobookWidget.Deps::class.java).player()
        val itemId = parameters[ItemKey]
        withContext(Dispatchers.Main) {
            val state = player.state.value
            val loaded = state.active && state.itemId == itemId && !state.loading && state.error == null
            when (parameters[ActionKey]) {
                // From a widget drawn before this update: only for the book that's loaded (opening
                // another from here would start it in the background, without the service).
                AudiobookWidget.TOGGLE -> if (loaded) player.togglePlay()
                AudiobookWidget.BACK -> if (loaded) player.jumpBack()
                AudiobookWidget.FORWARD -> if (loaded) player.jumpForward()
            }
        }
        AudiobookWidget.refresh(context)
    }

    companion object {
        val ActionKey = ActionParameters.Key<String>("action")
        val ItemKey = ActionParameters.Key<String>("itemId")
    }
}

class AudiobookWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = AudiobookWidget()
}
