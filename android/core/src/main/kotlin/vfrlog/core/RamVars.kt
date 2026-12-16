package vfrlog.core

/**
 * RAM variables readable with KWP 0x27 (two bytes per request).
 * Port of vfrlog/ramvars.py. KEEP IN STEP with the Python file: VectorsTest
 * compares every variable against tests/vectors.json.
 *
 * kind: u8 s8 u16 s16 u32 s32 (big-endian; 32-bit = two reads, high word
 * first). value = raw * scale + add. Every address must be in
 * 0xFFFF0000..0xFFFFBFFF (checked at construction).
 */
class RamVar(
    val group: String,
    val name: String,
    val address: Long,
    val kind: String = "u8",
    val scale: Double = 1.0,
    val add: Double = 0.0,
    val unit: String = "",
    fmt: String? = null,
    val note: String = "",
) {
    val size: Int = KIND_SIZE[kind] ?: throw IllegalArgumentException("$name: unknown kind $kind")
    val signed = kind.startsWith("s")
    val fmt: String = fmt ?: if (scale == 1.0 && add == 0.0) "%.0f" else "%.2f"

    init {
        for ((a, _) in readPlan()) {
            require(a in Kwp.RAM_FIRST..Kwp.RAM_LAST_READ_START) { Fmt.s("%s: address 0x%08X not readable", name, address) }
        }
    }

    val key: String get() = "$group/$name"

    /** (read_start_address, bytes_to_take_from_offset) per 2-byte read. */
    fun readPlan(): List<Pair<Long, Int>> = when {
        size == 4 -> listOf(address to 0, address + 2 to 0)
        size == 1 && address == 0xFFFFBFFFL -> listOf(address - 1 to 1)   // last RAM byte: only reachable as 2nd byte
        else -> listOf(address to 0)
    }

    /** chunks: 2-byte replies matching readPlan(). Returns the raw integer. */
    fun decode(chunks: List<ByteArray>): Long {
        val b = if (size == 4) chunks[0] + chunks[1] else {
            val start = readPlan()[0].second
            chunks[0].copyOfRange(start, minOf(start + size, chunks[0].size))
        }
        var raw = 0L
        for (x in b) raw = (raw shl 8) or (x.toLong() and 0xFF)
        if (signed && raw >= 1L shl (8 * size - 1)) raw -= 1L shl (8 * size)
        return raw
    }

    fun value(raw: Long): Double = raw * scale + add

    fun text(raw: Long): String = Fmt.format(fmt, value(raw))

    companion object {
        val KIND_SIZE = mapOf("u8" to 1, "s8" to 1, "u16" to 2, "s16" to 2, "u32" to 4, "s32" to 4)
    }
}

object RamVars {
    private const val IGN = 0.4            // internal ignition byte -> deg (not confirmed)

    private const val FUEL = "Fuel map (stock)"
    private const val IGNG = "Ignition (stock)"

    /** The stock image's variables. A modified image's variables never go here: they come from a .vfrvars file. */
    val STOCK: List<RamVar> = listOf(
        // ---- Fuel map selection (stock) ----
        RamVar(FUEL, "map_sel_tps", 0xFFFF2046L, "u8", note = "0 = IAP map, 1 = TPS map"),
        RamVar(FUEL, "fuel_c1_front", 0xFFFF2048L, "u16", note = "fuel map output"),
        RamVar(FUEL, "fuel_c2_rear", 0xFFFF204AL, "u16"),
        RamVar(FUEL, "fuel_c3_rear", 0xFFFF204CL, "u16"),
        RamVar(FUEL, "fuel_c4_front", 0xFFFF204EL, "u16"),
        // ---- Ignition (stock) ----
        RamVar(IGNG, "ign_base_map", 0xFFFF2260L, "u8", IGN, -10.0, "deg", "%.1f", "advance from the map; scale not confirmed"),
        RamVar(IGNG, "ign_final_c1_front", 0xFFFF22CCL, "u8", IGN, -10.0, "deg", "%.1f", "final advance per cylinder; scale not confirmed"),
        RamVar(IGNG, "ign_final_c2_rear", 0xFFFF22CDL, "u8", IGN, -10.0, "deg", "%.1f"),
        RamVar(IGNG, "ign_final_c3_rear", 0xFFFF22CEL, "u8", IGN, -10.0, "deg", "%.1f"),
        RamVar(IGNG, "ign_final_c4_front", 0xFFFF22CFL, "u8", IGN, -10.0, "deg", "%.1f"),
        RamVar(IGNG, "ign_retard_c1_front", 0xFFFF22F8L, "u8", note = "per-cyl retard from map (raw)"),
        RamVar(IGNG, "ign_retard_c2_rear", 0xFFFF22F9L, "u8"),
        RamVar(IGNG, "ign_retard_c3_rear", 0xFFFF22FAL, "u8"),
        RamVar(IGNG, "ign_retard_c4_front", 0xFFFF22FBL, "u8"),
    )

    private class Installed(val set: VarSet?) {
        val all = STOCK + (set?.variables ?: emptyList())
        val byKey = all.associateBy { it.key }.also {
            require(it.size == all.size) { "duplicate RAM variable names within a group" }
        }
    }

    @Volatile private var installed = Installed(null)

    /** Stock + custom, in display order. */
    val ALL: List<RamVar> get() = installed.all
    val BY_KEY: Map<String, RamVar> get() = installed.byKey

    /** The custom set in use, if any. */
    val custom: VarSet? get() = installed.set

    /**
     * Use the stock variables plus those of [set] (null = stock only). Not while a
     * session or recording is running: they look variables up by key.
     */
    fun install(set: VarSet?) { installed = Installed(set) }
}
