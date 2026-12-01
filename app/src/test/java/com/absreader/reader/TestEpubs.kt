package com.absreader.reader

import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Builds small EPUBs for tests. */
object TestEpubs {
    data class Item(val id: String, val linear: Boolean = true, val paragraphs: Int = 40)

    /** An EPUB 3 whose OPF lives in a sub-folder with the given spine. */
    fun build(items: List<Item>, dir: String = "OEBPS"): File {
        val prefix = if (dir.isEmpty()) "" else "$dir/"
        val file = File.createTempFile("spine-test", ".epub")
        ZipOutputStream(file.outputStream()).use { zip ->
            val mimetype = "application/epub+zip".toByteArray()
            zip.putNextEntry(ZipEntry("mimetype").apply {
                method = ZipEntry.STORED; size = mimetype.size.toLong(); compressedSize = size
                crc = CRC32().apply { update(mimetype) }.value
            })
            zip.write(mimetype)
            fun put(name: String, text: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray())
            }
            put(
                "META-INF/container.xml",
                """<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">""" +
                    """<rootfiles><rootfile full-path="${prefix}content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""",
            )
            val manifest = items.joinToString("") { """<item id="${it.id}" href="text/${it.id}.xhtml" media-type="application/xhtml+xml"/>""" }
            val spine = items.joinToString("") { """<itemref idref="${it.id}"${if (it.linear) "" else " linear=\"no\""}/>""" }
            put(
                "${prefix}content.opf",
                """<?xml version="1.0"?><package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="id">""" +
                    """<metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:identifier id="id">urn:uuid:1</dc:identifier>""" +
                    """<dc:title>Spine Test</dc:title><dc:language>en</dc:language><meta property="dcterms:modified">2026-01-01T00:00:00Z</meta></metadata>""" +
                    """<manifest><item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>$manifest</manifest>""" +
                    """<spine>$spine</spine></package>""",
            )
            put(
                "${prefix}nav.xhtml",
                """<?xml version="1.0"?><html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body>""" +
                    """<nav epub:type="toc"><ol>${items.joinToString("") { """<li><a href="text/${it.id}.xhtml">${it.id}</a></li>""" }}</ol></nav></body></html>""",
            )
            for (item in items) {
                val body = (1..item.paragraphs).joinToString("") { "<p>Paragraph $it of ${item.id}. " + "Lorem ipsum dolor sit amet. ".repeat(12) + "</p>" }
                put(
                    "${prefix}text/${item.id}.xhtml",
                    """<?xml version="1.0"?><html xmlns="http://www.w3.org/1999/xhtml"><head><title>${item.id}</title></head><body>$body</body></html>""",
                )
            }
        }
        return file
    }
}
