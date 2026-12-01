package com.absreader.data

import com.absreader.data.db.AccountDao
import com.absreader.data.db.AccountEntity
import com.absreader.data.db.BookDao
import com.absreader.data.prefs.SettingsRepository
import com.absreader.data.secure.TokenCipher
import com.absreader.di.AppModule
import com.absreader.di.ApplicationScope
import com.absreader.net.CertificateProbe
import com.absreader.net.ServerConnection
import com.absreader.net.forServer
import com.absreader.net.isTlsFailure
import com.absreader.sync.abs.AbsException
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import com.absreader.sync.abs.AbsClient
import com.absreader.sync.abs.AbsLoginResponse
import com.absreader.sync.abs.AbsTokenStore
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/** Auth details for image loading, which needs them synchronously. */
data class ServerAuth(val serverUrl: String, val accessToken: String)

@OptIn(ExperimentalCoroutinesApi::class)
@Singleton
class AccountRepository @Inject constructor(
    private val accountDao: AccountDao,
    private val bookDao: BookDao,
    private val settings: SettingsRepository,
    private val cipher: TokenCipher,
    private val http: HttpClient,
    private val baseOkHttp: OkHttpClient,
    private val json: Json,
    private val probe: CertificateProbe,
    private val serverClock: com.absreader.sync.ServerClock,
    @ApplicationScope scope: CoroutineScope,
) {
    private val clients = ConcurrentHashMap<String, AbsClient>()
    private val okHttps = ConcurrentHashMap<String, OkHttpClient>()

    val accounts: Flow<List<AccountEntity>> = accountDao.observeAll()

    val activeAccount: StateFlow<AccountEntity?> = settings.activeAccountId
        .flatMapLatest { id -> if (id == null) flowOf(null) else accountDao.observe(id) }
        .stateIn(scope, SharingStarted.Eagerly, null)

    @Volatile
    var currentAuth: ServerAuth? = null
        private set

    init {
        activeAccount.onEach { account ->
            // A token that can't be decrypted (Keystore key lost) means "signed out", not a crash.
            currentAuth = account?.let { a -> cipher.decryptOrNull(a.accessTokenEnc)?.let { ServerAuth(a.serverUrl, it) } }
        }.launchIn(scope)
    }

    /** Resolves the persisted active account (waits for DataStore instead of reading the initial null). */
    suspend fun awaitActiveAccount(): AccountEntity? {
        val id = settings.activeAccountId.first() ?: return null
        return accountDao.get(id)
    }

    /**
     * Signs in. Throws [AbsException.UntrustedCertificate] when the server uses a certificate Android
     * doesn't trust; call again with its fingerprint as [trustedCertSha256] once the user approves.
     */
    suspend fun login(
        serverInput: String,
        username: String,
        password: String,
        trustedCertSha256: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): AccountEntity {
        val baseUrl = AbsClient.normalizeServerUrl(serverInput)
        val connection = ServerConnection(baseUrl, trustedCertSha256, headers)
        val http = AppModule.buildHttpClient(baseOkHttp.forServer(connection), json)
        val status = try {
            AbsClient.status(http, baseUrl)
        } catch (e: AbsException.Network) {
            if (!e.isTlsFailure()) throw e
            val info = probe.fetch(baseUrl) ?: throw e
            throw AbsException.UntrustedCertificate(info, changed = trustedCertSha256 != null && trustedCertSha256 != info.sha256)
        }
        val response: AbsLoginResponse = AbsClient.login(http, baseUrl, username.trim(), password)
        val user = response.user
        val access = user.accessToken ?: user.token
            ?: error("The server didn't return a token.")
        val account = AccountEntity(
            id = "$baseUrl|${user.id}",
            serverUrl = baseUrl,
            userId = user.id,
            username = user.username,
            accessTokenEnc = cipher.encrypt(access),
            refreshTokenEnc = user.refreshToken?.let(cipher::encrypt),
            defaultLibraryId = response.userDefaultLibraryId,
            serverVersion = response.serverSettings?.version ?: status.serverVersion,
            createdAt = System.currentTimeMillis(),
            trustedCertSha256 = trustedCertSha256,
            headersEnc = headers.takeIf { it.isNotEmpty() }?.let { cipher.encrypt(json.encodeToString(it)) },
        )
        accountDao.upsert(account)
        invalidate(account.id)
        settings.setActiveAccount(account.id)
        return account
    }

    suspend fun switchTo(accountId: String) = settings.setActiveAccount(accountId)

    /** Removes the account, its downloads and its local progress. */
    suspend fun logout(account: AccountEntity) {
        bookDao.downloadedPaths(account.id).forEach { File(it).delete() }
        accountDao.deleteAccountAndData(account.id)
        invalidate(account.id)
        val next = accountDao.observeAll().first().firstOrNull()
        settings.setActiveAccount(next?.id)
    }

    fun connection(account: AccountEntity) = ServerConnection(
        account.serverUrl,
        account.trustedCertSha256,
        account.headersEnc?.let { cipher.decryptOrNull(it)?.let { plain -> runCatching { json.decodeFromString<Map<String, String>>(plain) }.getOrNull() } }
            .orEmpty(),
    )

    /** OkHttp client for this account's server (pinned certificate, extra headers). */
    fun okHttp(account: AccountEntity): OkHttpClient = okHttps.getOrPut(account.id) { baseOkHttp.forServer(connection(account)) }

    /** OkHttp client for the active account, used for cover images. */
    fun activeOkHttp(): OkHttpClient = activeAccount.value?.let(::okHttp) ?: baseOkHttp

    fun client(account: AccountEntity): AbsClient = clients.getOrPut(account.id) {
        val okHttp = okHttp(account)
        val accountHttp = if (okHttp === baseOkHttp) http else AppModule.buildHttpClient(okHttp, json)
        AbsClient(account.serverUrl, accountHttp, DbTokenStore(account.id)) { date, localMs ->
            serverClock.recordDateHeader(account.serverUrl, date, localMs)
        }
    }

    suspend fun updateHeaders(account: AccountEntity, headers: Map<String, String>) {
        accountDao.updateHeaders(account.id, headers.takeIf { it.isNotEmpty() }?.let { cipher.encrypt(json.encodeToString(it)) })
        invalidate(account.id)
    }

    private fun invalidate(accountId: String) {
        clients.remove(accountId)
        okHttps.remove(accountId)
    }

    suspend fun activeClient(): Pair<AccountEntity, AbsClient>? =
        awaitActiveAccount()?.let { it to client(it) }

    private inner class DbTokenStore(private val accountId: String) : AbsTokenStore {
        // Undecryptable tokens read as missing, so requests fail with "sign in again".
        override suspend fun accessToken(): String? = accountDao.get(accountId)?.accessTokenEnc?.let(cipher::decryptOrNull)
        override suspend fun refreshToken(): String? = accountDao.get(accountId)?.refreshTokenEnc?.let(cipher::decryptOrNull)
        override suspend fun updateTokens(accessToken: String, refreshToken: String?) {
            accountDao.updateTokens(accountId, cipher.encrypt(accessToken), refreshToken?.let(cipher::encrypt))
        }
    }
}
