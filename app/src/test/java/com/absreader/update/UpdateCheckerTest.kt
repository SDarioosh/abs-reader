package com.absreader.update

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.security.MessageDigest

class UpdateCheckerTest {
    @get:Rule val tmp = TemporaryFolder()

    private val apkBytes = ByteArray(200_000) { (it % 251).toByte() }
    private val apkSha = MessageDigest.getInstance("SHA-256").digest(apkBytes).joinToString("") { "%02x".format(it) }

    private fun release(tag: String, digest: String? = "sha256:$apkSha", size: Long = apkBytes.size.toLong()) = """
        {"tag_name":"$tag","name":"ABS Reader $tag","body":"Notes for $tag","html_url":"https://github.com/o/r/releases/$tag",
         "draft":false,"prerelease":false,
         "assets":[{"name":"abs-reader-$tag.apk","size":$size,"browser_download_url":"https://github.com/o/r/releases/download/$tag/a.apk"
         ${digest?.let { ",\"digest\":\"$it\"" } ?: ""}}]}
    """

    private fun checker(
        installed: String,
        status: HttpStatusCode = HttpStatusCode.OK,
        json: String = "{}",
        apk: ByteArray = apkBytes,
        flavor: String = "foss",
    ) =
        UpdateChecker(
            HttpClient(MockEngine { request ->
                val url = request.url.toString()
                if (url.endsWith(".apk")) {
                    respond(apk, HttpStatusCode.OK, headersOf(HttpHeaders.ContentLength, apk.size.toString()))
                } else {
                    assertEquals("https://api.github.com/repos/o/r/releases/latest", url)
                    respond(json, status, headersOf(HttpHeaders.ContentType, "application/json"))
                }
            }) {
                install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
                install(HttpTimeout)
                expectSuccess = false
            },
            repo = "o/r",
            installedVersion = installed,
            flavor = flavor,
        )

    @Test fun `compares versions numerically`() {
        assertTrue(Version.parse("v0.10.0")!! > Version.parse("0.9.9")!!)
        assertEquals(0, Version.parse("1.0")!!.compareTo(Version.parse("1.0.0")!!))
        assertEquals(Version(listOf(0, 7, 0)), Version.parse("0.7.0-debug"))
        assertNull(Version.parse("nightly"))
    }

    @Test fun `offers a newer release`() = runTest {
        val update = checker("0.7.0", json = release("v0.8.0")).check()
        assertNotNull(update)
        assertEquals("0.8.0", update!!.version)
        assertEquals("Notes for v0.8.0", update.notes)
        assertTrue(update.apk.downloadUrl.endsWith(".apk"))
    }

    @Test fun `nothing when current, ahead, or no releases`() = runTest {
        assertNull(checker("0.7.0", json = release("v0.7.0")).check())
        assertNull(checker("0.8.0", json = release("v0.7.0")).check())
        assertNull(checker("0.7.0", HttpStatusCode.NotFound, "{}").check())
        assertNull(checker("0.7.0", json = release("v0.9.0").replace("\"prerelease\":false", "\"prerelease\":true")).check())
    }

    @Test fun `rate limits and missing APKs are errors`() = runTest {
        val limited = runCatching { checker("0.7.0", HttpStatusCode.Forbidden, "{}").check() }.exceptionOrNull()
        assertTrue(limited is UpdateException)
        val noApk = runCatching {
            checker("0.7.0", json = """{"tag_name":"v0.8.0","assets":[{"name":"notes.txt","browser_download_url":"x"}]}""").check()
        }.exceptionOrNull()
        assertTrue(noApk is UpdateException)
    }

    @Test fun `each build updates from its own APK`() = runTest {
        val json = """
            {"tag_name":"v0.8.0","draft":false,"prerelease":false,"assets":[
             {"name":"abs-reader-v0.8.0.apk","size":10,"browser_download_url":"https://github.com/o/r/releases/download/v0.8.0/abs-reader-v0.8.0.apk"},
             {"name":"abs-reader-with-cast-v0.8.0.apk","size":12,"browser_download_url":"https://github.com/o/r/releases/download/v0.8.0/abs-reader-with-cast-v0.8.0.apk"}]}
        """
        assertEquals("abs-reader-v0.8.0.apk", checker("0.7.0", json = json, flavor = "foss").check()!!.apk.name)
        assertEquals("abs-reader-with-cast-v0.8.0.apk", checker("0.7.0", json = json, flavor = "play").check()!!.apk.name)
        // A release with only the foss APK has nothing for the play build.
        val fossOnly = runCatching { checker("0.7.0", json = release("v0.8.0"), flavor = "play").check() }.exceptionOrNull()
        assertTrue(fossOnly is UpdateException)
    }

    @Test fun `downloads and verifies the APK`() = runTest {
        val c = checker("0.7.0", json = release("v0.8.0"))
        val update = c.check()!!
        val dest = tmp.root.resolve("updates/u.apk")
        var last = 0L
        c.download(update.apk, dest) { read, _ -> last = read }
        assertTrue(dest.readBytes().contentEquals(apkBytes))
        assertEquals(apkBytes.size.toLong(), last)
        assertFalse(tmp.root.resolve("updates/u.apk.part").exists())
    }

    @Test fun `rejects a download with the wrong checksum or size`() = runTest {
        val tampered = apkBytes.copyOf().also { it[0] = 99 }
        val bad = checker("0.7.0", json = release("v0.8.0"), apk = tampered)
        val dest = tmp.root.resolve("u.apk")
        val e = runCatching { bad.download(bad.check()!!.apk, dest) { _, _ -> } }.exceptionOrNull()
        assertTrue(e is UpdateException)
        assertFalse(dest.exists())
        assertFalse(tmp.root.resolve("u.apk.part").exists())

        val short = checker("0.7.0", json = release("v0.8.0", digest = null), apk = apkBytes.copyOf(1000))
        assertThrows(UpdateException::class.java) {
            kotlinx.coroutines.runBlocking { short.download(short.check()!!.apk, dest) { _, _ -> } }
        }
        assertFalse(dest.exists())
    }
}
