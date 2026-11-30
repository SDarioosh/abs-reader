package com.absreader.annotations

import com.absreader.data.db.AnnotationDao
import com.absreader.data.db.AnnotationEntity
import com.absreader.data.db.AnnotationType
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AnnotationRepository @Inject constructor(private val dao: AnnotationDao) {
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
        return dao.insert(
            AnnotationEntity(
                accountId = accountId, itemId = itemId, type = type, locatorJson = locatorJson,
                color = color, note = note, text = text, chapter = chapter, progression = progression,
                createdAt = now, updatedAt = now,
            )
        )
    }

    suspend fun update(annotation: AnnotationEntity) =
        dao.update(annotation.copy(updatedAt = System.currentTimeMillis()))

    suspend fun delete(id: Long) = dao.delete(id)

    /** Returns how many annotations were added. */
    suspend fun import(accountId: String, itemId: String, content: String): Int {
        val file = AnnotationExport.parse(content)
        val added = AnnotationExport.newAnnotations(file, accountId, itemId, dao.getAll(accountId, itemId))
        dao.insertAll(added)
        return added.size
    }
}
