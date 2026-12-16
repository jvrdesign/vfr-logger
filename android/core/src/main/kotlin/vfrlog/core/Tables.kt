package vfrlog.core

/**
 * Table layouts for the stock VFR1200F image. Port of vfrlog/tables.py
 * KEEP IN STEP with the Python file: VectorsTest
 * compares every attribute against tests/vectors.json.
 *
 * Every field is linear: value = raw * scale + add. size is 1 or 2 bytes,
 * 2-byte fields are big-endian. bit (0-7) turns a 1-byte field into a 0/1
 * flag. bitsPriority [(bit, value), ...] decodes a one-hot byte: the first set
 * bit in the list gives the value (null if no bit is set). labels maps a value
 * to display text (e.g. 0 -> "N").
 */
class Field(
    val name: String,
    val offset: Int,
    val size: Int = 1,
    val scale: Double = 1.0,
    val add: Double = 0.0,
    val unit: String = "",
    val fmt: String = "%.0f",
    val note: String = "",
    val bit: Int? = null,
    val bitsPriority: List<Pair<Int, Int>>? = null,
    val labels: Map<Int, String> = emptyMap(),
) {
    fun raw(data: ByteArray): Int? {
        if (offset + size > data.size) return null
        if (size == 2) return (data.u(offset) shl 8) or data.u(offset + 1)
        if (bit != null) return (data.u(offset) shr bit) and 1
        return data.u(offset)
    }

    fun value(data: ByteArray): Double? {
        val r = raw(data) ?: return null
        if (bitsPriority != null) {
            for ((b, v) in bitsPriority) if ((r shr b) and 1 == 1) return v.toDouble()
            return null
        }
        return r * scale + add
    }

    fun text(data: ByteArray): String {
        val v = value(data) ?: return "--"
        val k = v.toInt()
        if (k.toDouble() == v) labels[k]?.let { return it }
        return if (Fmt.isInt(fmt)) Fmt.format(fmt, Fmt.pyRound(v).toDouble()) else Fmt.format(fmt, v)
    }
}

class Table(val tableId: Int, val name: String, val length: Int, val fields: List<Field>)

object Tables {
    private const val V = 5.0 / 256.0   // raw ADC byte -> volts

    val T16 = Table(0x16, "engine", 26, listOf(
        Field("rpm", 0, 2, unit = "rpm"),
        Field("aps1_v", 2, scale = V, unit = "V", fmt = "%.2f", note = "grip sensor 1 raw"),
        Field("aps2_v", 3, scale = V, unit = "V", fmt = "%.2f", note = "grip sensor 2 raw"),
        // Closed grip 0, full grip 157/158 (0.49->4.43 V / 0.20->2.17 V).
        Field("aps1", 4, unit = "raw", note = "grip 1: 0 closed .. 157 full (bike-observed)"),
        Field("aps2", 5, unit = "raw", note = "grip 2: 0 closed .. 158 full (bike-observed)"),
        Field("aps_pct", 4, scale = 100.0 / 157.0, unit = "%", fmt = "%.0f", note = "grip 1 as % of observed full scale"),
        // Throttle bodies: closed 4-5, WOT 166 (0.70->3.93 V / 1.56->4.12 V).
        Field("tps1_v", 6, scale = V, unit = "V", fmt = "%.2f"),
        Field("tps2_v", 7, scale = V, unit = "V", fmt = "%.2f"),
        Field("tps1", 8, unit = "raw", note = "throttle 1: ~5 closed .. 166 WOT (bike-observed)"),
        Field("tps2", 9, unit = "raw", note = "throttle 2: ~5 closed .. 165 WOT (bike-observed)"),
        Field("tps_pct", 8, scale = 100.0 / 166.0, unit = "%", fmt = "%.0f", note = "throttle 1 as % of observed WOT"),
        Field("etv_cmd", 10, unit = "raw", note = "~6 closed .. 211 WOT"),
        Field("ect_v", 11, scale = V, unit = "V", fmt = "%.2f"),
        Field("ect", 12, add = -40.0, unit = "C"),
        Field("iat_v", 13, scale = V, unit = "V", fmt = "%.2f"),
        Field("iat", 14, add = -40.0, unit = "C"),
        Field("map_v", 15, scale = V, unit = "V", fmt = "%.2f"),
        Field("map", 16, unit = "kPa"),
        Field("ff17", 17, unit = "raw", note = "constant 0xFF"),
        Field("ff18", 18, unit = "raw", note = "constant 0xFF"),
        Field("batt", 19, scale = 0.1, unit = "V", fmt = "%.1f"),
        Field("speed", 20, unit = "km/h"),
        Field("inj", 21, 2, scale = 265.5 / 65535.0, unit = "ms", fmt = "%.3f",
            note = "scale not confirmed; ~3.7 ms at cold idle"),
        Field("ign", 23, scale = 0.5, add = -64.0, unit = "deg", fmt = "%.1f", note = "0.0 = engine static (0x80)"),
        Field("etv_temp", 24, 2, unit = "raw",
            note = "unknown value; drops after start, then rises"),
    ))

    val T00 = Table(0x00, "ecu_id", 10, (0 until 10).map { Field("id$it", it, unit = "hex", fmt = "%02X") })

    // Heater flags: 1 when heater control is enabled for that bank (engine running and warm).
    val T21 = Table(0x21, "lambda", 6, listOf(
        Field("o2_1", 0, scale = V, unit = "V", fmt = "%.2f", note = "bank 1 sensor, 8-bit ADC"),
        Field("trim_1", 1, unit = "raw", note = "bank 1 trim word, high byte"),
        Field("heater_en_1", 2, unit = "", note = "bank 1 heater control enabled"),
        Field("o2_2", 3, scale = V, unit = "V", fmt = "%.2f", note = "bank 2 sensor, 8-bit ADC"),
        Field("trim_2", 4, unit = "raw", note = "bank 2 trim word, high byte"),
        Field("heater_en_2", 5, unit = "", note = "bank 2 heater control enabled"),
    ))

    val TD0 = Table(0xD0, "aux", 20, listOf(
        Field("dtc_count", 0, unit = "hex", fmt = "%02X", note = "active DTCs | 0x80; only written when nonzero"),
        Field("knock_1", 1, unit = "raw", note = "knock IC channel 1 level >>2"),
        Field("knock_2", 2, unit = "raw", note = "knock IC channel 2 level >>2"),
        Field("ign_retard_c1", 3, unit = "raw", note = "ignition retard map, cyl 1 (front) (scaled x1.15)"),
        Field("ign_retard_c2", 4, unit = "raw", note = "ignition retard map, cyl 2 (rear) (scaled x1.15)"),
        Field("exh_pos_v", 5, scale = V, unit = "V", fmt = "%.2f", note = "exhaust valve servo position"),
        Field("exh_target", 6, unit = "raw", note = "exhaust valve target"),
        Field("exh_duty", 7, unit = "raw", note = "exhaust valve duty /250"),
        Field("fuel_c1", 11, 2, unit = "raw", note = "cyl 1 fuel map value >>2 (IAP or TPS map, see RAM)"),
        Field("oil_v", 19, scale = V, unit = "V", fmt = "%.2f", note = "oil pressure input, raw"),
    ))

    val TD1 = Table(0xD1, "switches", 6, listOf(
        Field("clutch", 0, bit = 0, note = "1 = clutch pulled or in neutral (start interlock); 0 = in gear, clutch out"),
        Field("sidestand", 0, bit = 1),
        Field("sw_unknown", 0, bit = 2, note = "unknown input"),
        // Neutral first, then gears 1-6.
        // No bit set = between gears.
        Field("gear", 2, bitsPriority = listOf(5 to 0, 0 to 1, 1 to 2, 2 to 3, 3 to 4, 4 to 5, 7 to 6),
            labels = mapOf(0 to "N"), note = "from gear switches; -- = between gears"),
        Field("gear_bits", 2, unit = "hex", fmt = "%02X", note = "raw: b0-4 gears 1-5, b5 neutral, b7 gear 6"),
        Field("neutral", 2, bit = 5),
        Field("inj_ok", 4, bit = 0, note = "injectors OK"),
        Field("status_b2", 4, bit = 2, note = "unknown"),
        Field("status_b3", 4, bit = 3, note = "unknown"),
        Field("fan", 5, unit = ""),
    ))

    /** Same order as the Python dict. */
    val ALL: Map<Int, Table> = linkedMapOf(*listOf(T00, T16, T21, TD0, TD1).map { it.tableId to it }.toTypedArray())

    /** Table 0x00 bytes 0-4 of the supported ECU version. */
    val EXPECTED_ID_PREFIX = byteArrayOf(0x01, 0x01, 0x19, 0x01, 0x01)
}
