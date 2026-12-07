package com.absreader.annotations

import com.absreader.data.db.AnnotationDao
import com.absreader.data.db.AnnotationEntity
import com.absreader.data.db.AnnotationType
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AnnotationRepository @Inject constructor(
    private val dao: AnnotationDao,
    private val trackerCredentials: com.absreader.trackers.TrackerCredentials,
    private val trackerSync: com.absreader.trackers.TrackerSyncScheduler,
) {
    fun observe(accountId: String, itemId: String): Flow<List<AnnotationEntity>> = dao.observe(accountId, itemId)

    suspend fun getAll(accountId: String, itemId: String) = dao.getAll(accountId, itemId)

    suspend fun get(id: Long) = dao.get(id)

    suspend fun add(
        accountId: String,
        itemId: String,
        type: AnnotationType,
        locatorJson: String,
        progression: Double,
        text: String? = null,
        chapter: String? = null,
        color: Int? = null,
        note: String? = null,
    ): Long {
        val now = System.currentTimeMillis()
        // "Always" posts new highlights to the Hardcover journal (once the book is matched there).
        val post = type == AnnotationType.Highlight &&
            trackerCredentials.journalMode.first() == com.absreader.trackers.hardcover.JournalMode.Always &&
            !(text.isNullOrBlank() && note.isNullOrBlank())
        val id = dao.insert(
            AnnotationEntity(
                accountId = accountId, itemId = itemId, type = type, locatorJson = locatorJson,
                color = color, note = note, text = text, chapter = chapter, progression = progression,
                createdAt = now, updatedAt = now, journalPending = post,
            )
        )
        if (post) trackerSync.schedule(delaySeconds = 5)
        return id
    }

    suspend fun update(annotation: AnnotationEntity) {
        val before = dao.get(annotation.id) ?: return
        // A posted highlight whose words changed is updated on Hardcover too. The statement keeps the
        // journal columns as the sync left them, even if it records a post between these two calls.
        dao.updateEdit(
            annotation.id, annotation.locatorJson, annotation.color, annotation.note, annotation.text,
            annotation.chapter, annotation.progression, System.currentTimeMillis(),
        )
        if (before.journalId != null && (before.note != annotation.note || before.text != annotation.text)) {
            trackerSync.schedule(delaySeconds = 5)
        }
    }

    /** Queues one highlight for the Hardcover journal. */
    suspend fun postToJournal(id: Long) {
        if (dao.markOneJournalPending(id) > 0) trackerSync.schedule(delaySeconds = 0)
    }

    suspend fun delete(id: Long) {
        val journalId = dao.get(id)?.journalId
        dao.delete(id)
        // Take it off Hardcover too.
        if (journalId != null) {
            trackerCredentials.updateJournalDeletes { it + journalId }
            trackerSync.schedule(delaySeconds = 5)
        }
    }

    /** Returns how many annotations were added. */
    suspend fun import(accountId: String, itemId: String, content: String): Int {
        val file = AnnotationExport.parse(content)
        val added = AnnotationExport.newAnnotations(file, accountId, itemId, dao.getAll(accountId, itemId))
        dao.insertAll(added)
        return added.size
    }
}
