package com.absreader.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.security.cert.X509Certificate
import java.text.DateFormat
import javax.inject.Inject
import javax.inject.Singleton
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/** What the user sees before deciding to trust a certificate. */
data class CertificateInfo(
    val sha256: String,
    val subject: String,
    val issuer: String,
    val validUntil: String,
    val selfSigned: Boolean,
)

/**
 * Reads a server's certificate without trusting it, so the user can decide. The connection made
 * here sends no credentials and its response is discarded.
 */
@Singleton
class CertificateProbe @Inject constructor(private val base: OkHttpClient) {
    suspend fun fetch(baseUrl: String): CertificateInfo? = withContext(Dispatchers.IO) {
        var seen: X509Certificate? = null
        val recorder = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                seen = chain.firstOrNull()
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(recorder), null) }
        val client = base.newBuilder()
            .sslSocketFactory(ssl.socketFactory, recorder)
            .hostnameVerifier { _, _ -> true }
            .build()
        runCatching {
            client.newCall(Request.Builder().url("$baseUrl/status").head().build()).execute().close()
        }
        seen?.let { cert ->
            CertificateInfo(
                sha256 = cert.sha256(),
                subject = cert.subjectX500Principal.name,
                issuer = cert.issuerX500Principal.name,
                validUntil = DateFormat.getDateInstance(DateFormat.MEDIUM).format(cert.notAfter),
                selfSigned = cert.subjectX500Principal == cert.issuerX500Principal,
            )
        }
    }
}
