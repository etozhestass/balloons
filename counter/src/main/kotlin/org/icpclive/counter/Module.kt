package org.icpclive.counter

import io.ktor.http.CacheControl
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.CachingOptions
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.auth.authenticate
import io.ktor.server.http.content.react
import io.ktor.server.http.content.singlePageApplication
import io.ktor.server.plugins.ContentTransformationException
import io.ktor.server.plugins.cachingheaders.CachingHeaders
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.path
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import java.util.UUID

internal fun Application.counterModule(
    database: CounterDatabase,
    repository: InflationRepository,
    language: Language,
    sync: CounterSync? = null,
) {
    install(ContentNegotiation) {
        json(Json { encodeDefaults = true })
    }
    install(CachingHeaders) {
        options { call, _ ->
            if (call.request.path().startsWith("/assets/")) {
                CachingOptions(CacheControl.MaxAge(maxAgeSeconds = 31536000))
            } else {
                CachingOptions(CacheControl.NoStore(null))
            }
        }
    }
    operatorAuth(Operators(database), language)
    if (sync != null) launch { sync.run() }

    routing {
        authenticate {
            post("/api/inflation/{station}") {
                try {
                    val station = UUID.fromString(call.parameters["station"]).toString()
                    val command = call.receive<InflationCommand>()
                    call.respond(repository.apply(station, command))
                } catch (_: StationConflict) {
                    call.respond(HttpStatusCode.Conflict)
                } catch (_: SyncUnavailable) {
                    call.respond(HttpStatusCode.ServiceUnavailable)
                } catch (_: ContentTransformationException) {
                    call.respond(HttpStatusCode.BadRequest)
                } catch (_: IllegalArgumentException) {
                    call.respond(HttpStatusCode.BadRequest)
                }
            }
        }
        // Unknown APIs must not fall through to the React HTML entry point.
        get("/api/{...}") { call.respond(HttpStatusCode.NotFound) }
        singlePageApplication {
            react("frontend")
            useResources = true
        }
    }
}
