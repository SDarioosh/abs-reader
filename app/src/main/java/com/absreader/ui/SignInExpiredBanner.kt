package com.absreader.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.absreader.data.AccountRepository
import com.absreader.data.db.AccountEntity
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

@HiltViewModel
class SignInStatusViewModel @Inject constructor(accounts: AccountRepository) : ViewModel() {
    /** The active account while its sign-in is expired, otherwise null. */
    val expiredAccount: StateFlow<AccountEntity?> =
        combine(accounts.activeAccount, accounts.activeSignInExpired) { account, expired -> account?.takeIf { expired } }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
}

/** Host part of a server address, for short messages. */
fun serverLabel(serverUrl: String): String = runCatching { java.net.URI(serverUrl).host }.getOrNull() ?: serverUrl

/**
 * Tells the user their sign-in expired and offers to sign the same account in again. Shows
 * nothing while the active account's sign-in works.
 */
@Composable
fun SignInExpiredBanner(
    onSignInAgain: (accountId: String) -> Unit,
    modifier: Modifier = Modifier,
    viewModel: SignInStatusViewModel = hiltViewModel(),
) {
    val account by viewModel.expiredAccount.collectAsStateWithLifecycle()
    val expired = account ?: return
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(Modifier.padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Your sign-in to ${serverLabel(expired.serverUrl)} expired.",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = { onSignInAgain(expired.id) },
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onErrorContainer),
            ) { Text("Sign in again") }
        }
    }
}
