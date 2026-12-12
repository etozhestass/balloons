package org.icpclive.balloons.counter

import org.icpclive.balloons.db.tables.references.BALLOON
import org.icpclive.balloons.db.tables.references.TRANSIT_LOSS
import org.icpclive.balloons.event.State
import org.icpclive.balloons.inflation.InflationPalette
import org.icpclive.counter.contract.DeliveryDemand
import org.icpclive.counter.contract.SupplySnapshot
import org.icpclive.counter.contract.SyncStatus
import org.jooq.DSLContext
import org.jooq.impl.DSL

const val INFLATION_HALL = "spb"

data class StockAtPickup(
    val tracked: Boolean,
    val color: String? = null,
)

data class DeliveryStock(
    val free: Map<String, Long>,
    val queueRank: Map<String, Int>,
    val problemColors: Map<String, String?>,
    val sync: SyncStatus? = null,
)

/** A single view of the feed and the physical balloons already handed to carriers. */
internal class DeliveryInventory(
    db: DSLContext,
    private val state: State,
    palette: InflationPalette,
) {
    private val problemColors = state.contest.problems.associate { it.id to palette.key(it.color) }
    private val spbTeams = state.contest.teams.filter { it.hall == INFLATION_HALL }.mapTo(mutableSetOf()) { it.id }
    private val requests by lazy { state.balloons.values.filter { !it.isFTS && it.teamId in spbTeams } }

    // Older manual reservations have no stock fields. Only infer their colors for known regular requests.
    private val legacyIssued by lazy {
        requests.filter { it.takenBy != null || it.delivered }.map { it.teamId to it.problemId }.toHashSet()
    }

    private fun legacyColor(
        team: String,
        problem: String,
        batched: Boolean,
    ): String? = if (team in spbTeams && (batched || (team to problem) in legacyIssued)) problemColors[problem] else null

    // The DB keeps reservations and deliveries even if a rejudge removes their solve from the feed.
    private val issued =
        db.select(BALLOON.TEAM_ID, BALLOON.PROBLEM_ID, BALLOON.TRACK_STOCK, BALLOON.STOCK_COLOR, BALLOON.BATCH_ID)
            .from(BALLOON).where(BALLOON.VOLUNTEER_ID.isNotNull.or(BALLOON.DELIVERED.eq(true)))
            .fetchMap({ row -> row[BALLOON.TEAM_ID]!! to row[BALLOON.PROBLEM_ID]!! }) { row ->
                val team = row[BALLOON.TEAM_ID]!!
                val problem = row[BALLOON.PROBLEM_ID]!!
                when (row[BALLOON.TRACK_STOCK]) {
                    true -> row[BALLOON.STOCK_COLOR] ?: problemColors[problem]
                    false -> null
                    null -> legacyColor(team, problem, row[BALLOON.BATCH_ID] != null)
                }
            }

    private val counts = issued.values.filterNotNull().groupingBy { it }.eachCount()
    private val lost =
        db.select(TRANSIT_LOSS.COLOR, DSL.count()).from(TRANSIT_LOSS).groupBy(TRANSIT_LOSS.COLOR)
            .fetch().associate { it.value1()!! to it.value2()!!.toLong() }

    fun spent(color: String): Long = (counts[color] ?: 0) + (lost[color] ?: 0L)

    fun stock(
        snapshot: SupplySnapshot?,
        sync: SyncStatus? = null,
    ): DeliveryStock {
        val supply = snapshot?.supply.orEmpty()
        val keys = supply.keys + counts.keys + lost.keys + problemColors.values.filterNotNull()
        val free = keys.associateWith { color -> (supply[color] ?: 0L) - spent(color) }
        return DeliveryStock(free, snapshot?.queueRank.orEmpty(), problemColors, sync)
    }

    fun demand(started: Boolean = false): DeliveryDemand {
        val pending = requests.filterNot { (it.teamId to it.problemId) in issued }.groupBy { problemColors[it.problemId] }
        val times = pending.keys.filterNotNull().associateWith { key -> pending.getValue(key).map { it.time.inWholeMilliseconds }.sorted() }
        return DeliveryDemand(
            pendingMs = times,
            issued = counts,
            transitLost = lost,
            unassigned = pending[null].orEmpty().size,
            problemColors = problemColors.values.filterNotNull().toSet(),
            contestLoaded = state.contest.loaded,
            contestStarted = started || state.hasStarted,
        )
    }
}
