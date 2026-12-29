package com.absreader.net

import okhttp3.ConnectionPool
import okhttp3.Interceptor
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** Per-server connection options: a pinned self-signed certificate and extra headers (e.g. for an auth proxy). */
data class ServerConnection(
    val baseUrl: String,
    /** SHA-256 of the server certificate the user chose to trust, as lowercase hex. */
    val trustedCertSha256: String? = null,
    val headers: Map<String, String> = emptyMap(),
) {
    val host: String? get() = runCatching { java.net.URI(baseUrl).host }.getOrNull()
}

fun X509Certificate.sha256(): String =
    MessageDigest.getInstance("SHA-256").digest(encoded).joinToString("") { "%02x".format(it) }

/** Formats a hex fingerprint as `AB:CD:…` for display. */
fun formatFingerprint(hex: String): String = hex.uppercase().chunked(2).joinToString(":")

/**
 * Accepts anything the system trusts, plus exactly one pinned leaf certificate. A pinned
 * certificate is accepted regardless of its issuer, which is what makes self-signed servers work.
 */
class PinningTrustManager(private val system: X509TrustManager, private val pinSha256: String) : X509TrustManager {
    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = system.checkClientTrusted(chain, authType)

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        if (chain.firstOrNull()?.sha256() == pinSha256) return
        try {
            system.checkServerTrusted(chain, authType)
        } catch (e: CertificateException) {
            throw CertificateException("Server certificate isn't trusted and doesn't match the one you approved.", e)
        }
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = system.acceptedIssuers

    companion object {
        fun systemTrustManager(): X509TrustManager {
            val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            factory.init(null as KeyStore?)
            return factory.trustManagers.filterIsInstance<X509TrustManager>().first()
        }
    }
}

/** Header lines are `Name: value`, one per line. Blank lines and lines starting with # are ignored. */
object HeaderParser {
    private val token = Regex("^[!#$%&'*+.^_`|~0-9A-Za-z-]+$")

    fun parse(text: String): Result<Map<String, String>> = runCatching {
        text.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.associate { line ->
            val i = line.indexOf(':')
            require(i > 0) { "“$line” should look like Name: value" }
            val name = line.substring(0, i).trim()
            require(token.matches(name)) { "“$name” isn't a valid header name" }
            require(!name.equals("Authorization", ignoreCase = true)) { "Authorization is set by the app" }
            name to line.substring(i + 1).trim()
        }
    }

    fun format(headers: Map<String, String>): String = headers.entries.joinToString("\n") { "${it.key}: ${it.value}" }
}

/** Builds an OkHttp client that honours [connection], derived from [base] so pools and timeouts are shared. */
fun OkHttpClient.forServer(connection: ServerConnection): OkHttpClient {
    if (connection.trustedCertSha256 == null && connection.headers.isEmpty()) return this
    val builder = newBuilder()
    connection.trustedCertSha256?.let { pin ->
        val tm = PinningTrustManager(PinningTrustManager.systemTrustManager(), pin)
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }
        builder.sslSocketFactory(ssl.socketFactory, tm)
        val default: HostnameVerifier = HttpsURLConnection.getDefaultHostnameVerifier()
        // Self-signed certificates often don't name the host (e.g. a LAN IP), so the pin stands in for it.
        builder.hostnameVerifier { host, session ->
            default.verify(host, session) ||
                (session.peerCertificates.firstOrNull() as? X509Certificate)?.sha256() == pin
        }
    }
    if (connection.headers.isNotEmpty()) {
        val host = connection.host
        builder.addInterceptor(Interceptor { chain ->
            val request = chain.request()
            if (host != null && request.url.host.equals(host, ignoreCase = true)) {
                val withHeaders = request.newBuilder()
                connection.headers.forEach { (k, v) -> withHeaders.header(k, v) }
                chain.proceed(withHeaders.build())
            } else {
                chain.proceed(request)
            }
        })
    }
    return builder.build()
}

/**
 * A client like this one with connections of its own, for audio. Over HTTP/2 every request to the
 * server shares one connection, and a player that has buffered enough stops reading its file: a
 * server or proxy may then hold back the answers to everything else (saving the position, loading
 * the library) until the player reads on.
 */
fun OkHttpClient.withOwnConnections(): OkHttpClient = newBuilder().connectionPool(ConnectionPool()).build()

/**
 * True if [this] or anything it wraps is a TLS trust failure. OkHttp tries every address of a
 * host, so when a dual-stack name fails TLS on one address and can't connect on another, the TLS
 * error is only attached as a suppressed exception of the last failure.
 */
fun Throwable.isTlsFailure(): Boolean {
    val seen = HashSet<Throwable>()
    fun visit(t: Throwable?): Boolean {
        if (t == null || !seen.add(t)) return false
        if (t is javax.net.ssl.SSLException || t is CertificateException) return true
        return visit(t.cause) || t.suppressed.any { visit(it) }
    }
    return visit(this)
}

/**
 * Whether [url] is on the server at [serverUrl]: same scheme, host, port and path prefix. A plain
 * string prefix check also matched hosts like `abs.example.com.evil.net`, which would get the
 * user's token (tracker cover URLs come from third-party search results).
 */
fun isOnServer(url: okhttp3.HttpUrl, serverUrl: String): Boolean {
    val server = serverUrl.toHttpUrlOrNull() ?: return false
    if (url.scheme != server.scheme || !url.host.equals(server.host, ignoreCase = true) || url.port != server.port) return false
    val base = server.encodedPath.trimEnd('/')
    return base.isEmpty() || url.encodedPath == base || url.encodedPath.startsWith("$base/")
}
