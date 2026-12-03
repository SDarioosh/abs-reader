package com.absreader.tts

import android.app.Application
import android.content.Intent
import androidx.media3.session.MediaSession
import com.absreader.di.ApplicationScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.readium.navigator.media.common.MediaNavigator
import org.readium.navigator.media.tts.AndroidTtsNavigator
import org.readium.navigator.media.tts.TtsNavigator
import org.readium.navigator.media.tts.TtsNavigatorFactory
import org.readium.navigator.media.tts.android.AndroidTtsPreferences
import org.readium.r2.shared.ExperimentalReadiumApi
import org.readium.r2.shared.publication.Locator
import org.readium.r2.shared.publication.Publication
import org.readium.r2.shared.util.Url
import org.readium.r2.shared.util.getOrElse
import javax.inject.Inject
import javax.inject.Singleton

/** How the sleep timer ends playback. */
sealed interface SleepTimer {
    data object Off : SleepTimer
    data class At(val endsAtMs: Long) : SleepTimer
    data object EndOfChapter : SleepTimer
}

data class TtsState(
    val active: Boolean = false,
    val itemId: String? = null,
    val playing: Boolean = false,
    val utteranceLocator: Locator? = null,
    val speed: Double = 1.0,
    val pitch: Double = 1.0,
    val sleepTimer: SleepTimer = SleepTimer.Off,
    val error: String? = null,
    /** Whether the reader should turn pages to follow the sentence being read. */
    val follow: Boolean = true,
)

/**
 * Owns the Readium TTS navigator and its media session, so speech keeps going with the screen off
 * or the reader closed (see [TtsService]).
 */
@OptIn(ExperimentalReadiumApi::class)
@Singleton
class TtsController @Inject constructor(
    private val app: Application,
    @ApplicationScope private val scope: CoroutineScope,
) {
    private val _state = MutableStateFlow(TtsState())
    val state: StateFlow<TtsState> = _state.asStateFlow()

    /** Media3 and the TTS navigator must be driven from the main thread. */
    private val main = CoroutineScope(scope.coroutineContext + Dispatchers.Main.immediate)

    private var navigator: AndroidTtsNavigator? = null
    private val _session = MutableStateFlow<MediaSession?>(null)
    /** The current media session, for [TtsService]; a new one is created for every start. */
    val sessionFlow: StateFlow<MediaSession?> = _session.asStateFlow()
    val session: MediaSession? get() = _session.value
    private var jobs = mutableListOf<Job>()
    private var timerJob: Job? = null
    private var chapterAtTimerStart: Url? = null

    /** Called once when the current speech session ends, to release the publication it reads. */
    private var onRelease: (() -> Unit)? = null

    /**
     * Starts reading [publication] aloud. [onRelease] is called exactly once when this speech
     * session ends (stopped, finished, replaced or failed to start).
     */
    suspend fun start(
        itemId: String,
        publication: Publication,
        from: Locator?,
        speed: Double,
        pitch: Double,
        onRelease: () -> Unit = {},
    ) {
        stop()
        val factory = TtsNavigatorFactory(app, publication)
            ?: return fail("This book can't be read aloud.").also { onRelease() }
        val nav = factory.createNavigator(
            listener = object : TtsNavigator.Listener {
                override fun onStopRequested() {
                    main.launch { stop() }
                }
            },
            initialLocator = TtsStart.resolve(publication, from),
            initialPreferences = AndroidTtsPreferences(speed = speed, pitch = pitch),
        ).getOrElse {
            onRelease()
            return fail("Text-to-speech isn't available: ${it.message}")
        }

        withContext(Dispatchers.Main) {
            this@TtsController.onRelease = onRelease
            navigator = nav
            _session.value = MediaSession.Builder(app, nav.asMedia3Player()).setId("tts-$itemId-${System.nanoTime()}").build()
            _state.value = TtsState(active = true, itemId = itemId, speed = speed, pitch = pitch)
            jobs += nav.location.onEach { loc ->
                _state.update { it.copy(utteranceLocator = loc.utteranceLocator) }
                val timer = _state.value.sleepTimer
                val startChapter = chapterAtTimerStart
                if (timer == SleepTimer.EndOfChapter && startChapter != null && loc.href != startChapter) {
                    nav.pause()
                    setSleepTimer(SleepTimer.Off)
                }
            }.launchIn(main)
            jobs += nav.playback.onEach { playback ->
                val failure = playback.state as? TtsNavigator.State.Failure
                _state.update {
                    it.copy(
                        playing = playback.playWhenReady && playback.state !is MediaNavigator.State.Ended,
                        error = failure?.error?.message,
                    )
                }
                if (playback.state is MediaNavigator.State.Ended) stop()
            }.launchIn(main)
            app.startService(Intent(app, TtsService::class.java))
            nav.play()
        }
    }

    fun togglePlay() {
        val nav = navigator ?: return
        if (_state.value.playing) {
            nav.pause()
        } else {
            resumeFollowing()
            nav.play()
        }
    }

    fun pause() = navigator?.pause()

    fun next() {
        resumeFollowing()
        navigator?.skipToNextUtterance()
    }

    fun previous() {
        resumeFollowing()
        navigator?.skipToPreviousUtterance()
    }

    /** The user turned pages or jumped elsewhere: stop pulling the page back to the spoken sentence. */
    fun userNavigated() {
        if (_state.value.active) _state.update { it.copy(follow = false) }
    }

    private fun resumeFollowing() = _state.update { it.copy(follow = true) }

    fun go(locator: Locator) {
        navigator?.go(locator)
    }

    fun setSpeed(speed: Double) {
        _state.update { it.copy(speed = speed) }
        submit()
    }

    fun setPitch(pitch: Double) {
        _state.update { it.copy(pitch = pitch) }
        submit()
    }

    private fun submit() {
        val s = _state.value
        navigator?.submitPreferences(AndroidTtsPreferences(speed = s.speed, pitch = s.pitch))
    }

    fun setSleepTimer(timer: SleepTimer, now: Long = System.currentTimeMillis()) {
        timerJob?.cancel()
        chapterAtTimerStart = null
        _state.update { it.copy(sleepTimer = timer) }
        when (timer) {
            SleepTimer.Off -> Unit
            SleepTimer.EndOfChapter -> chapterAtTimerStart = navigator?.location?.value?.href
            is SleepTimer.At -> timerJob = main.launch {
                delay((timer.endsAtMs - now).coerceAtLeast(0))
                navigator?.pause()
                _state.update { it.copy(sleepTimer = SleepTimer.Off) }
            }
        }
    }

    fun stop() {
        // Media3 sessions and the TTS navigator must be released on the main thread.
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            main.launch { stop() }
            return
        }
        jobs.forEach { it.cancel() }
        jobs.clear()
        timerJob?.cancel()
        val old = _session.value
        _session.value = null
        old?.release()
        navigator?.close()
        navigator = null
        onRelease?.invoke()
        onRelease = null
        _state.value = TtsState()
        app.stopService(Intent(app, TtsService::class.java))
    }

    private fun fail(message: String) {
        _state.value = TtsState(error = message)
    }
}
