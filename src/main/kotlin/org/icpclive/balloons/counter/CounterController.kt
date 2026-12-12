package org.icpclive.balloons.counter

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.plugins.ContentTransformationException
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import org.icpclive.balloons.event.EventStream
import org.icpclive.counter.contract.SYNC_PATH
import org.icpclive.counter.contract.SyncRequest
import java.security.MessageDigest

/** A dedicated service credential, independent of volunteer logins and JWT keys. */
internal fun Route.counterController(
    stream: EventStream,
    token: String,
) {
    val expected = "Bearer $token".toByteArray()
    post(SYNC_PATH) {
        val header = call.request.headers[HttpHeaders.Authorization].orEmpty()
        if (!MessageDigest.isEqual(expected, header.toByteArray())) return@post call.respond(HttpStatusCode.Unauthorized)
        try {
            val request = call.receive<SyncRequest>()
            call.respond(stream.syncCounter(request))
        } catch (_: CounterConflict) {
            call.respond(HttpStatusCode.Conflict)
        } catch (_: ContentTransformationException) {
            call.respond(HttpStatusCode.BadRequest)
        } catch (_: IllegalArgumentException) {
            call.respond(HttpStatusCode.BadRequest)
        }
    }
}
