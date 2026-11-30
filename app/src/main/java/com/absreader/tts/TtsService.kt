package com.absreader.tts

import android.content.Intent
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/** Keeps read-aloud playing in the background with a media notification and lock-screen controls. */
@AndroidEntryPoint
class TtsService : MediaSessionService() {
    @Inject lateinit var controller: TtsController

    override fun onCreate() {
        super.onCreate()
        controller.session?.let(::addSession)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = controller.session

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiping the app away while paused ends the session; while playing, keep reading.
        if (!controller.state.value.playing) {
            controller.stop()
            stopSelf()
        }
    }
}
