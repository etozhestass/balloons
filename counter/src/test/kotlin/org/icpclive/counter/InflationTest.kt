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
import java.sql.DriverManager
import java.sql.SQLIntegrityConstraintViolationException
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InflationTest {
    @TempDir
    lateinit var directory: Path
    private val palette = InflationPalette.load()
    private val yellow = palette.key("#ffff00")!!
    private val blue = palette.key("#0000ff")!!
    private val first = UUID.randomUUID().toString()
    private val second = UUID.randomUUID().toString()
    private val database by lazy { CounterDatabase(directory.resolve("h2")) }
    private val config = CounterConfig("test")
    private val repo by lazy { InflationRepository(database, palette, config, false) }

    @AfterEach
    fun close() = database.close()

    private fun demand(
        yellows: Int,
        blues: Int = 0,
        unknown: Int = 0,
    ) = DeliveryDemand(
        pendingMs =
            mapOf(
                yellow to List(yellows) { it * 1000L },
                blue to List(blues) { (it + yellows) * 1000L },
            ),
        unassigned = unknown,
        problemColors = setOf(yellow, blue),
        contestLoaded = true,
    )

    private suspend fun receive(demand: DeliveryDemand) {
        repo.receive(repo.hello(), SyncResponse(0, demand))
    }

    private suspend fun send(
        type: String,
        station: String = first,
        batch: String? = null,
    ) = repo.apply(station, InflationCommand(type, batchId = batch))

    private fun InflationView.mine() = active.single { it.station == number }

    private fun InflationView.row(key: String) = colors.single { it.color == key }

    @Test
    fun `issued stock is deducted from the free count once and a return frees one balloon`() =
        runBlocking {
            val delivery = demand(4).copy(issued = mapOf(yellow to 3))
            receive(delivery)
            val initial = send("sync")
            assertEquals(-3L, initial.row(yellow).free)
            val station = repo.apply(first, InflationCommand("stock", color = "#FFFF00", expected = 0, quantity = 4))
            assertEquals(1L, station.number)
            val assigned = send("resume")
            val batch = assigned.mine()
            assertEquals(3, batch.planned)
            assertEquals(1L, assigned.row(yellow).free)
            val partial = repo.apply(first, InflationCommand("finish", batchId = batch.id, quantity = 1))
            assertEquals(2L, partial.row(yellow).free)
            assertEquals(1L, send("undo", batch = batch.id).row(yellow).free)
            receive(delivery)
            assertEquals(1L, send("sync").row(yellow).free)
            receive(delivery.copy(issued = mapOf(yellow to 2)))
            assertEquals(2L, send("sync").row(yellow).free)
        }

    @Test
    fun `an issued balloon stays spent even when its solve is recalled`() =
        runBlocking {
            receive(demand(1).copy(issued = mapOf(yellow to 1)))
            repo.apply(first, InflationCommand("stock", color = yellow, expected = 0, quantity = 1))
            val waiting = send("sync").row(yellow)
            assertEquals(0L, waiting.free)
            assertEquals(1, waiting.remaining)
            val batch = send("resume").mine()
            assertEquals(yellow, batch.color)
            assertEquals(1, batch.planned)
            val done = send("finish", batch = batch.id)
            assertTrue(done.active.isEmpty())
            assertEquals(1L, done.row(yellow).free)
        }

    @Test
    fun `a transit loss reopens the missing unit without reducing the published production twice`() =
        runBlocking {
            repo.apply(first, InflationCommand("stock", color = yellow, expected = 0, quantity = 2))
            receive(demand(1).copy(issued = mapOf(yellow to 1)))
            val before = send("sync").row(yellow)
            assertEquals(1L, before.free)
            assertEquals(0, before.remaining)
            val loss = demand(2).copy(transitLost = mapOf(yellow to 1L))
            receive(loss)
            receive(loss)
            val after = send("sync").row(yellow)
            assertEquals(1L, after.lost)
            assertEquals(1L, after.free)
            assertEquals(1, after.remaining)
            assertEquals(2L, repo.outbound().snapshot!!.supply[yellow])
        }

    @Test
    fun `an overdrawn color covers live demand before preparation and replaces a loss once`() =
        runBlocking {
            val issued = mapOf(yellow to 1)
            receive(demand(0).copy(issued = issued))
            val idle = send("sync")
            assertEquals(0, idle.unassigned)
            assertEquals(-1L, idle.row(yellow).free)
            assertEquals(0, idle.row(yellow).liveNeeded)

            receive(demand(1).copy(issued = issued))
            val plan = InflationCommand("prepare", targets = mapOf(yellow to 1), revision = idle.revision)
            val live = repo.apply(first, plan)
            assertFalse(live.mine().preparation)
            assertEquals(2, live.mine().planned)
            assertEquals(2, live.row(yellow).liveNeeded)
            assertEquals(0, live.row(yellow).liveRemaining)
            val ready = send("finish", batch = live.mine().id)
            assertTrue(ready.active.isEmpty())
            assertEquals(1L, ready.row(yellow).free)
            assertEquals(1L, ready.row(yellow).planReady)

            val loss = InflationCommand("loss", quantity = 1, color = yellow, expected = 0, operationId = UUID.randomUUID().toString())
            val replacement = repo.apply(first, loss)
            assertEquals(1, replacement.mine().planned)
            assertFalse(replacement.mine().preparation)
            assertTrue(send("finish", batch = replacement.mine().id).active.isEmpty())
        }

    @Test
    fun `delivery reads active colors and earliest eligible queue position across stations without reserving work`() =
        runBlocking {
            send("resume")
            send("resume", second)
            val red = palette.key("#ff0000")!!
            val orders = demand(12, 10)
            receive(orders.copy(pendingMs = orders.pendingMs + (red to List(8) { it * 1000L }), problemColors = orders.problemColors + red))

            suspend fun ranks() = repo.outbound().snapshot!!.queueRank
            assertEquals(mapOf(yellow to 1, blue to 2, red to 3), ranks())
            assertEquals(mapOf(yellow to 1, blue to 2, red to 3), ranks())
            val active = send("sync").mine()
            assertEquals(yellow, active.color)
            assertEquals(mapOf(yellow to 0, blue to 1, red to 2), ranks())
            send("skip", batch = active.id)
            assertEquals(mapOf(blue to 0, yellow to 1, red to 1), ranks())
            send("pause", second)
            assertEquals(mapOf(blue to 0, red to 1), ranks())
            send("pause")
            assertEquals(mapOf(blue to 0), ranks())
        }

    @Test
    fun `delivery sees the previous station color win a queue tie`() =
        runBlocking {
            receive(demand(0, 1))
            val active = send("resume").mine()
            send("finish", batch = active.id)
            receive(demand(2, 3))
            assertEquals(mapOf(blue to 1, yellow to 2), repo.outbound().snapshot!!.queueRank)
        }

    @Test
    fun `replacing demand keeps existing reservations while updating the awaiting-color count`() =
        runBlocking {
            receive(demand(2, 2, 2))
            val waiting = send("sync")
            assertEquals(2, waiting.row(yellow).remaining)
            assertEquals(2, waiting.row(blue).remaining)
            assertEquals(2, waiting.unassigned)
            val assigned = send("resume").mine()
            assertEquals(2, assigned.planned)
            assertEquals(yellow, assigned.color)

            receive(demand(0))
            val other = send("resume", second)
            assertEquals(0, other.unassigned)
            assertTrue(other.colors.all { it.remaining == 0 })
            assertTrue(other.active.none { it.station == other.number })
            assertEquals(assigned, send("sync").mine())

            receive(demand(0, unknown = 3))
            assertEquals(3, send("sync").unassigned)
        }

    @Test
    fun `simultaneous reservations survive restart and retry without touching delivery`() =
        runBlocking {
            receive(demand(23, 18))
            val views = listOf(first, second).map { async { send("resume", it) } }.awaitAll()
            val assigned = views.map { it.mine() }
            assertEquals(setOf(yellow, blue), assigned.map { it.color }.toSet())
            assertEquals(listOf(15, 15), assigned.map { it.planned })
            val restarted = InflationRepository(database, palette, config, false)
            val current = restarted.apply(first, InflationCommand("sync"))
            assertEquals(assigned[0], current.mine())
            assertEquals(8, current.row(yellow).remaining)
            assertEquals(3, current.row(blue).remaining)
            assertFailsWith<StationConflict> { send("finish", second, assigned[0].id) }
            val done = send("finish", first, assigned[0].id)
            assertEquals(15, done.undo!!.confirmed)
            assertFailsWith<StationConflict> { send("finish", first, assigned[0].id) }
            val restored = send("undo", first, assigned[0].id)
            assertEquals(assigned[0].color, restored.mine().color)
            assertEquals(15, restored.mine().planned)
            assertEquals(assigned[1], restored.active.single { it.station == views[1].number })
        }

    @Test
    fun `partial completion, deferred pause, short final batch and replay reset`() =
        runBlocking {
            val demo = InflationRepository(database, palette, config, true)
            val replay = SyncResponse(0, demand(15), generation = "A")
            demo.receive(demo.hello(), replay)
            val batch = demo.apply(first, InflationCommand("resume")).mine()
            demo.apply(first, InflationCommand("pause"))
            demo.apply(first, InflationCommand("settings", batchSize = 10, skipLength = 3))
            assertEquals(batch, demo.apply(first, InflationCommand("sync")).mine())
            assertFailsWith<IllegalArgumentException> { demo.apply(first, InflationCommand("finish", batch.id, 16)) }
            val partial = demo.apply(first, InflationCommand("finish", batch.id, 9))
            assertEquals(9, partial.undo!!.confirmed)
            assertEquals(0, partial.active.size)
            assertEquals(6, partial.row(yellow).remaining)
            val last = demo.apply(first, InflationCommand("resume")).mine()
            assertEquals(6, last.planned)
            demo.apply(first, InflationCommand("pause"))
            demo.receive(demo.hello(), replay.copy(generation = "B"))
            val reset = demo.apply(first, InflationCommand("sync"))
            assertTrue(reset.active.isEmpty())
            assertNull(reset.undo)
            assertEquals(10, reset.batchSize)
            assertEquals(3, reset.skipLength)
            assertEquals(15, reset.row(yellow).remaining)
        }

    @Test
    fun `loss is charged exactly once across stations and reopens only the missing quantity`() =
        runBlocking {
            receive(demand(5, 0))
            val batch = send("resume").mine()
            send("pause")
            send("finish", batch = batch.id)
            val loss = InflationCommand("loss", quantity = 1, operationId = UUID.randomUUID().toString(), color = "#FEFF01", expected = 0)
            val calls =
                listOf(first, second).map { station ->
                    async { runCatching { repo.apply(station, loss) }.exceptionOrNull() }
                }.awaitAll()
            assertEquals(1, calls.count { it == null })
            assertEquals(1, calls.count { it is StationConflict })
            val after = send("sync", second).row(yellow)
            assertEquals(4L, after.free)
            assertEquals(1L, after.lost)
            assertEquals(1, after.remaining)
            assertFailsWith<StationConflict> { send("undo", batch = batch.id) }
            assertFailsWith<StationConflict> { repo.apply(first, loss.copy(expected = 1)) }
            val next = loss.copy(operationId = UUID.randomUUID().toString())
            assertFailsWith<StationConflict> { repo.apply(first, next) }
            assertFailsWith<StationConflict> { repo.apply(first, next.copy(quantity = 5, expected = 1)) }
            assertFailsWith<IllegalArgumentException> { repo.apply(first, next.copy(quantity = 0, expected = 1)) }
            assertEquals(1, send("resume", second).mine().planned)
            assertTrue(send("resume").active.none { it.station == batch.station })
            assertEquals(4L, repo.outbound().snapshot!!.supply[yellow])
        }

    @Test
    fun `ready loss uses up spare opening stock before requesting a replacement`() =
        runBlocking {
            receive(demand(3, 0))
            val stock = InflationCommand("stock", color = yellow, quantity = 4, expected = 0)
            repo.apply(first, stock)
            val loss = InflationCommand("loss", color = yellow, quantity = 1, expected = 0, operationId = UUID.randomUUID().toString())
            val row = repo.apply(first, loss).row(yellow)
            assertEquals(4, row.stock)
            assertEquals(3L, row.free)
            assertEquals(0, row.remaining)
            val restarted = InflationRepository(database, palette, config, false)
            assertEquals(3L, restarted.apply(second, InflationCommand("sync")).row(yellow).free)
            assertFailsWith<StationConflict> { repo.apply(second, stock.copy(quantity = 0, expected = 4)) }
            assertEquals(3L, send("sync").row(yellow).free)
        }

    @Test
    fun `stock, missing colors, late assignment and fixed assignment`() =
        runBlocking {
            receive(demand(200, 0, 6))
            val opening = InflationCommand("stock", color = yellow, quantity = 200, expected = 0)
            repo.apply(first, opening)
            val held = send("resume")
            assertEquals(6, held.unassigned)
            assertEquals(0, held.active.size)
            receive(demand(201, 0, 6))
            val one = send("sync").mine()
            assertEquals(1, one.planned)
            receive(demand(201, 6))
            val changed = send("sync")
            assertEquals(0, changed.unassigned)
            assertEquals(6, changed.row(blue).remaining)
            assertEquals(one, changed.mine())
            assertFailsWith<StationConflict> { repo.apply(second, opening.copy(quantity = 2)) }
            val next = send("finish", first, one.id).mine()
            assertEquals(blue, next.color)
            assertEquals(6, next.planned)
        }

    @Test
    fun `skip lasts for five completed local batches including partial batches`() =
        runBlocking {
            receive(demand(50, 40))
            repo.apply(first, InflationCommand("settings", batchSize = 2, skipLength = 5))
            val a = send("resume").mine()
            var view = send("skip", first, a.id)
            assertEquals(blue, view.mine().color)
            val b = send("resume", second).mine()
            assertEquals(yellow, b.color)
            send("pause", second)
            send("finish", second, b.id)
            // Keep yellow the largest by increasing the feed while the blue batch is active.
            receive(demand(90, 40))
            repeat(5) { step ->
                assertEquals((5 - step).toLong(), view.row(yellow).deferredFor)
                assertEquals(blue, view.mine().color)
                view = repo.apply(first, InflationCommand("finish", view.mine().id, 1))
            }
            assertEquals(yellow, view.mine().color)
            assertEquals(0L, view.row(yellow).deferredFor)
        }

    @Test
    fun `only deferred color waits for explicit restore and ties favor station color`() =
        runBlocking {
            receive(demand(4, 5))
            repo.apply(first, InflationCommand("settings", batchSize = 1, skipLength = 2))
            val initial = send("resume").mine()
            assertEquals(blue, initial.color)
            val tied = send("finish", first, initial.id).mine()
            assertEquals(blue, tied.color)
            receive(demand(0, 5))
            val waiting = send("skip", first, tied.id)
            assertEquals(0, waiting.active.size)
            assertEquals(2L, waiting.row(blue).deferredFor)
            val restored = repo.apply(first, InflationCommand("restore", color = blue)).mine()
            assertNotEquals(tied.id, restored.id)
            assertEquals(blue, restored.color)
        }

    @Test
    fun `camera evidence in an earlier interval never adds to production or a new batch`() =
        runBlocking {
            receive(demand(23, 0))
            val firstBatch = send("resume").mine()
            val after = send("finish", batch = firstBatch.id)
            val next = after.mine()
            DriverManager.getConnection(database.url).use { connection ->
                val sql = """insert into inflation_observation(event_id, station_id, observed_at, reported_color, batch_id)
                    select ?, ?, started_at, ?, id from inflation_batch where id = ? and ended_at >= started_at"""
                connection.prepareStatement(sql).use { statement ->
                    statement.setObject(1, UUID.randomUUID())
                    statement.setString(2, "helium-01")
                    statement.setString(3, "желтый")
                    statement.setString(4, firstBatch.id)
                    assertEquals(1, statement.executeUpdate())
                    assertFailsWith<SQLIntegrityConstraintViolationException> { statement.executeUpdate() }
                }
                connection.createStatement().use {
                    it.executeUpdate(
                        "insert into inflation_observation(event_id, station_id, observed_at) values(random_uuid(),'helium-01',current_timestamp)",
                    )
                }
            }
            val refreshed = send("sync")
            assertEquals(next, refreshed.mine())
            assertEquals(8, refreshed.mine().planned)
            assertEquals(15, refreshed.undo!!.confirmed)
        }
}
