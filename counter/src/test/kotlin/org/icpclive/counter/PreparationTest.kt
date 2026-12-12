package org.icpclive.counter

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.icpclive.balloons.inflation.InflationPalette
import org.icpclive.counter.contract.CounterConfig
import org.icpclive.counter.contract.DeliveryDemand
import org.icpclive.counter.contract.SyncResponse
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PreparationTest {
    @TempDir
    lateinit var directory: Path
    private val database by lazy { CounterDatabase(directory.resolve("h2")) }
    private val config = CounterConfig("practice")
    private val repository by lazy { InflationRepository(database, palette, config, true) }

    @AfterEach
    fun close() = database.close()

    private val palette = InflationPalette.load()
    private val red = palette.key("#FE0000")!!
    private val blue = palette.key("#1E00FE")!!

    private suspend fun update(
        delivery: DeliveryDemand = DeliveryDemand(),
        generation: String = "initial",
    ) = repository.receive(repository.hello(), SyncResponse(0, delivery, generation))

    private fun plan(
        targets: Map<String, Int>,
        revision: Long = 0L,
    ) = InflationCommand("prepare", targets = targets, revision = revision)

    private suspend fun send(
        command: InflationCommand = InflationCommand("sync"),
        station: String = "one",
    ) = repository.apply(station, command)

    private fun InflationView.redRow() = colors.single { it.color == red }

    private fun InflationView.mine() = active.single { it.station == number }

    private suspend fun solves(
        count: Int,
        issued: Int = 0,
    ) = update(
        DeliveryDemand(
            pendingMs = mapOf(red to List(count) { it.toLong() }),
            issued = mapOf(red to issued),
            contestStarted = true,
        ),
    )

    @Test
    fun `two stations share the deficit and only finished balloons become available`() =
        runBlocking {
            val stock = send(InflationCommand("stock", color = red, expected = 0, quantity = 7))
            val first = send(plan(mapOf("#FE0000FF" to 27), stock.revision))
            assertTrue(first.preparing)
            assertFalse(first.paused)
            assertEquals(27, first.redRow().target)
            assertEquals(7L, first.redRow().planReady)
            assertEquals(5, first.redRow().remaining)
            assertEquals(0, first.redRow().liveRemaining)
            val a = first.active.single()
            assertTrue(a.preparation)
            assertEquals(15, a.planned)
            val second = send(InflationCommand("resume"), "two")
            val b = second.active.single { it.station == second.number }
            assertEquals(5, b.planned)
            assertEquals(0, second.redRow().remaining)
            assertEquals(7L, first.redRow().free)

            val partial = send(InflationCommand("finish", batchId = a.id, quantity = 9))
            val last = partial.active.single { it.station == first.number }
            assertEquals(6, last.planned)
            val restarted = InflationRepository(database, palette, config, true)
            val restored = restarted.apply("two", InflationCommand("sync"))
            assertTrue(restored.preparing)
            assertEquals(27, restored.redRow().target)
            assertEquals(setOf(b, last), restored.active.toSet())
            assertEquals(16L, restored.redRow().free)
            send(InflationCommand("finish", batchId = b.id), "two")
            val ready = send(InflationCommand("finish", batchId = last.id))
            assertTrue(ready.active.isEmpty())
            assertEquals(27L, ready.redRow().free)

            val loss = InflationCommand("loss", color = red, quantity = 1, expected = 0, operationId = UUID.randomUUID().toString())
            val replacement = send(loss)
            assertEquals(26L, replacement.redRow().free)
            assertEquals(1, replacement.active.single().planned)
        }

    @Test
    fun `only one simultaneous plan edit succeeds and stale changes cannot stop it`() =
        runBlocking {
            val attempts =
                listOf(red, blue).map { color ->
                    async { runCatching { send(plan(mapOf(color to 5)), color) } }
                }.awaitAll()
            val winner = attempts.single { it.isSuccess }.getOrThrow()
            assertTrue(attempts.single { it.isFailure }.exceptionOrNull() is StationConflict)
            assertEquals(1L, winner.revision)
            assertFailsWith<StationConflict> { send(InflationCommand("endPreparation", revision = 0L)) }
            val current = send()
            assertEquals(winner.active, current.active)
            assertEquals(winner.active.single().color, current.colors.single { it.target == 5 }.color)
        }

    @Test
    fun `invalid plans leave no partial writes and new plans replace omitted colors`() =
        runBlocking {
            val invalid = listOf(emptyMap(), mapOf(red to 0), mapOf(red to 2, blue to -1), mapOf(red to 1, "#FE0000" to 2))
            for (targets in invalid) assertFailsWith<IllegalArgumentException> { send(plan(targets)) }
            assertFalse(send().preparing)
            val stock = send(InflationCommand("stock", color = red, quantity = 3, expected = 0))
            val first = send(plan(mapOf(red to 2), stock.revision))
            assertTrue(first.active.isEmpty())
            val changed = send(plan(mapOf(blue to 1), first.revision))
            assertEquals(0, changed.redRow().target)
            assertEquals(3L, changed.redRow().free)
            assertEquals(blue, changed.active.single().color)
        }

    @Test
    fun `ending a plan preserves work in hand and only real demand can trigger another batch`() =
        runBlocking {
            val first = send(plan(mapOf(red to 50)))
            val batch = first.active.single()
            val ended = send(InflationCommand("endPreparation", revision = first.revision), "two")
            assertFalse(ended.preparing)
            assertEquals(0, ended.redRow().target)
            assertEquals(batch, ended.active.single())
            val done = send(InflationCommand("finish", batchId = batch.id, quantity = 3))
            assertTrue(done.active.isEmpty())
            solves(2)
            assertTrue(send().active.isEmpty())
            solves(5)
            val live = send().active.single()
            assertFalse(live.preparation)
            assertEquals(2, live.planned)
        }

    @Test
    fun `stations can create and edit a plan and start work before CDS loads`() =
        runBlocking {
            update()
            val first = send(plan(mapOf(red to 20)))
            assertFalse(first.contestLoaded)
            assertTrue(first.mine().preparation)
            assertEquals(15, first.mine().planned)
            val edited = send(plan(mapOf(red to 22), first.revision))
            val second = send(InflationCommand("resume"), "two")
            assertTrue(second.mine().preparation)
            assertEquals(7, second.mine().planned)
            update(DeliveryDemand(contestLoaded = true))
            val loaded = send()
            assertTrue(loaded.contestLoaded)
            assertEquals(edited.revision, loaded.revision)
            assertEquals(22, loaded.redRow().target)
            assertEquals(setOf(first.mine(), second.mine()), loaded.active.toSet())
        }

    @Test
    fun `CDS start while stations are offline persists without closing or locking the plan`() =
        runBlocking {
            val first = send(plan(mapOf(red to 20)))
            update(DeliveryDemand(contestStarted = true))
            update()
            val restarted = InflationRepository(database, palette, config, true)
            val restored = restarted.apply("two", InflationCommand("sync"))
            assertTrue(restored.contestStarted)
            assertTrue(restored.preparing)
            assertEquals(20, restored.redRow().target)
            assertEquals(first.revision, restored.revision)
            assertEquals(first.active, restored.active)
            val edited = restarted.apply("two", plan(mapOf(red to 25), restored.revision))
            assertEquals(25, edited.redRow().target)
            val stop = InflationCommand("endPreparation", revision = edited.revision)
            val ended = restarted.apply("two", stop)
            assertFalse(ended.preparing)
            val renewed = restarted.apply("two", plan(mapOf(blue to 3), ended.revision))
            assertTrue(renewed.contestStarted)
            assertTrue(renewed.mine().preparation)
            assertEquals(blue, renewed.mine().color)
        }

    @Test
    fun `the free station handles urgent orders before a larger plan without interrupting the other station`() =
        runBlocking {
            val first = send(plan(mapOf(blue to 100)))
            update(DeliveryDemand(contestStarted = true))
            val edited = send(plan(mapOf(blue to 80), first.revision))
            assertTrue(edited.contestStarted)
            assertEquals(first.mine(), edited.mine())
            solves(2)
            assertEquals(2, send().redRow().liveRemaining)
            val live = send(InflationCommand("resume"), "two")
            assertTrue(live.preparing)
            assertEquals(0, live.redRow().liveRemaining)
            assertFalse(live.mine().preparation)
            assertEquals(red, live.mine().color)
            assertEquals(2, live.mine().planned)
            val partial = send(InflationCommand("finish", live.mine().id, quantity = 1), "two")
            assertFalse(partial.mine().preparation)
            assertEquals(1, partial.mine().planned)
            val resumed = send(InflationCommand("finish", partial.mine().id), "two")
            assertTrue(resumed.mine().preparation)
            assertEquals(blue, resumed.mine().color)
            assertEquals(15, resumed.mine().planned)
            assertEquals(first.mine(), resumed.active.single { it.station == first.number })
        }

    @Test
    fun `the first solve bypasses a preparation deferral of the same color without ending the plan`() =
        runBlocking {
            val batch = send(plan(mapOf(red to 10))).active.single()
            val skipped = send(InflationCommand("skip", batch.id))
            assertTrue(skipped.redRow().deferredFor > 0L)
            solves(2)
            val live = send()
            assertTrue(live.preparing)
            assertEquals(10, live.redRow().target)
            assertFalse(live.mine().preparation)
            assertEquals(2, live.mine().planned)
            send(InflationCommand("skip", live.mine().id))
            val ended = send(InflationCommand("endPreparation", revision = live.revision))
            assertTrue(ended.redRow().deferredFor > 0L)
            assertTrue(ended.active.isEmpty())
            val restored = send(InflationCommand("restore", color = red))
            assertFalse(restored.mine().preparation)
            assertEquals(2, restored.mine().planned)
        }

    @Test
    fun `live work counts toward the same color target and undo restores only the live shortage`() =
        runBlocking {
            solves(5)
            val stock = send(InflationCommand("stock", color = red, expected = 0, quantity = 2))
            val live = send(plan(mapOf(red to 12), stock.revision)).mine()
            assertFalse(live.preparation)
            assertEquals(3, live.planned)
            val next = send(InflationCommand("finish", live.id))
            assertEquals(5L, next.redRow().planReady)
            assertTrue(next.mine().preparation)
            assertEquals(7, next.mine().planned)
            val undone = send(InflationCommand("undo", live.id))
            assertEquals(2L, undone.redRow().free)
            assertEquals(2L, undone.redRow().planReady)
            assertFalse(undone.mine().preparation)
            assertEquals(3, undone.mine().planned)
            val remaining = send(InflationCommand("finish", undone.mine().id)).mine()
            assertTrue(remaining.preparation)
            assertEquals(7, remaining.planned)
            val ready = send(InflationCommand("finish", remaining.id))
            assertEquals(12L, ready.redRow().free)
            assertTrue(ready.active.isEmpty())
        }

    @Test
    fun `a plan starts from free stock but later pickups do not create a permanent reserve`() =
        runBlocking {
            solves(2)
            val stock = send(InflationCommand("stock", color = red, expected = 0, quantity = 5))
            solves(1, issued = 1)
            val first = send(plan(mapOf(red to 5), stock.revision))
            assertEquals(4L, first.redRow().planReady)
            assertTrue(first.mine().preparation)
            assertEquals(1, first.mine().planned)
            send(InflationCommand("finish", first.mine().id))
            solves(0, issued = 2)
            val ready = send()
            assertEquals(4L, ready.redRow().free)
            assertEquals(5L, ready.redRow().planReady)
            assertTrue(ready.active.isEmpty())
            val edited = send(plan(mapOf(red to 6), ready.revision))
            assertEquals(5L, edited.redRow().planReady)
            assertEquals(1, edited.mine().planned)
            val ended = send(InflationCommand("endPreparation", revision = edited.revision))
            assertEquals(4L, ended.redRow().planReady)
        }

    @Test
    fun `work in hand covers overlapping orders and a partial finish reopens only the missing live quantity`() =
        runBlocking {
            val first = send(plan(mapOf(red to 15))).mine()
            solves(12)
            val covered = send(InflationCommand("resume"), "two")
            assertEquals(first, covered.active.single())
            assertEquals(12, covered.redRow().liveNeeded)
            assertEquals(0, covered.redRow().liveRemaining)
            solves(17)
            val second = send(station = "two").mine()
            assertFalse(second.preparation)
            assertEquals(2, second.planned)
            val partial = send(InflationCommand("finish", first.id, quantity = 11))
            assertFalse(partial.mine().preparation)
            assertEquals(4, partial.mine().planned)
            send(InflationCommand("finish", second.id), "two")
            val ready = send(InflationCommand("finish", partial.mine().id))
            assertTrue(ready.preparing)
            assertEquals(0, ready.redRow().liveNeeded)
            assertEquals(17L, ready.redRow().free)
            assertTrue(ready.active.isEmpty())
        }

    @Test
    fun `team progress tracks new orders without counting assignments or unrelated stock as ready`() =
        runBlocking {
            val prep = send(plan(mapOf(red to 5)))
            val batch = prep.mine()
            assertEquals(0L, prep.liveTotal)
            val orders =
                DeliveryDemand(
                    pendingMs = mapOf(red to listOf(1L, 2L), blue to listOf(3L, 4L, 5L)),
                    unassigned = 1,
                    contestLoaded = true,
                    contestStarted = true,
                )
            update(orders)
            val live = send(InflationCommand("resume"), "two")
            assertEquals(batch, live.active.single { it.station == prep.number })
            assertEquals(blue, live.mine().color)
            assertFalse(live.mine().preparation)
            assertEquals(5L, live.liveTotal)
            assertEquals(5, live.colors.sumOf { it.liveNeeded })
            assertEquals(0, live.colors.sumOf { it.liveRemaining })
            assertEquals(1, live.unassigned)

            val complete = send(InflationCommand("finish", batch.id))
            assertEquals(5L, complete.redRow().planReady)
            assertEquals(3, complete.colors.sumOf { it.liveNeeded })
            val pickedUp = orders.copy(pendingMs = orders.pendingMs - red, issued = mapOf(red to 2))
            update(pickedUp)
            val partial = send(InflationCommand("finish", live.mine().id, quantity = 1), "two")
            assertEquals(5L, partial.liveTotal)
            assertEquals(2, partial.colors.sumOf { it.liveNeeded })
            assertEquals(2, partial.mine().planned)
            update(pickedUp.copy(pendingMs = mapOf(blue to listOf(3L, 4L, 5L, 6L)), unassigned = 0))
            val more = send(InflationCommand("pause"))
            assertEquals(6L, more.liveTotal)
            assertEquals(3, more.colors.sumOf { it.liveNeeded })
            assertEquals(1, more.colors.sumOf { it.liveRemaining })
            assertEquals(5L, more.redRow().planReady)
        }

    @Test
    fun `undoing preparation keeps the live batch in hand and restores the plan deficit`() =
        runBlocking {
            val prep = send(plan(mapOf(blue to 5))).mine()
            solves(2)
            val live = send(InflationCommand("finish", prep.id)).mine()
            assertFalse(live.preparation)
            val undone = send(InflationCommand("undo", prep.id))
            assertEquals(live, undone.active.single())
            assertEquals(0L, undone.colors.single { it.color == blue }.free)
            val resumed = send(InflationCommand("finish", live.id)).mine()
            assertTrue(resumed.preparation)
            assertEquals(blue, resumed.color)
            assertEquals(5, resumed.planned)
        }

    @Test
    fun `large opening stocks do not overflow and replay reset discards the plan`() =
        runBlocking {
            update()
            val first = send(plan(mapOf(red to 1)))
            send(InflationCommand("finish", batchId = first.active.single().id))
            val stock = send(InflationCommand("stock", color = red, quantity = Int.MAX_VALUE, expected = 0))
            val large = send(plan(mapOf(red to Int.MAX_VALUE, blue to 2), stock.revision))
            assertEquals(Int.MAX_VALUE + 1L, large.redRow().free)
            assertEquals(0, large.redRow().remaining)
            assertEquals(blue, large.active.single().color)
            update(generation = "restarted")
            val reset = send()
            assertFalse(reset.preparing)
            assertTrue(reset.revision > large.revision)
            assertTrue(reset.colors.all { it.target == 0 })
            assertTrue(reset.active.isEmpty())
            assertEquals(Int.MAX_VALUE.toLong(), reset.redRow().free)
        }
}
