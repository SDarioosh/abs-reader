package com.absreader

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

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            val signedIn by viewModel.signedIn.collectAsStateWithLifecycle()
            val theme by viewModel.appTheme.collectAsStateWithLifecycle()
            val dynamic by viewModel.dynamicColor.collectAsStateWithLifecycle()
            val eink by viewModel.einkMode.collectAsStateWithLifecycle()
            AbsReaderTheme(theme, dynamic, eink) {
                signedIn?.let { AppNavHost(startSignedIn = it) }
                com.absreader.update.UpdateDialogHost(viewModel.updater)
            }
        }
    }
}
