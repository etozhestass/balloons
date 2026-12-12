package org.icpclive.counter

import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.parse
import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.icpclive.balloons.inflation.InflationPalette
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ApiTest {
    @TempDir
    lateinit var directory: Path
    private val station = "/api/inflation/${UUID.randomUUID()}"
    private val sync = """{"type":"sync"}"""

    private fun operator(vararg arguments: String) {
        CounterCommand().parse(listOf("-c", directory.toString(), "operator") + arguments)
    }

    private fun counter(
        language: Language = Language.EN,
        block: suspend HttpClient.() -> Unit,
    ) {
        CounterDatabase(directory.resolve("h2-counter")).use { database ->
            testApplication {
                application {
                    counterModule(database, InflationRepository(database, InflationPalette.load(), null, false), language)
                }
                client.block()
            }
        }
    }

    private suspend fun HttpClient.send(
        path: String,
        body: String,
        token: String? = null,
    ) = post(path) {
        if (token != null) bearerAuth(token)
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private suspend fun HttpResponse.json() = Json.parseToJsonElement(bodyAsText()).jsonObject

    private suspend fun HttpClient.login(password: String) =
        send("/api/login", """{"login":"operator","password":"$password"}""").json().getValue("token").jsonPrimitive.content

    @Test
    fun `preparation only needs a Counter operator and survives restart without Balloons`() {
        operator("create", "operator", "first")
        lateinit var token: String
        counter(Language.RU) {
            val anonymous = get("/api/info").json()
            assertEquals(JsonNull, anonymous["login"])
            assertEquals("RU", anonymous.getValue("language").jsonPrimitive.content)
            assertEquals(HttpStatusCode.NotFound, get("/api/balloons").status)
            assertEquals(HttpStatusCode.Unauthorized, send(station, sync).status)
            assertEquals(HttpStatusCode.Unauthorized, send(station, sync, "invalid").status)
            val wrong = """{"login":"operator","password":"wrong"}"""
            assertEquals(HttpStatusCode.Forbidden, send("/api/login", wrong).status)
            assertTrue(send("/api/register", wrong).status in setOf(HttpStatusCode.NotFound, HttpStatusCode.MethodNotAllowed))

            token = login("first")
            val info = get("/api/info") { bearerAuth(token) }.json()
            assertEquals("operator", info.getValue("login").jsonPrimitive.content)
            assertEquals(HttpStatusCode.BadRequest, send("/api/inflation/broken", sync, token).status)
            assertEquals(HttpStatusCode.BadRequest, send(station, "{}", token).status)
            assertEquals(HttpStatusCode.BadRequest, send(station, """{"type":"invalid"}""", token).status)
            val plan = """{"type":"prepare","targets":{"#1E00FE":5},"revision":0}"""
            val active = send(station, plan, token).json().getValue("active").jsonArray.single().jsonObject
            assertEquals("5", active.getValue("planned").jsonPrimitive.content)
            assertEquals(HttpStatusCode.Conflict, send(station, plan, token).status)
        }
        counter {
            val view = send(station, sync, token).json()
            assertEquals("true", view.getValue("preparing").jsonPrimitive.content)
            assertEquals("false", view.getValue("contestLoaded").jsonPrimitive.content)
            assertEquals(1, view.getValue("active").jsonArray.size)
        }
    }

    @Test
    fun `operator changes revoke tokens and cannot accidentally overwrite another account`() {
        CounterCommand().parse(listOf("-c", directory.toString(), "--demo-replay", "operator", "create", "operator", "demo"))
        operator("create", "operator", "first")
        assertFailsWith<CliktError> { operator("create", "operator", "other") }
        lateinit var token: String
        counter {
            token = login("first")
        }
        operator("update", "operator", "--new-password=second")
        counter {
            assertEquals(HttpStatusCode.Unauthorized, send(station, sync, token).status)
            token = login("second")
            assertEquals(HttpStatusCode.OK, send(station, sync, token).status)
        }
        operator("delete", "operator")
        counter {
            assertEquals(HttpStatusCode.Unauthorized, send(station, sync, token).status)
        }
        assertFailsWith<CliktError> { operator("delete", "operator") }
    }
}
