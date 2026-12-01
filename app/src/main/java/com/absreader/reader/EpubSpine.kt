package com.absreader.reader

import org.readium.r2.shared.publication.Publication
import org.readium.r2.shared.util.Url
import org.w3c.dom.Element
import javax.xml.parsers.DocumentBuilderFactory

/**
 * The OPF `<spine>` as epub.js sees it: every itemref, including `linear="no"` ones (covers,
 * pop-up notes), which Readium leaves out of `readingOrder`. CFIs index this list, so it is what
 * maps CFIs to and from Readium positions.
 */
class EpubSpine(
    /** Resource of each itemref, in spine order. */
    val hrefs: List<Url>,
    /** idref of each itemref, for the CFI id assertion. */
    val idrefs: List<String?>,
) {
    val size: Int get() = hrefs.size

    /** OPF spine index of a resource, or -1. */
    fun indexOf(href: Url): Int {
        val target = href.removeFragment()
        return hrefs.indexOfFirst { it.isEquivalent(target) }
    }

    companion object {
        /** No OPF (PDF, CBZ) or an unreadable one: CFIs fall back to the reading order. */
        fun fromReadingOrder(publication: Publication) =
            EpubSpine(publication.readingOrder.map { it.url().removeFragment() }, publication.readingOrder.map { null })

        /** Reads the OPF through the publication's container. Never throws. */
        suspend fun read(publication: Publication): EpubSpine = runCatching {
            val containerXml = readText(publication, "META-INF/container.xml") ?: return@runCatching null
            val opfPath = parse(containerXml).getElementsByTagNameNS("*", "rootfile").let { nodes ->
                (0 until nodes.length).map { nodes.item(it) as Element }
                    .firstOrNull { it.getAttribute("media-type").ifEmpty { "application/oebps-package+xml" } == "application/oebps-package+xml" }
                    ?.getAttribute("full-path")
            }?.takeIf { it.isNotBlank() } ?: return@runCatching null
            val opfUrl = Url.fromDecodedPath(opfPath) ?: return@runCatching null
            val opf = parse(readText(publication, opfUrl) ?: return@runCatching null)
            val manifest = opf.getElementsByTagNameNS("*", "item").let { nodes ->
                (0 until nodes.length).associate { i ->
                    val e = nodes.item(i) as Element
                    e.getAttribute("id") to e.getAttribute("href")
                }
            }
            val itemrefs = opf.getElementsByTagNameNS("*", "itemref").let { nodes -> (0 until nodes.length).map { nodes.item(it) as Element } }
            val hrefs = mutableListOf<Url>()
            val ids = mutableListOf<String?>()
            for (ref in itemrefs) {
                val id = ref.getAttribute("idref")
                val href = manifest[id]?.let { Url(it) } ?: return@runCatching null
                hrefs += opfUrl.resolve(href).removeFragment()
                ids += id.ifBlank { null }
            }
            // Sanity check: every reading-order item must be in the spine, or our indexes would be wrong.
            val spine = EpubSpine(hrefs, ids)
            if (publication.readingOrder.any { spine.indexOf(it.url()) < 0 }) null else spine
        }.getOrNull() ?: fromReadingOrder(publication)

        private suspend fun readText(publication: Publication, path: String): String? =
            Url.fromDecodedPath(path)?.let { readText(publication, it) }

        private suspend fun readText(publication: Publication, url: Url): String? {
            val resource = publication.get(url) ?: return null
            return try {
                resource.read().getOrNull()?.toString(Charsets.UTF_8)
            } finally {
                resource.close()
            }
        }

        private fun parse(xml: String) = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            // No DTDs or external entities from book files.
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            isExpandEntityReferences = false
        }.newDocumentBuilder().parse(xml.byteInputStream())
    }
}
