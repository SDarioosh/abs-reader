package com.absreader.audio

import android.content.Intent
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Keeps an audiobook playing in the background with a media notification and lock-screen controls. */
@AndroidEntryPoint
class AudioPlaybackService : MediaSessionService() {
    @Inject lateinit var controller: AudioPlayerController

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        // A new book gets a new session while the service keeps running; follow the current one.
        scope.launch {
            controller.sessionFlow.collect { session ->
                if (session != null && !isSessionAdded(session)) addSession(session)
            }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = controller.session

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiping the app away while paused ends listening (the position is saved); while playing, keep going.
        if (!controller.state.value.playing) {
            controller.stop()
            stopSelf()
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
