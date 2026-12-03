package com.absreader.ui.components

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.absreader.ui.theme.LocalEInk

/**
 * A spinner, or in e-ink mode a still "Loading…" (or "…" for a small one, as in a button):
 * a spinner keeps an e-ink screen redrawing, ghosting and draining the battery.
 */
@Composable
fun LoadingIndicator(modifier: Modifier = Modifier, small: Dp? = null) {
    if (LocalEInk.current) {
        Text(if (small != null) "…" else "Loading…", modifier = modifier, style = MaterialTheme.typography.bodyMedium)
    } else if (small != null) {
        CircularProgressIndicator(modifier.size(small), strokeWidth = 2.dp)
    } else {
        CircularProgressIndicator(modifier)
    }
}

/** An indeterminate progress bar, or in e-ink mode a still "Loading…" for the same reason. */
@Composable
fun IndeterminateProgressBar(modifier: Modifier = Modifier) {
    if (LocalEInk.current) {
        Text("Loading…", modifier = modifier.padding(vertical = 4.dp), style = MaterialTheme.typography.bodySmall)
    } else {
        LinearProgressIndicator(modifier)
    }
}
