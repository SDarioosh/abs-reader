package com.absreader.trackers

import com.absreader.data.db.BookDao
import com.absreader.data.db.ProgressDao
import com.absreader.data.db.TrackerLinkDao
import com.absreader.data.db.TrackerLinkEntity
import com.absreader.trackers.hardcover.HardcoverTracker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class TrackerRepository internal constructor(
    val all: List<Tracker>,
    private val links: TrackerLinkDao,
    private val books: BookDao,
    private val progress: ProgressDao,
    private val credentials: TrackerCredentials,
    private val scheduler: TrackerSyncScheduler,
) {
    @Inject constructor(
        hardcover: HardcoverTracker,
        links: TrackerLinkDao,
        books: BookDao,
        progress: ProgressDao,
        credentials: TrackerCredentials,
        scheduler: TrackerSyncScheduler,
    ) : this(listOf(hardcover), links, books, progress, credentials, scheduler)

    /** Removes links and the stored session left over from the retired Goodreads tracker. */
    suspend fun removeRetiredTrackers() {
        links.deleteAllFor("Goodreads")
        credentials.removeGoodreads()
    }

    fun tracker(id: TrackerId): Tracker = all.first { it.id == id }

    suspend fun connected(): List<Tracker> = all.filter { it.available && it.isConnected() }

    fun observeLinks(accountId: String, itemId: String): Flow<List<TrackerLinkEntity>> = links.observe(accountId, itemId)

    /**
     * Links the book on every connected tracker where we can match it confidently. Runs on every
     * book open and download, so a search that found nothing isn't repeated for [retryMissAfterMs];
     * failed searches (offline, rate limited) aren't remembered and are retried next time.
     */
    suspend fun autoMatch(accountId: String, itemId: String, now: Long = System.currentTimeMillis()) {
        if (!credentials.autoMatch.first()) return
        val book = books.get(accountId, itemId) ?: return
        for (tracker in connected()) {
            if (links.get(accountId, itemId, tracker.id.name) != null) continue
            val missKey = "$accountId|$itemId|${tracker.id.name}"
            val lastMiss = credentials.noMatchAt(missKey)
            if (lastMiss != null && now - lastMiss < retryMissAfterMs) continue
            val match = try {
                // An ISBN match is authoritative; otherwise require title and author to agree.
                book.isbn?.takeIf { it.isNotBlank() }?.let { tracker.findByIsbn(it) }
                    ?: TrackerMatcher.best(book.title, book.author, tracker.search(listOfNotNull(book.title, book.author).joinToString(" ")))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                continue
            }
            if (match == null) {
                credentials.setNoMatch(missKey, now, now)
                continue
            }
            link(accountId, itemId, tracker.id, match, automatic = true)
        }
        scheduler.schedule()
    }

    /** How long a search that found no match is trusted before searching again. */
    var retryMissAfterMs: Long = 7L * 24 * 3600_000

    suspend fun search(tracker: TrackerId, query: String): List<TrackerBook> = tracker(tracker).search(query)

    suspend fun link(accountId: String, itemId: String, tracker: TrackerId, book: TrackerBook, automatic: Boolean = false) {
        links.upsert(
            TrackerLinkEntity(
                accountId = accountId, itemId = itemId, tracker = tracker.name,
                remoteBookId = book.remoteId, editionId = book.editionId, title = book.title,
                author = book.author, pages = book.pages, coverUrl = book.coverUrl,
                matchedAutomatically = automatic,
            )
        )
        scheduler.schedule(delaySeconds = 5)
    }

    suspend fun unlink(accountId: String, itemId: String, tracker: TrackerId) {
        links.delete(accountId, itemId, tracker.name)
        // The user removed this match on purpose: don't auto-match the book again right away.
        credentials.setNoMatch("$accountId|$itemId|${tracker.name}", System.currentTimeMillis())
    }

    suspend fun setEnabled(link: TrackerLinkEntity, enabled: Boolean) {
        links.upsert(link.copy(enabled = enabled))
        if (enabled) scheduler.schedule(delaySeconds = 5)
    }

    suspend fun disconnect(tracker: TrackerId) {
        tracker(tracker).disconnect()
        links.deleteAllFor(tracker.name)
    }

    /**
     * Pushes every enabled link whose progress moved. Returns true if something should be retried
     * later (network or rate limit).
     */
    suspend fun pushAll(force: Boolean = false): Boolean {
        var retry = false
        val connected = connected().map { it.id.name }.toSet()
        for (link in links.getEnabled()) {
            if (link.tracker !in connected) continue
            val p = progress.get(link.accountId, link.itemId) ?: continue
            val status = TrackerMatcher.statusFor(p.progress, p.isFinished) ?: continue
            if (!force && !TrackerMatcher.needsPush(status, p.progress, link.lastPushedStatus, link.lastPushedProgress)) continue
            val tracker = all.firstOrNull { it.id.name == link.tracker } ?: continue
            try {
                val result = tracker.push(
                    TrackerBook(link.remoteBookId, link.title, link.author, link.coverUrl, link.pages, link.editionId),
                    status, p.progress, PushResult(link.userBookId, link.readId),
                )
                links.upsert(
                    link.copy(
                        userBookId = result.userBookId ?: link.userBookId,
                        readId = result.readId ?: link.readId,
                        lastPushedProgress = p.progress,
                        lastPushedStatus = status.name,
                        lastSyncedAt = System.currentTimeMillis(),
                        lastError = null,
                    )
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: TrackerException.Network) {
                retry = true
            } catch (e: TrackerException.RateLimited) {
                retry = true
                links.upsert(link.copy(lastError = e.message))
            } catch (e: Exception) {
                links.upsert(link.copy(lastError = e.message ?: "Sync failed."))
            }
        }
        return retry
    }
}
