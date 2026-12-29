package com.absreader.data.prefs

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.absreader.sync.abs.AbsSort
import com.absreader.ui.theme.EInk
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

private val Context.dataStore by preferencesDataStore("settings")

@Singleton
class SettingsRepository @Inject constructor(
    @ApplicationContext context: Context,
    private val json: Json,
) {
    private val store = context.dataStore

    val activeAccountId: Flow<String?> = store.data.map { it[ACTIVE_ACCOUNT] }.distinctUntilChanged()

    suspend fun setActiveAccount(id: String?) {
        store.edit { if (id == null) it.remove(ACTIVE_ACCOUNT) else it[ACTIVE_ACCOUNT] = id }
    }

    fun libraryId(accountId: String): Flow<String?> =
        store.data.map { it[stringPreferencesKey("library_$accountId")] }.distinctUntilChanged()

    suspend fun setLibraryId(accountId: String, libraryId: String) {
        store.edit { it[stringPreferencesKey("library_$accountId")] = libraryId }
    }

    /** The library the app opens to on launch; null means the last one browsed. */
    fun defaultLibraryId(accountId: String): Flow<String?> =
        store.data.map { it[stringPreferencesKey("default_library_$accountId")] }.distinctUntilChanged()

    suspend fun setDefaultLibraryId(accountId: String, libraryId: String?) {
        val key = stringPreferencesKey("default_library_$accountId")
        store.edit { if (libraryId == null) it.remove(key) else it[key] = libraryId }
    }

    /** Ids of the libraries whose covers are square, as last heard from the server. */
    fun squareLibraries(accountId: String): Flow<Set<String>> =
        store.data.map { it[stringSetPreferencesKey("square_libraries_$accountId")].orEmpty() }.distinctUntilChanged()

    suspend fun setSquareLibraries(accountId: String, libraryIds: Set<String>) {
        store.edit { it[stringSetPreferencesKey("square_libraries_$accountId")] = libraryIds }
    }

    val librarySort: Flow<Pair<AbsSort, Boolean>> = store.data.map { prefs ->
        val sort = prefs[LIBRARY_SORT]?.let { s -> AbsSort.entries.firstOrNull { it.name == s } } ?: AbsSort.Title
        sort to (prefs[LIBRARY_SORT_DESC] ?: false)
    }.distinctUntilChanged()

    suspend fun setLibrarySort(sort: AbsSort, descending: Boolean) {
        store.edit {
            it[LIBRARY_SORT] = sort.name
            it[LIBRARY_SORT_DESC] = descending
        }
    }

    val readerSettings: Flow<ReaderSettings> = store.data.map { it.readerSettings() }.distinctUntilChanged()

    suspend fun currentReaderSettings(): ReaderSettings = store.data.first().readerSettings()

    suspend fun updateReaderSettings(transform: (ReaderSettings) -> ReaderSettings) {
        store.edit { prefs -> prefs[READER] = json.encodeToString(transform(prefs.readerSettings())) }
    }

    val appTheme: Flow<AppTheme> = store.data.map { prefs ->
        prefs[APP_THEME]?.let { s -> AppTheme.entries.firstOrNull { it.name == s } } ?: AppTheme.System
    }.distinctUntilChanged()

    suspend fun setAppTheme(theme: AppTheme) {
        store.edit { it[APP_THEME] = theme.name }
    }

    val dynamicColor: Flow<Boolean> = store.data.map { it[DYNAMIC_COLOR] ?: true }.distinctUntilChanged()

    suspend fun setDynamicColor(enabled: Boolean) {
        store.edit { it[DYNAMIC_COLOR] = enabled }
    }

    /** E-ink mode. Until it's set, it's on for devices that look like e-ink readers. */
    val einkMode: Flow<Boolean> = store.data.map { it[EINK_MODE] ?: EInk.isEInkDevice }.distinctUntilChanged()

    suspend fun currentEInkMode(): Boolean = einkMode.first()

    suspend fun setEInkMode(enabled: Boolean) {
        store.edit { it[EINK_MODE] = enabled }
    }

    /** Whether the app looks for a new GitHub release when it starts. */
    val autoCheckUpdates: Flow<Boolean> = store.data.map { it[AUTO_CHECK_UPDATES] ?: true }.distinctUntilChanged()

    suspend fun setAutoCheckUpdates(enabled: Boolean) {
        store.edit { it[AUTO_CHECK_UPDATES] = enabled }
    }

    val lastUpdateCheck: Flow<Long> = store.data.map { it[LAST_UPDATE_CHECK] ?: 0L }

    suspend fun setLastUpdateCheck(millis: Long) {
        store.edit { it[LAST_UPDATE_CHECK] = millis }
    }

    /** A version the user chose to skip: the app doesn't offer it again on its own. */
    val skippedUpdateVersion: Flow<String?> = store.data.map { it[SKIPPED_UPDATE] }

    suspend fun setSkippedUpdateVersion(version: String) {
        store.edit { it[SKIPPED_UPDATE] = version }
    }

    /** The Sleep folder (a document tree URI) the sleep cover is written to; null when it's off. */
    val sleepCoverFolder: Flow<String?> = store.data.map { it[SLEEP_COVER_FOLDER] }.distinctUntilChanged()

    suspend fun setSleepCoverFolder(uri: String?) {
        store.edit { if (uri == null) it.remove(SLEEP_COVER_FOLDER) else it[SLEEP_COVER_FOLDER] = uri }
    }

    /** Audiobook downloads wait for Wi-Fi (an unmetered network). On until turned off. */
    val audioDownloadWifiOnly: Flow<Boolean> = store.data.map { it[AUDIO_DOWNLOAD_WIFI_ONLY] ?: true }.distinctUntilChanged()

    suspend fun setAudioDownloadWifiOnly(enabled: Boolean) {
        store.edit { it[AUDIO_DOWNLOAD_WIFI_ONLY] = enabled }
    }

    /** Audiobooks that aren't downloaded may stream on mobile data. On until turned off. */
    val streamOnMobileData: Flow<Boolean> = store.data.map { it[STREAM_ON_MOBILE_DATA] ?: true }.distinctUntilChanged()

    suspend fun setStreamOnMobileData(enabled: Boolean) {
        store.edit { it[STREAM_ON_MOBILE_DATA] = enabled }
    }

    /** The audiobook player's settings ([ListeningSettings]). */
    val listeningSettings: Flow<ListeningSettings> = store.data.map { it.listeningSettings() }.distinctUntilChanged()

    suspend fun updateListeningSettings(transform: (ListeningSettings) -> ListeningSettings) {
        store.edit { prefs -> prefs[LISTENING] = json.encodeToString(transform(prefs.listeningSettings())) }
    }

    private fun Preferences.listeningSettings(): ListeningSettings =
        this[LISTENING]?.let { runCatching { json.decodeFromString<ListeningSettings>(it) }.getOrNull() } ?: ListeningSettings()

    private fun Preferences.readerSettings(): ReaderSettings =
        this[READER]?.let { runCatching { json.decodeFromString<ReaderSettings>(it) }.getOrNull() } ?: ReaderSettings()

    private companion object {
        val ACTIVE_ACCOUNT = stringPreferencesKey("active_account")
        val LIBRARY_SORT = stringPreferencesKey("library_sort")
        val LIBRARY_SORT_DESC = booleanPreferencesKey("library_sort_desc")
        val READER = stringPreferencesKey("reader_settings")
        val APP_THEME = stringPreferencesKey("app_theme")
        val DYNAMIC_COLOR = booleanPreferencesKey("dynamic_color")
        val EINK_MODE = booleanPreferencesKey("eink_mode")
        val AUTO_CHECK_UPDATES = booleanPreferencesKey("auto_check_updates")
        val LAST_UPDATE_CHECK = longPreferencesKey("last_update_check")
        val SKIPPED_UPDATE = stringPreferencesKey("skipped_update_version")
        val SLEEP_COVER_FOLDER = stringPreferencesKey("sleep_cover_folder")
        val AUDIO_DOWNLOAD_WIFI_ONLY = booleanPreferencesKey("audio_download_wifi_only")
        val STREAM_ON_MOBILE_DATA = booleanPreferencesKey("stream_on_mobile_data")
        val LISTENING = stringPreferencesKey("listening_settings")
    }
}
