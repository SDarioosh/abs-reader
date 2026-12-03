package com.absreader.update

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** Shows the update offer and its download and install progress, whenever [AppUpdater] asks for it. */
@Composable
fun UpdateDialogHost(updater: AppUpdater) {
    val visible by updater.dialogVisible.collectAsStateWithLifecycle()
    val state by updater.state.collectAsStateWithLifecycle()
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        updater.onPermissionResult()
    }
    if (!visible) return
    val update = when (val s = state) {
        is UpdateState.Available -> s.update
        is UpdateState.NeedsPermission -> s.update
        is UpdateState.Downloading -> s.update
        is UpdateState.Installing -> s.update
        is UpdateState.Failed -> s.update
        else -> null
    } ?: return

    val busy = state is UpdateState.Downloading || state is UpdateState.Installing
    AlertDialog(
        onDismissRequest = { if (!busy) updater.dismissDialog() },
        title = { Text("ABS Reader ${update.version} is available") },
        text = {
            Column {
                if (updater.isDebugBuild) {
                    Text(
                        "This is a debug build, so the update installs the release app alongside it.",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(bottom = 8.dp),
                    )
                }
                when (val s = state) {
                    is UpdateState.NeedsPermission -> Text(
                        "To install updates, Android needs you to allow ABS Reader to install apps. " +
                            "Turn on “Allow from this source”, then come back.",
                    )
                    is UpdateState.Downloading -> {
                        Text("Downloading… ${formatMb(s.read)} of ${formatMb(s.total)}")
                        LinearProgressIndicator(
                            progress = { if (s.total > 0) (s.read.toFloat() / s.total).coerceIn(0f, 1f) else 0f },
                            modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                        )
                    }
                    is UpdateState.Installing -> {
                        Text("Installing… Android may ask you to confirm. The app restarts when it's done.")
                        LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 12.dp))
                    }
                    is UpdateState.Failed -> Text(s.message, color = MaterialTheme.colorScheme.error)
                    else -> Text(
                        update.notes.ifBlank { "A new version is ready to install." },
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                    )
                }
            }
        },
        confirmButton = {
            when (state) {
                is UpdateState.NeedsPermission -> TextButton(onClick = { permissionLauncher.launch(updater.permissionIntent()) }) {
                    Text("Open settings")
                }
                is UpdateState.Downloading, is UpdateState.Installing -> Unit
                is UpdateState.Failed -> TextButton(onClick = { updater.install(update) }) { Text("Try again") }
                else -> TextButton(onClick = { updater.install(update) }) { Text("Update") }
            }
        },
        dismissButton = {
            if (!busy) {
                Row {
                    if (state is UpdateState.Available) TextButton(onClick = { updater.skip(update) }) { Text("Skip this version") }
                    TextButton(onClick = updater::dismissDialog) { Text("Later") }
                }
            }
        },
    )
}

private fun formatMb(bytes: Long) = "%.1f MB".format(bytes / 1_048_576.0)
