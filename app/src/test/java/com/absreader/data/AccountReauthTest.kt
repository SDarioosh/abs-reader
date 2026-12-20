package com.absreader.data

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.absreader.data.db.AccountEntity
import com.absreader.data.db.AppDatabase
import com.absreader.data.db.BookEntity
import com.absreader.data.db.ProgressEntity
import com.absreader.data.prefs.SettingsRepository
import com.absreader.data.secure.TokenCipher
import com.absreader.di.AppModule
import com.absreader.net.CertificateProbe
import com.absreader.sync.ServerClock
import com.absreader.sync.abs.AbsException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Headers.Companion.headersOf
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import javax.crypto.KeyGenerator

/** An expired sign-in is reported, and signing in again keeps the account and its data. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AccountReauthTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; explicitNulls = false; encodeDefaults = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val cipher = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().let { k -> TokenCipher { k } }
    private lateinit var db: AppDatabase
    private lateinit var server: MockWebServer
    private lateinit var accounts: AccountRepository
    private lateinit var accountId: String

    /** Access token the server accepts; anything else gets 401. */
    @Volatile private var validAccess = "fresh-access"
    /** User id the server signs in as. */
    @Volatile private var loginUserId = "u1"
    private val logins = mutableListOf<RecordedRequest>()

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                "/status" -> ok("""{"isInit":true,"serverVersion":"2.26.0"}""")
                "/login" -> {
                    synchronized(logins) { logins += request }
                    ok(
                        """{"user":{"id":"$loginUserId","username":"sam","accessToken":"$validAccess","refreshToken":"fresh-refresh"},""" +
                            """"userDefaultLibraryId":"server-default","serverSettings":{"version":"2.26.1"}}""",
                    )
                }
                // The old refresh token has expired on the server.
                "/auth/refresh" -> MockResponse(code = 401, body = """{"error":"Invalid refresh token"}""")
                "/api/libraries" ->
                    if (request.headers["Authorization"] == "Bearer $validAccess") ok("""{"libraries":[]}""")
                    else MockResponse(code = 401, body = "Unauthorized")
                else -> MockResponse(code = 404)
            }
        }
        server.start(java.net.InetAddress.getByName("localhost"), 0)
        val baseUrl = server.url("/").toString().trimEnd('/')
        val base = OkHttpClient()
        accounts = AccountRepository(
            db.accountDao(), db.bookDao(), SettingsRepository(context, json), cipher, AppModule.buildHttpClient(base, json), base, json,
            CertificateProbe(base), ServerClock(context), scope,
        )
        accountId = "$baseUrl|u1"
        kotlinx.coroutines.runBlocking {
            db.accountDao().upsert(
                AccountEntity(
                    id = accountId, serverUrl = baseUrl, userId = "u1", username = "sam",
                    accessTokenEnc = cipher.encrypt("old-access"), refreshTokenEnc = cipher.encrypt("old-refresh"),
                    defaultLibraryId = "lib-chosen", serverVersion = "2.26.0", createdAt = 42,
                    headersEnc = cipher.encrypt("""{"X-Proxy-Key":"secret"}"""),
                ),
            )
            db.bookDao().upsert(BookEntity(accountId, "book1", "lib1", "Dune", null, null, null, "epub", filePath = "/books/dune.epub", fileSize = 10))
            db.progressDao().upsert(ProgressEntity(accountId, "book1", null, 0.4, "cfi", false, 1, 0, dirty = true))
            accounts.switchTo(accountId)
        }
    }

    @After fun tearDown() {
        server.close()
        db.close()
        scope.cancel()
    }

    private fun ok(body: String) = MockResponse(code = 200, headers = headersOf("Content-Type", "application/json"), body = body)

    private suspend fun account(): AccountEntity = requireNotNull(db.accountDao().get(accountId))

    @Test fun `rejected refresh marks the account expired`() = runTest {
        val error = runCatching { accounts.client(account()).libraries() }.exceptionOrNull()
        assertTrue("expected Unauthorized, got $error", error is AbsException.Unauthorized)
        assertEquals(setOf(accountId), accounts.expiredAccountIds.value)
    }

    @Test fun `signing in again keeps downloads, progress and settings`() = runTest {
        runCatching { accounts.client(account()).libraries() }
        assertTrue(accountId in accounts.expiredAccountIds.value)

        accounts.reauthenticate(accountId, "sam", "pw")

        val after = account()
        assertEquals("fresh-access", cipher.decryptOrNull(after.accessTokenEnc))
        assertEquals("fresh-refresh", after.refreshTokenEnc?.let(cipher::decryptOrNull))
        assertEquals(42L, after.createdAt)
        assertEquals("lib-chosen", after.defaultLibraryId)
        assertEquals("2.26.1", after.serverVersion)
        assertEquals("""{"X-Proxy-Key":"secret"}""", after.headersEnc?.let(cipher::decryptOrNull))
        assertEquals("/books/dune.epub", db.bookDao().get(accountId, "book1")?.filePath)
        assertTrue(db.progressDao().get(accountId, "book1")?.dirty == true)
        assertFalse(accountId in accounts.expiredAccountIds.value)
        // The account's custom headers went with the sign-in.
        assertEquals("secret", synchronized(logins) { logins.single() }.headers["X-Proxy-Key"])
        // And requests work again with the new token.
        assertEquals(emptyList<Any>(), accounts.client(after).libraries())
    }

    @Test fun `signing in again as another user changes nothing`() = runTest {
        loginUserId = "someone-else"
        val error = runCatching { accounts.reauthenticate(accountId, "other", "pw") }.exceptionOrNull()
        assertTrue("expected InvalidServer, got $error", error is AbsException.InvalidServer)
        assertEquals("old-access", cipher.decryptOrNull(account().accessTokenEnc))
    }
}
