package com.absreader.cast

import android.content.Context
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.cast.Cast
import androidx.media3.cast.CastParams
import androidx.media3.cast.RemoteCastPlayer
import androidx.media3.cast.SessionAvailabilityListener
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import com.google.android.gms.cast.CastMediaControlIntent
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Google Cast through Media3: one [RemoteCastPlayer] for the app's lifetime, which follows the Cast
 * session the user starts from the Cast button. Books play on Google's Default Media Receiver, which
 * every Cast device has; it plays the server's files and shows the title, author and cover.
 *
 * On a phone without Google Play Services the Cast framework fails to load: no session ever starts
 * and the Cast button stays hidden.
 */
@OptIn(UnstableApi::class)
@Singleton
class PlayCastBridge @Inject constructor(@ApplicationContext private val app: Context) : CastBridge {
    private val _device = MutableStateFlow<String?>(null)
    override val device: StateFlow<String?> = _device.asStateFlow()

    private var player: RemoteCastPlayer? = null
    private var listener: ((Boolean) -> Unit)? = null

    override fun initialize() {
        if (player != null) return
        try {
            val cast = Cast.getSingletonInstance(app)
            cast.initialize(
                CastParams.Builder()
                    .setReceiverApplicationId(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID)
                    .build()
            )
            val remote = RemoteCastPlayer.Builder(app).build()
            remote.setSessionAvailabilityListener(object : SessionAvailabilityListener {
                override fun onCastSessionAvailable() {
                    _device.value = deviceName(cast)
                    listener?.invoke(true)
                }

                override fun onCastSessionUnavailable() {
                    _device.value = null
                    listener?.invoke(false)
                }
            })
            if (remote.isCastSessionAvailable) _device.value = deviceName(cast)
            player = remote
            ready = true
        } catch (e: Exception) {
            // No Play Services, or one too old: the app works on without Cast.
            Log.w(TAG, "Cast isn't available", e)
        }
    }

    override fun setSessionListener(listener: ((available: Boolean) -> Unit)?) {
        this.listener = listener
    }

    override fun remotePlayer(): Player? = player?.takeIf { it.isCastSessionAvailable }

    private fun deviceName(cast: Cast): String =
        runCatching { cast.currentCastSession?.castDevice?.friendlyName }.getOrNull()?.takeIf { it.isNotBlank() } ?: "the Cast device"

    companion object {
        private const val TAG = "PlayCastBridge"

        /** Set once Cast has been set up; the Cast button would fail without it. */
        @Volatile
        var ready: Boolean = false
            private set
    }
}
