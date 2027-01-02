package com.absreader.feature.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.AccountCircle
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Login
import androidx.compose.material.icons.outlined.Logout
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.SystemUpdate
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
import androidx.compose.ui.Alignment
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
import com.absreader.ui.components.readableWidth
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val accounts: AccountRepository,
    private val settings: SettingsRepository,
    private val sync: ProgressSyncScheduler,
    liveSync: com.absreader.sync.LiveSyncManager,
    private val trackers: com.absreader.trackers.TrackerRepository,
    private val trackerCredentials: com.absreader.trackers.TrackerCredentials,
    private val hardcoverAuth: com.absreader.trackers.hardcover.HardcoverAuth,
    private val hardcover: com.absreader.trackers.hardcover.HardcoverTracker,
    private val trackerSync: com.absreader.trackers.TrackerSyncScheduler,
    private val downloads: com.absreader.download.Downloads,
    private val progress: com.absreader.sync.ProgressRepository,
    private val audioDownloads: com.absreader.download.AudioDownloads,
    private val listening: com.absreader.audio.ListeningRepository,
    private val bookmarks: com.absreader.audio.BookmarkRepository,
    private val player: com.absreader.audio.AudioPlayerController,
    val updater: com.absreader.update.AppUpdater,
    val sleepCover: com.absreader.sleep.SleepCover,
) : ViewModel() {
    val autoCheckUpdates = settings.autoCheckUpdates.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)
    fun setAutoCheckUpdates(enabled: Boolean) = viewModelScope.launch { settings.setAutoCheckUpdates(enabled) }

    val liveStatus = liveSync.status

    val audioDownloadWifiOnly = settings.audioDownloadWifiOnly.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)
    fun setAudioDownloadWifiOnly(enabled: Boolean) = viewModelScope.launch {
        settings.setAudioDownloadWifiOnly(enabled)
        // Downloads waiting to start follow the new setting.
        audioDownloads.applyWifiOnly(enabled)
    }

    val streamOnMobileData = settings.streamOnMobileData.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)
    fun setStreamOnMobileData(enabled: Boolean) = viewModelScope.launch { settings.setStreamOnMobileData(enabled) }

    val listeningSettings = settings.listeningSettings.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), com.absreader.data.prefs.ListeningSettings())
    fun updateListening(transform: (com.absreader.data.prefs.ListeningSettings) -> com.absreader.data.prefs.ListeningSettings) =
        viewModelScope.launch { settings.updateListeningSettings(transform) }

    data class TrackerRow(val id: com.absreader.trackers.TrackerId, val available: Boolean, val connected: Boolean, val account: String?)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val trackerRows = trackerCredentials.changes.mapLatest {
        trackers.all.map { t -> TrackerRow(t.id, t.available, t.available && t.isConnected(), t.accountName()) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val autoMatch = trackerCredentials.autoMatch.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    fun setAutoMatch(enabled: Boolean) = viewModelScope.launch { trackerCredentials.setAutoMatch(enabled) }

    val askRating = trackerCredentials.askRatingOnFinish.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)
    fun setAskRating(enabled: Boolean) = viewModelScope.launch { trackerCredentials.setAskRatingOnFinish(enabled) }

    val journalMode = trackerCredentials.journalMode
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), com.absreader.trackers.hardcover.JournalMode.Off)
    fun setJournalMode(mode: com.absreader.trackers.hardcover.JournalMode) = viewModelScope.launch { trackerCredentials.setJournalMode(mode) }

    val journalPrivacy = trackerCredentials.journalPrivacy
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), com.absreader.trackers.hardcover.JournalPrivacy.Private)
    fun setJournalPrivacy(privacy: com.absreader.trackers.hardcover.JournalPrivacy) =
        viewModelScope.launch { trackerCredentials.setJournalPrivacy(privacy) }

    fun connectHardcover(context: android.content.Context) = viewModelScope.launch {
        val uri = hardcoverAuth.startSignIn()
        runCatching {
            androidx.browser.customtabs.CustomTabsIntent.Builder().build().launchUrl(context, uri)
        }.onFailure { context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, uri)) }
    }

    val hardcoverOAuthAvailable: Boolean get() = hardcover.oauthAvailable

    /** Returns an error message, or null when connected. */
    suspend fun connectHardcoverToken(token: String): String? =
        runCatching { hardcover.connectWithToken(token) }.exceptionOrNull()?.let {
            if (it is kotlinx.coroutines.CancellationException) throw it
            it.message ?: "Couldn't connect Hardcover."
        }

    fun disconnect(id: com.absreader.trackers.TrackerId) = viewModelScope.launch { trackers.disconnect(id) }

    fun syncTrackersNow() = trackerSync.schedule(delaySeconds = 0, force = true)

    fun headersText(account: AccountEntity): String =
        com.absreader.net.HeaderParser.format(accounts.connection(account).headers)

    /** Returns an error message, or null when saved. */
    suspend fun saveHeaders(account: AccountEntity, text: String): String? {
        val headers = com.absreader.net.HeaderParser.parse(text).getOrElse { return it.message }
        accounts.updateHeaders(account, headers)
        return null
    }

    val account = accounts.activeAccount
    /** Accounts that have to sign in again. */
    val expiredAccountIds = accounts.expiredAccountIds
    val allAccounts = accounts.accounts.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val appTheme = settings.appTheme.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AppTheme.System)
    val dynamicColor = settings.dynamicColor.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val defaultLibraryId = account.flatMapLatest { a -> a?.let { settings.defaultLibraryId(it.id) } ?: flowOf(null) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val _libraries = MutableStateFlow<List<com.absreader.sync.abs.AbsLibrary>?>(null)
    /** The active server's book libraries; null until loaded or when the server can't be reached. */
    val libraries = _libraries.asStateFlow()

    fun loadLibraries() = viewModelScope.launch {
        val loaded = runCatching {
            val (_, client) = accounts.activeClient() ?: return@launch
            client.libraries().filter { it.mediaType == "book" }
        }.getOrNull()
        _libraries.value = loaded
    }

    fun setDefaultLibrary(libraryId: String?) = viewModelScope.launch {
        val a = account.value ?: return@launch
        settings.setDefaultLibraryId(a.id, libraryId)
    }

    fun syncNow() = sync.syncNow()
    fun setTheme(theme: AppTheme) = viewModelScope.launch { settings.setAppTheme(theme) }
    fun setDynamicColor(enabled: Boolean) = viewModelScope.launch { settings.setDynamicColor(enabled) }
    val einkMode = settings.einkMode.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), com.absreader.ui.theme.EInk.isEInkDevice)
    fun setEInkMode(enabled: Boolean) = viewModelScope.launch { settings.setEInkMode(enabled) }
    val sleepCoverOn = sleepCover.isOn
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)
    suspend fun enableSleepCover(tree: android.net.Uri): String? = sleepCover.enable(tree)
    fun disableSleepCover() = viewModelScope.launch { sleepCover.disable() }
    fun switchTo(account: AccountEntity) = viewModelScope.launch { accounts.switchTo(account.id) }

    /** Returns true if no accounts remain. */
    suspend fun logout(account: AccountEntity): Boolean {
        // Downloads still running would write files for an account that no longer exists.
        downloads.cancelAll(account.id)
        audioDownloads.cancelAll(account.id)
        // Its downloaded audiobooks are about to be deleted. Waits for the last position, so the
        // push below sends it instead of it being saved after the account's data is gone.
        player.stopForAccount(account.id)
        // Signing out deletes local progress and bookmarks: push page turns, listening and bookmarks
        // that haven't synced yet first.
        kotlinx.coroutines.withTimeoutOrNull(5_000) {
            runCatching { progress.pushDirty() }
            runCatching { listening.pushDirty() }
            runCatching { bookmarks.pushDirty() }
        }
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
    signInAgain: (accountId: String) -> Unit = {},
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val account by viewModel.account.collectAsStateWithLifecycle()
    val expiredIds by viewModel.expiredAccountIds.collectAsStateWithLifecycle()
    val accounts by viewModel.allAccounts.collectAsStateWithLifecycle()
    val theme by viewModel.appTheme.collectAsStateWithLifecycle()
    val dynamic by viewModel.dynamicColor.collectAsStateWithLifecycle()
    val eink by viewModel.einkMode.collectAsStateWithLifecycle()
    var confirmLogout by remember { mutableStateOf(false) }
    var editHeaders by remember { mutableStateOf(false) }
    var connectHardcover by remember { mutableStateOf(false) }
    var chooseLibrary by remember { mutableStateOf(false) }
    val defaultLibraryId by viewModel.defaultLibraryId.collectAsStateWithLifecycle()
    val libraries by viewModel.libraries.collectAsStateWithLifecycle()
    androidx.compose.runtime.LaunchedEffect(account?.id) { if (account != null) viewModel.loadLibraries() }
    val trackerRows by viewModel.trackerRows.collectAsStateWithLifecycle()
    val autoMatch by viewModel.autoMatch.collectAsStateWithLifecycle()
    val liveStatus by viewModel.liveStatus.collectAsStateWithLifecycle()
    val updateState by viewModel.updater.state.collectAsStateWithLifecycle()
    val autoCheckUpdates by viewModel.autoCheckUpdates.collectAsStateWithLifecycle()
    val audioWifiOnly by viewModel.audioDownloadWifiOnly.collectAsStateWithLifecycle()
    val streamOnMobileData by viewModel.streamOnMobileData.collectAsStateWithLifecycle()
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val sleepCoverOn by viewModel.sleepCoverOn.collectAsStateWithLifecycle()
    val appContext = androidx.compose.ui.platform.LocalContext.current
    val pickSleepFolder = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val tree = result.data?.data ?: return@rememberLauncherForActivityResult
        scope.launch {
            val error = viewModel.enableSleepCover(tree)
            val message = error ?: "Done. The book you're reading shows when the device sleeps."
            android.widget.Toast.makeText(appContext, message, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    Scaffold(modifier = modifier, topBar = { TopAppBar(title = { Text("Settings") }) }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).readableWidth()) {
            SectionHeader("Audiobookshelf")
            accounts.forEach { a ->
                ListItem(
                    leadingContent = { Icon(Icons.Outlined.AccountCircle, null) },
                    headlineContent = { Text(a.username) },
                    supportingContent = {
                        Column {
                            Text(listOfNotNull(a.serverUrl, a.serverVersion?.let { "v$it" }).joinToString(" · "))
                            if (a.id in expiredIds) Text("Sign-in expired", color = MaterialTheme.colorScheme.error)
                        }
                    },
                    trailingContent = { if (a.id == account?.id) Icon(Icons.Filled.Check, "Active account") },
                    modifier = Modifier.clickable { viewModel.switchTo(a) },
                )
            }
            // Offered whenever the session may be gone, including when only live updates were refused.
            account?.takeIf { it.id in expiredIds || liveStatus == com.absreader.sync.LiveSyncManager.Status.AuthFailed }?.let { a ->
                ListItem(
                    leadingContent = { Icon(Icons.Outlined.Login, null) },
                    headlineContent = { Text("Sign in again") },
                    supportingContent = { Text("Signs ${a.username} back in. Downloads, progress and settings are kept.") },
                    modifier = Modifier.clickable { signInAgain(a.id) },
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
                supportingContent = {
                    Text(
                        when (liveStatus) {
                            com.absreader.sync.LiveSyncManager.Status.Live ->
                                "Live: changes from other devices arrive within seconds."
                            com.absreader.sync.LiveSyncManager.Status.Connecting -> "Connecting for live updates…"
                            com.absreader.sync.LiveSyncManager.Status.AuthFailed ->
                                "Live updates unavailable: sign in again. Progress still syncs every 30 minutes."
                            com.absreader.sync.LiveSyncManager.Status.Off -> "Progress syncs while you read and every 30 minutes."
                        },
                    )
                },
                modifier = Modifier.clickable { viewModel.syncNow() },
            )
            account?.let {
                ListItem(
                    headlineContent = { Text("Default library") },
                    supportingContent = {
                        Text(
                            when (val id = defaultLibraryId) {
                                null -> "The library you browsed last"
                                else -> libraries?.firstOrNull { it.id == id }?.name?.let { "Always opens $it" } ?: "A chosen library"
                            },
                        )
                    },
                    modifier = Modifier.clickable {
                        viewModel.loadLibraries()
                        chooseLibrary = true
                    },
                )
            }
            account?.let { a ->
                ListItem(
                    headlineContent = { Text("Connection settings") },
                    supportingContent = {
                        Text(
                            listOfNotNull(
                                a.trustedCertSha256?.let { "Trusted certificate ${com.absreader.net.formatFingerprint(it).take(23)}…" },
                                if (a.headersEnc != null) "Custom headers set" else "No custom headers",
                            ).joinToString(" · "),
                        )
                    },
                    modifier = Modifier.clickable { editHeaders = true },
                )
            }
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
                headlineContent = { Text("E-ink mode") },
                supportingContent = {
                    Text("For e-ink screens: black and white, no animations, and highlights drawn as shades and underlines.")
                },
                trailingContent = { Switch(checked = eink, onCheckedChange = viewModel::setEInkMode) },
            )
            ListItem(
                headlineContent = { Text("Dynamic color") },
                supportingContent = {
                    Text(if (eink) "Not used in e-ink mode." else "Use colors from your wallpaper (Android 12+).")
                },
                trailingContent = { Switch(checked = dynamic, onCheckedChange = viewModel::setDynamicColor, enabled = !eink) },
            )
            if (viewModel.sleepCover.isSupported) {
                ListItem(
                    headlineContent = { Text("Book cover on sleep screen") },
                    supportingContent = {
                        Text(
                            "Show the cover of the book you're reading when the device sleeps. " +
                                "To turn it on, pick the Sleep folder. Other images in that folder take turns with the cover.",
                        )
                    },
                    trailingContent = {
                        Switch(
                            checked = sleepCoverOn,
                            onCheckedChange = { on ->
                                if (on) pickSleepFolder.launch(viewModel.sleepCover.pickFolderIntent()) else viewModel.disableSleepCover()
                            },
                        )
                    },
                )
            }
            HorizontalDivider()

            SectionHeader("Audiobooks")
            ListItem(
                headlineContent = { Text("Download only on Wi-Fi") },
                supportingContent = { Text("Audiobook downloads wait for Wi-Fi or another unmetered network.") },
                trailingContent = { Switch(checked = audioWifiOnly, onCheckedChange = { viewModel.setAudioDownloadWifiOnly(it) }) },
            )
            ListItem(
                headlineContent = { Text("Stream on mobile data") },
                supportingContent = {
                    Text("Play audiobooks that aren't downloaded over mobile data. On mobile data the listening position is sent every minute instead of every 15 seconds.")
                },
                trailingContent = { Switch(checked = streamOnMobileData, onCheckedChange = { viewModel.setStreamOnMobileData(it) }) },
            )
            ListeningSettingsRows(viewModel)
            HorizontalDivider()

            SectionHeader("Reading trackers")
            val context = androidx.compose.ui.platform.LocalContext.current
            trackerRows.forEach { row ->
                ListItem(
                    headlineContent = { Text(row.id.displayName) },
                    supportingContent = {
                        Text(
                            when {
                                !row.available -> "Not available in this build."
                                row.connected -> "Connected as ${row.account ?: "you"}. Progress and status update as you read."
                                else -> "Update your Hardcover progress and status automatically."
                            },
                        )
                    },
                    trailingContent = {
                        if (row.available) {
                            TextButton(onClick = {
                                when {
                                    row.connected -> viewModel.disconnect(row.id)
                                    row.id == com.absreader.trackers.TrackerId.Hardcover -> connectHardcover = true
                                }
                            }) { Text(if (row.connected) "Disconnect" else "Connect") }
                        }
                    },
                )
            }
            if (trackerRows.any { it.connected }) {
                ListItem(
                    headlineContent = { Text("Match books automatically") },
                    supportingContent = { Text("Link books by ISBN, or by exact title and author. You can change a match on the book's page.") },
                    trailingContent = { Switch(checked = autoMatch, onCheckedChange = viewModel::setAutoMatch) },
                )
                ListItem(
                    headlineContent = { Text("Update trackers now") },
                    modifier = Modifier.clickable { viewModel.syncTrackersNow() },
                )
            }
            if (trackerRows.any { it.connected && it.id == com.absreader.trackers.TrackerId.Hardcover }) {
                HardcoverSettings(viewModel)
            }
            HorizontalDivider()

            SectionHeader("About")
            ListItem(
                headlineContent = { Text("ABS Reader ${BuildConfig.VERSION_NAME}") },
                supportingContent = { Text("Rendering by the Readium Kotlin Toolkit (BSD-3-Clause).") },
            )
            if (viewModel.updater.supported) {
                UpdateRows(
                    state = updateState,
                    debugBuild = viewModel.updater.isDebugBuild,
                    autoCheck = autoCheckUpdates,
                    onCheck = viewModel.updater::checkNow,
                    onShow = viewModel.updater::showDialog,
                    onAutoCheckChange = viewModel::setAutoCheckUpdates,
                )
            }
        }
    }

    if (connectHardcover) {
        val context = androidx.compose.ui.platform.LocalContext.current
        var token by remember { mutableStateOf("") }
        var error by remember { mutableStateOf<String?>(null) }
        var busy by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { if (!busy) connectHardcover = false },
            title = { Text("Connect Hardcover") },
            text = {
                Column {
                    Text(
                        "Open your Hardcover account settings, copy your API token, and paste it here. " +
                            "The token is stored encrypted on this device and sent only to Hardcover.",
                    )
                    TextButton(onClick = {
                        runCatching {
                            context.startActivity(
                                android.content.Intent(
                                    android.content.Intent.ACTION_VIEW,
                                    android.net.Uri.parse(com.absreader.trackers.hardcover.HardcoverAuth.API_TOKEN_PAGE),
                                ),
                            )
                        }
                    }) { Text("Open Hardcover settings") }
                    androidx.compose.material3.OutlinedTextField(
                        value = token,
                        onValueChange = { token = it; error = null },
                        label = { Text("API token") },
                        singleLine = true,
                        enabled = !busy,
                        isError = error != null,
                        supportingText = error?.let { e -> { Text(e) } },
                        visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                    )
                    if (viewModel.hardcoverOAuthAvailable) {
                        TextButton(enabled = !busy, onClick = {
                            connectHardcover = false
                            viewModel.connectHardcover(context)
                        }) { Text("Sign in with Hardcover instead") }
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = !busy && token.isNotBlank(), onClick = {
                    busy = true
                    scope.launch {
                        error = viewModel.connectHardcoverToken(token)
                        busy = false
                        if (error == null) connectHardcover = false
                    }
                }) { Text(if (busy) "Checking…" else "Connect") }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { connectHardcover = false }) { Text("Cancel") } },
        )
    }

    if (editHeaders) {
        account?.let { a ->
            var text by remember { mutableStateOf(viewModel.headersText(a)) }
            var error by remember { mutableStateOf<String?>(null) }
            AlertDialog(
                onDismissRequest = { editHeaders = false },
                title = { Text("Custom headers") },
                text = {
                    Column {
                        Text(
                            "Sent with every request to ${a.serverUrl}, for servers behind an authenticating proxy. " +
                                "One “Name: value” per line.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        androidx.compose.material3.OutlinedTextField(
                            value = text,
                            onValueChange = { text = it; error = null },
                            minLines = 3,
                            isError = error != null,
                            supportingText = { error?.let { Text(it) } },
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        scope.launch {
                            error = viewModel.saveHeaders(a, text)
                            if (error == null) editHeaders = false
                        }
                    }) { Text("Save") }
                },
                dismissButton = { TextButton(onClick = { editHeaders = false }) { Text("Cancel") } },
            )
        }
    }

    if (chooseLibrary) {

        DefaultLibraryDialog(

            libraries = libraries,

            selected = defaultLibraryId,

            onSelect = { id ->

                viewModel.setDefaultLibrary(id)

                chooseLibrary = false

            },

            onDismiss = { chooseLibrary = false },

        )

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
private fun UpdateRows(
    state: com.absreader.update.UpdateState,
    debugBuild: Boolean,
    autoCheck: Boolean,
    onCheck: () -> Unit,
    onShow: () -> Unit,
    onAutoCheckChange: (Boolean) -> Unit,
) {
    val pending = when (state) {
        is com.absreader.update.UpdateState.Available -> state.update
        is com.absreader.update.UpdateState.NeedsPermission -> state.update
        is com.absreader.update.UpdateState.Downloading -> state.update
        is com.absreader.update.UpdateState.Installing -> state.update
        is com.absreader.update.UpdateState.Failed -> state.update
        else -> null
    }
    ListItem(
        leadingContent = { Icon(Icons.Outlined.SystemUpdate, null) },
        headlineContent = { Text(if (pending != null) "Update to ${pending.version}" else "Check for updates") },
        supportingContent = {
            Text(
                when (state) {
                    com.absreader.update.UpdateState.Checking -> "Checking GitHub…"
                    com.absreader.update.UpdateState.UpToDate -> "You have the latest version."
                    is com.absreader.update.UpdateState.Downloading -> "Downloading…"
                    is com.absreader.update.UpdateState.Installing -> "Installing…"
                    is com.absreader.update.UpdateState.Failed -> state.message
                    else -> if (pending != null) "Tap to see what's new and install it." else "Looks for a new release on GitHub."
                } + if (debugBuild) " Debug build: an update installs the release app alongside this one." else "",
            )
        },
        modifier = Modifier.clickable { if (pending != null) onShow() else onCheck() },
    )
    if (!debugBuild) {
        ListItem(
            headlineContent = { Text("Check for updates automatically") },
            supportingContent = { Text("When the app starts, at most twice a day.") },
            trailingContent = { Switch(checked = autoCheck, onCheckedChange = onAutoCheckChange) },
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

@Composable
private fun DefaultLibraryDialog(
    libraries: List<com.absreader.sync.abs.AbsLibrary>?,
    selected: String?,
    onSelect: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Default library") },
        text = {
            Column {
                Text(
                    "The library the app opens to. You can still switch libraries from the Library tab.",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
                LibraryOption("Last used", selected == null) { onSelect(null) }
                when {
                    libraries == null -> Text(
                        "Couldn't load your libraries. Check your connection and try again.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                    else -> libraries.forEach { library ->
                        LibraryOption(library.name, library.id == selected) { onSelect(library.id) }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun LibraryOption(label: String, selected: Boolean, onClick: () -> Unit) {
    androidx.compose.foundation.layout.Row(
        Modifier
            .fillMaxWidth()
            .selectable(selected = selected, onClick = onClick, role = androidx.compose.ui.semantics.Role.RadioButton)
            .padding(vertical = 4.dp),
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
    ) {
        androidx.compose.material3.RadioButton(selected = selected, onClick = null)
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(start = 12.dp))
    }
}

@Composable
private fun HardcoverSettings(viewModel: SettingsViewModel) {
    val askRating by viewModel.askRating.collectAsStateWithLifecycle()
    val journalMode by viewModel.journalMode.collectAsStateWithLifecycle()
    val journalPrivacy by viewModel.journalPrivacy.collectAsStateWithLifecycle()
    var pickMode by remember { mutableStateOf(false) }
    var pickPrivacy by remember { mutableStateOf(false) }
    ListItem(
        headlineContent = { Text("Rate books when you finish") },
        supportingContent = { Text("At the end of a book, offer to mark it finished and rate or review it on Hardcover.") },
        trailingContent = { Switch(checked = askRating, onCheckedChange = viewModel::setAskRating) },
    )
    ListItem(
        headlineContent = { Text("Post highlights to Hardcover") },
        supportingContent = {
            Text("${journalMode.label}. Highlights and notes go to your Hardcover reading journal as quotes and notes.")
        },
        modifier = Modifier.clickable { pickMode = true },
    )
    if (journalMode != com.absreader.trackers.hardcover.JournalMode.Off) {
        ListItem(
            headlineContent = { Text("Who sees journal entries") },
            supportingContent = { Text(journalPrivacy.label) },
            modifier = Modifier.clickable { pickPrivacy = true },
        )
    }
    if (pickMode) {
        ChoiceDialog(
            title = "Post highlights to Hardcover",
            options = com.absreader.trackers.hardcover.JournalMode.entries.toList(),
            selected = journalMode,
            label = { it.label },
            onPick = { viewModel.setJournalMode(it); pickMode = false },
            onDismiss = { pickMode = false },
        )
    }
    if (pickPrivacy) {
        ChoiceDialog(
            title = "Who sees journal entries",
            options = com.absreader.trackers.hardcover.JournalPrivacy.entries.toList(),
            selected = journalPrivacy,
            label = { it.label },
            onPick = { viewModel.setJournalPrivacy(it); pickPrivacy = false },
            onDismiss = { pickPrivacy = false },
        )
    }
}

@Composable
private fun <T> ChoiceDialog(
    title: String,
    options: List<T>,
    selected: T,
    label: (T) -> String,
    onPick: (T) -> Unit,
    onDismiss: () -> Unit,
) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                options.forEach { option ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { onPick(option) }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        androidx.compose.material3.RadioButton(selected = option == selected, onClick = { onPick(option) })
                        Text(label(option))
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ListeningSettingsRows(viewModel: SettingsViewModel) {
    val listening by viewModel.listeningSettings.collectAsStateWithLifecycle()
    var pickBack by remember { mutableStateOf(false) }
    var pickForward by remember { mutableStateOf(false) }
    var pickLength by remember { mutableStateOf(false) }
    var pickStart by remember { mutableStateOf(false) }
    var pickEnd by remember { mutableStateOf(false) }
    val context = androidx.compose.ui.platform.LocalContext.current
    val clock = remember(context) { ClockFormat(android.text.format.DateFormat.is24HourFormat(context)) }

    ListItem(
        headlineContent = { Text("Jump back") },
        supportingContent = { Text("${listening.jumpBackSeconds} seconds, on the player, the notification and headphones") },
        modifier = Modifier.clickable { pickBack = true },
    )
    ListItem(
        headlineContent = { Text("Jump forward") },
        supportingContent = { Text("${listening.jumpForwardSeconds} seconds") },
        modifier = Modifier.clickable { pickForward = true },
    )
    ListItem(
        headlineContent = { Text("Rewind after a pause") },
        supportingContent = { Text("Go back a little when you press play again: 3 seconds after a short pause, up to 30 seconds after a long one.") },
        trailingContent = { Switch(checked = listening.autoRewind, onCheckedChange = { on -> viewModel.updateListening { it.copy(autoRewind = on) } }) },
    )
    ListItem(
        headlineContent = { Text("Shake to reset the sleep timer") },
        supportingContent = {
            Text("While a sleep timer runs, or within a minute of it pausing, shake the phone to start it again. An end-of-chapter timer in its last minute moves to the end of the next chapter.")
        },
        trailingContent = { Switch(checked = listening.shakeToResetSleep, onCheckedChange = { on -> viewModel.updateListening { it.copy(shakeToResetSleep = on) } }) },
    )
    ListItem(
        headlineContent = { Text("Fade out before sleeping") },
        supportingContent = { Text("The sound fades out over the last 10 seconds before the sleep timer pauses.") },
        trailingContent = { Switch(checked = listening.sleepFadeOut, onCheckedChange = { on -> viewModel.updateListening { it.copy(sleepFadeOut = on) } }) },
    )
    ListItem(
        headlineContent = { Text("Automatic sleep timer") },
        supportingContent = {
            Text(
                "Starts a ${listening.autoSleepMinutes} minute sleep timer when you play between " +
                    "${clock.format(listening.autoSleepStartMinute)} and ${clock.format(listening.autoSleepEndMinute)}. " +
                    "Turn it off in the player and it stays off until the next night.",
            )
        },
        trailingContent = { Switch(checked = listening.autoSleep, onCheckedChange = { on -> viewModel.updateListening { it.copy(autoSleep = on) } }) },
    )
    if (listening.autoSleep) {
        ListItem(
            headlineContent = { Text("Starts at") },
            supportingContent = { Text(clock.format(listening.autoSleepStartMinute)) },
            modifier = Modifier.clickable { pickStart = true },
        )
        ListItem(
            headlineContent = { Text("Ends at") },
            supportingContent = { Text(clock.format(listening.autoSleepEndMinute)) },
            modifier = Modifier.clickable { pickEnd = true },
        )
        ListItem(
            headlineContent = { Text("Timer length") },
            supportingContent = { Text("${listening.autoSleepMinutes} minutes") },
            modifier = Modifier.clickable { pickLength = true },
        )
    }

    if (pickBack) {
        ChoiceDialog(
            title = "Jump back",
            options = com.absreader.audio.JUMP_CHOICES,
            selected = listening.jumpBackSeconds,
            label = { "$it seconds" },
            onPick = { s -> viewModel.updateListening { it.copy(jumpBackSeconds = s) }; pickBack = false },
            onDismiss = { pickBack = false },
        )
    }
    if (pickForward) {
        ChoiceDialog(
            title = "Jump forward",
            options = com.absreader.audio.JUMP_CHOICES,
            selected = listening.jumpForwardSeconds,
            label = { "$it seconds" },
            onPick = { s -> viewModel.updateListening { it.copy(jumpForwardSeconds = s) }; pickForward = false },
            onDismiss = { pickForward = false },
        )
    }
    if (pickLength) {
        ChoiceDialog(
            title = "Timer length",
            options = com.absreader.audio.AUTO_SLEEP_LENGTHS,
            selected = listening.autoSleepMinutes,
            label = { "$it minutes" },
            onPick = { m -> viewModel.updateListening { it.copy(autoSleepMinutes = m) }; pickLength = false },
            onDismiss = { pickLength = false },
        )
    }
    if (pickStart) {
        TimeDialog("Automatic sleep timer starts at", listening.autoSleepStartMinute, clock.is24Hour, onDismiss = { pickStart = false }) { minute ->
            viewModel.updateListening { it.copy(autoSleepStartMinute = minute) }
            pickStart = false
        }
    }
    if (pickEnd) {
        TimeDialog("Automatic sleep timer ends at", listening.autoSleepEndMinute, clock.is24Hour, onDismiss = { pickEnd = false }) { minute ->
            viewModel.updateListening { it.copy(autoSleepEndMinute = minute) }
            pickEnd = false
        }
    }
}

/** Minutes after midnight as the phone shows times (22:00, or 10:00 PM). */
private class ClockFormat(val is24Hour: Boolean) {
    private val formatter = java.time.format.DateTimeFormatter.ofPattern(if (is24Hour) "H:mm" else "h:mm a")

    fun format(minuteOfDay: Int): String {
        val m = Math.floorMod(minuteOfDay, 24 * 60)
        return java.time.LocalTime.of(m / 60, m % 60).format(formatter)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TimeDialog(title: String, minuteOfDay: Int, is24Hour: Boolean, onDismiss: () -> Unit, onPick: (Int) -> Unit) {
    val m = Math.floorMod(minuteOfDay, 24 * 60)
    val state = androidx.compose.material3.rememberTimePickerState(initialHour = m / 60, initialMinute = m % 60, is24Hour = is24Hour)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { androidx.compose.material3.TimePicker(state = state) },
        confirmButton = { TextButton(onClick = { onPick(state.hour * 60 + state.minute) }) { Text("OK") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
