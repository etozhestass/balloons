package org.icpclive.counter.contract

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.net.URI
import java.nio.file.Path
import kotlin.io.path.notExists
import kotlin.io.path.readText

@Serializable
data class CounterConfig(
    val sessionId: String,
    val balloonsUrl: String? = null,
    val counterUrl: String? = null,
) {
    init {
        require(sessionId.isNotBlank() && sessionId.length <= 128) { "Set a unique sessionId in counter.json" }
        if (counterUrl != null) {
            val uri = URI.create(counterUrl)
            require(uri.scheme in setOf("http", "https") && uri.host != null && uri.userInfo == null) {
                "counterUrl must be a public HTTP(S) URL without credentials"
            }
        }
    }

    companion object {
        fun load(directory: Path): CounterConfig? {
            val path = directory.resolve("counter.json")
            return if (path.notExists()) null else Json.decodeFromString<CounterConfig>(path.readText())
        }
    }
}

const val SYNC_PATH = "/api/internal/v1/counter/sync"
const val SYNC_TIMEOUT_MS = 6_000L

/** A null snapshot negotiates the replay generation without publishing stock. */
@Serializable
data class SyncRequest(
    val sessionId: String,
    val paletteVersion: String,
    val demo: Boolean = false,
    val generation: String? = null,
    val snapshot: SupplySnapshot? = null,
)

/** Absolute production after station losses. Only corrections need an operation ID. */
@Serializable
data class SupplySnapshot(
    val revision: Long,
    val supply: Map<String, Long>,
    val queueRank: Map<String, Int>,
    val operationId: String? = null,
)

@Serializable
data class SyncResponse(
    val acceptedRevision: Long,
    val demand: DeliveryDemand,
    val generation: String? = null,
    val operationAccepted: Boolean? = null,
)

/** Waiting solve times in order, grouped by canonical color. Issued includes delivered balloons. */
@Serializable
data class DeliveryDemand(
    val pendingMs: Map<String, List<Long>> = emptyMap(),
    val issued: Map<String, Int> = emptyMap(),
    val transitLost: Map<String, Long> = emptyMap(),
    val unassigned: Int = 0,
    val problemColors: Set<String> = emptySet(),
    val contestLoaded: Boolean = false,
    val contestStarted: Boolean = false,
)

@Serializable
data class SyncStatus(
    val status: String,
    val lastSyncMs: Long? = null,
    val pending: Boolean = false,
    val linked: Boolean = false,
)
