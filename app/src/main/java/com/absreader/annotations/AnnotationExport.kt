package com.absreader.annotations

import com.absreader.data.db.AnnotationEntity
import com.absreader.data.db.AnnotationType
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Serializable
data class ExportedBook(val itemId: String, val title: String, val author: String? = null)

@Serializable
data class ExportedAnnotation(
    val type: AnnotationType,
    val locator: JsonElement,
    val color: Int? = null,
    val note: String? = null,
    val text: String? = null,
    val chapter: String? = null,
    val progression: Double = 0.0,
    val createdAt: Long,
    val updatedAt: Long,
)

@Serializable
data class AnnotationFile(
    val format: String = FORMAT,
    val version: Int = 1,
    val book: ExportedBook,
    val annotations: List<ExportedAnnotation>,
) {
    companion object {
        const val FORMAT = "abs-reader-annotations"
    }
}

/** Converts annotations to Markdown for reading and JSON for backup/restore. */
object AnnotationExport {
    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true; encodeDefaults = true }

    fun toMarkdown(book: ExportedBook, annotations: List<AnnotationEntity>, zone: ZoneId = ZoneId.systemDefault()): String {
        val date = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(zone)
        return buildString {
            appendLine("# ${book.title}")
            book.author?.let { appendLine("*by $it*") }
            appendLine()
            val highlights = annotations.filter { it.type == AnnotationType.Highlight }.sortedBy { it.progression }
            if (highlights.isNotEmpty()) {
                appendLine("## Highlights")
                var chapter: String? = null
                for (h in highlights) {
                    if (h.chapter != null && h.chapter != chapter) {
                        chapter = h.chapter
                        appendLine()
                        appendLine("### $chapter")
                    }
                    appendLine()
                    h.text?.trim()?.lines()?.forEach { appendLine("> $it") }
                    h.note?.takeIf { it.isNotBlank() }?.let {
                        appendLine()
                        appendLine("**Note:** ${it.trim()}")
                    }
                    appendLine()
                    appendLine("<sub>${(h.progression * 100).toInt()}% · ${date.format(Instant.ofEpochMilli(h.createdAt))}</sub>")
                }
                appendLine()
            }
            val bookmarks = annotations.filter { it.type == AnnotationType.Bookmark }.sortedBy { it.progression }
            if (bookmarks.isNotEmpty()) {
                appendLine("## Bookmarks")
                appendLine()
                for (b in bookmarks) {
                    val where = listOfNotNull(b.chapter, "${(b.progression * 100).toInt()}%").joinToString(", ")
                    appendLine("- $where${b.note?.takeIf { it.isNotBlank() }?.let { " — $it" } ?: ""}")
                }
            }
        }.trimEnd() + "\n"
    }

    fun toJson(book: ExportedBook, annotations: List<AnnotationEntity>): String = json.encodeToString(
        AnnotationFile(
            book = book,
            annotations = annotations.map {
                ExportedAnnotation(
                    type = it.type,
                    locator = json.parseToJsonElement(it.locatorJson),
                    color = it.color,
                    note = it.note,
                    text = it.text,
                    chapter = it.chapter,
                    progression = it.progression,
                    createdAt = it.createdAt,
                    updatedAt = it.updatedAt,
                )
            },
        )
    )

    /** Parses an export. Throws [IllegalArgumentException] if the file isn't one of ours. */
    fun parse(content: String): AnnotationFile {
        val file = try {
            json.decodeFromString<AnnotationFile>(content)
        } catch (e: Exception) {
            throw IllegalArgumentException("This isn't an ABS Reader annotations file.", e)
        }
        require(file.format == AnnotationFile.FORMAT) { "This isn't an ABS Reader annotations file." }
        require(file.version <= 1) { "This file was made by a newer version of ABS Reader." }
        return file
    }

    /** Annotations from [file] that aren't already present (same type and position). */
    fun newAnnotations(
        file: AnnotationFile,
        accountId: String,
        itemId: String,
        existing: List<AnnotationEntity>,
    ): List<AnnotationEntity> {
        val seen = existing.map { it.type to normalize(it.locatorJson) }.toMutableSet()
        return file.annotations.mapNotNull { a ->
            val locator = (a.locator as? JsonObject)?.toString() ?: return@mapNotNull null
            val key = a.type to normalize(locator)
            if (!seen.add(key)) return@mapNotNull null
            AnnotationEntity(
                accountId = accountId,
                itemId = itemId,
                type = a.type,
                locatorJson = locator,
                color = a.color,
                note = a.note,
                text = a.text,
                chapter = a.chapter,
                progression = a.progression,
                createdAt = a.createdAt,
                updatedAt = a.updatedAt,
            )
        }
    }

    private fun normalize(locatorJson: String): String =
        runCatching { json.parseToJsonElement(locatorJson).toString() }.getOrDefault(locatorJson)
}
