package com.absreader.audio

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/** How listening behaves on metered networks, like the Audiobookshelf app. */
object NetworkPolicy {
    /** Session sync while playing: every 15 seconds on Wi-Fi and other unmetered networks. */
    const val SYNC_UNMETERED_MS = 15_000L

    /** Every minute on mobile data and other metered networks, to save data. */
    const val SYNC_METERED_MS = 60_000L

    fun sessionSyncIntervalMs(metered: Boolean): Long = if (metered) SYNC_METERED_MS else SYNC_UNMETERED_MS

    /**
     * Whether streaming is allowed: always on unmetered networks (and when there's no network, so
     * the player says the server can't be reached rather than blaming the setting).
     */
    fun mayStream(metered: Boolean, streamOnMobileData: Boolean): Boolean = !metered || streamOnMobileData

    /** True when the active network is metered (mobile data, a metered hotspot). False with no network. */
    fun isMetered(context: Context): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }
}
