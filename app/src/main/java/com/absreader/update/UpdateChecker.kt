package com.absreader.update

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.contentLength
import io.ktor.http.isSuccess
import io.ktor.utils.io.readAvailable
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.io.File
import java.io.IOException
import java.security.MessageDigest

@Serializable
data class GitHubRelease(
    @SerialName("tag_name") val tagName: String,
    val name: String? = null,
    val body: String? = null,
    @SerialName("html_url") val htmlUrl: String? = null,
    val draft: Boolean = false,
    val prerelease: Boolean = false,
    val assets: List<GitHubAsset> = emptyList(),
)

@Serializable
data class GitHubAsset(
    val name: String,
    val size: Long = 0,
    @SerialName("browser_download_url") val downloadUrl: String,
    /** "sha256:<hex>", when GitHub has computed it. */
    val digest: String? = null,
)

/** A release newer than the installed app, with the APK to install. */
data class AvailableUpdate(
    val version: String,
    val notes: String,
    val pageUrl: String?,
    val apk: GitHubAsset,
)

class UpdateException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * Reads the latest release of a public GitHub repository and downloads its APK. GitHub's
 * "latest" release is never a draft or a prerelease.
 */
class UpdateChecker(
    private val http: HttpClient,
    private val repo: String,
    private val installedVersion: String,
    /** The installed build's flavor (BuildConfig.FLAVOR): it updates from its own APK, see [UpdateAssets]. */
    private val flavor: String = "foss",
) {
    /** The newer release, or null when the installed version is current. */
    suspend fun check(): AvailableUpdate? {
        val response = try {
            http.get("https://api.github.com/repos/$repo/releases/latest") {
                header(HttpHeaders.Accept, "application/vnd.github+json")
            }
        } catch (e: IOException) {
            throw UpdateException("Couldn't reach GitHub. Check your connection.", e)
        }
        when {
            response.status.value == 404 -> return null // No releases yet.
            response.status.value == 403 || response.status.value == 429 ->
                throw UpdateException("GitHub is limiting requests. Try again later.")
            !response.status.isSuccess() -> throw UpdateException("GitHub returned HTTP ${response.status.value}.")
        }
        val release: GitHubRelease = response.body()
        if (release.draft || release.prerelease) return null
        val latest = Version.parse(release.tagName) ?: return null
        val installed = Version.parse(installedVersion) ?: return null
        if (latest <= installed) return null
        val apk = UpdateAssets.pick(release.assets, flavor)
            ?: throw UpdateException("Release ${release.tagName} has no APK attached for this build.")
        return AvailableUpdate(
            version = latest.toString(),
            notes = release.body.orEmpty().trim(),
            pageUrl = release.htmlUrl,
            apk = apk,
        )
    }

    /**
     * Downloads [asset] to [dest], checking its size and, when GitHub published one, its SHA-256.
     * Writes to a temp file first so a partial download never looks complete.
     */
    suspend fun download(asset: GitHubAsset, dest: File, onProgress: (read: Long, total: Long) -> Unit) {
        val tmp = File(dest.parentFile, dest.name + ".part")
        val sha = MessageDigest.getInstance("SHA-256")
        try {
            tmp.parentFile?.mkdirs()
            http.prepareGet(asset.downloadUrl) {
                timeout { requestTimeoutMillis = Long.MAX_VALUE }
            }.execute { response ->
                if (!response.status.isSuccess()) throw UpdateException("Download failed (HTTP ${response.status.value}).")
                val total = response.contentLength()?.takeIf { it > 0 } ?: asset.size
                val channel = response.bodyAsChannel()
                tmp.outputStream().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    var read = 0L
                    while (true) {
                        val n = channel.readAvailable(buffer, 0, buffer.size)
                        if (n == -1) break
                        if (n == 0) continue
                        out.write(buffer, 0, n)
                        sha.update(buffer, 0, n)
                        read += n
                        onProgress(read, total)
                    }
                }
            }
            if (asset.size > 0 && tmp.length() != asset.size) throw UpdateException("The download was incomplete. Try again.")
            val expected = asset.digest?.takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:")
            val actual = sha.digest().joinToString("") { "%02x".format(it) }
            if (expected != null && !expected.equals(actual, ignoreCase = true)) {
                throw UpdateException("The download didn't match the release's checksum. Try again.")
            }
            dest.delete()
            if (!tmp.renameTo(dest)) throw UpdateException("Couldn't save the update.")
        } catch (e: Throwable) {
            tmp.delete()
            if (e is IOException && e !is UpdateException) throw UpdateException("The download failed. Check your connection.", e)
            throw e
        }
    }
}

/** A dotted numeric version like 0.7.0; a leading "v" and any "-suffix" are ignored. */
data class Version(val parts: List<Int>) : Comparable<Version> {
    override fun compareTo(other: Version): Int {
        for (i in 0 until maxOf(parts.size, other.parts.size)) {
            val c = parts.getOrElse(i) { 0 }.compareTo(other.parts.getOrElse(i) { 0 })
            if (c != 0) return c
        }
        return 0
    }

    override fun toString() = parts.joinToString(".")

    companion object {
        fun parse(text: String): Version? {
            val core = text.trim().removePrefix("v").removePrefix("V").substringBefore('-').substringBefore('+')
            val parts = core.split('.').map { it.toIntOrNull() ?: return null }
            return if (parts.isEmpty()) null else Version(parts)
        }
    }
}
