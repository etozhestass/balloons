package org.icpclive.counter

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.main
import com.github.ajalt.clikt.core.requireObject
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.check
import com.github.ajalt.clikt.parameters.options.check
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.types.enum
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.path
import com.github.ajalt.clikt.parameters.types.restrictTo
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import org.icpclive.balloons.inflation.InflationPalette
import org.icpclive.counter.contract.CounterConfig
import kotlin.io.path.Path
import kotlin.io.path.createDirectories

internal enum class Language { EN, RU }

internal class CounterCommand : CliktCommand("counter") {
    override val invokeWithoutSubcommand = true
    private val directory by option("-c", "--config-directory", help = "Directory for configuration and Counter data")
        .path(canBeFile = false).default(Path("config"))
    private val port by option("-p", "--port", help = "HTTP port").int().restrictTo(1, 65535).default(8002)
    private val lang by option("--lang", help = "Web interface language").enum<Language> { it.name.lowercase() }.default(Language.EN)
    private val demo by option("--demo-replay", help = "Use the separate replay database").flag()

    init {
        subcommands(OperatorCommand())
    }

    override fun run() {
        directory.createDirectories()
        val database = CounterDatabase(directory.resolve(if (demo) "h2-counter-replay" else "h2-counter"))
        currentContext.callOnClose { database.close() }
        if (currentContext.invokedSubcommand != null) {
            currentContext.findOrSetObject { Operators(database) }
            return
        }

        val config = CounterConfig.load(directory)
        val remote =
            config?.let {
                val url = it.balloonsUrl?.takeIf(String::isNotBlank) ?: throw CliktError("Missing balloonsUrl in counter.json")
                val token = System.getenv("COUNTER_SYNC_TOKEN").orEmpty()
                if (token.isEmpty() || token.any { it !in '!'..'~' }) {
                    throw CliktError("Set COUNTER_SYNC_TOKEN to a non-empty token with printable ASCII characters and no spaces")
                }
                url to token
            }
        val palette = InflationPalette.load(directory.resolve("inflation-colors.json"))
        val repository = InflationRepository(database, palette, config, demo)
        val sync = remote?.let { (url, token) -> CounterSync(repository, url, token) }
        embeddedServer(Netty, port = port) { counterModule(database, repository, lang, sync) }.start(wait = true)
    }
}

private class OperatorCommand : CliktCommand("operator") {
    override fun help(context: Context) = "Manage Counter operators"

    init {
        subcommands(Create(), Update(), Delete())
    }

    override fun run() {}

    private class Create : CliktCommand("create") {
        private val login by argument().check("Use a non-blank login of at most 128 characters") { it.isNotBlank() && it.length <= 128 }
        private val password by argument().check("Use a non-blank password of at most 72 bytes", ::validPassword)
        private val operators by requireObject<Operators>()

        override fun run() {
            if (!operators.create(login, password)) throw CliktError("Operator already exists")
            echo("Operator $login created")
        }
    }

    private class Update : CliktCommand("update") {
        private val login by argument()
        private val password by option("--new-password").required().check("Use a non-blank password of at most 72 bytes", ::validPassword)
        private val operators by requireObject<Operators>()

        override fun run() {
            if (!operators.update(login, password)) throw CliktError("Operator not found")
            echo("Password for $login updated")
        }
    }

    private class Delete : CliktCommand("delete") {
        private val login by argument()
        private val operators by requireObject<Operators>()

        override fun run() {
            if (!operators.delete(login)) throw CliktError("Operator not found")
            echo("Operator $login deleted")
        }
    }
}

fun main(args: Array<String>) {
    CounterCommand().main(args)
}
