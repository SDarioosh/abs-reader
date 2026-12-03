package com.absreader.feature.library

import com.absreader.sync.abs.AbsLibrary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PickLibraryTest {
    private val books = AbsLibrary("books", "Books")
    private val audio = AbsLibrary("audio", "Audio Books")
    private val libraries = listOf(audio, books)

    @Test fun `on launch the chosen default wins over the last used and the server default`() =
        assertEquals("books", pickLibrary(libraries, current = null, pinned = "books", lastUsed = "audio", serverDefault = "audio"))

    @Test fun `a refresh keeps the library being browsed`() =
        assertEquals("audio", pickLibrary(libraries, current = "audio", pinned = "books", lastUsed = "audio", serverDefault = null))

    @Test fun `without a default the last used library opens`() =
        assertEquals("books", pickLibrary(libraries, current = null, pinned = null, lastUsed = "books", serverDefault = "audio"))

    @Test fun `then the server default, then the first library`() {
        assertEquals("audio", pickLibrary(libraries, current = null, pinned = null, lastUsed = null, serverDefault = "audio"))
        assertEquals("audio", pickLibrary(libraries, current = null, pinned = null, lastUsed = null, serverDefault = null))
    }

    @Test fun `a default that was deleted on the server is skipped`() =
        assertEquals("books", pickLibrary(libraries, current = null, pinned = "gone", lastUsed = "books", serverDefault = null))

    @Test fun `no libraries means no choice`() =
        assertNull(pickLibrary(emptyList(), current = null, pinned = "books", lastUsed = null, serverDefault = null))
}
