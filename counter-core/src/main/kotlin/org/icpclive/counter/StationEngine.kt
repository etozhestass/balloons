package org.icpclive.counter

import org.icpclive.balloons.inflation.InflationPalette
import org.icpclive.counter.contract.DeliveryDemand
import org.icpclive.counter.contract.SupplySnapshot
import org.icpclive.counter.contract.SyncStatus
import org.icpclive.counter.station.db.tables.references.INFLATION_BATCH
import org.icpclive.counter.station.db.tables.references.INFLATION_DEFERRAL
import org.icpclive.counter.station.db.tables.references.INFLATION_LOSS
import org.icpclive.counter.station.db.tables.references.INFLATION_OBSERVATION
import org.icpclive.counter.station.db.tables.references.INFLATION_PLAN
import org.icpclive.counter.station.db.tables.references.INFLATION_STATION
import org.icpclive.counter.station.db.tables.references.INFLATION_STOCK
import org.icpclive.counter.station.db.tables.references.INFLATION_TARGET
import org.jooq.DSLContext

/** Both hosts serialize these calls with their own inventory writes, in the caller's transaction. */
object StationEngine {
    fun install(db: DSLContext) {
        db.execute("RUNSCRIPT FROM 'classpath:station-schema.sql'")
    }

    fun reset(
        db: DSLContext,
        keepSettings: Boolean,
    ) {
        // Balloons can also run without any station tables.
        if (!db.connectionResult { it.metaData.getTables(null, "PUBLIC", "INFLATION_PLAN", null).use { tables -> tables.next() } }) return
        db.deleteFrom(INFLATION_TARGET).execute()
        db.deleteFrom(INFLATION_LOSS).execute()
        db.deleteFrom(INFLATION_OBSERVATION).execute()
        db.deleteFrom(INFLATION_DEFERRAL).execute()
        db.deleteFrom(INFLATION_BATCH).execute()
        db.update(INFLATION_PLAN).set(INFLATION_PLAN.CONTEST_STARTED, false)
            .set(INFLATION_PLAN.REVISION, INFLATION_PLAN.REVISION.plus(1L)).execute()
        if (keepSettings) {
            db.update(INFLATION_STATION).set(INFLATION_STATION.COMPLETED, 0L)
                .setNull(INFLATION_STATION.UNDO_ID).setNull(INFLATION_STATION.LAST_COLOR).execute()
        } else {
            db.deleteFrom(INFLATION_STATION).execute()
            db.deleteFrom(INFLATION_STOCK).execute()
        }
    }

    fun contestStarted(db: DSLContext) {
        db.update(INFLATION_PLAN).set(INFLATION_PLAN.CONTEST_STARTED, true)
            .where(INFLATION_PLAN.CONTEST_STARTED.eq(false)).execute()
    }

    fun supply(db: DSLContext): Map<String, Long> = InflationInventory(db).supply

    fun snapshot(
        db: DSLContext,
        palette: InflationPalette,
        delivery: DeliveryDemand,
    ): SupplySnapshot {
        val inventory = InflationSupply(db, InflationDemand(delivery, palette))
        return SupplySnapshot(0L, inventory.supply, inventory.queueRanks())
    }

    fun apply(
        db: DSLContext,
        stationId: String,
        command: InflationCommand,
        palette: InflationPalette,
        delivery: DeliveryDemand,
    ): InflationView = checkNotNull(execute(db, stationId, command, palette, delivery, SyncStatus("embedded")))

    /** A remote host can defer a decrease and replay it after approval without assigning a new batch. */
    fun execute(
        db: DSLContext,
        stationId: String,
        command: InflationCommand,
        palette: InflationPalette,
        delivery: DeliveryDemand,
        sync: SyncStatus,
        approved: Boolean = false,
        deferDecrease: (String, SupplySnapshot) -> Boolean = { _, _ -> false },
    ): InflationView? {
        val plan = db.selectFrom(INFLATION_PLAN).forUpdate().fetchSingle()
        val station =
            db.fetchOne(INFLATION_STATION, INFLATION_STATION.ID.eq(stationId)) ?: run {
                db.insertInto(INFLATION_STATION).set(INFLATION_STATION.ID, stationId).execute()
                db.fetchSingle(INFLATION_STATION, INFLATION_STATION.ID.eq(stationId))
            }
        val demand = InflationDemand(delivery, palette)
        var deferred = false

        fun decrease(
            color: String,
            amount: Int,
        ): Boolean {
            val inventory = InflationSupply(db, demand)
            if ((inventory.free[color] ?: 0L) < amount) throw StationConflict()
            val adjusted = inventory.supply + (color to inventory.supply.getValue(color) - amount)
            deferred = deferDecrease(color, SupplySnapshot(0L, adjusted, inventory.queueRanks()))
            return deferred
        }

        val session = StationSession(db, station, palette, demand, plan, sync, ::decrease, approved)
        session.execute(command)
        return if (approved || deferred) null else session.view()
    }
}
