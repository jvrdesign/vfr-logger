package vfrlog.core

/**
 * What the session polls: which tables (each with its interval) and which RAM
 * variables (one shared interval). The Android counterpart of gui.py's job
 * row (TABLE_JOBS, the RAM tick box + interval, build_jobs, current_layout,
 * update_load). Only tables and variables from these lists can be chosen (stock,
 * plus a range-checked .vfrvars file), so every request stays inside the allowed
 * read-only set (Kwp checks it again before sending).
 *
 * intervalS = 0 means "as often as possible" (round-robin with the other 0 jobs).
 */
data class TableSetting(val id: Int, val enabled: Boolean, val intervalS: Double)

data class PollConfig(
    val tables: List<TableSetting>,
    val ramEnabled: Boolean,
    val ramIntervalS: Double,
    val ramKeys: List<String>,
) {
    companion object {
        /** gui.py TABLE_JOBS: 0x16 as fast as possible, the others interleaved. RAM on at 0 s, nothing ticked. */
        val DEFAULT = PollConfig(
            listOf(TableSetting(0x16, true, 0.0), TableSetting(0x21, true, 0.25),
                TableSetting(0xD0, true, 0.25), TableSetting(0xD1, true, 0.1)),
            ramEnabled = true, ramIntervalS = 0.0, ramKeys = emptyList(),
        )

        // gui.py line budget: 10400 baud 8N1 and the measured turnaround.
        const val BYTE_MS = 0.96
        const val TURNAROUND_MS = 7.0
        fun tableTxnMs(n: Int) = (15 + n) * BYTE_MS + TURNAROUND_MS      // req 5 + echo 5 + reply 5+n
        const val RAM_TXN_MS = 17 * BYTE_MS + TURNAROUND_MS                // req 6 + echo 6 + reply 5

        /** Inverse of [encode]; anything unknown or malformed falls back to DEFAULT values. */
        fun decode(text: String?): PollConfig {
            if (text.isNullOrBlank()) return DEFAULT
            return try {
                val parts = text.split("|").associate { p -> p.substringBefore("=") to p.substringAfter("=", "") }
                val tables = DEFAULT.tables.map { d ->
                    val f = parts["t" + Fmt.s("%02X", d.id)]?.split(",")
                    if (f == null || f.size != 2) d else TableSetting(d.id, f[0] == "1", f[1].toDouble().coerceAtLeast(0.0))
                }
                val ram = parts["ram"]?.split(",")
                val keys = parts["keys"]?.split(";")?.filter { it.isNotEmpty() } ?: emptyList()
                PollConfig(
                    tables,
                    ramEnabled = ram?.getOrNull(0)?.let { it == "1" } ?: DEFAULT.ramEnabled,
                    ramIntervalS = ram?.getOrNull(1)?.toDouble()?.coerceAtLeast(0.0) ?: DEFAULT.ramIntervalS,
                    ramKeys = keys,
                ).normalized()
            } catch (_: Exception) {
                DEFAULT
            }
        }
    }

    /** Known RAM keys only, in RamVars.ALL order (gui.py's tree order), no duplicates. */
    fun normalized(): PollConfig {
        val set = ramKeys.toSet()
        return copy(ramKeys = RamVars.ALL.map { it.key }.filter { it in set })
    }

    /** Only the preset's variables, every table off. */
    fun withPreset(p: RamPreset) = copy(
        tables = tables.map { it.copy(enabled = false) },
        ramEnabled = true, ramIntervalS = p.intervalS, ramKeys = p.keys,
    ).normalized()

    /** gui.py build_jobs(). */
    fun jobs(): List<Job> {
        val out = mutableListOf<Job>()
        for (t in tables) if (t.enabled) out.add(Jobs.table(t.id, t.intervalS))
        if (ramEnabled) for (k in normalized().ramKeys) out.add(Jobs.ram(RamVars.BY_KEY.getValue(k), ramIntervalS))
        return out
    }

    /** gui.py current_layout(): the recorder's columns. */
    val recordTables: List<Int> get() = tables.filter { it.enabled }.map { it.id }
    val recordRam: List<String> get() = if (ramEnabled) normalized().ramKeys else emptyList()

    /**
     * gui.py update_load(): share of line time needed by jobs with an interval
     * (above 1.0 their intervals stretch), and how many 0-interval jobs share the rest.
     */
    fun lineLoad(): Pair<Double, Int> {
        var load = 0.0
        var fill = 0
        for (t in tables) {
            if (!t.enabled) continue
            val ms = tableTxnMs(Tables.ALL.getValue(t.id).length)
            if (t.intervalS > 0) load += ms / (t.intervalS * 1000.0) else fill += 1
        }
        if (ramEnabled) {
            for (k in normalized().ramKeys) {
                val ms = RAM_TXN_MS * RamVars.BY_KEY.getValue(k).readPlan().size
                if (ramIntervalS > 0) load += ms / (ramIntervalS * 1000.0) else fill += 1
            }
        }
        return load to fill
    }

    /** "t16=1,0|t21=1,0.25|…|ram=1,0|keys=a;b" for settings storage. */
    fun encode(): String {
        val t = tables.joinToString("|") { Fmt.s("t%02X=%s,%s", it.id, if (it.enabled) "1" else "0", num(it.intervalS)) }
        return t + "|ram=" + (if (ramEnabled) "1" else "0") + "," + num(ramIntervalS) + "|keys=" + normalized().ramKeys.joinToString(";")
    }

    private fun num(v: Double) = java.math.BigDecimal.valueOf(v).stripTrailingZeros().toPlainString()
}
