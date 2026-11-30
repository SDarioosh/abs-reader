package com.absreader.feature.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.AccountCircle
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Logout
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.absreader.BuildConfig
import com.absreader.data.AccountRepository
import com.absreader.data.db.AccountEntity
import com.absreader.data.prefs.AppTheme
import com.absreader.data.prefs.SettingsRepository
import com.absreader.sync.ProgressSyncScheduler
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val accounts: AccountRepository,
    private val settings: SettingsRepository,
    private val sync: ProgressSyncScheduler,
) : ViewModel() {
    val account = accounts.activeAccount
    val allAccounts = accounts.accounts.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val appTheme = settings.appTheme.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AppTheme.System)
    val dynamicColor = settings.dynamicColor.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    fun syncNow() = sync.syncNow()
    fun setTheme(theme: AppTheme) = viewModelScope.launch { settings.setAppTheme(theme) }
    fun setDynamicColor(enabled: Boolean) = viewModelScope.launch { settings.setDynamicColor(enabled) }
    fun switchTo(account: AccountEntity) = viewModelScope.launch { accounts.switchTo(account.id) }

    /** Returns true if no accounts remain. */
    suspend fun logout(account: AccountEntity): Boolean {
        accounts.logout(account)
        return accounts.awaitActiveAccount() == null
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    addAccount: () -> Unit,
    onSignedOut: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val account by viewModel.account.collectAsStateWithLifecycle()
    val accounts by viewModel.allAccounts.collectAsStateWithLifecycle()
    val theme by viewModel.appTheme.collectAsStateWithLifecycle()
    val dynamic by viewModel.dynamicColor.collectAsStateWithLifecycle()
    var confirmLogout by remember { mutableStateOf(false) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()

    Scaffold(modifier = modifier, topBar = { TopAppBar(title = { Text("Settings") }) }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())) {
            SectionHeader("Audiobookshelf")
            accounts.forEach { a ->
                ListItem(
                    leadingContent = { Icon(Icons.Outlined.AccountCircle, null) },
                    headlineContent = { Text(a.username) },
                    supportingContent = { Text(listOfNotNull(a.serverUrl, a.serverVersion?.let { "v$it" }).joinToString(" · ")) },
                    trailingContent = { if (a.id == account?.id) Icon(Icons.Filled.Check, "Active account") },
                    modifier = Modifier.clickable { viewModel.switchTo(a) },
                )
            }
            ListItem(
                leadingContent = { Icon(Icons.Outlined.Add, null) },
                headlineContent = { Text("Add account") },
                modifier = Modifier.clickable(onClick = addAccount),
            )
            ListItem(
                leadingContent = { Icon(Icons.Outlined.Sync, null) },
                headlineContent = { Text("Sync progress now") },
                supportingContent = { Text("Progress also syncs automatically while you read and every 30 minutes.") },
                modifier = Modifier.clickable { viewModel.syncNow() },
            )
            account?.let {
                ListItem(
                    leadingContent = { Icon(Icons.Outlined.Logout, null) },
                    headlineContent = { Text("Sign out of ${it.username}") },
                    supportingContent = { Text("Removes this account's downloads from the device.") },
                    modifier = Modifier.clickable { confirmLogout = true },
                )
            }
            HorizontalDivider()

            SectionHeader("Appearance")
            SingleChoiceSegmentedButtonRow(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                AppTheme.entries.forEachIndexed { index, t ->
                    SegmentedButton(
                        selected = theme == t,
                        onClick = { viewModel.setTheme(t) },
                        shape = SegmentedButtonDefaults.itemShape(index, AppTheme.entries.size),
                    ) { Text(t.name) }
                }
            }
            ListItem(
                headlineContent = { Text("Dynamic color") },
                supportingContent = { Text("Use colors from your wallpaper (Android 12+).") },
                trailingContent = { Switch(checked = dynamic, onCheckedChange = viewModel::setDynamicColor) },
            )
            HorizontalDivider()

            SectionHeader("Reading trackers")
            ListItem(
                headlineContent = { Text("Hardcover and Goodreads") },
                supportingContent = { Text("Coming in a later version.") },
            )
            HorizontalDivider()

            SectionHeader("About")
            ListItem(
                headlineContent = { Text("ABS Reader ${BuildConfig.VERSION_NAME}") },
                supportingContent = { Text("Rendering by the Readium Kotlin Toolkit (BSD-3-Clause).") },
            )
        }
    }

    if (confirmLogout) {
        val current = account
        AlertDialog(
            onDismissRequest = { confirmLogout = false },
            title = { Text("Sign out?") },
            text = { Text("Downloaded books for this account will be removed. Your progress on the server is kept.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmLogout = false
                    if (current != null) scope.launch { if (viewModel.logout(current)) onSignedOut() }
                }) { Text("Sign out") }
            },
            dismissButton = { TextButton(onClick = { confirmLogout = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun SectionHeader(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp),
    )
}
