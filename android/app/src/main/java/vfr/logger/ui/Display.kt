package vfr.logger.ui

import vfrlog.core.Tables

/**
 * How values are presented: which fields get a big tile, friendly labels and
 * units. Presentation only; decoding stays in :core (Tables.kt).
 */
class Tile(val label: String, val tableId: Int, val fields: List<String>, val unit: String)

object Display {
    /** Main gauges, three per row. */
    val TILES = listOf(
        Tile("RPM", 0x16, listOf("rpm"), ""),
        Tile("Speed", 0x16, listOf("speed"), "km/h"),
        Tile("Gear", 0xD1, listOf("gear"), ""),
        Tile("Throttle", 0x16, listOf("tps_pct"), "%"),
        Tile("Grip", 0x16, listOf("aps_pct"), "%"),
        Tile("MAP", 0x16, listOf("map"), "kPa"),
        Tile("Coolant", 0x16, listOf("ect"), "°C"),
        Tile("Intake air", 0x16, listOf("iat"), "°C"),
        Tile("Battery", 0x16, listOf("batt"), "V"),
        Tile("Ignition", 0x16, listOf("ign"), "°"),
        Tile("Injector", 0x16, listOf("inj"), "ms"),
        Tile("O₂ 1 / 2", 0x21, listOf("o2_1", "o2_2"), "V"),
        Tile("Trim 1 / 2", 0x21, listOf("trim_1", "trim_2"), ""),
        Tile("Knock 1 / 2", 0xD0, listOf("knock_1", "knock_2"), ""),
        Tile("Retard F / R", 0xD0, listOf("ign_retard_c1", "ign_retard_c2"), ""),
    )

    /** On/off switches from table 0xD1 shown as chips. */
    val SWITCHES = listOf("neutral" to "Neutral", "clutch" to "Clutch/N", "sidestand" to "Side stand", "fan" to "Fan")

    /** Order of the "All values" sections. */
    val TABLE_ORDER = listOf(0x16, 0x21, 0xD1, 0xD0)

    val TABLE_TITLES = mapOf(0x16 to "Engine", 0x21 to "Lambda", 0xD1 to "Switches", 0xD0 to "Auxiliary")

    fun unit(u: String) = when (u) {
        "C" -> "°C"
        "deg" -> "°"
        "raw", "hex" -> ""
        else -> u
    }

    fun label(name: String) = name.replace('_', ' ')

    fun field(tableId: Int, name: String) = Tables.ALL.getValue(tableId).fields.first { it.name == name }
}
