package org.icpclive.counter

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.icpclive.counter.contract.SYNC_PATH
import org.icpclive.counter.contract.SyncRequest
import org.icpclive.counter.contract.SyncResponse
import org.slf4j.LoggerFactory
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

class CounterSync(
    private val repository: InflationRepository,
    url: String,
    private val token: String,
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val endpoint =
        URI.create(url.trimEnd('/') + SYNC_PATH).also {
            require(
                it.scheme in setOf("http", "https") && it.host != null && it.userInfo == null && it.query == null && it.fragment == null,
            ) {
                "Expected an HTTP(S) base URL for balloonsUrl"
            }
        }

    suspend fun run() {
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build().use { client ->
            var hello = true
            var error: String? = null
            while (currentCoroutineContext().isActive) {
                try {
                    if (hello) {
                        exchange(client, repository.hello())
                        hello = false
                    }
                    exchange(client, repository.outbound(), refreshReplay = true)
                    if (error != null) logger.info("Balloons synchronization restored")
                    error = null
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (failure: Exception) {
                    if (failure is IllegalArgumentException) {
                        hello = true
                        repository.conflict = true
                    }
                    val detail = failure.message ?: failure.javaClass.simpleName
                    if (error != detail) logger.warn("Balloons synchronization failed: {}", detail)
                    error = detail
                }
                withTimeoutOrNull(2_000L) { repository.changes.receive() }
            }
        }
    }

    private suspend fun exchange(
        client: HttpClient,
        request: SyncRequest,
        refreshReplay: Boolean = false,
    ) {
        val http =
            HttpRequest.newBuilder(endpoint)
                .timeout(Duration.ofSeconds(2))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer $token")
                .POST(HttpRequest.BodyPublishers.ofString(Json.encodeToString(request))).build()
        val response = runInterruptible(Dispatchers.IO) { client.send(http, HttpResponse.BodyHandlers.ofString()) }
        val code = response.statusCode()
        // Replay restarts invalidate the old snapshot. Negotiate once before reporting a configuration error.
        if (code == 409 && request.demo && refreshReplay) {
            exchange(client, repository.hello())
            exchange(client, repository.outbound())
            return
        }
        if (code in 400..499) throw IllegalArgumentException("HTTP $code (check token, session, palette and replay mode)")
        if (code != 200) throw IOException("HTTP $code")
        repository.receive(request, Json.decodeFromString<SyncResponse>(response.body()))
    }
}
