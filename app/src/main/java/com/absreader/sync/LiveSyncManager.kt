package com.absreader.sync

import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.absreader.data.AccountRepository
import com.absreader.data.db.AccountEntity
import com.absreader.di.ApplicationScope
import com.absreader.sync.abs.AbsMediaProgress
import com.absreader.sync.abs.AbsSocket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

/** A progress change pushed by the server that replaced our local position. */
data class RemoteProgressChange(val accountId: String, val itemId: String, val progress: Double)

/**
 * Keeps a socket open to the active account's server while the app is in the foreground, so
 * positions read on other devices arrive within seconds instead of on the next sync.
 */
@Singleton
class LiveSyncManager @Inject constructor(
    private val accounts: AccountRepository,
    private val progress: ProgressRepository,
    private val json: Json,
    @ApplicationScope private val scope: CoroutineScope,
) {
    enum class Status { Off, Connecting, Live, AuthFailed }

    private val _status = MutableStateFlow(Status.Off)
    val status: StateFlow<Status> = _status.asStateFlow()

    private val _changes = MutableSharedFlow<RemoteProgressChange>(extraBufferCapacity = 16)
    /** Changes that replaced the local position, e.g. so an open reader can offer to jump. */
    val changes: SharedFlow<RemoteProgressChange> = _changes

    private val foreground = MutableStateFlow(false)
    private var socket: AbsSocket? = null
    private var refreshedOnce = false

    @OptIn(ExperimentalCoroutinesApi::class)
    fun start() {
        scope.launch(Dispatchers.Main) {
            ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) { foreground.value = true }
                override fun onStop(owner: LifecycleOwner) { foreground.value = false }
            })
        }
        combine(foreground, accounts.activeAccount) { fg, account -> account.takeIf { fg } }
            .distinctUntilChanged { a, b -> a?.id == b?.id }
            .onEach { account -> if (account == null) disconnect() else connect(account) }
            .launchIn(scope)
    }

    private fun connect(account: AccountEntity) {
        disconnect()
        val client = accounts.client(account)
        refreshedOnce = false
        _status.value = Status.Connecting
        socket = AbsSocket(
            account.serverUrl,
            accounts.okHttp(account),
            json,
            token = { runBlocking { client.accessToken() } },
            listener = object : AbsSocket.Listener {
                override fun onAuthenticated() {
                    _status.value = Status.Live
                    refreshedOnce = false
                    // Catch up on anything missed while disconnected.
                    scope.launch { runCatching { progress.pullAll(account.id, client) } }
                }

                override fun onAuthFailed() {
                    if (refreshedOnce) {
                        _status.value = Status.AuthFailed
                        return
                    }
                    refreshedOnce = true
                    scope.launch {
                        if (client.refreshAccessToken()) socket?.reauthenticate() else _status.value = Status.AuthFailed
                    }
                }

                override fun onProgress(progress: List<AbsMediaProgress>) {
                    events.trySend(account.id to progress)
                }

                override fun onDisconnected() {
                    if (_status.value == Status.Live) _status.value = Status.Connecting
                }
            },
        ).also { it.connect() }
    }

    /**
     * Socket events are merged one batch at a time, in arrival order. A burst of `user_updated`
     * events (each carrying the whole progress list) used to start one coroutine per record.
     */
    private val events = kotlinx.coroutines.channels.Channel<Pair<String, List<AbsMediaProgress>>>(kotlinx.coroutines.channels.Channel.UNLIMITED)

    init {
        scope.launch {
            for ((accountId, batch) in events) {
                runCatching { progress.applyRemoteAll(accountId, batch) }.getOrDefault(emptyList()).forEach { remote ->
                    _changes.tryEmit(RemoteProgressChange(accountId, remote.libraryItemId, remote.ebookProgress ?: 0.0))
                }
            }
        }
    }

    private fun disconnect() {
        socket?.close()
        socket = null
        _status.value = Status.Off
    }
}
