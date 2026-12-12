package org.icpclive.balloons.inflation

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.io.path.exists
import kotlin.io.path.readText

@Serializable
data class PaletteColor(
    val hex: String,
    val cameraName: String,
    val ru: String,
    val en: String,
    val aliases: List<String> = emptyList(),
)

private val rgb = Regex("#[0-9a-f]{6}([0-9a-f]{2})?")

class InflationPalette(
    entries: List<PaletteColor>,
) {
    private val lookup =
        buildMap {
            for (entry in entries) {
                val canonical = entry.hex.lowercase()
                require(canonical.length == 7 && canonical.matches(rgb)) { "Invalid inflation color: ${entry.hex}" }
                for (hex in entry.aliases + canonical) {
                    val alias = hex.lowercase()
                    require(alias.matches(rgb)) { "Invalid inflation color alias: $hex" }
                    require(put(alias.take(7), canonical) == null) { "Duplicate inflation color or alias: $hex" }
                }
            }
        }
    val colors = entries.map { it.copy(hex = it.hex.lowercase()) }.associateBy { it.hex }

    fun key(value: String?): String? {
        val hex = value?.lowercase()?.takeIf { it.matches(rgb) }?.take(7) ?: return null
        return lookup[hex] ?: hex
    }

    // The stock identity depends only on the normalized alias mapping, not translations or JSON order.
    val version: String =
        HexFormat.of().formatHex(
            MessageDigest.getInstance("SHA-256").digest(lookup.toSortedMap().entries.joinToString("\n").toByteArray()),
        )

    // A guessed name can send an operator to the wrong physical bin.
    fun label(key: String): PaletteColor = colors[key] ?: PaletteColor(key, "", "Вне палитры · $key", "Not in palette · $key")

    companion object {
        fun load(path: Path? = null): InflationPalette {
            val data =
                if (path?.exists() == true) {
                    path.readText()
                } else {
                    checkNotNull(javaClass.getResource("/inflation-colors.json")).readText()
                }
            return InflationPalette(Json.decodeFromString<List<PaletteColor>>(data))
        }
    }
}
