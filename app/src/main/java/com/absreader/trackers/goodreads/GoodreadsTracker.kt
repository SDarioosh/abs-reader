package com.absreader.trackers.goodreads

import android.webkit.CookieManager
import com.absreader.trackers.GoodreadsSession
import com.absreader.trackers.PushResult
import com.absreader.trackers.ReadingStatus
import com.absreader.trackers.Tracker
import com.absreader.trackers.TrackerBook
import com.absreader.trackers.TrackerCredentials
import com.absreader.trackers.TrackerException
import com.absreader.trackers.TrackerId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToInt

/**
 * Goodreads has had no public API since 2020, so this acts as the signed-in website would: it
 * uses the session cookies from [GoodreadsLoginActivity] and the same form posts the site makes.
 * It can break whenever Goodreads changes its pages; failures are reported on the book, never thrown
 * at the reader.
 */
@Singleton
class GoodreadsTracker @Inject constructor(
    private val okHttp: OkHttpClient,
    private val json: Json,
    private val credentials: TrackerCredentials,
) : Tracker {
    override val id = TrackerId.Goodreads

    override suspend fun isConnected() = credentials.goodreads() != null

    override suspend fun accountName() = credentials.goodreads()?.let { it.name ?: "Goodreads user ${it.userId}" }

    /** Checks the WebView session and remembers the user. Returns false if not signed in. */
    suspend fun verifySession(): Boolean {
        val html = get("$BASE/").use { if (it.isSuccessful) it.body.string() else return false }
        val session = GoodreadsParsing.session(html) ?: return false
        credentials.setGoodreads(session)
        return true
    }

    override suspend fun search(query: String): List<TrackerBook> {
        val url = "$BASE/book/auto_complete".toHttpUrl().newBuilder()
            .addQueryParameter("format", "json").addQueryParameter("q", query).build()
        val body = get(url.toString()).use { response ->
            if (!response.isSuccessful) throw TrackerException.Failed("Goodreads search failed (HTTP ${response.code}).")
            response.body.string()
        }
        return GoodreadsParsing.autocomplete(json, body)
    }

    override suspend fun findByIsbn(isbn: String): TrackerBook? = search(isbn.filter { it.isLetterOrDigit() }).firstOrNull()

    override suspend fun push(book: TrackerBook, status: ReadingStatus, progress: Double, previous: PushResult): PushResult {
        val token = csrfToken(book.remoteId)
        val shelf = when (status) {
            ReadingStatus.WantToRead -> "to-read"
            ReadingStatus.Reading -> "currently-reading"
            ReadingStatus.Read -> "read"
        }
        post(
            "$BASE/shelf/add_to_shelf",
            FormBody.Builder().add("book_id", book.remoteId).add("name", shelf).add("authenticity_token", token).build(),
            token,
        )
        if (status == ReadingStatus.Reading) {
            val percent = (progress * 100).roundToInt().coerceIn(1, 99)
            post(
                "$BASE/user_status",
                FormBody.Builder()
                    .add("user_status[book_id]", book.remoteId)
                    .add("user_status[percent]", percent.toString())
                    .add("user_status[body]", "")
                    .add("authenticity_token", token)
                    .build(),
                token,
            )
        }
        return previous
    }

    override suspend fun disconnect() {
        credentials.setGoodreads(null)
        withContext(Dispatchers.Main) {
            val cookies = CookieManager.getInstance()
            // Expire every Goodreads cookie by name.
            for (domain in COOKIE_DOMAINS) {
                cookies.getCookie(domain)?.split(';')?.map { it.substringBefore('=').trim() }?.forEach { name ->
                    cookies.setCookie(domain, "$name=; Max-Age=0; Path=/")
                }
            }
            cookies.flush()
        }
    }

    private suspend fun csrfToken(bookId: String): String {
        val html = get("$BASE/book/show/$bookId").use { response ->
            if (!response.isSuccessful) throw TrackerException.Failed("Goodreads book page failed (HTTP ${response.code}).")
            response.body.string()
        }
        if (GoodreadsParsing.session(html) == null) {
            credentials.setGoodreads(null)
            throw TrackerException.NotConnected(id)
        }
        return GoodreadsParsing.csrf(html) ?: throw TrackerException.Failed("Goodreads changed its pages; couldn't update.")
    }

    private suspend fun post(url: String, body: FormBody, token: String) {
        val request = Request.Builder().url(url).post(body)
            .header("X-CSRF-Token", token)
            .header("X-Requested-With", "XMLHttpRequest")
        execute(request).use { response ->
            when {
                response.code == 401 || response.request.url.encodedPath.contains("sign_in") -> {
                    credentials.setGoodreads(null)
                    throw TrackerException.NotConnected(id)
                }
                response.code == 429 -> throw TrackerException.RateLimited(id)
                !response.isSuccessful -> throw TrackerException.Failed("Goodreads didn't accept the update (HTTP ${response.code}).")
            }
        }
    }

    private suspend fun get(url: String): Response = execute(Request.Builder().url(url).get())

    private suspend fun execute(builder: Request.Builder): Response = withContext(Dispatchers.IO) {
        val url = builder.build().url.toString()
        val cookie = withContext(Dispatchers.Main) { CookieManager.getInstance().getCookie(url) }
        try {
            okHttp.newCall(
                builder.header("User-Agent", USER_AGENT)
                    .apply { if (cookie != null) header("Cookie", cookie) }
                    .build(),
            ).execute()
        } catch (e: java.io.IOException) {
            throw TrackerException.Network(id, e)
        }
    }

    companion object {
        const val BASE = "https://www.goodreads.com"
        const val SIGN_IN = "$BASE/user/sign_in"
        private val COOKIE_DOMAINS = listOf("https://www.goodreads.com", "https://goodreads.com")
        /** Goodreads serves its full site (and the forms we post) to browser user agents. */
        const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36"
    }
}

/** HTML/JSON parsing, kept pure for tests. */
internal object GoodreadsParsing {
    private val csrf = Regex("""<meta\s+name="csrf-token"\s+content="([^"]+)"""")
    private val csrfAlt = Regex("""<meta\s+content="([^"]+)"\s+name="csrf-token"""")
    private val userLink = Regex("""/user/show/(\d+)(?:-[^"'?/]*)?""")
    private val signedOutMarker = Regex("""/user/sign_in|/ap/signin""")

    fun csrf(html: String): String? = (csrf.find(html) ?: csrfAlt.find(html))?.groupValues?.get(1)

    /** The signed-in user's id, from their profile link. Null when the page is for a signed-out visitor. */
    fun session(html: String): GoodreadsSession? {
        val id = userLink.find(html)?.groupValues?.get(1) ?: return null
        if (signedOutMarker.containsMatchIn(html) && !html.contains("signOut") && !html.contains("sign_out")) return null
        return GoodreadsSession(userId = id)
    }

    fun autocomplete(json: Json, body: String): List<TrackerBook> {
        val array = runCatching { json.parseToJsonElement(body) as? JsonArray }.getOrNull() ?: return emptyList()
        return array.mapNotNull { e ->
            val o = e as? JsonObject ?: return@mapNotNull null
            val id = o.anyString("bookId") ?: return@mapNotNull null
            TrackerBook(
                remoteId = id,
                title = o.anyString("bookTitleBare") ?: o.anyString("title") ?: return@mapNotNull null,
                author = (o["author"] as? JsonObject)?.anyString("name"),
                coverUrl = o.anyString("imageUrl"),
                pages = o.anyString("numPages")?.toIntOrNull(),
            )
        }
    }

    private fun JsonObject.anyString(key: String): String? =
        (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.content?.takeIf { it.isNotBlank() && it != "null" }
}
