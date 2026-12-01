package com.absreader.sync.abs

/**
 * Converts between Readium positions and the `ebookLocation` strings the Audiobookshelf web
 * reader stores:
 *  - EPUB: an epub.js CFI such as `epubcfi(/6/14[chap05]!/4/2/10/1:120)`.
 *  - PDF: the 1-based page number as a string.
 *
 * Only the parts needed for interop are implemented: the spine step and the element path.
 * Character offsets are dropped; position inside a chapter comes from `ebookProgress`.
 *
 * The spine index is the item's index in the OPF `<spine>`, counting `linear="no"` items, as
 * epub.js does. It is not the Readium `readingOrder` index (see `EpubSpine`).
 */
object EbookLocationCodec {
    /** The parts of a CFI this app uses. [steps] are the in-document steps after `!`. */
    data class Cfi(val spineStep: Int, val idAssertion: String?, val steps: List<Int>)

    private val idPattern = Regex("""^[A-Za-z0-9_\-.]+$""")

    /**
     * Builds a CFI for spine item [spineIndex] (0-based). [elementPath] is like `/4/2/6`; defaults
     * to `<body>`. [idref] is the itemref's idref, written as an id assertion as epub.js does.
     */
    fun buildCfi(spineIndex: Int, elementPath: String? = null, idref: String? = null): String {
        require(spineIndex >= 0) { "spineIndex must be >= 0" }
        val path = elementPath?.takeIf { it.matches(Regex("""(/\d+(\[[^\]]*])?)+""")) } ?: "/4"
        val assertion = idref?.takeIf { idPattern.matches(it) }?.let { "[$it]" }.orEmpty()
        return "epubcfi(/6/${(spineIndex + 1) * 2}$assertion!$path)"
    }

    /**
     * Parses the CFI forms epub.js writes, including range CFIs (`epubcfi(/6/4!/4/2,/1:0,/1:20)`,
     * whose common parent is used) and id assertions with `^`-escaped characters. Null for anything
     * that isn't a CFI into the spine.
     */
    fun parse(cfi: String?): Cfi? {
        val body = cfi?.trim()?.removePrefix("epubcfi(")?.takeIf { it != cfi.trim() && it.endsWith(")") }?.dropLast(1)
            ?: return null
        val tokens = tokenize(body) ?: return null
        // tokens: list of (step, assertion) and the "!" separator.
        if (tokens.size < 2 || tokens[0].step != 6 || tokens[0].indirect) return null
        val spine = tokens[1]
        if (spine.step < 2 || spine.step % 2 != 0) return null
        val inner = tokens.drop(2)
        return Cfi(spine.step, spine.assertion, inner.map { it.step })
    }

    private data class Token(val step: Int, val assertion: String?, val indirect: Boolean)

    /**
     * Splits `/6/4[id]!/4/2/1:0` into steps, stopping at the first offset (`:`, `~`, `@`), range
     * comma or second indirection. Returns null on malformed input.
     */
    private fun tokenize(body: String): List<Token>? {
        val tokens = mutableListOf<Token>()
        var i = 0
        var indirect = false
        var indirections = 0
        while (i < body.length) {
            when (body[i]) {
                '!' -> {
                    indirections++
                    if (indirections > 1) break
                    indirect = true
                    i++
                }
                '/' -> {
                    i++
                    val start = i
                    while (i < body.length && body[i].isDigit()) i++
                    if (i == start || i - start > 9) return null
                    val step = body.substring(start, i).toInt()
                    var assertion: String? = null
                    if (i < body.length && body[i] == '[') {
                        val sb = StringBuilder()
                        i++
                        while (i < body.length && body[i] != ']') {
                            if (body[i] == '^' && i + 1 < body.length) i++
                            sb.append(body[i])
                            i++
                        }
                        if (i >= body.length) return null
                        i++ // ]
                        assertion = sb.toString().substringBefore(';') // drop side-bias parameters
                    }
                    tokens += Token(step, assertion, indirect)
                    indirect = false
                }
                ':', '~', '@', ',' -> break
                else -> return null
            }
        }
        return tokens
    }

    /** 0-based spine index, or null if [cfi] isn't a CFI. */
    fun spineIndex(cfi: String?): Int? = parse(cfi)?.let { it.spineStep / 2 - 1 }

    /** The idref asserted on the spine step (`/6/4[chap01]!`), if any. */
    fun spineIdref(cfi: String?): String? = parse(cfi)?.idAssertion?.takeIf { it.isNotBlank() }

    /**
     * Converts the in-document part of a CFI into a CSS selector, e.g. `/4/2/6` becomes
     * `:root > :nth-child(2) > :nth-child(1) > :nth-child(3)`. Stops at the first text-node
     * (odd) step. Returns null when there is no element step below `<html>`.
     */
    fun cssSelector(cfi: String?): String? {
        val steps = parse(cfi)?.steps?.takeWhile { it % 2 == 0 && it > 0 } ?: return null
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
