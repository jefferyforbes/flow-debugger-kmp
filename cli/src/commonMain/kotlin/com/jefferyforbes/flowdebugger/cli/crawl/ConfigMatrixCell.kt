package com.jefferyforbes.flowdebugger.cli.crawl

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Single accessibility, configuration, or lifecycle cell swept by [ConfigMatrixSweeper].
 */
@Serializable
data class ConfigMatrixCell(
    @SerialName("name") val name: String,
    @SerialName("font_scale") val fontScale: Float? = null,
    @SerialName("dark_mode") val darkMode: Boolean? = null,
    @SerialName("rtl") val rtl: Boolean? = null,
    @SerialName("orientation") val orientation: String? = null,
    @SerialName("recreate") val recreate: Boolean = false
) {
    companion object {
        val BUILTIN_CELLS: Map<String, ConfigMatrixCell> = mapOf(
            "default" to ConfigMatrixCell(name = "default", fontScale = 1.0f, darkMode = false, rtl = false, orientation = "portrait"),
            "font_1_5x" to ConfigMatrixCell(name = "font_1_5x", fontScale = 1.5f),
            "font_2x" to ConfigMatrixCell(name = "font_2x", fontScale = 2.0f),
            "dark" to ConfigMatrixCell(name = "dark", darkMode = true),
            "light" to ConfigMatrixCell(name = "light", darkMode = false),
            "rtl" to ConfigMatrixCell(name = "rtl", rtl = true),
            "landscape" to ConfigMatrixCell(name = "landscape", orientation = "landscape"),
            "recreate" to ConfigMatrixCell(name = "recreate", recreate = true)
        )

        fun resolveCsv(spec: String): Pair<List<ConfigMatrixCell>?, String?> {
            val names = spec.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
            if (names.isEmpty()) return null to "Config matrix spec must specify at least one preset."
            val cells = mutableListOf<ConfigMatrixCell>()
            for (name in names) {
                val preset = BUILTIN_CELLS[name]
                    ?: return null to "Unknown config-matrix preset '$name'. Valid presets: ${BUILTIN_CELLS.keys.sorted().joinToString(", ")}."
                cells += preset
            }
            return cells to null
        }
    }
}
