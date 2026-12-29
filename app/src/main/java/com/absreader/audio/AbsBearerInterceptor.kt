package com.absreader.audio

import com.absreader.sync.abs.AbsClient
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response

/**
 * Adds the account's current token to every request made outside [AbsClient] (audio streams and
 * audio file downloads), refreshing it once on a 401.
 */
internal class AbsBearerInterceptor(private val client: AbsClient) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val token = runBlocking { client.accessToken() }
        val response = chain.proceed(chain.request().withToken(token))
        if (response.code != 401) return response
        response.close()
        val refreshed = runCatching { runBlocking { client.refreshAccessToken() } }.getOrDefault(false)
        val retryToken = if (refreshed) runBlocking { client.accessToken() } else token
        return chain.proceed(chain.request().withToken(retryToken))
    }

    private fun Request.withToken(token: String?): Request =
        if (token == null) this else newBuilder().header("Authorization", "Bearer $token").build()
}
