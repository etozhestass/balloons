package org.icpclive.balloons.event

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.icpclive.balloons.FakeCds
import org.icpclive.balloons.TestDatabase
import org.icpclive.balloons.counter.CounterRepository
import org.icpclive.balloons.inflation.InflationPalette
import org.icpclive.cds.api.Color
import org.icpclive.counter.InflationCommand
import org.icpclive.counter.contract.SupplySnapshot
import org.icpclive.counter.contract.SyncRequest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class DelayedColorTest {
    @TempDir lateinit var directory: Path
    private val palette = InflationPalette.load()
    private val red = assertNotNull(palette.key("#ff0000"))
    private val blue = assertNotNull(palette.key("#0000ff"))
    private val colors = MutableStateFlow<Map<String, Color?>>(emptyMap())
    private val request = SyncRequest("live", palette.version, snapshot = SupplySnapshot(1, mapOf(red to 1L), emptyMap()))

    private fun withRequest(
        embedded: Boolean = false,
        test: suspend EventStream.(Long) -> Unit,
    ) = runBlocking {
        val db = TestDatabase(directory)
        val cds = FakeCds()
        val counter = CounterRepository(db.module.config, if (embedded) null else "live", palette)
        val stream =
            EventStream(
                db.module.balloonRepository,
                cds.flow.withProblemColors(colors),
                seats = listOf(Seat("B2", 0.0, 0.0, "spb")),
                counter = counter,
            )
        val consumption = launch { stream.consumeCds() }
        try {
            cds.contest(firstTeamHall = "spb", otherHall = "spb")
            cds.run("first", "t2", "B")
            cds.run("regular", "t1", "B")
            withTimeout(10.seconds) {
                while (stream.snapshot().balloons["regular"]?.isFTS != false) delay(10)
            }
            stream.test(db.addVolunteer("runner"))
        } finally {
            consumption.cancelAndJoin()
        }
    }

    private suspend fun EventStream.setColor(rgb: String?) {
        val value = rgb?.let(Color::normalize)
        colors.value = mapOf("B" to value)
        withTimeout(5.seconds) {
            while (snapshot().contest.problems.single { it.id == "B" }.color != value?.value) delay(10)
        }
    }

    @Test
    fun `pending SPB requests wait for RGB and retain their solve time when the color returns`() =
        withRequest { runner ->
            val pending = syncCounter(request).demand
            assertEquals(1, pending.unassigned)
            assertTrue(pending.pendingMs.isEmpty())
            assertFalse(takeBatch(1, "spb", runner, "runner"))
            setColor("#fe0000")
            assertEquals(mapOf(red to listOf(2.minutes.inWholeMilliseconds)), syncCounter(request).demand.pendingMs)
            assertEquals(1, batchAvailability("spb").count)
            setColor(null)
            assertEquals(pending, syncCounter(request).demand)
            assertFalse(takeBatch(1, "spb", runner, "runner"))
            setColor("#0000ff")
            assertEquals(mapOf(blue to listOf(2.minutes.inWholeMilliseconds)), syncCounter(request).demand.pendingMs)
            assertFalse(takeBatch(1, "spb", runner, "runner"))
            setColor("#ff0000")
            assertTrue(takeBatch(1, "spb", runner, "runner"))
            assertEquals(mapOf(red to 1), syncCounter(request).demand.issued)
        }

    @Test
    fun `manual pickup before RGB is assigned to the first physical color only and supports a loss`() =
        withRequest { runner ->
            assertTrue(processCommand(TakeBalloon("regular"), runner))
            assertNull(snapshot().balloons.getValue("regular").pickupId)
            val taken = syncCounter(request).demand
            assertEquals(0, taken.unassigned)
            assertTrue(taken.issued.isEmpty())
            setColor("#ff0000")
            val pickup = assertNotNull(snapshot().balloons.getValue("regular").pickupId)
            setColor(null)
            assertEquals(mapOf(red to 1), syncCounter(request).demand.issued)
            setColor("#0000ff")
            assertEquals(mapOf(red to 1), syncCounter(request).demand.issued)
            assertTrue(reportLoss("regular", pickup, runner))
            val reopened = syncCounter(request).demand
            assertEquals(mapOf(red to 1L), reopened.transitLost)
            assertEquals(setOf(blue), reopened.pendingMs.keys)
            assertTrue(reopened.issued.isEmpty())
        }

    @Test
    fun `embedded operator receives the original live request only once a color arrives`() =
        withRequest(embedded = true) {
            val waiting = inflation("post", InflationCommand("resume"))
            assertEquals(1, waiting.unassigned)
            assertTrue(waiting.active.isEmpty())
            setColor("#fe0000")
            val ready = inflation("post", InflationCommand("sync"))
            assertEquals(0, ready.unassigned)
            assertEquals(red, ready.active.single().color)
            assertEquals(1, ready.active.single().planned)
            setColor(null)
            val changed = inflation("post", InflationCommand("sync"))
            assertEquals(1, changed.unassigned)
            assertEquals(ready.active, changed.active)
        }
}
