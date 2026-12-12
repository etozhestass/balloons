package org.icpclive.counter

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.icpclive.balloons.inflation.InflationPalette
import org.icpclive.counter.contract.CounterConfig
import org.icpclive.counter.contract.DeliveryDemand
import org.icpclive.counter.contract.SYNC_TIMEOUT_MS
import org.icpclive.counter.contract.SupplySnapshot
import org.icpclive.counter.contract.SyncRequest
import org.icpclive.counter.contract.SyncResponse
import org.icpclive.counter.contract.SyncStatus
import org.icpclive.counter.db.tables.records.CounterLinkRecord
import org.icpclive.counter.db.tables.references.COUNTER_CORRECTION
import org.icpclive.counter.db.tables.references.COUNTER_LINK
import org.jooq.DSLContext
import java.util.UUID

@Serializable
private data class Correction(
    val stationId: String,
    val command: InflationCommand,
    val snapshot: SupplySnapshot,
)

class SyncUnavailable : RuntimeException()

class InflationRepository(
    private val database: CounterDatabase,
    private val palette: InflationPalette,
    private val config: CounterConfig?,
    private val demo: Boolean,
    private val now: () -> Long = System::currentTimeMillis,
) {
    internal val changes = Channel<Unit>(Channel.CONFLATED)
    private val decisions = MutableStateFlow(0L)

    @Volatile
    internal var conflict = false

    init {
        database.transaction { db ->
            val link = db.fetchOne(COUNTER_LINK)
            if (link == null) {
                db.insertInto(COUNTER_LINK)
                    .set(COUNTER_LINK.ID, 1).set(COUNTER_LINK.SESSION_ID, config?.sessionId)
                    .set(COUNTER_LINK.PALETTE_VERSION, palette.version).execute()
            } else {
                require(link.paletteVersion == palette.version) {
                    "Palette changed. Use the original palette or a fresh Counter directory."
                }
                require(link.sessionId == null || link.sessionId == config?.sessionId) {
                    "This Counter database belongs to another session. Use a fresh directory for a new tour."
                }
                if (link.sessionId == null && config != null) {
                    link.sessionId = config.sessionId
                    link.update()
                }
            }
        }
    }

    // The singleton link row serializes station assignments and snapshots. Never hold it over HTTP.
    private suspend fun <T> locked(action: (DSLContext, CounterLinkRecord) -> T): T =
        withContext(Dispatchers.IO) {
            database.transaction { db ->
                val link = db.selectFrom(COUNTER_LINK).forUpdate().fetchSingle()
                val result = action(db, link)
                if (link.touched()) link.update()
                result
            }
        }

    private fun CounterLinkRecord.status(): SyncStatus {
        val last = lastSyncMs
        val status =
            when {
                config == null -> "standalone"
                conflict -> "conflict"
                last == null -> "waiting"
                now() - last !in 0 until SYNC_TIMEOUT_MS -> "offline"
                else -> "online"
            }
        return SyncStatus(status, last, pending != null, snapshot != null)
    }

    private fun CounterLinkRecord.currentDemand(): DeliveryDemand {
        val current = demand?.let { Json.decodeFromString<DeliveryDemand>(it) } ?: DeliveryDemand()
        // Keep previously spent stock, but never make more live assignments from an obsolete feed.
        return if (status().status == "online") {
            current
        } else {
            current.copy(pendingMs = emptyMap(), unassigned = 0, contestLoaded = false)
        }
    }

    suspend fun apply(
        stationId: String,
        command: InflationCommand,
    ): InflationView {
        var waitingFor: UUID? = null
        val view =
            locked { db, link ->
                val status = link.status()
                if (status.pending && command.type in setOf("undo", "loss", "stock")) throw SyncUnavailable()

                StationEngine.execute(db, stationId, command, palette, link.currentDemand(), status) { color, next ->
                    val published = link.snapshot?.let { Json.decodeFromString<SupplySnapshot>(it) } ?: return@execute false
                    // Unpublished production can be corrected locally, even during an outage.
                    if (next.supply.getValue(color) >= (published.supply[color] ?: 0L)) return@execute false
                    if (status.status != "online") throw SyncUnavailable()
                    val id = if (command.type == "loss") UUID.fromString(command.operationId) else UUID.randomUUID()
                    if (db.fetchExists(COUNTER_CORRECTION, COUNTER_CORRECTION.OPERATION_ID.eq(id))) throw StationConflict()
                    val candidate = next.copy(revision = published.revision + 1, operationId = id.toString())
                    link.pending = Json.encodeToString(Correction(stationId, command, candidate))
                    waitingFor = id
                    true
                }
            }
        if (command.type != "sync") changes.trySend(Unit)
        if (view != null) return view

        // A timeout leaves the command durable. The same UUID will be retried by the background worker.
        val id = checkNotNull(waitingFor)
        var accepted: Boolean? = null
        withTimeoutOrNull(5_000L) {
            decisions.first {
                accepted = locked { db, _ -> db.fetchOne(COUNTER_CORRECTION, COUNTER_CORRECTION.OPERATION_ID.eq(id))?.accepted }
                accepted != null
            }
        }
        if (accepted == null) throw SyncUnavailable()
        if (accepted == false) throw StationConflict()
        return apply(stationId, InflationCommand("sync"))
    }

    internal fun hello() = SyncRequest(checkNotNull(config).sessionId, palette.version, demo)

    internal suspend fun outbound(): SyncRequest =
        locked { db, link ->
            val request = hello().copy(generation = link.generation)
            val correction = link.pending?.let { Json.decodeFromString<Correction>(it) }
            if (correction != null) return@locked request.copy(snapshot = correction.snapshot)
            val previous = link.snapshot?.let { Json.decodeFromString<SupplySnapshot>(it) }
            val next = StationEngine.snapshot(db, palette, link.currentDemand()).copy(revision = previous?.revision ?: 0L)
            if (previous == next) return@locked request.copy(snapshot = previous)
            val snapshot = next.copy(revision = next.revision + 1)
            // This is already a ceiling on local corrections even if the response is lost.
            link.snapshot = Json.encodeToString(snapshot)
            request.copy(snapshot = snapshot)
        }

    internal suspend fun receive(
        request: SyncRequest,
        response: SyncResponse,
    ) {
        val resolved =
            locked { db, link ->
                require(demo == (response.generation != null)) { "Mismatched replay mode" }
                val sent = request.snapshot
                if (sent == null) {
                    if (demo && link.generation != null && link.generation != response.generation) {
                        db.deleteFrom(COUNTER_CORRECTION).execute()
                        StationEngine.reset(db, keepSettings = true)
                        link.snapshot = null
                        link.pending = null
                    }
                    link.generation = response.generation
                    val previous = link.snapshot?.let { Json.decodeFromString<SupplySnapshot>(it) }
                    val pending = link.pending?.let { Json.decodeFromString<Correction>(it) }
                    require(response.acceptedRevision <= (pending?.snapshot?.revision ?: previous?.revision ?: 0L)) {
                        "Balloons already has newer stock for this session"
                    }
                } else {
                    require(request.generation == response.generation && link.generation == request.generation)
                    if (sent.operationId == null) {
                        require(response.acceptedRevision == sent.revision) { "Stock revision mismatch" }
                    } else {
                        val correction = Json.decodeFromString<Correction>(checkNotNull(link.pending))
                        require(correction.snapshot == sent)
                        val accepted = requireNotNull(response.operationAccepted)
                        if (accepted) {
                            require(response.acceptedRevision == sent.revision)
                            StationEngine.execute(
                                db,
                                correction.stationId,
                                correction.command,
                                palette,
                                link.currentDemand(),
                                link.status(),
                                approved = true,
                            )
                            link.snapshot = Json.encodeToString(sent)
                        }
                        db.insertInto(COUNTER_CORRECTION)
                            .set(COUNTER_CORRECTION.OPERATION_ID, UUID.fromString(sent.operationId))
                            .set(COUNTER_CORRECTION.ACCEPTED, accepted).execute()
                        link.pending = null
                    }
                }
                if (response.demand.contestStarted) StationEngine.contestStarted(db)
                link.demand = Json.encodeToString(response.demand)
                link.lastSyncMs = now()
                sent?.operationId != null
            }
        conflict = false
        if (resolved) {
            decisions.value++
            changes.trySend(Unit)
        }
    }
}
