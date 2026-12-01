package com.absreader.tts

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

/** Keeps read-aloud playing in the background with a media notification and lock-screen controls. */
@AndroidEntryPoint
class TtsService : MediaSessionService() {
    @Inject lateinit var controller: TtsController

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        // Read-aloud can restart (another book, or stop then play) while the service is still
        // running; onCreate isn't called again, so follow the controller's current session.
        scope.launch {
            controller.sessionFlow.collect { session ->
                if (session != null && !isSessionAdded(session)) addSession(session)
            }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = controller.session

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiping the app away while paused ends the session; while playing, keep reading.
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
