package com.absreader.sync.abs

/**
 * Converts between Readium positions and the `ebookLocation` strings the Audiobookshelf web
 * reader stores:
 *  - EPUB: an epub.js CFI such as `epubcfi(/6/14[chap05]!/4/2/10/1:120)`.
 *  - PDF: the 1-based page number as a string.
 *
 * Only the parts needed for interop are implemented: the spine step and the element path.
 * Character offsets are dropped; position inside a chapter comes from `ebookProgress`.
 */
object EbookLocationCodec {
    private val cfiRegex = Regex("""^epubcfi\(/6/(\d+)(?:\[[^\]]*])?!?([^)]*)\)$""")

    /** Builds a CFI for spine item [spineIndex] (0-based). [elementPath] is like `/4/2/6`; defaults to `<body>`. */
    fun buildCfi(spineIndex: Int, elementPath: String? = null): String {
        require(spineIndex >= 0) { "spineIndex must be >= 0" }
        val path = elementPath?.takeIf { it.matches(Regex("""(/\d+(\[[^\]]*])?)+""")) } ?: "/4"
        return "epubcfi(/6/${(spineIndex + 1) * 2}!$path)"
    }

    /** 0-based spine index, or null if [cfi] isn't a CFI. */
    fun spineIndex(cfi: String?): Int? {
        val step = cfi?.trim()?.let(cfiRegex::matchEntire)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        if (step < 2 || step % 2 != 0) return null
        return step / 2 - 1
    }

    /**
     * Converts the in-document part of a CFI into a CSS selector, e.g. `/4/2/6` becomes
     * `:root > :nth-child(2) > :nth-child(1) > :nth-child(3)`. Stops at the first text-node
     * (odd) step. Returns null when there is no element step below `<html>`.
     */
    fun cssSelector(cfi: String?): String? {
        val inner = cfi?.trim()?.let(cfiRegex::matchEntire)?.groupValues?.get(2) ?: return null
        val steps = inner.substringBefore(':').split('/').filter { it.isNotEmpty() }
            .map { it.substringBefore('[').toIntOrNull() ?: return null }
            .takeWhile { it % 2 == 0 && it > 0 }
        if (steps.isEmpty()) return null
        return (listOf(":root") + steps.map { ":nth-child(${it / 2})" }).joinToString(" > ")
    }

    fun pdfLocation(page: Int): String = page.coerceAtLeast(1).toString()

    fun pdfPage(location: String?): Int? = location?.trim()?.toIntOrNull()?.takeIf { it >= 1 }

    /**
     * JavaScript run inside the EPUB WebView that returns the CFI element path (e.g. `/4/2/6`)
     * of the element matched by a CSS selector, or an empty string.
     */
    fun elementPathScript(cssSelector: String): String {
        val selector = cssSelector.replace("\\", "\\\\").replace("'", "\\'")
        return """
            (function() {
              var el = document.querySelector('$selector');
              if (!el) return '';
              var steps = [];
              while (el && el.parentElement) {
                var idx = Array.prototype.indexOf.call(el.parentElement.children, el);
                var id = el.id && /^[A-Za-z0-9_\-.]+$/.test(el.id) ? '[' + el.id + ']' : '';
                steps.unshift(((idx + 1) * 2) + id);
                el = el.parentElement;
              }
              return '/' + steps.join('/');
            })();
        """.trimIndent()
    }
}
