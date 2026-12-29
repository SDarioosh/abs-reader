package com.absreader.cast

import androidx.media3.common.Player
import kotlinx.coroutines.flow.StateFlow

/**
 * What the audiobook player needs from Google Cast. The play flavor implements it with Media3's
 * Cast support; the foss flavor, which has no Google libraries, with a stand-in that never casts.
 * Nothing in src/main may import Cast or Play Services classes, so the foss APK has none.
 *
 * Main thread only.
 */
interface CastBridge {
    /** The receiver's name while a Cast session is up, otherwise null. */
    val device: StateFlow<String?>

    /** Starts Cast (from Application.onCreate). Does nothing where Cast isn't available. */
    fun initialize()

    /**
     * Called synchronously whenever a Cast session becomes usable (true) or goes away (false);
     * null stops the calls.
     */
    fun setSessionListener(listener: ((available: Boolean) -> Unit)?)

    /**
     * The player that plays on the receiver while a session is up, otherwise null. It lives as long
     * as the app: callers add and remove their listeners, stop it, and never release it (releasing
     * it would end the Cast session).
     */
    fun remotePlayer(): Player?
}
