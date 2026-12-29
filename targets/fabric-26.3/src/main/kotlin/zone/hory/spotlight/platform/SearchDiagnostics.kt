package zone.hory.spotlight.platform

import org.slf4j.LoggerFactory

/** Enable with -Dspotlight.searchDiagnostics=true. Never pass search text to diagnostics. */
internal object SearchDiagnostics {
    enum class Stage { CATALOG, CATALOG_ENTRIES, SLASH_PARSE, SLASH_RANK, SLASH_NBT, SLASH_PROVIDER, SLASH_ROWS, PALETTE_CATALOG, PALETTE_RANK, PALETTE_ROWS }

    private val enabled = java.lang.Boolean.getBoolean("spotlight.searchDiagnostics")
    private val logger = LoggerFactory.getLogger("spotlight.search")
    private val last = LongArray(Stage.entries.size)
    private val emitted = BooleanArray(Stage.entries.size)
    private const val INTERVAL_NS = 1_000_000_000L

    private val counts = LongArray(Stage.entries.size)
    private val totals = DoubleArray(Stage.entries.size)
    private val maximum = DoubleArray(Stage.entries.size)

    fun start(): Long = System.nanoTime()

    @Synchronized fun summary(): String = Stage.entries.filter { counts[it.ordinal] > 0 }.joinToString("\n") {
        val index = it.ordinal
        "$it: ${counts[index]} samples; mean %.3f ms; max %.3f ms".format(java.util.Locale.ROOT, totals[index] / counts[index], maximum[index])
    }.ifEmpty { "Search latency: no samples yet; open/search Spotlight first" }

    fun record(stage: Stage, start: Long, length: Int = 0, input: Int = 0, output: Int = 0) {
        if (start == 0L) return
        val now = System.nanoTime()
        val elapsed = (now - start) / 1_000_000.0
        synchronized(this) {
            counts[stage.ordinal]++
            totals[stage.ordinal] += elapsed
            maximum[stage.ordinal] = maxOf(maximum[stage.ordinal], elapsed)
            if (!enabled) return
            if (emitted[stage.ordinal] && now - last[stage.ordinal] < INTERVAL_NS) return
            emitted[stage.ordinal] = true
            last[stage.ordinal] = now
        }
        logger.info("stage={} length={} input={} output={} elapsed_ms={}", stage, length, input, output, (now - start) / 1_000_000.0)
    }
}
