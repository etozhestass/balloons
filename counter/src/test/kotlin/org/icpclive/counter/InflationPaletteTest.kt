package org.icpclive.counter

import kotlinx.coroutines.runBlocking
import org.icpclive.balloons.inflation.InflationPalette
import org.icpclive.counter.contract.CounterConfig
import org.icpclive.counter.contract.DeliveryDemand
import org.icpclive.counter.contract.SyncResponse
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class InflationPaletteTest {
    @TempDir
    lateinit var directory: Path

    private val palette = InflationPalette.load()
    private val database by lazy { CounterDatabase(directory.resolve("h2")) }
    private val repository by lazy { InflationRepository(database, palette, CounterConfig("test"), false) }

    @AfterEach
    fun close() = database.close()

    // Contest RGB -> physical stock RGB. Keep these expectations independent of inflation-colors.json.
    private val expected =
        mapOf(
            "#1E00FE" to "#1f51c6",
            "#EBD1DC" to "#e78ea5",
            "#FF9A00" to "#ff6624",
            "#9A00FF" to "#714d9e",
            "#FEFF01" to "#f2df3c",
            "#F2C230" to "#c19a3b",
            "#FF01FF" to "#c62b6d",
            "#FE0000" to "#94161b",
            "#000000" to "#2b2b2b",
            "#00FF01" to "#2cb13b",
            "#39751F" to "#228b22",
            "#01FFFF" to "#5ca3e4",
            "#FFFFFF" to "#f3ebd7",
            "#44BDC6" to "#00a3a1",
            "#731A46" to "#5a3a54",
        )

    private suspend fun receive(colors: List<String?>) {
        val keys = colors.map(palette::key)
        val pending = keys.withIndex().filter { it.value != null }.groupBy({ it.value!! }, { it.index * 1000L })
        val demand = DeliveryDemand(pendingMs = pending, unassigned = keys.count { it == null }, problemColors = pending.keys)
        repository.receive(repository.hello(), SyncResponse(0, demand))
    }

    @Test
    fun `all fifteen contest colors use physical stock in the queue and delivery`() =
        runBlocking {
            receive(expected.keys.map { it + "FF" } + expected.values)
            assertEquals(expected.values.toSet(), palette.colors.keys)
            for ((alias, physical) in expected) {
                assertEquals(physical, palette.key(alias))
                val stock = InflationCommand("stock", color = alias, quantity = 2, expected = 0)
                repository.apply("first", stock)
            }
            val view = repository.apply("second", InflationCommand("sync"))
            assertEquals(15, view.colors.size)
            assertEquals(0, view.unassigned)
            assertTrue(view.colors.all { it.stock == 2 && it.remaining == 0 })
            assertEquals(expected.values.associateWith { 2L }, repository.outbound().snapshot!!.supply)
            assertEquals("Красные", palette.label(palette.key("#FF0000FF")!!).ru)
        }

    @Test
    fun `unknown shades keep separate stock and visible hex without borrowing a nearby label`() =
        runBlocking {
            receive(listOf("#FE0001ff", "#FE0000", "#FF0000", "#invalid", null))
            val stock = InflationCommand("stock", color = "#94161B", quantity = 3, expected = 0)
            val view = repository.apply("first", stock)
            assertEquals(2, view.unassigned)
            assertEquals(16, view.colors.size)
            val unknown = view.colors.single { it.remaining > 0 }
            assertEquals("#fe0001", unknown.color)
            assertEquals("Вне палитры · #fe0001", unknown.ru)
            assertEquals("Not in palette · #fe0001", unknown.en)
            assertEquals(1, unknown.remaining)
            assertEquals(0L, unknown.free)
            assertEquals(3L, view.colors.single { it.color == "#94161b" }.free)
            assertEquals(mapOf("#94161b" to 3L), repository.outbound().snapshot!!.supply)
        }

    @Test
    fun `palette sync version reflects color mapping regardless of labels and order`() {
        val reordered = palette.colors.values.reversed().map { it.copy(ru = "Другой", aliases = it.aliases.reversed()) }
        assertEquals(palette.version, InflationPalette(reordered).version)
        assertNotEquals(palette.version, InflationPalette(reordered.drop(1)).version)
        assertEquals(palette.version, repository.hello().paletteVersion)
    }

    @Test
    fun `a local palette replaces the bundle and rejects ambiguous or malformed aliases`() {
        val path = directory.resolve("inflation-colors.json")
        path.writeText("""[{"hex":"#ABCDEF","cameraName":"custom","ru":"Свой","en":"Custom","aliases":["#FE0000"]}]""")
        val custom = InflationPalette.load(path)
        assertEquals(setOf("#abcdef"), custom.colors.keys)
        assertEquals("#abcdef", custom.key("#fe0000ff"))
        assertEquals("#ff0000", custom.key("#FF0000"))
        val entry = custom.colors.values.single()
        val other = entry.copy(hex = "#fedcba", aliases = listOf("#fe0000FF"))
        assertFailsWith<IllegalArgumentException> { InflationPalette(listOf(entry, other)) }
        assertFailsWith<IllegalArgumentException> { InflationPalette(listOf(entry.copy(aliases = listOf("#invalid")))) }
    }
}
