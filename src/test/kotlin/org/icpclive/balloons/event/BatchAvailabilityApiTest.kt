package org.icpclive.balloons.event

import io.ktor.client.plugins.websocket.webSocket
import io.ktor.http.HttpStatusCode
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.icpclive.balloons.Api
import org.icpclive.balloons.SYNC_TOKEN
import org.icpclive.balloons.admin.Role
import org.icpclive.balloons.apiTest
import org.icpclive.balloons.inflation.InflationPalette
import org.icpclive.balloons.json
import org.icpclive.balloons.next
import org.icpclive.balloons.text
import org.icpclive.counter.InflationCommand
import org.icpclive.counter.InflationView
import org.icpclive.counter.contract.SYNC_PATH
import org.icpclive.counter.contract.SupplySnapshot
import org.icpclive.counter.contract.SyncRequest
import org.icpclive.counter.contract.SyncResponse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class BatchAvailabilityApiTest {
    @TempDir lateinit var directory: Path
    private val availability = "/api/batches/availability"

    private val hello = SyncRequest("test", InflationPalette.load().version, demo = true)
    private val red = "#94161b"

    private fun enableCounter() = directory.resolve("counter.json").writeText("""{"sessionId":"test"}""")

    private suspend fun Api.sync(request: SyncRequest = hello): SyncResponse {
        val reply = post(SYNC_PATH, Json.encodeToString(request), SYNC_TOKEN)
        assertEquals(HttpStatusCode.OK, reply.status)
        return Json.decodeFromJsonElement(SyncResponse.serializer(), reply.json())
    }

    private suspend fun Api.stock(
        count: Long,
        revision: Long = 1,
    ) = hello.copy(generation = sync().generation, snapshot = SupplySnapshot(revision, mapOf(red to count), emptyMap()))

    private fun replay(): DemoReplay {
        val teams = (1..6).map { Team("team$it", "$it", "Team $it", "spb") }
        val seats = teams.mapIndexed { index, team -> Seat(team.displayName, index.toDouble(), 0.0, team.hall) }
        val contest = Contest("Delivery", teams, listOf(Problem("A", "A", "A", "#ff0000")), seats)
        val runs = teams.map { Balloon(it.id, false, it.id, "A", Duration.ZERO) }
        return DemoReplay(State(contest, runs.associateBy { it.runId }))
    }

    private suspend fun Api.waitForReplay(token: String) =
        withTimeout(10.seconds) {
            while (get("/api/demo-replay", token).json()["released"].text != "6") delay(10)
        }

    private suspend fun Api.checkAvailable(
        expected: Int,
        token: String,
    ) {
        val result = get("$availability?hall=spb", token).json()
        assertEquals("spb", result["hall"].text)
        assertEquals(expected.toString(), result["count"].text)
    }

    @Test
    fun `embedded production pickup and transit loss share stock and replay reset keeps opening stock`() {
        directory.resolve("inflation.json").writeText("""{"operatorLogin":"operator"}""")
        apiTest(directory, demoReplay = replay()) {
            val operator = db.tokenFor("operator")
            val runner = db.tokenFor("runner")
            val path = "/api/inflation/${UUID.randomUUID()}"
            waitForReplay(runner)

            suspend fun station(command: InflationCommand): InflationView {
                val result = post(path, Json.encodeToString(command), operator)
                assertEquals(HttpStatusCode.OK, result.status)
                return Json.decodeFromJsonElement(InflationView.serializer(), result.json())
            }

            checkAvailable(0, runner)
            station(InflationCommand("stock", color = red, expected = 0, quantity = 1))
            val batch = station(InflationCommand("resume")).active.single()
            assertEquals(5, batch.planned)
            checkAvailable(1, runner)
            val ready = station(InflationCommand("finish", batchId = batch.id, quantity = 1))
            checkAvailable(2, runner)
            assertEquals(HttpStatusCode.NoContent, post("/api/batches", """{"hall":"spb","count":5}""", runner).status)
            val undo = InflationCommand("undo", batchId = batch.id)
            assertEquals(HttpStatusCode.Conflict, post(path, Json.encodeToString(undo), operator).status)
            client.webSocket("/api/balloons") {
                send(runner)
                val state = Json.decodeFromString<State>((incoming.next() as Frame.Text).readText())
                val item = state.balloons.values.first { it.takenBy == "runner" }
                val loss = """{"runId":"${item.runId}","pickupId":"${assertNotNull(item.pickupId)}"}"""
                assertEquals(HttpStatusCode.NoContent, post("/api/balloons/loss", loss, runner).status)
            }
            val status = station(InflationCommand("sync"))
            val row = status.colors.single { it.color == red }
            assertEquals(0L, row.free)
            assertEquals(1L, row.lost)
            assertEquals(5, row.liveNeeded)
            checkAvailable(0, runner)

            val generation = get("/api/demo-replay", runner).json()["generation"].text
            assertEquals(HttpStatusCode.OK, post("/api/demo-replay/$generation/restart", "{}", runner).status)
            waitForReplay(runner)
            checkAvailable(1, runner)
            val fresh = station(InflationCommand("sync"))
            assertEquals(ready.number, fresh.number)
            assertEquals(0L, fresh.colors.single { it.color == red }.lost)
        }
    }

    @Test
    fun `embedded correction and concurrent pickup cannot both spend the last balloon`() {
        directory.resolve("inflation.json").writeText("""{"operatorLogin":"operator"}""")
        apiTest(directory, demoReplay = replay()) {
            val operator = db.tokenFor("operator")
            val runner = db.tokenFor("runner")
            val path = "/api/inflation/${UUID.randomUUID()}"
            waitForReplay(runner)
            val opening = InflationCommand("stock", color = red, expected = 0, quantity = 1)
            assertEquals(HttpStatusCode.OK, post(path, Json.encodeToString(opening), operator).status)
            coroutineScope {
                val pickup = async { post("/api/batches", """{"hall":"spb","count":1}""", runner).status }
                val correction = async { post(path, Json.encodeToString(opening.copy(expected = 1, quantity = 0)), operator).status }
                val removed = correction.await()
                if (removed == HttpStatusCode.OK) {
                    assertEquals(HttpStatusCode.Conflict, pickup.await())
                } else {
                    assertEquals(HttpStatusCode.Conflict, removed)
                    assertEquals(HttpStatusCode.NoContent, pickup.await())
                }
            }
            checkAvailable(0, runner)
        }
    }

    @Test
    fun `carrier can take available stock then add confirmed production deliver and return`() {
        enableCounter()
        apiTest(directory, demoReplay = replay()) {
            val runner = db.tokenFor("runner")
            waitForReplay(runner)
            checkAvailable(0, runner)
            sync(stock(3))
            checkAvailable(3, runner)
            assertEquals(HttpStatusCode.NoContent, post("/api/batches", """{"hall":"spb","count":5}""", runner).status)
            checkAvailable(0, runner)

            client.webSocket("/api/balloons") {
                send(runner)
                val state = Json.decodeFromString<State>((incoming.next() as Frame.Text).readText())
                val taken = state.balloons.values.filter { it.takenBy == "runner" }
                assertEquals(3, taken.size)
                val batchId = assertNotNull(taken.map { it.batchId }.distinct().single())
                sync(stock(4, revision = 2))
                checkAvailable(1, runner)
                val noHall = """{"count":1,"hall":null,"batchId":"$batchId","expectedSize":3}"""
                assertEquals(HttpStatusCode.BadRequest, post("/api/batches", noHall, runner).status)
                checkAvailable(1, runner)
                val add = """{"hall":"spb","count":5,"batchId":"$batchId","expectedSize":3}"""
                assertEquals(HttpStatusCode.NoContent, post("/api/batches", add, runner).status)
                val place = state.contest.teams.single { it.id == taken.first().teamId }.displayName
                val path = "/api/batches/$batchId"
                val previous = Json.encodeToString(taken.associate { it.runId to it.pickupId })
                val stale = """{"expectedItems":$previous}"""
                assertEquals(HttpStatusCode.Conflict, post("$path/deliver", stale, runner).status)
                assertEquals(HttpStatusCode.Conflict, post("$path/return", stale, runner).status)
                val staleStop = """{"place":"$place","hall":"spb","expectedItems":{}}"""
                assertEquals(HttpStatusCode.Conflict, post("$path/deliver-stop", staleStop, runner).status)
                assertEquals(HttpStatusCode.NoContent, post("$path/deliver-stop", """{"place":"$place","hall":"spb"}""", runner).status)
                checkAvailable(0, runner)
                assertEquals(HttpStatusCode.NoContent, post("$path/return", "{}", runner).status)
                checkAvailable(3, runner)
            }
            client.webSocket("/api/balloons") {
                send(runner)
                val state = Json.decodeFromString<State>((incoming.next() as Frame.Text).readText())
                val run = state.balloons.values.first { it.takenBy == null }
                send(Json.encodeToString<Command>(TakeBalloon(run.runId)))
                val event = Json.decodeFromString<Event>((incoming.next() as Frame.Text).readText()) as BalloonUpdated
                assertEquals("runner", event.balloon.takenBy)
                checkAvailable(2, runner)
            }
        }
    }

    @Test
    fun `losing one of five releases the request without returning the missing unit to stock`() {
        enableCounter()
        apiTest(directory, demoReplay = replay()) {
            val runner = db.tokenFor("runner")
            val other = db.tokenFor("other")
            val loss = "/api/balloons/loss"
            waitForReplay(runner)

            suspend fun carried(): List<Balloon> {
                var result = emptyList<Balloon>()
                client.webSocket("/api/balloons") {
                    send(runner)
                    val state = Json.decodeFromString<State>((incoming.next() as Frame.Text).readText())
                    result = state.balloons.values.filter { it.takenBy == "runner" && !it.delivered }
                }
                return result
            }

            val opening = stock(5)
            sync(opening)
            val pickup = """{"count":5,"hall":"spb"}"""
            assertEquals(HttpStatusCode.NoContent, post("/api/batches", pickup, runner).status)
            val held = carried()
            assertEquals(5, held.size)
            val one = held.first()
            val batch = assertNotNull(one.batchId)
            val request = """{"runId":"${one.runId}","pickupId":"${assertNotNull(one.pickupId)}"}"""
            val original = Json.encodeToString(held.associate { it.runId to it.pickupId })
            val staleBody = """{"expectedItems":$original}"""
            assertEquals(HttpStatusCode.Conflict, post(loss, request, other).status)
            assertEquals(HttpStatusCode.NoContent, post(loss, request, runner).status)
            assertEquals(HttpStatusCode.Conflict, post(loss, request, runner).status)
            assertEquals(4, carried().size)
            checkAvailable(0, runner)
            assertEquals(HttpStatusCode.Conflict, post("/api/batches/$batch/deliver", staleBody, runner).status)
            val demand = sync(opening).demand
            assertEquals(1L, demand.transitLost[red])
            assertEquals(4, demand.issued[red])
            assertEquals(2, demand.pendingMs[red]?.size)
            val correction = stock(4, revision = 2)
            val writeOff = correction.snapshot!!.copy(operationId = UUID.randomUUID().toString())
            assertEquals(false, sync(correction.copy(snapshot = writeOff)).operationAccepted)
            assertEquals(HttpStatusCode.NoContent, post("/api/batches/$batch/return", "{}", runner).status)
            checkAvailable(4, runner)
            assertEquals(HttpStatusCode.NoContent, post("/api/batches", pickup, runner).status)
            assertEquals(4, carried().size)
            assertEquals(HttpStatusCode.Conflict, post(loss, request, runner).status)
            assertEquals(4, carried().size)
        }
    }

    @Test
    fun `two carriers compete for one physical balloon`() {
        enableCounter()
        apiTest(directory, demoReplay = replay()) {
            val runners = listOf(db.tokenFor("alice"), db.tokenFor("bob"))
            waitForReplay(runners.first())
            sync(stock(1))
            val body = """{"hall":"spb","count":1}"""
            val results = coroutineScope { runners.map { async { post("/api/batches", body, it).status } }.awaitAll() }
            assertEquals(setOf(HttpStatusCode.NoContent, HttpStatusCode.Conflict), results.toSet())
            checkAvailable(0, runners.first())
        }
    }

    @Test
    fun `correction and concurrent pickup cannot both spend the last balloon`() {
        enableCounter()
        apiTest(directory, demoReplay = replay()) {
            val runner = db.tokenFor("runner")
            waitForReplay(runner)
            val initial = stock(1)
            sync(initial)
            val remove = initial.copy(snapshot = SupplySnapshot(2, emptyMap(), emptyMap(), UUID.randomUUID().toString()))
            coroutineScope {
                val pickup = async { post("/api/batches", """{"hall":"spb","count":1}""", runner).status }
                val correction = async { sync(remove) }
                val decision = assertNotNull(correction.await().operationAccepted)
                assertEquals(if (decision) HttpStatusCode.Conflict else HttpStatusCode.NoContent, pickup.await())
                assertEquals(decision, sync(remove).operationAccepted)
            }
            checkAvailable(0, runner)
        }
    }

    @Test
    fun `sync is restricted to the configured service and active replay generation`() {
        enableCounter()
        apiTest(directory, demoReplay = replay()) {
            val runner = db.tokenFor("runner")
            waitForReplay(runner)
            val initial = stock(3)
            val body = Json.encodeToString(initial)
            assertEquals(HttpStatusCode.Unauthorized, post(SYNC_PATH, body).status)
            assertEquals(HttpStatusCode.Unauthorized, post(SYNC_PATH, body, runner).status)
            assertEquals(HttpStatusCode.BadRequest, post(SYNC_PATH, "{}", SYNC_TOKEN).status)
            assertEquals(HttpStatusCode.NotFound, post("/api/inflation/${UUID.randomUUID()}", "{}", runner).status)
            assertEquals("false", get("/api/info", runner).json()["canInflate"].text)
            val invalid = initial.copy(snapshot = SupplySnapshot(1, mapOf(red to -1L), emptyMap()))
            assertEquals(HttpStatusCode.BadRequest, post(SYNC_PATH, Json.encodeToString(invalid), SYNC_TOKEN).status)

            suspend fun conflict(request: SyncRequest) {
                assertEquals(HttpStatusCode.Conflict, post(SYNC_PATH, Json.encodeToString(request), SYNC_TOKEN).status)
            }
            conflict(initial.copy(demo = false))
            conflict(initial.copy(generation = null))
            conflict(initial.copy(sessionId = "other"))
            conflict(initial.copy(paletteVersion = "other"))
            checkAvailable(0, runner)
            assertEquals(1L, sync(initial).acceptedRevision)
            conflict(stock(1))
            conflict(stock(1, revision = 2))
            assertEquals(2L, sync(stock(4, revision = 2)).acceptedRevision)
            conflict(initial)
            checkAvailable(4, runner)
            val reset = "/api/demo-replay/${initial.generation}/restart"
            assertEquals(HttpStatusCode.OK, post(reset, "{}", runner).status)
            waitForReplay(runner)
            conflict(initial)
            assertEquals(0L, sync().acceptedRevision)
            checkAvailable(0, runner)
        }
    }

    @Test
    fun `approved carriers can read availability without a configured station`() =
        apiTest(directory, demoReplay = replay()) {
            val runner = db.tokenFor("runner")
            waitForReplay(runner)
            assertEquals(HttpStatusCode.Unauthorized, get(availability).status)
            assertEquals(HttpStatusCode.Forbidden, get(availability, db.tokenFor("pending", Role.PENDING)).status)
            assertEquals(HttpStatusCode.BadRequest, get(availability, runner).status)
            assertEquals(HttpStatusCode.BadRequest, post("/api/batches", """{"count":1}""", runner).status)
            for (hall in listOf("", "all", "null", "*")) {
                assertEquals(HttpStatusCode.BadRequest, get("$availability?hall=$hall", runner).status)
                assertEquals(HttpStatusCode.BadRequest, post("/api/batches", """{"count":1,"hall":"$hall"}""", runner).status)
            }
            checkAvailable(6, runner)
            assertEquals(HttpStatusCode.NotFound, post(SYNC_PATH, Json.encodeToString(hello), SYNC_TOKEN).status)
            assertEquals("0", get("$availability?hall=other", runner).json()["count"].text)
        }
}
