package dev.spotlight.platform

import org.slf4j.LoggerFactory

/** Enable with -Dspotlight.searchDiagnostics=true. Never pass search text to diagnostics. */
internal object SearchDiagnostics {
    enum class Stage { CATALOG, CATALOG_ENTRIES, SLASH_PARSE, SLASH_RANK, SLASH_NBT, SLASH_PROVIDER, SLASH_ROWS, PALETTE_CATALOG, PALETTE_RANK, PALETTE_ROWS }

    private val enabled = java.lang.Boolean.getBoolean("spotlight.searchDiagnostics")
    private val logger = LoggerFactory.getLogger("spotlight.search")
    private val last = LongArray(Stage.entries.size)
    private val emitted = BooleanArray(Stage.entries.size)
    private const val INTERVAL_NS = 1_000_000_000L

    fun start(): Long = if (enabled) System.nanoTime() else 0L

    fun record(stage: Stage, start: Long, length: Int = 0, input: Int = 0, output: Int = 0) {
        if (!enabled) return
        val now = System.nanoTime()
        synchronized(this) {
            if (emitted[stage.ordinal] && now - last[stage.ordinal] < INTERVAL_NS) return
            emitted[stage.ordinal] = true
            last[stage.ordinal] = now
        }
        logger.info("stage={} length={} input={} output={} elapsed_ms={}", stage, length, input, output, (now - start) / 1_000_000.0)
    }
}
