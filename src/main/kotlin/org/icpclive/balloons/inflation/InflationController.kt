package org.icpclive.balloons.inflation

import io.ktor.http.HttpStatusCode
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.plugins.ContentTransformationException
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import org.icpclive.balloons.auth.VolunteerPrincipal
import org.icpclive.balloons.event.EventStream
import org.icpclive.counter.InflationCommand
import org.icpclive.counter.StationConflict
import java.util.UUID

fun Route.inflationController(
    stream: EventStream,
    access: InflationAccess,
) {
    authenticate {
        post("/api/inflation/{station}") {
            val user = call.principal<VolunteerPrincipal>()!!.volunteer
            if (!access.allows(user)) return@post call.respond(HttpStatusCode.Forbidden)
            try {
                val station = UUID.fromString(call.parameters["station"]).toString()
                val command = call.receive<InflationCommand>()
                call.respond(stream.inflation(station, command))
            } catch (_: StationConflict) {
                call.respond(HttpStatusCode.Conflict)
            } catch (_: ContentTransformationException) {
                call.respond(HttpStatusCode.BadRequest)
            } catch (_: IllegalArgumentException) {
                call.respond(HttpStatusCode.BadRequest)
            }
        }
    }
}
