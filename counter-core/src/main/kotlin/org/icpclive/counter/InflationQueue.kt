package org.icpclive.counter

import kotlinx.serialization.Serializable
import org.icpclive.balloons.inflation.InflationPalette
import org.icpclive.counter.contract.DeliveryDemand
import org.icpclive.counter.contract.SyncStatus

@Serializable
data class InflationBatch(
    val id: String,
    val station: Long,
    val color: String,
    val planned: Int,
    val confirmed: Int,
    val preparation: Boolean = false,
)

@Serializable
data class ColorQueue(
    val color: String,
    val ru: String,
    val en: String,
    val stock: Int,
    val remaining: Int,
    val deferredFor: Long,
    val free: Long = 0,
    val lost: Long = 0,
    val target: Int = 0,
    val planReady: Long = 0,
    val liveRemaining: Int = 0,
    val liveNeeded: Int = 0,
)

@Serializable
data class InflationView(
    val number: Long,
    val paused: Boolean,
    val batchSize: Int,
    val skipLength: Int,
    val colors: List<ColorQueue>,
    val unassigned: Int,
    val active: List<InflationBatch>,
    val undo: InflationBatch?,
    val preparing: Boolean,
    val revision: Long,
    val contestStarted: Boolean,
    val contestLoaded: Boolean,
    val sync: SyncStatus,
    val liveTotal: Long,
)

internal data class PreparationTarget(
    val quantity: Int,
    val issuedBefore: Int,
)

internal data class ColorDeferral(
    val batches: Long,
    val preparation: Boolean,
)

internal class InflationDemand(
    val delivery: DeliveryDemand,
    private val palette: InflationPalette,
) {
    fun queue(
        stock: Map<String, Int>,
        produced: Map<String, Long>,
        free: Map<String, Long>,
        active: List<InflationBatch>,
        deferrals: Map<String, ColorDeferral>,
        previous: String?,
        targets: Map<String, PreparationTarget> = emptyMap(),
    ): List<ColorQueue> {
        val keys = palette.colors.keys + free.keys + active.map { it.color } + targets.keys
        val reserved = active.groupingBy { it.color }.fold(0L) { total, batch -> total + batch.planned }
        val oldest = mutableMapOf<String, Long>()
        return keys.map { key ->
            // A recalled solve can disappear from demand while its balloon still uses stock.
            val pending = delivery.pendingMs[key].orEmpty()
            val available = free[key] ?: 0L
            val assigned = reserved[key] ?: 0L
            val shortage = if (pending.isEmpty()) 0L else (pending.size - available).coerceAtLeast(0)
            val liveNeeded = shortage.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val liveRemaining = (shortage - assigned).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
            if (liveRemaining > 0) {
                val covered = (available + assigned).coerceAtLeast(0)
                oldest[key] = pending[covered.toInt()]
            }

            // Count available stock at activation plus production since then. Later pickups
            // consume real inventory without turning a one-off target into a minimum stock.
            val target = targets[key]
            val confirmed = (stock[key] ?: 0).toLong() + (produced[key] ?: 0L)
            val planReady = (confirmed - (target?.issuedBefore ?: 0)).coerceAtLeast(0)
            val forPlan = ((target?.quantity ?: 0) - planReady - assigned).coerceAtLeast(0).toInt()
            val deferred = deferrals[key]?.takeUnless { it.preparation && liveRemaining > 0 }
            val label = palette.label(key)
            ColorQueue(
                key,
                label.ru,
                label.en,
                stock[key] ?: 0,
                remaining = maxOf(liveRemaining, forPlan),
                deferredFor = deferred?.batches ?: 0L,
                target = target?.quantity ?: 0,
                planReady = planReady,
                liveRemaining = liveRemaining,
                liveNeeded = liveNeeded,
            )
        }.sortedWith(
            compareByDescending<ColorQueue> { it.liveRemaining }
                .thenByDescending { if (it.liveRemaining == 0) it.remaining else 0 }
                .thenByDescending { it.color == previous }
                .thenBy { oldest[it.color] }.thenBy { it.color },
        )
    }
}
