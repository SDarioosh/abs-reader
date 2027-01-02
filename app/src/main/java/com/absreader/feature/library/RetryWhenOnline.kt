package com.absreader.feature.library

import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext

/**
 * Calls [onOnline] when a connection comes up while this is shown. The network that was already there
 * doesn't count: the server failed over that one, so trying again at once would only repeat it.
 */
@Composable
internal fun RetryWhenOnline(onOnline: () -> Unit) {
    val context = LocalContext.current
    val retry by rememberUpdatedState(onOnline)
    DisposableEffect(context) {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        var failedOver = connectivity?.activeNetwork
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (network == failedOver) return
                failedOver = network
                retry()
            }

            override fun onLost(network: Network) {
                failedOver = null
            }
        }
        val watching = runCatching { connectivity?.registerDefaultNetworkCallback(callback, Handler(Looper.getMainLooper())) }.isSuccess
        onDispose { if (watching) connectivity?.unregisterNetworkCallback(callback) }
    }
}
