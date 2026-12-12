package org.icpclive.counter

import org.jooq.DSLContext
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import java.nio.file.Path
import java.sql.DriverManager
import kotlin.io.path.absolutePathString

class CounterDatabase(
    val path: Path,
) : AutoCloseable {
    val url = "jdbc:h2:${path.absolutePathString()};AUTO_SERVER=TRUE"
    private val anchor = DriverManager.getConnection("$url;INIT=RUNSCRIPT FROM 'classpath:counter-schema.sql'")

    init {
        try {
            StationEngine.install(DSL.using(anchor, SQLDialect.H2))
        } catch (failure: Exception) {
            anchor.close()
            throw failure
        }
    }

    fun <T> transaction(block: (DSLContext) -> T): T =
        DriverManager.getConnection(url).use { connection ->
            DSL.using(connection, SQLDialect.H2).transactionResult { tx -> block(tx.dsl()) }
        }

    override fun close() = anchor.close()
}
