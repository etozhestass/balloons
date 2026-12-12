package org.icpclive.counter

import at.favre.lib.crypto.bcrypt.BCrypt
import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.jwt.jwt
import io.ktor.server.auth.principal
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.icpclive.counter.db.tables.references.COUNTER_OPERATOR
import org.icpclive.counter.db.tables.references.SECRET_KEY
import java.security.SecureRandom
import java.time.Instant
import java.time.temporal.ChronoUnit

private const val ISSUER = "counter"

@Serializable
private data class Credentials(
    val login: String,
    val password: String,
)

@Serializable
private data class Info(
    val login: String?,
    val language: Language,
)

internal class Operators(
    private val database: CounterDatabase,
) {
    private val table = COUNTER_OPERATOR

    val algorithm by lazy {
        val secret =
            database.transaction { db ->
                db.fetchOne(SECRET_KEY, SECRET_KEY.ID.eq(1))?.data ?: ByteArray(32).also { key ->
                    SecureRandom().nextBytes(key)
                    db.insertInto(SECRET_KEY).set(SECRET_KEY.ID, 1).set(SECRET_KEY.DATA, key).execute()
                }
            }
        Algorithm.HMAC256(secret)
    }

    fun create(
        login: String,
        password: String,
    ): Boolean {
        val hash = BCrypt.withDefaults().hashToString(12, password.toCharArray())
        return database.transaction { db ->
            db.insertInto(table).set(table.LOGIN, login).set(table.PASSWORD_HASH, hash).onDuplicateKeyIgnore().execute() == 1
        }
    }

    fun update(
        login: String,
        password: String,
    ): Boolean {
        val hash = BCrypt.withDefaults().hashToString(12, password.toCharArray())
        return database.transaction { db ->
            // Password changes revoke every previously issued token for the account.
            db.update(table).set(table.PASSWORD_HASH, hash).set(table.AUTH_VERSION, table.AUTH_VERSION.plus(1L))
                .where(table.LOGIN.eq(login)).execute() == 1
        }
    }

    fun delete(login: String): Boolean = database.transaction { db -> db.deleteFrom(table).where(table.LOGIN.eq(login)).execute() == 1 }

    suspend fun token(
        login: String,
        password: String,
    ): String? =
        withContext(Dispatchers.IO) {
            if (!validPassword(password)) return@withContext null
            val operator = database.transaction { it.fetchOne(table, table.LOGIN.eq(login)) } ?: return@withContext null
            if (!BCrypt.verifyer().verify(password.toCharArray(), operator.passwordHash).verified) return@withContext null
            JWT.create()
                .withIssuer(ISSUER)
                .withSubject(operator.id.toString())
                .withClaim("version", operator.authVersion)
                .withExpiresAt(Instant.now().plus(365, ChronoUnit.DAYS))
                .sign(algorithm)
        }

    suspend fun login(
        id: Long,
        version: Long,
    ): String? =
        withContext(Dispatchers.IO) {
            database.transaction { db ->
                db.select(table.LOGIN).from(table).where(table.ID.eq(id).and(table.AUTH_VERSION.eq(version))).fetchOne(table.LOGIN)
            }
        }
}

internal fun validPassword(password: String) = password.isNotBlank() && password.toByteArray().size <= 72

internal fun Application.operatorAuth(
    operators: Operators,
    language: Language,
) {
    install(Authentication) {
        jwt {
            realm = ISSUER
            verifier(JWT.require(operators.algorithm).withIssuer(ISSUER).build())
            validate { credential ->
                val id = credential.payload.subject?.toLongOrNull() ?: return@validate null
                val version = credential.payload.getClaim("version").asLong() ?: return@validate null
                operators.login(id, version)
            }
            challenge { _, _ -> call.respond(HttpStatusCode.Unauthorized) }
        }
    }
    routing {
        post("/api/login") {
            val credentials = call.receive<Credentials>()
            val token = operators.token(credentials.login, credentials.password)
            if (token == null) {
                call.respond(HttpStatusCode.Forbidden)
            } else {
                call.respond(mapOf("token" to token))
            }
        }
        authenticate(optional = true) {
            get("/api/info") {
                call.respond(Info(call.principal<String>(), language))
            }
        }
    }
}
