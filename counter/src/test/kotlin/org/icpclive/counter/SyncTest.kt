package org.icpclive.counter

import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.icpclive.balloons.inflation.InflationPalette
import org.icpclive.counter.contract.CounterConfig
import org.icpclive.counter.contract.DeliveryDemand
import org.icpclive.counter.contract.SYNC_TIMEOUT_MS
import org.icpclive.counter.contract.SyncResponse
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SyncTest {
    @TempDir lateinit var directory: Path
    private val palette = InflationPalette.load()
    private val red = "#94161b"
    private val blue = "#1f51c6"
    private val config = CounterConfig("main")
    private var now = 1_000L
    private val db by lazy { CounterDatabase(directory.resolve("counter")) }

    @AfterEach
    fun close() = db.close()

    private fun repository() = InflationRepository(db, palette, config, false) { now }

    private suspend fun InflationRepository.view() = apply("one", InflationCommand("sync"))

    private fun InflationView.redRow() = colors.single { it.color == red }

    private suspend fun InflationRepository.publish(demand: DeliveryDemand = DeliveryDemand()) {
        val request = outbound()
        receive(request, SyncResponse(request.snapshot!!.revision, demand))
    }

    private suspend fun InflationRepository.nextCorrection() =
        withTimeout(3_000L) {
            while (!view().sync.pending) changes.receive()
            outbound().also { assertNotNull(it.snapshot?.operationId) }
        }

    @Test
    fun `two stations prepare fifty offline then deliveries and restart leave forty free`() =
        runBlocking<Unit> {
            val repo = repository()
            assertEquals("waiting", repo.view().sync.status)
            for (station in listOf("one", "two")) repo.apply(station, InflationCommand("settings", batchSize = 25, skipLength = 5))
            val first = repo.apply("one", InflationCommand("prepare", targets = mapOf(red to 50), revision = 0))
            val second = repo.apply("two", InflationCommand("resume"))
            assertEquals(listOf(25, 25), second.active.map { it.planned })
            repo.apply("one", InflationCommand("finish", first.active.single().id))
            repo.apply("two", InflationCommand("finish", second.active.last().id))
            repo.receive(repo.hello(), SyncResponse(0, DeliveryDemand()))
            val message = repo.outbound()
            assertEquals(50L, message.snapshot!!.supply[red])
            repo.publish()
            assertEquals(message, repo.outbound())
            val delivered = DeliveryDemand(issued = mapOf(red to 10))
            repo.publish(delivered)
            val restarted = repository()
            restarted.receive(restarted.hello(), SyncResponse(message.snapshot!!.revision, delivered))
            val row = restarted.view().redRow()
            assertEquals(40L, row.free)
            assertEquals(50L, row.planReady)
            assertEquals(message, restarted.outbound())
            assertFailsWith<IllegalArgumentException> { InflationRepository(db, palette, CounterConfig("practice"), false) }
            assertFailsWith<IllegalArgumentException> { InflationRepository(db, InflationPalette(emptyList()), config, false) }
        }

    @Test
    fun `a stale feed keeps spent stock but cannot issue live jobs or decrease published stock`() =
        runBlocking<Unit> {
            val repo = repository()
            repo.apply("one", InflationCommand("stock", color = red, expected = 0, quantity = 3))
            val delivery = DeliveryDemand(pendingMs = mapOf(blue to listOf(15L)), issued = mapOf(red to 1))
            repo.publish(delivery)
            now += SYNC_TIMEOUT_MS
            val stale = repo.apply("one", InflationCommand("resume"))
            assertEquals("offline", stale.sync.status)
            assertEquals(1_000L, stale.sync.lastSyncMs)
            assertEquals(2L, stale.redRow().free)
            assertTrue(stale.active.isEmpty())
            assertFailsWith<SyncUnavailable> {
                repo.apply("one", InflationCommand("stock", color = red, expected = 3, quantity = 2))
            }
            val prep = repo.apply("one", InflationCommand("prepare", targets = mapOf(red to 5), revision = 0))
            assertTrue(prep.active.single().preparation)
            repo.apply("one", InflationCommand("finish", prep.active.single().id))
            repo.publish(delivery)
            assertEquals(blue, repo.view().active.single().color)
            assertEquals(6L, repo.outbound().snapshot!!.supply[red])
        }

    @Test
    fun `lost correction response is recovered with one UUID even after more production and restart`() =
        runBlocking<Unit> {
            val repo = repository()
            val prep = repo.apply("one", InflationCommand("prepare", targets = mapOf(red to 20), revision = 0))
            val active = repo.apply("one", InflationCommand("finish", prep.active.single().id)).active.single()
            repo.publish()
            val loss = InflationCommand("loss", color = red, expected = 0, quantity = 1, operationId = UUID.randomUUID().toString())
            val waiter = async { repo.apply("one", loss) }
            val request = repo.nextCorrection()
            assertEquals(14L, request.snapshot!!.supply[red])
            assertEquals(loss.operationId, request.snapshot!!.operationId)
            waiter.cancelAndJoin()
            repo.apply("one", InflationCommand("finish", active.id))
            val restarted = repository()
            val revision = request.snapshot!!.revision
            restarted.receive(restarted.hello(), SyncResponse(revision, DeliveryDemand()))
            assertEquals(request, restarted.outbound())
            restarted.receive(request, SyncResponse(revision, DeliveryDemand(), operationAccepted = true))
            val view = restarted.view()
            assertFalse(view.sync.pending)
            assertEquals(19L, view.redRow().free)
            assertEquals(1L, view.redRow().lost)
            assertEquals(19L, restarted.outbound().snapshot!!.supply[red])
            assertFailsWith<StationConflict> { restarted.apply("one", loss) }
        }

    @Test
    fun `delivery wins concurrent undo and the rejected batch remains confirmed`() =
        runBlocking<Unit> {
            val repo = repository()
            val id = repo.apply("one", InflationCommand("prepare", targets = mapOf(red to 1), revision = 0)).active.single().id
            repo.apply("one", InflationCommand("finish", id))
            repo.publish()
            val undo = async { runCatching { repo.apply("one", InflationCommand("undo", id)) } }
            val request = repo.nextCorrection()
            val delivery = DeliveryDemand(issued = mapOf(red to 1))
            repo.receive(request, SyncResponse(1, delivery, operationAccepted = false))
            assertTrue(undo.await().exceptionOrNull() is StationConflict)
            val view = repo.view()
            assertEquals(id, view.undo?.id)
            assertEquals(0L, view.redRow().free)
            assertEquals(1L, view.redRow().planReady)
            assertFalse(view.sync.pending)
            assertEquals(1L, repo.outbound().snapshot!!.supply[red])
        }
}
