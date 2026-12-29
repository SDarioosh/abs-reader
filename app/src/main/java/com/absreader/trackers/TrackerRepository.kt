package com.absreader.trackers

import com.absreader.data.db.BookDao
import com.absreader.data.db.ListeningDao
import com.absreader.data.db.ListeningEntity
import com.absreader.data.db.ProgressEntity
import com.absreader.data.db.ProgressDao
import com.absreader.data.db.TrackerLinkDao
import com.absreader.data.db.TrackerLinkEntity
import com.absreader.data.db.AnnotationDao
import com.absreader.trackers.hardcover.HardcoverData
import com.absreader.trackers.hardcover.HardcoverService
import com.absreader.trackers.hardcover.HardcoverStatus
import com.absreader.trackers.hardcover.HardcoverTracker
import com.absreader.trackers.hardcover.JournalEntry
import com.absreader.trackers.hardcover.RatingUpdate
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.map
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
    /** Hardcover extras (ratings, journal); null in tests that only exercise progress sync. */
    private val hardcoverService: HardcoverService? = null,
    private val annotations: AnnotationDao? = null,
    /** Pause between journal posts, to stay well inside Hardcover's rate limit. */
    private val journalSpacingMs: Long = 1_100,
    /** Audiobook positions; null in tests that only exercise reading progress. */
    private val listening: ListeningDao? = null,
) {
    @Inject constructor(
        hardcover: HardcoverTracker,
        links: TrackerLinkDao,
        books: BookDao,
        progress: ProgressDao,
        credentials: TrackerCredentials,
        scheduler: TrackerSyncScheduler,
        hardcoverService: HardcoverService,
        annotations: AnnotationDao,
        listening: ListeningDao,
    ) : this(listOf(hardcover), links, books, progress, credentials, scheduler, hardcoverService, annotations, listening = listening)

    fun observeLink(accountId: String, itemId: String, tracker: TrackerId): Flow<TrackerLinkEntity?> =
        links.observe(accountId, itemId).map { list -> list.firstOrNull { it.tracker == tracker.name } }

    suspend fun link(accountId: String, itemId: String, tracker: TrackerId): TrackerLinkEntity? =
        links.get(accountId, itemId, tracker.name)

    /** The local book linked to a Hardcover book, if any. */
    suspend fun linkedItem(accountId: String, tracker: TrackerId, remoteBookId: String): TrackerLinkEntity? =
        links.findByRemote(accountId, tracker.name, remoteBookId)

    /**
     * Queues a rating and review change for the book's Hardcover entry; sent with the next sync, so
     * it works offline. A part [update] leaves as it is keeps whatever is already queued for it.
     * Returns false if the book isn't matched on Hardcover.
     */
    suspend fun rate(accountId: String, itemId: String, update: RatingUpdate): Boolean {
        val link = links.get(accountId, itemId, TrackerId.Hardcover.name) ?: return false
        val queued = link.ratingPending
        val review = update.review?.trim()
        links.upsert(
            link.copy(
                ratingPending = true,
                pendingRating = update.rating ?: link.pendingRating.takeIf { queued },
                pendingReview = review ?: link.pendingReview.takeIf { queued },
                pendingReviewSpoilers = if (review != null) update.spoilers else link.pendingReviewSpoilers && queued,
            )
        )
        scheduler.schedule(delaySeconds = 0)
        return true
    }

    /** Queues all of the book's highlights that aren't on Hardcover yet. Returns how many. */
    suspend fun postHighlightsToJournal(accountId: String, itemId: String): Int {
        val count = annotations?.markJournalPending(accountId, itemId) ?: 0
        if (count > 0) scheduler.schedule(delaySeconds = 0)
        return count
    }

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
     * later (network or rate limit). [force] sends progress that hasn't moved too; of a book both
     * read and listened to, only the kind used last, since the book has one status on the tracker.
     * With [only], just that book is forced; the others still go if they moved. A forced sync that
     * runs again after a failure passes when it was asked for as [forcedAt], so books sent since
     * then aren't sent again. A tracker that limits requests gets no more of them in this run.
     */
    suspend fun pushAll(force: Boolean = false, only: BookKey? = null, forcedAt: Long = Long.MAX_VALUE): Boolean {
        var retry = false
        val limited = mutableSetOf<String>()
        val connected = connected().map { it.id.name }.toSet()
        for (link in links.getEnabled()) {
            if (link.tracker !in connected || link.tracker in limited) continue
            val tracker = all.firstOrNull { it.id.name == link.tracker } ?: continue
            val p = progress.get(link.accountId, link.itemId)
            val l = listening?.get(link.accountId, link.itemId)
            val listenedLast = TrackerMatcher.listenedLast(p, l)
            val forceLink = force && (only == null || only == BookKey(link.accountId, link.itemId)) &&
                (link.lastError != null || (link.lastSyncedAt ?: 0) < forcedAt)
            // The kind used last goes last, so the book's status ends up as its.
            for (audio in listOf(!listenedLast, listenedLast)) {
                // Read again: the first push may have changed the link.
                val current = links.get(link.accountId, link.itemId, link.tracker) ?: break
                val forced = forceLink && audio == listenedLast
                try {
                    val again = if (audio) l != null && pushListening(tracker, current, l, forced) else p != null && pushReading(tracker, current, p, forced)
                    if (again) retry = true
                } catch (e: TrackerException.RateLimited) {
                    updateLink(link) { it.copy(lastError = e.message) }
                    limited += link.tracker
                    retry = true
                    break
                }
            }
        }
        hardcoverService?.let { service ->
            if (TrackerId.Hardcover.name in connected && TrackerId.Hardcover.name !in limited) {
                if (pushRatings(service)) retry = true
                when (pushJournal(service)) {
                    JournalRun.Retry -> retry = true
                    // A full batch isn't a failure: carry on shortly rather than after a retry's backoff.
                    JournalRun.More -> if (!retry) scheduler.scheduleFollowUp(JOURNAL_FOLLOW_UP_SECONDS)
                    JournalRun.Done -> Unit
                }
            }
        }
        return retry
    }

    /** Pushes the ebook position. Returns true if it should be retried later; throws when rate limited. */
    private suspend fun pushReading(tracker: Tracker, link: TrackerLinkEntity, p: ProgressEntity, force: Boolean): Boolean {
        val status = TrackerMatcher.statusFor(p.progress, p.isFinished) ?: return false
        if (!force && !TrackerMatcher.needsPush(status, p.progress, link.lastPushedStatus, link.lastPushedProgress)) return false
        try {
            val result = tracker.push(
                TrackerBook(link.remoteBookId, link.title, link.author, link.coverUrl, link.pages, link.editionId),
                status, p.progress,
                PushResult(link.userBookId, link.readId, link.lastPushedStatus?.let { s -> ReadingStatus.entries.firstOrNull { it.name == s } }),
            )
            updateLink(link) {
                it.copy(
                    userBookId = result.userBookId ?: it.userBookId,
                    readId = result.readId ?: it.readId,
                    lastPushedProgress = p.progress,
                    lastPushedStatus = status.name,
                    lastSyncedAt = System.currentTimeMillis(),
                    lastError = null,
                )
            }
            if (status == ReadingStatus.Read) hardcoverService?.invalidateStats()
        } catch (e: CancellationException) {
            throw e
        } catch (e: TrackerException.Network) {
            return true
        } catch (e: TrackerException.RateLimited) {
            throw e
        } catch (e: Exception) {
            updateLink(link) { it.copy(lastError = e.message ?: "Sync failed.") }
        }
        return false
    }

    /**
     * Pushes the audiobook position as time listened on the tracker's audiobook edition, as a read
     * of its own so it never overwrites the ebook's progress. A book whose tracker entry has no
     * audiobook edition isn't pushed (and is looked up again after [retryMissAfterMs]). Returns true
     * if it should be retried later; throws when rate limited.
     */
    private suspend fun pushListening(
        tracker: Tracker,
        link: TrackerLinkEntity,
        l: ListeningEntity,
        force: Boolean,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        if (l.duration <= 0 && !l.isFinished) return false
        val fraction = l.progress
        val status = TrackerMatcher.statusFor(fraction, l.isFinished) ?: return false
        if (!force && !TrackerMatcher.needsPush(status, fraction, link.audioLastPushedStatus, link.audioLastPushedProgress)) return false
        val book = TrackerBook(link.remoteBookId, link.title, link.author, link.coverUrl, link.pages, link.editionId)
        try {
            var current = link
            val lookedUp = current.audioLookupAt
            if (current.audioEditionId == null && (lookedUp == null || now - lookedUp >= retryMissAfterMs)) {
                val edition = tracker.findAudioEdition(book, books.get(link.accountId, link.itemId)?.asin)
                updateLink(current) { it.copy(audioEditionId = edition?.editionId, audioSeconds = edition?.seconds, audioLookupAt = now) }
                current = links.get(link.accountId, link.itemId, link.tracker) ?: return false
            }
            val editionId = current.audioEditionId ?: return false
            val seconds = current.audioSeconds ?: return false
            val result = tracker.push(
                book, status, fraction,
                PushResult(current.userBookId, current.audioReadId, current.audioLastPushedStatus?.let { s -> ReadingStatus.entries.firstOrNull { it.name == s } }),
                AudioEdition(editionId, seconds),
            )
            updateLink(current) {
                it.copy(
                    userBookId = result.userBookId ?: it.userBookId,
                    audioReadId = result.readId ?: it.audioReadId,
                    audioLastPushedProgress = fraction,
                    audioLastPushedStatus = status.name,
                    lastSyncedAt = System.currentTimeMillis(),
                    lastError = null,
                )
            }
            if (status == ReadingStatus.Read) hardcoverService?.invalidateStats()
        } catch (e: CancellationException) {
            throw e
        } catch (e: TrackerException.Network) {
            return true
        } catch (e: TrackerException.RateLimited) {
            throw e
        } catch (e: Exception) {
            updateLink(link) { it.copy(lastError = e.message ?: "Sync failed.") }
        }
        return false
    }

    /**
     * Writes [change] onto the link as it is now rather than onto [link], read before a network call:
     * a rating queued or a setting changed meanwhile isn't undone. Nothing is written if the link was
     * removed meanwhile.
     */
    private suspend fun updateLink(link: TrackerLinkEntity, change: (TrackerLinkEntity) -> TrackerLinkEntity) {
        val now = links.get(link.accountId, link.itemId, link.tracker) ?: return
        links.upsert(change(now))
    }

    /** Sends queued ratings and reviews. Returns true if something should be retried later. */
    private suspend fun pushRatings(service: HardcoverService): Boolean {
        var retry = false
        for (link in links.getRatingPending()) {
            val bookId = link.remoteBookId.toIntOrNull() ?: continue
            try {
                val userBookId = link.userBookId?.toIntOrNull()
                    ?: service.entry(bookId)?.userBookId
                    // Rating a book that isn't on any shelf yet: it was read.
                    ?: service.setStatus(bookId, link.editionId?.toIntOrNull(), HardcoverStatus.READ)
                service.rate(userBookId, link.pendingRating, link.pendingReview, link.pendingReviewSpoilers)
                service.invalidateStats()
                // Clear only what was sent: a newer rating queued meanwhile stays pending.
                val now = links.get(link.accountId, link.itemId, link.tracker) ?: continue
                val unchanged = now.pendingRating == link.pendingRating && now.pendingReview == link.pendingReview &&
                    now.pendingReviewSpoilers == link.pendingReviewSpoilers
                links.upsert(
                    now.copy(
                        userBookId = userBookId.toString(),
                        ratingPending = !unchanged,
                        lastError = null,
                        lastSyncedAt = System.currentTimeMillis(),
                    )
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: TrackerException.Network) {
                retry = true
            } catch (e: TrackerException.RateLimited) {
                return true
            } catch (e: Exception) {
                // Leave it queued (a missing permission can be fixed by reconnecting) and say why.
                updateLink(link) { it.copy(lastError = "Rating not sent: " + (e.message ?: "failed")) }
            }
        }
        return retry
    }

    private enum class JournalRun { Done, More, Retry }

    /**
     * Posts queued highlights to the reading journal, updates edited ones and deletes those removed
     * here, a few at a time.
     */
    private suspend fun pushJournal(service: HardcoverService): JournalRun {
        val dao = annotations ?: return JournalRun.Done
        val privacy = credentials.journalPrivacy.first()
        var sent = 0
        for (journalId in credentials.journalDeletes()) {
            if (sent >= JOURNAL_BATCH) return JournalRun.More
            try {
                service.deleteJournal(journalId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: TrackerException.Network) {
                return JournalRun.Retry
            } catch (e: TrackerException.RateLimited) {
                return JournalRun.Retry
            } catch (_: Exception) {
                // Already gone on Hardcover, or not ours to delete: nothing more to do.
            }
            credentials.updateJournalDeletes { it - journalId }
            sent++
            delay(journalSpacingMs)
        }
        val linkCache = HashMap<String, TrackerLinkEntity?>()
        for (queued in dao.getJournalPending()) {
            if (sent >= JOURNAL_BATCH) return JournalRun.More
            // Read it again: it may have been edited or deleted since this run started.
            val a = dao.get(queued.id)?.takeIf { it.journalPending } ?: continue
            val link = linkCache.getOrPut("${a.accountId}|${a.itemId}") { links.get(a.accountId, a.itemId, TrackerId.Hardcover.name) }
                ?: continue // posted once the book is matched
            val bookId = link.remoteBookId.toIntOrNull() ?: continue
            val entry = JournalEntry.of(a.text, a.note)
            if (entry == null) {
                dao.clearJournalPending(a.id)
                continue
            }
            try {
                val journalId = a.journalId
                val position = HardcoverData.journalPosition(a.progression, link.pages)
                // Once Hardcover has the entry, record it even if this run is cancelled (a new sync
                // replaces it), or the next run would post the highlight a second time.
                if (journalId != null) {
                    service.updateJournal(journalId, entry, privacy, position)
                    withContext(NonCancellable) { dao.markJournalPosted(a.id, a.updatedAt, journalId) }
                } else {
                    withContext(NonCancellable) {
                        val id = service.postJournal(bookId, link.editionId?.toIntOrNull(), entry, privacy, position)
                        // Deleted while it was being posted: take it off Hardcover again.
                        if (dao.markJournalPosted(a.id, a.updatedAt, id) == 0) credentials.updateJournalDeletes { it + id }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: TrackerException.Network) {
                return JournalRun.Retry
            } catch (e: TrackerException.RateLimited) {
                return JournalRun.Retry
            } catch (e: TrackerException.MissingScope) {
                // Every entry would fail the same way: stop and say why.
                updateLink(link) { it.copy(lastError = "Journal not updated: " + (e.message ?: "failed")) }
                return JournalRun.Done
            } catch (e: TrackerException.NotConnected) {
                return JournalRun.Done
            } catch (e: Exception) {
                // This entry stays queued, but the ones after it still go.
                updateLink(link) { it.copy(lastError = "Journal not updated: " + (e.message ?: "failed")) }
            }
            sent++
            delay(journalSpacingMs)
        }
        return JournalRun.Done
    }

    private companion object {
        /** Journal requests per sync run; the rest go in the next run. */
        const val JOURNAL_BATCH = 40
        /** Pause before the next batch of journal requests. */
        const val JOURNAL_FOLLOW_UP_SECONDS = 30L
    }
}
