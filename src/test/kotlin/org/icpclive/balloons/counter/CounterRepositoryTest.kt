package org.icpclive.balloons.counter

import kotlinx.coroutines.runBlocking
import org.icpclive.balloons.TestDatabase
import org.icpclive.balloons.event.Balloon
import org.icpclive.balloons.event.Contest
import org.icpclive.balloons.event.Problem
import org.icpclive.balloons.event.State
import org.icpclive.balloons.event.Team
import org.icpclive.balloons.inflation.InflationPalette
import org.icpclive.counter.contract.SYNC_TIMEOUT_MS
import org.icpclive.counter.contract.SupplySnapshot
import org.icpclive.counter.contract.SyncRequest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class CounterRepositoryTest {
    @TempDir lateinit var directory: Path
    private val db by lazy { TestDatabase(directory) }
    private val palette = InflationPalette.load()
    private val red = "#94161b"
    private val blue = "#1f51c6"
    private val hello = SyncRequest("live", palette.version)
    private val beforeFeed = State(Contest("", emptyList(), emptyList(), loaded = false), emptyMap())
    private val teams = (1..6).map { Team("team$it", "$it", "Team $it", if (it == 6) "other" else "spb") }
    private val a = Problem("A", "A", "A", "#FE0000FF")
    private val b = Problem("B", "B", "B", null)
    private val contest = Contest("Live", teams, listOf(a, b))
    private var now = 5_000L

    private fun repository() = CounterRepository(db.module.config, "live", palette, nowMs = { now })

    private fun snapshot(
        revision: Long,
        count: Long,
        operation: UUID? = null,
    ) = hello.copy(snapshot = SupplySnapshot(revision, mapOf(red to count), mapOf(red to 0), operation?.toString()))

    @Test
    fun `only pending regular SPB solves contribute to live demand in time order`() =
        runBlocking {
            val repo = repository()
            val runs =
                listOf(
                    Balloon("first", true, "team1", "A", 1.seconds),
                    Balloon("other", false, "team6", "A", 2.seconds),
                    Balloon("missing", false, "team4", "B", 3.seconds),
                    Balloon("otherMissing", false, "team6", "B", 4.seconds),
                    Balloon("later", false, "team2", "A", 6.seconds),
                    Balloon("earlier", false, "team3", "A", 5.seconds),
                )
            val state = State(contest, runs.associateBy { it.runId })
            val opened = repo.sync(state, null, hello)
            assertEquals(0, opened.acceptedRevision)
            assertEquals(mapOf(red to listOf(5000L, 6000L)), opened.demand.pendingMs)
            assertEquals(1, opened.demand.unassigned)
            assertTrue(opened.demand.contestLoaded && opened.demand.contestStarted)
            val carrier = db.addVolunteer("alice")
            assertTrue(db.module.balloonRepository.reserveBalloon(runs.last(), carrier, StockAtPickup(true, red)))
            val withColor = state.copy(contest = contest.copy(problems = listOf(a, b.copy(color = "#fe0001"))))
            val demand = repo.sync(withColor, null, hello).demand
            assertEquals(0, demand.unassigned)
            assertEquals(setOf(red, "#fe0001"), demand.problemColors)
            assertEquals(mapOf(red to listOf(6000L), "#fe0001" to listOf(3000L)), demand.pendingMs)
            assertEquals(mapOf(red to 1), demand.issued)
            assertEquals(-1L, repo.deliveryStock(withColor).free[red])
        }

    @Test
    fun `issued colors survive a feed restart and older pickups resolve by team and problem`() =
        runBlocking {
            val repo = repository()
            db.module.config.createConnection().use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeUpdate(
                        """insert into balloon(team_id,problem_id,delivered,track_stock,stock_color,batch_id) values
                            ('team1','A',true,true,'$blue',null),
                            ('team2','A',true,false,null,'batch'),
                            ('team3','A',true,null,null,'batch'),
                            ('team4','A',true,true,null,null),
                            ('team5','A',false,true,'$blue',null)""",
                    )
                }
            }
            assertEquals(mapOf(blue to -1L, red to -2L), repo.deliveryStock(State(contest, emptyMap())).free)
            assertEquals(mapOf(blue to -1L), repository().deliveryStock(beforeFeed).free)
        }

    @Test
    fun `offline delivery uses durable supply and local pickups and reset retires the live session`() =
        runBlocking {
            val repo = repository()
            assertEquals("waiting", repo.deliveryStock(beforeFeed).sync?.status)
            assertFalse(repo.sync(beforeFeed, null, hello).demand.contestLoaded)
            repo.contestStarted()
            val initial = snapshot(1, 4)
            repo.sync(beforeFeed, null, initial)
            assertEquals("online", repo.deliveryStock(beforeFeed).sync?.status)
            now += SYNC_TIMEOUT_MS
            val restart = repository()
            val offline = restart.deliveryStock(beforeFeed)
            assertEquals("offline", offline.sync?.status)
            assertEquals(5_000L, offline.sync?.lastSyncMs)
            assertEquals(4L, offline.free[red])
            assertEquals(0, offline.queueRank[red])
            val carrier = db.addVolunteer("alice")
            val item = Balloon("one", false, "team1", "A", 1.seconds)
            assertTrue(db.module.balloonRepository.reserveBalloon(item, carrier, StockAtPickup(true, red)))
            assertEquals(3L, restart.deliveryStock(beforeFeed).free[red])
            assertTrue(restart.sync(beforeFeed, null, initial).demand.contestStarted)
            assertEquals("online", restart.deliveryStock(beforeFeed).sync?.status)
            assertFailsWith<IllegalStateException> { CounterRepository(db.module.config, "next", palette) }
            assertFailsWith<IllegalStateException> { CounterRepository(db.module.config, "live", InflationPalette(emptyList())) }
            db.module.balloonRepository.truncate()
            assertFailsWith<IllegalStateException> { repository() }
            val next = CounterRepository(db.module.config, "next", palette)
            assertFailsWith<CounterConflict> { next.sync(beforeFeed, null, initial) }
            val empty = next.sync(beforeFeed, null, hello.copy(sessionId = "next"))
            assertEquals(0L, empty.acceptedRevision)
            assertTrue(empty.demand.issued.isEmpty())
            assertFalse(empty.demand.contestStarted)
        }

    @Test
    fun `retries after restart return the original correction decision even if free stock changed`() =
        runBlocking {
            val repo = repository()
            repo.sync(beforeFeed, null, snapshot(1, 2))
            val item = Balloon("one", false, "team1", "A", 1.seconds)
            val carrier = db.addVolunteer("alice")
            assertTrue(db.module.balloonRepository.reserveBalloon(item, carrier, StockAtPickup(true, red)))
            val removeTwo = snapshot(2, 0, UUID.randomUUID())
            val declined = repo.sync(beforeFeed, null, removeTwo)
            assertEquals(false, declined.operationAccepted)
            assertEquals(1L, declined.acceptedRevision)
            assertTrue(db.module.balloonRepository.dropBalloon(item, carrier))
            val restart = repository()
            assertEquals(false, restart.sync(beforeFeed, null, removeTwo).operationAccepted)
            val correctionId = UUID.randomUUID()
            val removeOne = snapshot(3, 1, correctionId)
            assertEquals(true, restart.sync(beforeFeed, null, removeOne).operationAccepted)
            val retry = repository()
            assertEquals(true, retry.sync(beforeFeed, null, removeOne).operationAccepted)
            assertFailsWith<CounterConflict> { retry.sync(beforeFeed, null, snapshot(3, 0, correctionId)) }
            retry.sync(beforeFeed, null, snapshot(4, 5))
            assertEquals(4L, retry.sync(beforeFeed, null, removeOne).acceptedRevision)
            assertEquals(5L, retry.deliveryStock(beforeFeed).free[red])
        }
}
