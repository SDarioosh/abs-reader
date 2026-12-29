package com.absreader.net

import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress

class HeaderParserTest {
    @Test fun `parses name value lines`() {
        val headers = HeaderParser.parse("CF-Access-Client-Id: abc\n\n# comment\nX-Token:  with: colon ").getOrThrow()
        assertEquals(mapOf("CF-Access-Client-Id" to "abc", "X-Token" to "with: colon"), headers)
        assertEquals(headers, HeaderParser.parse(HeaderParser.format(headers)).getOrThrow())
    }

    @Test fun `token is only sent to the server itself`() {
        fun on(url: String, server: String) = isOnServer(url.toHttpUrl(), server)
        assertTrue(on("https://abs.example.com/api/items/1/cover", "https://abs.example.com"))
        assertTrue(on("https://ABS.example.com:443/x", "https://abs.example.com"))
        assertTrue(!on("https://abs.example.com.evil.net/api/items/1/cover", "https://abs.example.com"))
        assertTrue(!on("http://abs.example.com/x", "https://abs.example.com"))
        assertTrue(!on("https://abs.example.com:8443/x", "https://abs.example.com"))
        assertTrue(on("https://host/abs/api/items/1/cover", "https://host/abs"))
        assertTrue(!on("https://host/absolutely-not/x", "https://host/abs"))
    }

    @Test fun `audio doesn't share a connection with other requests`() {
        val server = MockWebServer()
        repeat(2) { server.enqueue(MockResponse.Builder().body("OK").build()) }
        server.start()
        try {
            val shared = OkHttpClient()
            val audio = shared.withOwnConnections()
            for (client in listOf(shared, audio)) {
                client.newCall(Request.Builder().url(server.url("/")).build()).execute().use { assertEquals("OK", it.body.string()) }
            }
            assertEquals(1, shared.connectionPool.connectionCount())
            assertEquals(1, audio.connectionPool.connectionCount())
        } finally {
            server.close()
        }
    }

    @Test fun `rejects bad lines and Authorization`() {
        assertTrue(HeaderParser.parse("no colon here").isFailure)
        assertTrue(HeaderParser.parse("Bad Name: x").isFailure)
        assertTrue(HeaderParser.parse("authorization: Bearer x").isFailure)
        assertTrue(HeaderParser.parse("  \n").getOrThrow().isEmpty())
    }
}

/** A real TLS server with a self-signed certificate, to check pinning end to end. */
class ServerConnectionTest {
    private lateinit var server: MockWebServer
    private lateinit var cert: HeldCertificate
    private val base = OkHttpClient()

    @Before fun start() {
        cert = HeldCertificate.Builder()
            .commonName("abs.home")
            // Deliberately no SAN for "localhost": common for home servers reached by IP or another name.
            .addSubjectAlternativeName("abs.home")
            .build()
        server = MockWebServer()
        server.useHttps(HandshakeCertificates.Builder().heldCertificate(cert).build().sslSocketFactory())
        server.start(InetAddress.getByName("localhost"), 0)
    }

    @After fun stop() = server.close()

    private fun get(client: OkHttpClient) = client.newCall(Request.Builder().url(server.url("/status")).build()).execute()

    @Test fun `untrusted self-signed server is rejected by default`() {
        server.enqueue(MockResponse(body = "ok"))
        val error = runCatching { get(base) }.exceptionOrNull()
        assertTrue("expected TLS failure, got $error", error?.isTlsFailure() == true)
    }

    @Test fun `pinned certificate is accepted even without a matching host name`() {
        server.enqueue(MockResponse(body = "ok"))
        val pinned = base.forServer(ServerConnection(server.url("/").toString(), trustedCertSha256 = cert.certificate.sha256()))
        get(pinned).use { assertEquals("ok", it.body.string()) }
    }

    @Test fun `a different certificate than the pinned one is rejected`() {
        server.enqueue(MockResponse(body = "ok"))
        val other = HeldCertificate.Builder().commonName("other").build()
        val pinned = base.forServer(ServerConnection(server.url("/").toString(), trustedCertSha256 = other.certificate.sha256()))
        val error = runCatching { get(pinned) }.exceptionOrNull()
        assertTrue("expected TLS failure, got $error", error?.isTlsFailure() == true)
    }

    @Test fun `TLS failure is found when another address of the host refuses connections`() {
        // Like a dual-stack name (localhost -> 127.0.0.1 and ::1) where only one address listens:
        // OkHttp reports the last route's ConnectException and suppresses the TLS error.
        server.enqueue(MockResponse(body = "ok"))
        val dualStack = base.newBuilder()
            .dns { listOf(java.net.InetAddress.getByName("127.0.0.1"), java.net.InetAddress.getByName("127.0.0.2")) }
            .fastFallback(false)
            .build()
        val error = runCatching { get(dualStack) }.exceptionOrNull()
        assertTrue("expected TLS failure somewhere in $error", error?.isTlsFailure() == true)
    }

    @Test fun `TLS failure is found when it is only a suppressed exception`() {
        // What OkHttp throws when one address fails TLS and the next refuses the connection.
        val connect = java.net.ConnectException("Connection refused")
        connect.addSuppressed(javax.net.ssl.SSLHandshakeException("PKIX path building failed"))
        assertTrue(connect.isTlsFailure())
        assertTrue(com.absreader.sync.abs.AbsException.Network(connect).isTlsFailure())
        assertTrue(!java.io.IOException("timeout").isTlsFailure())
    }

    @Test fun `custom headers go only to the server host`() {
        server.enqueue(MockResponse(body = "ok"))
        val url = server.url("/").toString()
        val client = base.forServer(ServerConnection(url, cert.certificate.sha256(), mapOf("X-Proxy-Auth" to "secret")))
        get(client).close()
        assertEquals("secret", server.takeRequest().headers["X-Proxy-Auth"])
    }

    @Test fun `no options returns the shared client`() {
        assertTrue(base.forServer(ServerConnection("https://x")) === base)
    }

    @Test fun `probe reads the certificate without trusting it`() = runTest {
        server.enqueue(MockResponse(body = "ok"))
        val info = CertificateProbe(base).fetch(server.url("/").toString().trimEnd('/'))
        assertNotNull(info)
        assertEquals(cert.certificate.sha256(), info!!.sha256)
        assertTrue(info.selfSigned)
        assertTrue(info.subject.contains("CN=abs.home"))
    }

    @Test fun `probe returns null for unreachable servers`() = runTest {
        server.close()
        assertNull(CertificateProbe(base).fetch("https://localhost:1"))
    }

    @Test fun `fingerprints format as colon separated pairs`() {
        assertEquals("AB:CD:01", formatFingerprint("abcd01"))
    }
}
