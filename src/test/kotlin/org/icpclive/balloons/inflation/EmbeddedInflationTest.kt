package org.icpclive.balloons.inflation

import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.Json
import org.icpclive.balloons.SYNC_TOKEN
import org.icpclive.balloons.admin.Role
import org.icpclive.balloons.apiTest
import org.icpclive.balloons.counter.CounterRepository
import org.icpclive.balloons.event.Contest
import org.icpclive.balloons.event.State
import org.icpclive.balloons.json
import org.icpclive.balloons.text
import org.icpclive.counter.InflationCommand
import org.icpclive.counter.InflationView
import org.icpclive.counter.contract.SYNC_PATH
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EmbeddedInflationTest {
    @TempDir lateinit var directory: Path
    private val first = UUID.randomUUID().toString()
    private val second = UUID.randomUUID().toString()

    @Test
    fun `external config overrides embedded operators and exposes only a public URL to approved users`() {
        directory.resolve("inflation.json").writeText("""{"operatorLogin":"operator"}""")
        val url = "https://counter.example.org"
        directory.resolve("counter.json").writeText("""{"sessionId":"test","counterUrl":"$url"}""")
        apiTest(directory) {
            assertNull(get("/api/info").json()["counterUrl"].text)
            assertNull(get("/api/info", db.tokenFor("pending", Role.PENDING)).json()["counterUrl"].text)
            val operator = db.tokenFor("operator")
            val info = get("/api/info", operator).json()
            assertEquals(url, info["counterUrl"].text)
            assertEquals("false", info["canInflate"].text)
            assertFalse(info.toString().contains(SYNC_TOKEN))
            assertEquals(HttpStatusCode.NotFound, post("/api/inflation/$first", """{"type":"sync"}""", operator).status)
        }
    }

    @Test
    fun `legacy operator prepares before the feed loads and the plan survives a restart`() {
        directory.resolve("inflation.json").writeText("""{"operatorLogin":"operator"}""")
        apiTest(directory) {
            val token = db.tokenFor("operator")
            val info = get("/api/info", token).json()
            assertEquals("true", info["canInflate"].text)
            assertNull(info["counterUrl"].text)
            assertEquals(HttpStatusCode.NotFound, post(SYNC_PATH, "{}", SYNC_TOKEN).status)
            val command = InflationCommand("prepare", targets = mapOf("#ff0000" to 4), revision = 0)
            val result = post("/api/inflation/$first", Json.encodeToString(command), token)
            assertEquals(HttpStatusCode.OK, result.status)
            val view = Json.decodeFromJsonElement(InflationView.serializer(), result.json())
            assertEquals("embedded", view.sync.status)
            assertFalse(view.contestLoaded)
            assertTrue(view.preparing)
            assertEquals(4, view.active.single().planned)
            val counter = CounterRepository(db.module.config, null, InflationPalette.load())
            val state = State(Contest("", emptyList(), emptyList(), loaded = false), emptyMap())
            assertEquals(view, counter.inflation(state, first, InflationCommand("sync")))
            db.module.balloonRepository.truncate()
            val reset = counter.inflation(state, first, InflationCommand("sync"))
            assertFalse(reset.preparing)
            assertTrue(reset.active.isEmpty())
        }
    }

    @Test
    fun `without a configured operator inflation is disabled`() =
        apiTest(directory) {
            val token = db.tokenFor("operator")
            assertEquals("false", get("/api/info", token).json()["canInflate"].text)
            assertEquals(HttpStatusCode.Forbidden, post("/api/inflation/$first", """{"type":"sync"}""", token).status)
        }

    @Test
    fun `an empty or blank operator list disables inflation even with a legacy login`() {
        val file = directory.resolve("inflation.json")
        file.writeText("""{"operatorLogin":"old","operatorLogins":[]}""")
        assertFalse(InflationAccess.load(directory).enabled)
        file.writeText("""{"operatorLogins":["","  "]}""")
        assertFalse(InflationAccess.load(directory).enabled)
    }

    @Test
    fun `two configured operators can use separate stations after approval`() {
        directory.resolve("inflation.json").writeText("""{"operatorLogins":["station-user","station-two"]}""")
        apiTest(directory) {
            val url = "/api/inflation/$first"
            val body = """{"type":"sync"}"""
            assertEquals("false", get("/api/info").json()["canInflate"].text)
            assertEquals(HttpStatusCode.Unauthorized, post(url, body).status)
            for (other in listOf(db.tokenFor("operator"), db.tokenFor("Station-user", Role.MANAGER))) {
                val info = get("/api/info", other).json()
                assertEquals("true", info["canAccess"].text)
                assertEquals("false", info["canInflate"].text)
                assertEquals(HttpStatusCode.Forbidden, post(url, body, other).status)
                assertEquals(HttpStatusCode.Forbidden, post(url, """{"type":"resume"}""", other).status)
            }
            val id = db.addVolunteer("station-user", Role.PENDING)
            val token = db.token(id)
            assertEquals("false", get("/api/info", token).json()["canInflate"].text)
            assertEquals(HttpStatusCode.Forbidden, post(url, body, token).status)
            val partner = db.tokenFor("station-two")
            assertEquals("true", get("/api/info", partner).json()["canInflate"].text)
            val partnerView = post("/api/inflation/$second", body, partner)
            assertEquals(HttpStatusCode.OK, partnerView.status)
            db.module.volunteerRepository.updateFlags(id, canAccess = true)
            assertEquals("true", get("/api/info", token).json()["canInflate"].text)
            val view = post(url, body, token)
            assertEquals(HttpStatusCode.OK, view.status)
            assertNotEquals(partnerView.json()["number"], view.json()["number"])
            assertEquals(HttpStatusCode.BadRequest, post(url, """{"type":"settings","batchSize":0,"skipLength":5}""", token).status)
            assertEquals(HttpStatusCode.Conflict, post(url, """{"type":"finish","batchId":"stale"}""", token).status)
        }
    }
}
