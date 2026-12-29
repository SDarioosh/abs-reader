package com.absreader.cast

import androidx.annotation.OptIn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.media3.cast.MediaRouteButton
import androidx.media3.common.util.UnstableApi

/**
 * The Cast button: picks a Cast device, or shows the connected one and disconnects. Media3's button
 * shows itself only once the Cast framework has loaded, so it stays hidden without Play Services.
 */
@OptIn(UnstableApi::class)
@Composable
fun CastButton(modifier: Modifier = Modifier) {
    if (!PlayCastBridge.ready) return
    MediaRouteButton(modifier)
}
