package com.absreader

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.absreader.data.AccountRepository
import com.absreader.data.prefs.AppTheme
import com.absreader.data.prefs.SettingsRepository
import com.absreader.ui.AppNavHost
import com.absreader.ui.theme.AbsReaderTheme
import com.absreader.ui.theme.EInk
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class MainViewModel @Inject constructor(
    accounts: AccountRepository,
    settings: SettingsRepository,
    val updater: com.absreader.update.AppUpdater,
) : ViewModel() {
    /** Null while loading; then whether an account exists. */
    private val _signedIn = MutableStateFlow<Boolean?>(null)
    val signedIn: StateFlow<Boolean?> = _signedIn.asStateFlow()

    val appTheme = settings.appTheme.stateIn(viewModelScope, SharingStarted.Eagerly, AppTheme.System)
    val dynamicColor = settings.dynamicColor.stateIn(viewModelScope, SharingStarted.Eagerly, true)
    val einkMode = settings.einkMode.stateIn(viewModelScope, SharingStarted.Eagerly, EInk.isEInkDevice)

    init {
        viewModelScope.launch { _signedIn.value = accounts.awaitActiveAccount() != null }
        updater.checkInBackground()
    }
}

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()

    @Inject lateinit var player: com.absreader.audio.AudioPlayerController

    /** An audiobook to open in the player, from the audiobook widget. */
    private val playerRequest = MutableStateFlow<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) handlePlayerIntent(intent)
        setContent {
            val signedIn by viewModel.signedIn.collectAsStateWithLifecycle()
            val theme by viewModel.appTheme.collectAsStateWithLifecycle()
            val dynamic by viewModel.dynamicColor.collectAsStateWithLifecycle()
            val eink by viewModel.einkMode.collectAsStateWithLifecycle()
            val openPlayer by playerRequest.collectAsStateWithLifecycle()
            AbsReaderTheme(theme, dynamic, eink) {
                signedIn?.let {
                    AppNavHost(startSignedIn = it, playerRequest = openPlayer, onPlayerRequestHandled = { playerRequest.value = null })
                }
                com.absreader.update.UpdateDialogHost(viewModel.updater)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handlePlayerIntent(intent)
    }

    private fun handlePlayerIntent(intent: Intent?) {
        // Reopened from Recents after the activity was closed, Android hands back the intent that
        // started it: the widget's play would start the book again without a tap.
        if (intent == null || intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val request = readPlayerIntent(this, intent)
        intent.removeExtra(EXTRA_PLAYER_ITEM)
        intent.removeExtra(EXTRA_TOKEN)
        request ?: return
        if (request.play) player.play(request.itemId)
        playerRequest.value = request.itemId
    }

    /** What a [playerIntent] asks for. */
    data class PlayerRequest(val itemId: String, val play: Boolean)

    companion object {
        private const val EXTRA_PLAYER_ITEM = "com.absreader.extra.PLAYER_ITEM"
        private const val EXTRA_PLAY = "com.absreader.extra.PLAY"
        private const val EXTRA_TOKEN = "com.absreader.extra.PLAYER_TOKEN"
        private const val TOKEN_PREFS = "player_links"
        private const val KEY_TOKEN = "token"

        /** Opens the app on the player for [itemId], starting it when [play]. */
        fun playerIntent(context: Context, itemId: String, play: Boolean): Intent =
            Intent(context, MainActivity::class.java)
                // Each book and button its own intent, so the widget's buttons don't share one.
                .setData(android.net.Uri.parse("absreader://player/${android.net.Uri.encode(itemId)}?play=$play"))
                .putExtra(EXTRA_PLAYER_ITEM, itemId)
                .putExtra(EXTRA_PLAY, play)
                .putExtra(EXTRA_TOKEN, token(context))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

        /**
         * The book [intent] asks to open (and maybe play), or null. This activity is exported for
         * the launcher, so any app could send these extras: only intents made by [playerIntent] in
         * this app (the widget's) carry the secret token, and others are ignored, so no other app
         * can stop the book playing, start another or open a server session.
         */
        fun readPlayerIntent(context: Context, intent: Intent): PlayerRequest? {
            val itemId = intent.getStringExtra(EXTRA_PLAYER_ITEM) ?: return null
            val given = intent.getStringExtra(EXTRA_TOKEN) ?: return null
            if (!java.security.MessageDigest.isEqual(given.toByteArray(), token(context).toByteArray())) return null
            return PlayerRequest(itemId, intent.getBooleanExtra(EXTRA_PLAY, false))
        }

        /** A random secret made once per install, kept in the app's private preferences. */
        @Synchronized
        private fun token(context: Context): String {
            val prefs = context.applicationContext.getSharedPreferences(TOKEN_PREFS, Context.MODE_PRIVATE)
            prefs.getString(KEY_TOKEN, null)?.let { return it }
            val bytes = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
            val token = bytes.joinToString("") { "%02x".format(it) }
            prefs.edit().putString(KEY_TOKEN, token).commit()
            return token
        }
    }
}
