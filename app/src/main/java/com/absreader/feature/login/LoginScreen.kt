package com.absreader.feature.login

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.absreader.data.AccountRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class LoginState(
    val loading: Boolean = false,
    val error: String? = null,
    val done: Boolean = false,
    /** Waiting for the user to decide whether to trust this certificate. */
    val certificate: com.absreader.net.CertificateInfo? = null,
    val certificateChanged: Boolean = false,
)

@HiltViewModel
class LoginViewModel @Inject constructor(private val accounts: AccountRepository) : ViewModel() {
    private val _state = MutableStateFlow(LoginState())
    val state: StateFlow<LoginState> = _state.asStateFlow()

    private var pendingPin: String? = null

    fun login(server: String, username: String, password: String, headersText: String) {
        if (server.isBlank() || username.isBlank()) {
            _state.update { it.copy(error = "Enter the server address and your username.") }
            return
        }
        val headers = com.absreader.net.HeaderParser.parse(headersText).getOrElse { e ->
            _state.update { it.copy(error = "Custom headers: ${e.message}") }
            return
        }
        _state.update { it.copy(loading = true, error = null, certificate = null) }
        viewModelScope.launch {
            try {
                accounts.login(server, username, password, pendingPin, headers)
                _state.update { it.copy(loading = false, done = true) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: com.absreader.sync.abs.AbsException.UntrustedCertificate) {
                _state.update { it.copy(loading = false, certificate = e.info, certificateChanged = e.changed) }
            } catch (e: Exception) {
                _state.update { it.copy(loading = false, error = e.message ?: "Sign-in failed.") }
            }
        }
    }

    /** The user approved the certificate shown; sign in again pinned to it. */
    fun trustCertificate(server: String, username: String, password: String, headersText: String) {
        pendingPin = _state.value.certificate?.sha256
        login(server, username, password, headersText)
    }

    fun rejectCertificate() {
        pendingPin = null
        _state.update { it.copy(certificate = null, error = "Not connected: the certificate wasn't trusted.") }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LoginScreen(
    onSignedIn: () -> Unit,
    onBack: (() -> Unit)?,
    viewModel: LoginViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    LaunchedEffect(state.done) { if (state.done) onSignedIn() }

    var server by rememberSaveable { mutableStateOf("") }
    var username by rememberSaveable { mutableStateOf("") }
    var password by rememberSaveable { mutableStateOf("") }
    var showPassword by rememberSaveable { mutableStateOf(false) }
    var showAdvanced by rememberSaveable { mutableStateOf(false) }
    var headers by rememberSaveable { mutableStateOf("") }
    val submit = { viewModel.login(server, username, password, headers) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Connect to Audiobookshelf") },
                navigationIcon = {
                    onBack?.let {
                        IconButton(onClick = it) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                "Sign in with your Audiobookshelf account. Your books and reading progress stay in sync with the server.",
                style = MaterialTheme.typography.bodyMedium,
            )
            OutlinedTextField(
                value = server,
                onValueChange = { server = it },
                label = { Text("Server address") },
                placeholder = { Text("https://abs.example.com") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = username,
                onValueChange = { username = it },
                label = { Text("Username") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = password,
                onValueChange = { password = it },
                label = { Text("Password") },
                singleLine = true,
                visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    IconButton(onClick = { showPassword = !showPassword }) {
                        Icon(
                            if (showPassword) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                            contentDescription = if (showPassword) "Hide password" else "Show password",
                        )
                    }
                },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { submit() }),
                modifier = Modifier.fillMaxWidth(),
            )
            androidx.compose.material3.TextButton(onClick = { showAdvanced = !showAdvanced }) {
                Text(if (showAdvanced) "Hide advanced options" else "Advanced options")
            }
            if (showAdvanced) {
                OutlinedTextField(
                    value = headers,
                    onValueChange = { headers = it },
                    label = { Text("Custom headers") },
                    placeholder = { Text("CF-Access-Client-Id: …\nCF-Access-Client-Secret: …") },
                    supportingText = {
                        Text("For servers behind an authenticating proxy. One “Name: value” per line. Stored encrypted.")
                    },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Button(onClick = submit, enabled = !state.loading, modifier = Modifier.fillMaxWidth()) {
                if (state.loading) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                else Text("Sign in")
            }
        }
    }

    state.certificate?.let { cert ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = viewModel::rejectCertificate,
            title = { Text(if (state.certificateChanged) "Certificate changed" else "Trust this certificate?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        if (state.certificateChanged) {
                            "The server is presenting a different certificate from the one you approved. " +
                                "This is expected after renewing it; otherwise someone may be intercepting the connection."
                        } else {
                            "Android doesn't trust this server's certificate${if (cert.selfSigned) " (it's self-signed)" else ""}. " +
                                "Only continue if this is your server and the fingerprint matches its certificate."
                        },
                    )
                    Text("Issued to: ${cert.subject}", style = MaterialTheme.typography.bodySmall)
                    Text("Issued by: ${cert.issuer}", style = MaterialTheme.typography.bodySmall)
                    Text("Valid until: ${cert.validUntil}", style = MaterialTheme.typography.bodySmall)
                    Text(
                        "SHA-256: ${com.absreader.net.formatFingerprint(cert.sha256)}",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                    )
                }
            },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = {
                    viewModel.trustCertificate(server, username, password, headers)
                }) { Text("Trust and connect") }
            },
            dismissButton = { androidx.compose.material3.TextButton(onClick = viewModel::rejectCertificate) { Text("Cancel") } },
        )
    }
}
