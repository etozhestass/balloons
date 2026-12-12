package org.icpclive.balloons.counter

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.icpclive.balloons.db.DatabaseConfig
import org.icpclive.balloons.db.tables.records.CounterStateRecord
import org.icpclive.balloons.db.tables.references.BALLOON
import org.icpclive.balloons.db.tables.references.COUNTER_RECEIPT
import org.icpclive.balloons.db.tables.references.COUNTER_STATE
import org.icpclive.balloons.db.tables.references.RETIRED_COUNTER_SESSION
import org.icpclive.balloons.db.tables.references.TRANSIT_LOSS
import org.icpclive.balloons.event.Balloon
import org.icpclive.balloons.event.State
import org.icpclive.balloons.inflation.InflationPalette
import org.icpclive.counter.InflationCommand
import org.icpclive.counter.InflationView
import org.icpclive.counter.StationEngine
import org.icpclive.counter.contract.SYNC_TIMEOUT_MS
import org.icpclive.counter.contract.SupplySnapshot
import org.icpclive.counter.contract.SyncRequest
import org.icpclive.counter.contract.SyncResponse
import org.icpclive.counter.contract.SyncStatus
import org.jooq.DSLContext
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import java.sql.DriverManager
import java.util.UUID

internal class CounterConflict : RuntimeException()

/** The local delivery projection. All runtime calls run under the same EventStream mutex as pickup. */
class CounterRepository(
    private val config: DatabaseConfig,
    private val sessionId: String?,
    private val palette: InflationPalette,
    private val demo: Boolean = false,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    init {
        transaction { db ->
            if (sessionId == null) {
                StationEngine.install(db)
                return@transaction
            }
            val active = db.selectFrom(COUNTER_STATE).forUpdate().fetchOne()
            if (!demo) {
                check(!db.fetchExists(RETIRED_COUNTER_SESSION, RETIRED_COUNTER_SESSION.SESSION_ID.eq(sessionId))) {
                    "Counter session '$sessionId' was reset. Set a new sessionId in both counter.json files."
                }
                check(active == null || (active.sessionId == sessionId && active.paletteVersion == palette.version)) {
                    "The current contest uses a different Counter session or palette. Restore its configuration or run reset-contest."
                }
            }
            if (active == null || demo) {
                // A replay always starts a new generation and clears delivery data before serving requests.
                db.insertInto(COUNTER_STATE, COUNTER_STATE.ID, COUNTER_STATE.SESSION_ID, COUNTER_STATE.PALETTE_VERSION)
                    .values(1, sessionId, palette.version).onDuplicateKeyUpdate()
                    .set(COUNTER_STATE.SESSION_ID, sessionId).set(COUNTER_STATE.PALETTE_VERSION, palette.version).execute()
            }
        }
    }

    private fun <T> transaction(action: (DSLContext) -> T): T =
        DriverManager.getConnection(config.toJdbcUrl()).use { connection ->
            DSL.using(connection, SQLDialect.H2).transactionResult { tx -> action(tx.dsl()) }
        }

    // Only embedded stations run without an external session. Never fall back to them
    // when a linked session has been retired or has not published any stock yet.
    private suspend fun <T> withSession(action: (DSLContext, CounterStateRecord?) -> T): T =
        withContext(Dispatchers.IO) {
            transaction { db ->
                if (sessionId == null) return@transaction action(db, null)
                val active = db.selectFrom(COUNTER_STATE).where(COUNTER_STATE.SESSION_ID.eq(sessionId)).forUpdate().fetchOne()
                action(db, active ?: throw CounterConflict())
            }
        }

    internal suspend fun inflation(
        state: State,
        station: String,
        command: InflationCommand,
    ): InflationView =
        withSession { db, active ->
            check(active == null)
            val demand = DeliveryInventory(db, state, palette).demand()
            StationEngine.apply(db, station, command, palette, demand)
        }

    internal suspend fun contestStarted() =
        withSession { db, active ->
            if (active == null) {
                StationEngine.contestStarted(db)
            } else if (active.contestStarted != true) {
                active.contestStarted = true
                active.update()
            }
        }

    private fun CounterStateRecord.supply() = snapshot?.let { Json.decodeFromString<SupplySnapshot>(it) }

    internal suspend fun deliveryStock(state: State): DeliveryStock =
        withSession { db, active ->
            val inventory = DeliveryInventory(db, state, palette)
            if (active == null) return@withSession inventory.stock(StationEngine.snapshot(db, palette, inventory.demand()))
            val snapshot = active.supply()
            val lastSync = active.lastSyncMs
            val status =
                when {
                    snapshot == null || lastSync == null -> "waiting"
                    nowMs() - lastSync !in 0 until SYNC_TIMEOUT_MS -> "offline"
                    else -> "online"
                }
            inventory.stock(snapshot, SyncStatus(status, lastSync, linked = snapshot != null))
        }

    internal suspend fun sync(
        state: State,
        generation: String?,
        request: SyncRequest,
    ): SyncResponse {
        if (request.sessionId != sessionId || request.paletteVersion != palette.version || request.demo != demo) throw CounterConflict()
        if (demo && generation.isNullOrEmpty()) throw CounterConflict()
        val incoming = request.snapshot
        if ((incoming != null || request.generation != null) && request.generation != generation) throw CounterConflict()
        if (incoming != null) {
            require(incoming.revision > 0)
            require(incoming.supply.all { (color, quantity) -> quantity >= 0 && palette.key(color) == color })
            require(incoming.queueRank.all { (color, rank) -> rank >= 0 && palette.key(color) == color })
        }

        return withSession { db, active ->
            checkNotNull(active)
            val inventory = DeliveryInventory(db, state, palette)
            val current = active.supply()
            var revision = current?.revision ?: 0L
            var decision: Boolean? = null
            if (incoming != null) {
                val operation = incoming.operationId?.let(UUID::fromString)
                val receipt = operation?.let { db.fetchOne(COUNTER_RECEIPT, COUNTER_RECEIPT.OPERATION_ID.eq(it)) }
                if (receipt != null) {
                    if (Json.decodeFromString<SupplySnapshot>(receipt.snapshot) != incoming) throw CounterConflict()
                    decision = receipt.accepted
                } else if (incoming.revision <= revision) {
                    if (incoming != current) throw CounterConflict()
                } else {
                    // Missing colors in a full snapshot mean zero. Existing manual overdrafts
                    // must not block increases for this or any other color.
                    val decreases = current?.supply.orEmpty().filter { (color, old) -> (incoming.supply[color] ?: 0L) < old }
                    if (decreases.isNotEmpty() && operation == null) throw CounterConflict()
                    val encoded = Json.encodeToString(incoming)
                    if (operation != null) {
                        decision = decreases.keys.all { color -> (incoming.supply[color] ?: 0L) >= inventory.spent(color) }
                        db.insertInto(COUNTER_RECEIPT).set(COUNTER_RECEIPT.OPERATION_ID, operation)
                            .set(COUNTER_RECEIPT.SNAPSHOT, encoded).set(COUNTER_RECEIPT.ACCEPTED, decision).execute()
                    }
                    if (decision != false) {
                        active.snapshot = encoded
                        revision = incoming.revision
                    }
                }
                active.lastSyncMs = nowMs()
                active.update()
            }
            SyncResponse(revision, inventory.demand(active.contestStarted == true), generation, decision)
        }
    }

    /** A transit loss and the reopened request commit together, even when Counter is offline. */
    internal suspend fun loseInTransit(
        balloon: Balloon,
        volunteerId: Long,
        pickupId: UUID,
    ): Boolean =
        withSession { db, active ->
            val held =
                BALLOON.VOLUNTEER_ID.eq(volunteerId)
                    .and(BALLOON.TEAM_ID.eq(balloon.teamId)).and(BALLOON.PROBLEM_ID.eq(balloon.problemId))
                    .and(BALLOON.DELIVERED.eq(false)).and(BALLOON.TRACK_STOCK.eq(true))
            val color = db.select(BALLOON.STOCK_COLOR).from(BALLOON).where(held).forUpdate().fetchOne()?.value1()
            if (color == null || db.fetchExists(TRANSIT_LOSS, TRANSIT_LOSS.PICKUP_ID.eq(pickupId))) return@withSession false
            val lost = db.fetchCount(TRANSIT_LOSS, TRANSIT_LOSS.COLOR.eq(color))
            val supply = if (active == null) StationEngine.supply(db) else active.supply()?.supply.orEmpty()
            if ((supply[color] ?: 0L) <= lost) return@withSession false
            db.insertInto(TRANSIT_LOSS).set(TRANSIT_LOSS.PICKUP_ID, pickupId).set(TRANSIT_LOSS.COLOR, color)
                .set(TRANSIT_LOSS.VOLUNTEER_ID, volunteerId).set(TRANSIT_LOSS.TEAM_ID, balloon.teamId)
                .set(TRANSIT_LOSS.PROBLEM_ID, balloon.problemId).execute()
            val updated =
                db.update(BALLOON).setNull(BALLOON.VOLUNTEER_ID).setNull(BALLOON.BATCH_ID)
                    .setNull(BALLOON.TRACK_STOCK).setNull(BALLOON.STOCK_COLOR).where(held).execute()
            check(updated == 1)
            true
        }
}
