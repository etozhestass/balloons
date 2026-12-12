package org.icpclive.counter

import kotlinx.serialization.Serializable
import org.icpclive.balloons.inflation.InflationPalette
import org.icpclive.counter.contract.SyncStatus
import org.icpclive.counter.station.db.tables.records.InflationBatchRecord
import org.icpclive.counter.station.db.tables.records.InflationPlanRecord
import org.icpclive.counter.station.db.tables.records.InflationStationRecord
import org.jooq.DSLContext
import org.jooq.impl.DSL
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import org.icpclive.counter.station.db.tables.references.INFLATION_BATCH as B
import org.icpclive.counter.station.db.tables.references.INFLATION_DEFERRAL as D
import org.icpclive.counter.station.db.tables.references.INFLATION_LOSS as L
import org.icpclive.counter.station.db.tables.references.INFLATION_STATION as S
import org.icpclive.counter.station.db.tables.references.INFLATION_STOCK as K
import org.icpclive.counter.station.db.tables.references.INFLATION_TARGET as T

@Serializable
data class InflationCommand(
    val type: String,
    val batchId: String? = null,
    val quantity: Int? = null,
    val color: String? = null,
    val expected: Int? = null,
    val batchSize: Int? = null,
    val skipLength: Int? = null,
    val operationId: String? = null,
    val targets: Map<String, Int>? = null,
    val revision: Long? = null,
)

class StationConflict : RuntimeException()

internal class InflationInventory(
    db: DSLContext,
) {
    val stock = db.select(K.COLOR, K.QUANTITY).from(K).fetch().associate { it.value1()!! to it.value2()!! }
    private val produced =
        db.select(B.COLOR, DSL.sum(B.CONFIRMED)).from(B).where(B.STATUS.eq("done")).groupBy(B.COLOR)
            .fetch().associate { it.value1()!! to it.value2()!!.toLong() }
    val lost =
        db.select(L.COLOR, DSL.sum(L.QUANTITY)).from(L).groupBy(L.COLOR)
            .fetch().associate { it.value1()!! to it.value2()!!.toLong() }
    val netProduced = (produced.keys + lost.keys).associateWith { (produced[it] ?: 0L) - (lost[it] ?: 0L) }
    val supply = (stock.keys + netProduced.keys).associateWith { (stock[it] ?: 0).toLong() + (netProduced[it] ?: 0L) }
}

internal class InflationSupply(
    private val db: DSLContext,
    private val demand: InflationDemand,
) {
    private val inventory = InflationInventory(db)
    private val delivery = demand.delivery
    private val keys =
        inventory.stock.keys + inventory.netProduced.keys + delivery.issued.keys +
            delivery.transitLost.keys + delivery.problemColors + delivery.pendingMs.keys
    val supply = inventory.supply
    val lost = keys.associateWith { (inventory.lost[it] ?: 0L) + (delivery.transitLost[it] ?: 0L) }
    private val net = keys.associateWith { (inventory.netProduced[it] ?: 0L) - (delivery.transitLost[it] ?: 0L) }
    val free =
        keys.associateWith {
            (supply[it] ?: 0L) - (delivery.issued[it] ?: 0) - (delivery.transitLost[it] ?: 0L)
        }

    fun queue(
        active: List<InflationBatch>,
        deferrals: Map<String, ColorDeferral>,
        previous: String?,
        targets: Map<String, PreparationTarget> = emptyMap(),
    ): List<ColorQueue> = demand.queue(inventory.stock, net, free, active, deferrals, previous, targets)

    fun queueRanks(): Map<String, Int> {
        val active = db.activeBatches()
        val ranks = active.associate { it.color to 0 }.toMutableMap()
        for (station in db.selectFrom(S).where(S.PAUSED.eq(false)).fetch()) {
            val queue = queue(active, db.deferrals(station), station.lastColor)
            queue.asSequence().filter { it.remaining > 0 && it.deferredFor == 0L }.forEachIndexed { index, row ->
                ranks.merge(row.color, index + 1, ::minOf)
            }
        }
        return ranks
    }
}

private fun DSLContext.activeBatches(): List<InflationBatch> =
    select(B.ID, S.NUMBER, B.COLOR, B.PLANNED, B.PREPARATION).from(B).join(S).on(S.ID.eq(B.STATION_ID))
        .where(B.STATUS.eq("active")).orderBy(S.NUMBER).fetch {
            InflationBatch(it.value1()!!, it.value2()!!, it.value3()!!, it.value4()!!, 0, it.value5()!!)
        }

private fun DSLContext.deferrals(station: InflationStationRecord): Map<String, ColorDeferral> =
    selectFrom(D).where(D.STATION_ID.eq(station.id).and(D.RESUME_AFTER.gt(station.completed)))
        .fetch().associate { it.color to ColorDeferral(it.resumeAfter - station.completed!!, it.preparation == true) }

internal class StationSession(
    private val db: DSLContext,
    private val station: InflationStationRecord,
    private val palette: InflationPalette,
    private val demand: InflationDemand,
    private val plan: InflationPlanRecord,
    private val sync: SyncStatus,
    private val deferDecrease: (String, Int) -> Boolean,
    private val approved: Boolean = false,
) {
    private val number = checkNotNull(station.number)
    private val now = OffsetDateTime.now(ZoneOffset.UTC)

    private var targets = db.selectFrom(T).fetch().associate { it.color to PreparationTarget(it.quantity, it.issuedBefore!!) }
    private val preparing get() = targets.isNotEmpty()

    private fun replaceTargets(next: Map<String, PreparationTarget>) {
        db.deleteFrom(T).execute()
        for ((key, target) in next) {
            db.insertInto(T, T.COLOR, T.QUANTITY, T.ISSUED_BEFORE).values(key, target.quantity, target.issuedBefore).execute()
        }
        // Preserve deliberate skips of live orders when the operator ends preparation.
        db.deleteFrom(D).where(D.PREPARATION.eq(true).and(D.COLOR.notIn(next.keys))).execute()
        targets = next
        plan.revision = plan.revision!! + 1
    }

    private fun prepare(command: InflationCommand) {
        if (command.revision != plan.revision) throw StationConflict()
        val next = mutableMapOf<String, Int>()
        for ((value, count) in requireNotNull(command.targets)) {
            val key = requireNotNull(palette.key(value))
            require(key in palette.colors || key in demand.delivery.problemColors || key in targets)
            require(count >= 0 && next.put(key, count) == null)
        }
        val positive = next.filterValues { it > 0 }
        require(positive.isNotEmpty())
        if (!preparing) station.paused = false
        val issued = demand.delivery.issued
        replaceTargets(
            positive.mapValues { (key, quantity) ->
                // Edits must not start refilling the balloons already handed to runners.
                PreparationTarget(quantity, targets[key]?.issuedBefore ?: issued[key] ?: 0)
            },
        )
    }

    private fun activeBatch(id: String?): InflationBatchRecord {
        val batch = id?.let { db.fetchOne(B, B.ID.eq(it).and(B.STATION_ID.eq(station.id)).and(B.STATUS.eq("active"))) }
        return batch ?: throw StationConflict()
    }

    private fun start(
        color: String,
        count: Int,
        preparation: Boolean,
    ): InflationBatch {
        val id = UUID.randomUUID().toString()
        db.insertInto(B)
            .set(B.ID, id).set(B.STATION_ID, station.id)
            .set(B.COLOR, color).set(B.PLANNED, count).set(B.PREPARATION, preparation)
            .set(B.STARTED_AT, now).set(B.STATUS, "active").execute()
        station.lastColor = color
        return InflationBatch(id, number, color, count, 0, preparation)
    }

    private fun finish(command: InflationCommand) {
        val batch = activeBatch(command.batchId)
        if (command.type == "skip") {
            if (batch.preparation != true || batch.color in targets) {
                val after = station.completed!! + station.skipLength!!
                db.insertInto(D, D.STATION_ID, D.COLOR, D.RESUME_AFTER, D.PREPARATION)
                    .values(station.id, batch.color, after, batch.preparation)
                    .onDuplicateKeyUpdate().set(D.RESUME_AFTER, after).set(D.PREPARATION, batch.preparation).execute()
            }
            batch.status = "skipped"
            station.undoId = null
        } else {
            val count = command.quantity ?: batch.planned
            require(count in 1..batch.planned)
            batch.confirmed = count
            batch.status = "done"
            station.completed = station.completed!! + 1
            station.undoId = batch.id
        }
        batch.endedAt = now
        batch.update()
    }

    private fun undo(id: String?) {
        if (id == null || (!approved && id != station.undoId)) throw StationConflict()
        val done = db.fetchSingle(B, B.ID.eq(id).and(B.STATION_ID.eq(station.id)).and(B.STATUS.eq("done")))
        if (!approved && deferDecrease(done.color, done.confirmed!!)) return
        // Never displace a live order or recreate a preparation task after the switch.
        if (done.preparation != true && id == station.undoId) {
            db.update(B).set(B.STATUS, "released").set(B.ENDED_AT, now)
                .where(B.STATION_ID.eq(station.id).and(B.STATUS.eq("active"))).execute()
            start(done.color, done.confirmed!!, preparation = false)
        }
        done.status = "undone"
        done.update()
        station.completed = station.completed!! - 1
        if (id == station.undoId) station.undoId = null
    }

    private fun color(command: InflationCommand): String = requireNotNull(palette.key(command.color))

    private fun setStock(command: InflationCommand) {
        val key = color(command)
        val quantity = requireNotNull(command.quantity)
        require(quantity >= 0 && command.expected != null)
        val previous = db.fetchOne(K, K.COLOR.eq(key))?.quantity ?: 0
        if (previous != command.expected && previous != quantity) throw StationConflict()
        if (!approved && quantity < previous && deferDecrease(key, previous - quantity)) return
        db.insertInto(K, K.COLOR, K.QUANTITY).values(key, quantity).onDuplicateKeyUpdate().set(K.QUANTITY, quantity).execute()
    }

    private fun loseReady(command: InflationCommand) {
        val key = color(command)
        val quantity = requireNotNull(command.quantity)
        val operationId = UUID.fromString(requireNotNull(command.operationId))
        require(quantity > 0 && command.expected != null)
        if (!approved) {
            val lost = InflationSupply(db, demand).lost[key] ?: 0L
            if (db.fetchExists(L, L.OPERATION_ID.eq(operationId)) || lost != command.expected.toLong()) throw StationConflict()
            if (deferDecrease(key, quantity)) return
        }
        db.insertInto(L).set(L.OPERATION_ID, operationId).set(L.COLOR, key)
            .set(L.QUANTITY, quantity).set(L.STATION_ID, station.id).execute()
    }

    fun execute(command: InflationCommand) {
        when (command.type) {
            "prepare" -> {
                prepare(command)
            }

            "endPreparation" -> {
                if (!preparing || command.revision != plan.revision) throw StationConflict()
                replaceTargets(emptyMap())
            }

            "sync" -> { /* An idle, running station may receive its next batch below. */ }

            "pause" -> {
                station.paused = true
            }

            "resume" -> {
                station.paused = false
            }

            "finish", "skip" -> {
                finish(command)
            }

            "undo" -> {
                undo(command.batchId)
            }

            "restore" -> {
                db.deleteFrom(D).where(D.STATION_ID.eq(station.id).and(D.COLOR.eq(color(command)))).execute()
            }

            "loss" -> {
                loseReady(command)
            }

            "stock" -> {
                setStock(command)
            }

            "settings" -> {
                station.batchSize = requireNotNull(command.batchSize).also { require(it > 0) }
                station.skipLength = requireNotNull(command.skipLength).also { require(it > 0) }
            }

            else -> {
                throw IllegalArgumentException("Unknown station operation")
            }
        }

        if (station.touched()) station.update()
        if (plan.touched()) plan.update()
    }

    fun view(): InflationView {
        val supply = InflationSupply(db, demand)
        val active = db.activeBatches().toMutableList()
        val deferrals = db.deferrals(station)

        fun queue() = supply.queue(active, deferrals, station.lastColor, targets)
        var colors = queue()
        if (station.paused == false && active.none { it.station == number }) {
            val next = colors.firstOrNull { it.remaining > 0 && it.deferredFor == 0L }
            if (next != null) {
                // Never pad a live batch with speculative work, even for the same color.
                val preparation = next.liveRemaining == 0
                val count = minOf(station.batchSize!!, if (preparation) next.remaining else next.liveRemaining)
                active.add(start(next.color, count, preparation))
                colors = queue()
            }
        }
        if (station.touched()) station.update()
        val undo =
            station.undoId?.let {
                db.fetchOne(B, B.ID.eq(it))
            }?.let { InflationBatch(it.id, number, it.color, it.planned, it.confirmed!!, it.preparation!!) }
        val free = supply.free
        val rows =
            colors.map {
                val available = free[it.color] ?: 0L
                it.copy(
                    free = available,
                    lost = supply.lost[it.color] ?: 0L,
                    planReady = if (it.target > 0) it.planReady else available.coerceAtLeast(0),
                )
            }
        // A pickup moves a request from pending to issued without changing the goal.
        // Count each color independently, including any shortage from manual overdrafts.
        val delivery = demand.delivery
        val liveTotal =
            rows.sumOf { row ->
                val issued = delivery.issued[row.color] ?: 0
                val pending = delivery.pendingMs[row.color].orEmpty().size
                maxOf(issued.toLong() + pending, row.liveNeeded.toLong())
            }
        return InflationView(
            number,
            station.paused!!,
            station.batchSize!!,
            station.skipLength!!,
            rows,
            delivery.unassigned,
            active,
            undo,
            preparing,
            plan.revision!!,
            plan.contestStarted!!,
            delivery.contestLoaded,
            sync,
            liveTotal,
        )
    }
}
