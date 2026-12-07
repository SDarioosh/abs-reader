package com.absreader.trackers.hardcover

import com.absreader.di.AppModule
import com.absreader.trackers.OAuthTokens
import com.absreader.trackers.PushResult
import com.absreader.trackers.ReadingStatus
import com.absreader.trackers.Tracker
import com.absreader.trackers.TrackerBook
import com.absreader.trackers.TrackerCredentials
import com.absreader.trackers.TrackerException
import com.absreader.trackers.TrackerId
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.time.LocalDate
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToInt

/** Hardcover status ids. */
internal object HardcoverStatus {
    const val WANT_TO_READ = 1
    const val CURRENTLY_READING = 2
    const val READ = 3

    fun of(status: ReadingStatus) = when (status) {
        ReadingStatus.WantToRead -> WANT_TO_READ
        ReadingStatus.Reading -> CURRENTLY_READING
        ReadingStatus.Read -> READ
    }
}

@Singleton
class HardcoverTracker @Inject constructor(
    private val http: HttpClient,
    private val json: Json,
    private val auth: HardcoverAuth,
    private val credentials: TrackerCredentials,
) : Tracker {
    override val id = TrackerId.Hardcover
    /** A personal API token works in every build; OAuth sign-in also needs a client id. */
    override val available: Boolean get() = true
    val oauthAvailable: Boolean get() = auth.available

    override suspend fun isConnected() = credentials.hardcover() != null

    override suspend fun accountName() = credentials.hardcover()?.username?.let { "@$it" }

    /** Finishes OAuth and records who signed in. */
    suspend fun completeSignIn(redirect: android.net.Uri) {
        val tokens = auth.completeSignIn(redirect)
        credentials.setHardcover(tokens)
        // Best effort: if this fails, push() looks the user up later.
        runCatching { userId() }
    }

    /**
     * Connects with a personal API token from Hardcover's settings, checking it by looking up who
     * it belongs to. Nothing stays saved if Hardcover doesn't accept it.
     */
    suspend fun connectWithToken(raw: String) {
        val token = HardcoverAuth.cleanApiToken(raw)
        if (token.isEmpty()) throw TrackerException.Failed("Paste your Hardcover API token.")
        // Check the token before saving it, so a rejected or interrupted check leaves nothing behind
        // (and doesn't replace a connection that works).
        val me = try {
            graphql(ME_QUERY, token = token).obj("me").let { (it as? JsonArray)?.firstOrNull() as? JsonObject ?: it as? JsonObject }
        } catch (e: TrackerException.NotConnected) {
            null
        } catch (e: TrackerException.Failed) {
            null
        }
        val userId = me?.int("id")
            ?: throw TrackerException.Failed("Hardcover didn't accept that token. Copy it again from your Hardcover account settings.")
        credentials.setHardcover(
            OAuthTokens(token, refreshToken = null, expiresAt = Long.MAX_VALUE, userId = userId, username = me.str("username"), apiToken = true),
        )
    }

    override suspend fun disconnect() = auth.signOut()

    override suspend fun search(query: String): List<TrackerBook> {
        val data = graphql(
            """query Search(${'$'}q: String!) { search(query: ${'$'}q, query_type: "Book", per_page: 10) { results } }""",
            buildJsonObject { put("q", query) },
        )
        return HardcoverParsing.searchResults((data.obj("search") as? JsonObject)?.obj("results"))
    }

    override suspend fun findByIsbn(isbn: String): TrackerBook? {
        val clean = isbn.filter { it.isDigit() || it == 'X' || it == 'x' }.uppercase()
        if (clean.length != 10 && clean.length != 13) return null
        val data = graphql(
            """
            query ByIsbn(${'$'}isbn: String!) {
              editions(where: {_or: [{isbn_13: {_eq: ${'$'}isbn}}, {isbn_10: {_eq: ${'$'}isbn}}]}, limit: 1) {
                id pages book_id title
                book { title pages release_year cached_contributors image { url } }
              }
            }
            """.trimIndent(),
            buildJsonObject { put("isbn", clean) },
        )
        return HardcoverParsing.edition((data.obj("editions") as? JsonArray)?.firstOrNull() as? JsonObject)
    }

    override suspend fun push(book: TrackerBook, status: ReadingStatus, progress: Double, previous: PushResult): PushResult {
        val bookId = book.remoteId.toIntOrNull() ?: throw TrackerException.Failed("Invalid Hardcover book id.")
        val userId = userId()
        val wanted = HardcoverStatus.of(status)
        val editionId = book.editionId?.toIntOrNull()

        var entry = findUserBook(userId, bookId)
        // Whether the book was being read before this push: on Hardcover, or here (this app pushed it
        // unfinished before). A book whose first push is already Read was finished at some unknown time.
        val wasReading = entry?.statusId == HardcoverStatus.CURRENTLY_READING || entry?.readId != null ||
            (previous.status != null && previous.status != ReadingStatus.Read)
        // Peeking at a book already marked Read shouldn't start a re-read on Hardcover.
        if (entry?.statusId == HardcoverStatus.READ && status == ReadingStatus.Reading && progress < 0.02) {
            return PushResult(userBookId = entry.id.toString(), readId = previous.readId)
        }
        if (entry == null) {
            val created = graphql(
                """mutation Add(${'$'}o: UserBookCreateInput!) { insert_user_book(object: ${'$'}o) { id error } }""",
                buildJsonObject {
                    put("o", buildJsonObject {
                        put("book_id", bookId)
                        put("status_id", wanted)
                        editionId?.let { put("edition_id", it) }
                    })
                },
            ).mutationResult("insert_user_book")
            created.int("id") ?: throw TrackerException.Failed("Hardcover didn't add the book.")
            entry = findUserBook(userId, bookId) ?: throw TrackerException.Failed("Hardcover didn't add the book.")
        } else if (entry.statusId != wanted) {
            // Moving a Read book back to Currently Reading starts a re-read on Hardcover.
            val entryId = entry.id
            graphql(
                """mutation Status(${'$'}id: Int!, ${'$'}s: Int!) { update_user_book(id: ${'$'}id, object: {status_id: ${'$'}s}) { id error } }""",
                buildJsonObject { put("id", entryId); put("s", wanted) },
            ).mutationResult("update_user_book")
            entry = findUserBook(userId, bookId) ?: entry
        }
        val current = entry
        if (status == ReadingStatus.Read) {
            finishRead(current, wasReading, editionId, current.readPages ?: book.pages)
            return PushResult(userBookId = current.id.toString(), readId = null)
        }

        var readId = current.readId
        if (status == ReadingStatus.Reading) {
            val pages = current.readPages ?: book.pages
            // A one-page "edition" (a placeholder) has no page between first and last to report.
            if (pages != null && pages >= 2) {
                // Reaching the last page would make Hardcover finish the read; leave that to the Read status.
                val page = (progress * pages).roundToInt().coerceIn(1, pages - 1)
                readId = if (readId != null) {
                    graphql(
                        """mutation P(${'$'}id: Int!, ${'$'}o: DatesReadInput!) { update_user_book_read(id: ${'$'}id, object: ${'$'}o) { id error } }""",
                        buildJsonObject {
                            put("id", readId)
                            put("o", buildJsonObject { put("progress_pages", page); editionId?.let { put("edition_id", it) } })
                        },
                    ).mutationResult("update_user_book_read").int("id") ?: readId
                } else {
                    graphql(
                        """mutation R(${'$'}ub: Int!, ${'$'}o: DatesReadInput!) { insert_user_book_read(user_book_id: ${'$'}ub, user_book_read: ${'$'}o) { id error } }""",
                        buildJsonObject {
                            put("ub", current.id)
                            put("o", buildJsonObject {
                                put("started_at", LocalDate.now().toString())
                                put("progress_pages", page)
                                editionId?.let { put("edition_id", it) }
                            })
                        },
                    ).mutationResult("insert_user_book_read").int("id")
                }
            }
        }
        return PushResult(userBookId = current.id.toString(), readId = readId?.toString())
    }

    /**
     * Gives the open read a finish date, so Hardcover's history and yearly stats count it, keeping
     * its start date. Without an open read, a book that was being read gets a read finished today,
     * unless Hardcover closed one itself today when the status changed. A book that wasn't being read
     * (marked finished long ago, then matched) only gets the status: its dates aren't known.
     */
    private suspend fun finishRead(current: UserBook, wasReading: Boolean, editionId: Int?, pages: Int?) {
        val today = LocalDate.now()
        if (current.readId != null) {
            graphql(
                UPDATE_READ,
                buildJsonObject {
                    put("id", current.readId)
                    put("o", HardcoverParsing.finishedReadInput(today.toString(), current.readStartedAt, editionId, pages))
                },
            ).mutationResult("update_user_book_read")
            return
        }
        if (!wasReading) return
        val closedToday = graphql(READ_FINISHED_ON, buildJsonObject { put("ub", current.id); put("d", today.toString()) })
            .obj("user_book_reads") as? JsonArray
        if (!closedToday.isNullOrEmpty()) return
        graphql(
            INSERT_READ,
            buildJsonObject {
                put("ub", current.id)
                put("o", HardcoverParsing.finishedReadInput(today.toString(), null, editionId, pages))
            },
        ).mutationResult("insert_user_book_read")
    }

    /**
     * The signed-in user's id. Sign-in stores it, but if that lookup failed (network) the tokens
     * were saved without it and every push failed with "Connect Hardcover"; look it up now instead.
     */
    internal suspend fun userId(): Int {
        val tokens = credentials.hardcover() ?: throw TrackerException.NotConnected(id)
        tokens.userId?.let { return it }
        val me = graphql(ME_QUERY).obj("me").let { (it as? JsonArray)?.firstOrNull() as? JsonObject ?: it as? JsonObject }
        val userId = me?.int("id") ?: throw TrackerException.Failed("Hardcover didn't say who is signed in.")
        credentials.hardcover()?.let { credentials.setHardcover(it.copy(userId = userId, username = me.str("username"))) }
        return userId
    }

    /** [readId] is the open (unfinished) read, if any. */
    private data class UserBook(val id: Int, val statusId: Int?, val readId: Int?, val readPages: Int?, val readStartedAt: LocalDate? = null)

    private suspend fun findUserBook(userId: Int, bookId: Int): UserBook? {
        val data = graphql(
            """
            query Mine(${'$'}u: Int!, ${'$'}b: Int!) {
              user_books(where: {user_id: {_eq: ${'$'}u}, book_id: {_eq: ${'$'}b}}, limit: 1) {
                id status_id
                user_book_reads(where: {finished_at: {_is_null: true}}, order_by: {id: desc}, limit: 1) {
                  id progress_pages started_at edition { pages }
                }
              }
            }
            """.trimIndent(),
            buildJsonObject { put("u", userId); put("b", bookId) },
        )
        val row = (data.obj("user_books") as? JsonArray)?.firstOrNull() as? JsonObject ?: return null
        val read = (row.obj("user_book_reads") as? JsonArray)?.firstOrNull() as? JsonObject
        return UserBook(
            id = row.int("id") ?: return null,
            statusId = row.int("status_id"),
            readId = read?.int("id"),
            readPages = read?.obj("edition")?.let { it as? JsonObject }?.int("pages"),
            readStartedAt = read?.str("started_at")?.let(HardcoverParsing::parseDate),
        )
    }

    /**
     * Runs a GraphQL request, refreshing the token once on 401. Returns `data`. With [token], uses
     * that token instead of the stored one and never refreshes or clears anything.
     */
    internal suspend fun graphql(query: String, variables: JsonObject = JsonObject(emptyMap()), token: String? = null): JsonObject {
        var current = token ?: auth.accessToken()
        repeat(2) { attempt ->
            val response = try {
                http.post(GRAPHQL) {
                    header(HttpHeaders.Authorization, "Bearer $current")
                    header(HttpHeaders.UserAgent, "${AppModule.USER_AGENT} hardcover-sync")
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(JsonObject.serializer(), buildJsonObject { put("query", query); put("variables", variables) }))
                }
            } catch (e: java.io.IOException) {
                throw TrackerException.Network(id, e)
            }
            when (response.status) {
                HttpStatusCode.Unauthorized -> if (attempt == 0 && token == null) {
                    current = auth.accessToken(rejected = current)
                    return@repeat
                } else {
                    throw TrackerException.NotConnected(id)
                }
                HttpStatusCode.TooManyRequests -> throw TrackerException.RateLimited(id)
                HttpStatusCode.Forbidden -> {
                    // A connection without the permission this request needs: say which.
                    val body = runCatching { json.parseToJsonElement(response.bodyAsText()).jsonObject }.getOrNull()
                    HardcoverParsing.missingScope(body)?.let { scopes ->
                        val apiToken = token != null || credentials.hardcover()?.apiToken == true
                        throw TrackerException.MissingScope(id, scopes, apiToken)
                    }
                    throw TrackerException.Failed("Hardcover refused the request. Disconnect and reconnect Hardcover in Settings.")
                }
            }
            // Outages answer with HTML error pages: retry those later instead of failing on the JSON.
            if (response.status.value >= 500) throw TrackerException.Network(id, java.io.IOException("HTTP ${response.status.value}"))
            val body = runCatching { json.parseToJsonElement(response.bodyAsText()).jsonObject }.getOrNull()
                ?: throw TrackerException.Failed("Hardcover returned an unexpected response (HTTP ${response.status.value}).")
            // Hasura reports a bad or expired token as HTTP 200 with an invalid-jwt error: handle it as a 401.
            if (HardcoverParsing.isTokenError(body)) {
                if (attempt == 0 && token == null) {
                    current = auth.accessToken(rejected = current)
                    return@repeat
                }
                throw TrackerException.NotConnected(id)
            }
            HardcoverParsing.errorMessage(body)?.let { throw TrackerException.Failed("Hardcover: $it") }
            if (response.status.value !in 200..299) throw TrackerException.Failed("Hardcover returned HTTP ${response.status.value}.")
            return body.obj("data") as? JsonObject ?: JsonObject(emptyMap())
        }
        throw TrackerException.NotConnected(id)
    }

    internal fun JsonObject.mutationResult(field: String): JsonObject {
        val result = obj(field) as? JsonObject ?: throw TrackerException.Failed("Hardcover didn't save the change.")
        result.str("error")?.let { throw TrackerException.Failed("Hardcover: $it") }
        return result
    }

    companion object {
        private const val ME_QUERY = "query { me { id username } }"
        private val READ_FINISHED_ON = """query ReadFinishedOn(${'$'}ub: Int!, ${'$'}d: date!) { user_book_reads(where: {user_book_id: {_eq: ${'$'}ub}, finished_at: {_eq: ${'$'}d}}, limit: 1) { id } }"""
        private val UPDATE_READ = """mutation FinishRead(${'$'}id: Int!, ${'$'}o: DatesReadInput!) { update_user_book_read(id: ${'$'}id, object: ${'$'}o) { id error } }"""
        private val INSERT_READ = """mutation AddRead(${'$'}ub: Int!, ${'$'}o: DatesReadInput!) { insert_user_book_read(user_book_id: ${'$'}ub, user_book_read: ${'$'}o) { id error } }"""
        const val GRAPHQL = "https://api.hardcover.app/v1/graphql"
    }
}

internal fun JsonObject.obj(key: String): JsonElement? = this[key]?.takeUnless { it is JsonNull }
internal fun JsonObject.str(key: String): String? = (obj(key) as? JsonPrimitive)?.contentOrNull
internal fun JsonObject.int(key: String): Int? = (obj(key) as? JsonPrimitive)?.let { it.intOrNull ?: it.contentOrNull?.toDoubleOrNull()?.toInt() }

/** Response parsing, kept pure for tests. */
internal object HardcoverParsing {
    /** GraphQL errors come back as `errors: [{message}]`; transport errors as `error`/`error_description`. */
    fun errorMessage(body: JsonObject): String? {
        (body.obj("errors") as? JsonArray)?.firstOrNull()?.let { e ->
            return (e as? JsonObject)?.str("message") ?: (e as? JsonPrimitive)?.contentOrNull ?: e.toString()
        }
        return body.str("error_description") ?: body.str("error")
    }

    /** The scopes a 403 `insufficient_scope` answer says are missing, or null for any other refusal. */
    fun missingScope(body: JsonObject?): String? {
        body ?: return null
        if (body.str("error") != "insufficient_scope") return null
        return body.str("scope")?.takeIf { it.isNotBlank() }
            ?: body.str("error_description")?.substringAfter("Missing scopes:", "")?.trim()?.takeIf { it.isNotBlank() }
            ?: "more permissions"
    }

    fun read(o: JsonObject): HardcoverRead? = HardcoverRead(
        id = o.int("id") ?: return null,
        startedAt = o.str("started_at")?.let(::parseDate),
        finishedAt = o.str("finished_at")?.let(::parseDate),
        progressPages = o.int("progress_pages"),
    )

    fun parseDate(value: String): LocalDate? = runCatching { LocalDate.parse(value.take(10)) }.getOrNull()

    /** A read's dates when it's finished: started today if it never had a start, at the last page. */
    fun finishedReadInput(today: String, startedAt: LocalDate?, editionId: Int?, pages: Int?): JsonObject = buildJsonObject {
        put("finished_at", today)
        put("started_at", startedAt?.toString() ?: today)
        pages?.takeIf { it > 0 }?.let { put("progress_pages", it) }
        editionId?.let { put("edition_id", it) }
    }

    /** True when the errors say the token itself was refused (Hasura answers these with HTTP 200). */
    fun isTokenError(body: JsonObject): Boolean {
        val errors = body.obj("errors") as? JsonArray ?: return false
        return errors.any { e ->
            val o = e as? JsonObject ?: return@any false
            val code = (o.obj("extensions") as? JsonObject)?.str("code")
            val message = o.str("message").orEmpty()
            code == "invalid-jwt" || code == "invalid-headers" || message.contains("JWT", ignoreCase = false)
        }
    }

    /** `search.results` is the raw Typesense response: `{ found, hits: [{ document: {...} }] }`. */
    fun searchResults(results: JsonElement?): List<TrackerBook> {
        val hits = when (results) {
            is JsonObject -> results.obj("hits") as? JsonArray
            is JsonArray -> results
            else -> null
        } ?: return emptyList()
        return hits.mapNotNull { hit ->
            val doc = ((hit as? JsonObject)?.obj("document") ?: hit) as? JsonObject ?: return@mapNotNull null
            val id = doc.str("id") ?: return@mapNotNull null
            TrackerBook(
                remoteId = id,
                title = doc.str("title") ?: return@mapNotNull null,
                author = (doc.obj("author_names") as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                    ?.take(2)?.joinToString(", ")?.ifBlank { null },
                coverUrl = (doc.obj("image") as? JsonObject)?.str("url"),
                pages = doc.int("pages"),
                year = doc.int("release_year"),
            )
        }
    }

    fun edition(edition: JsonObject?): TrackerBook? {
        edition ?: return null
        val book = edition.obj("book") as? JsonObject
        val contributors = book?.obj("cached_contributors") as? JsonArray
        val author = contributors?.mapNotNull { c ->
            val o = c as? JsonObject ?: return@mapNotNull null
            (o.obj("author") as? JsonObject)?.str("name") ?: o.str("name")
        }?.take(2)?.joinToString(", ")?.ifBlank { null }
        return TrackerBook(
            remoteId = (edition.int("book_id") ?: return null).toString(),
            title = book?.str("title") ?: edition.str("title") ?: return null,
            author = author,
            coverUrl = (book?.obj("image") as? JsonObject)?.str("url"),
            pages = edition.int("pages") ?: book?.int("pages"),
            editionId = edition.int("id")?.toString(),
            year = book?.int("release_year"),
        )
    }
}
