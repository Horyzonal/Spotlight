package zone.hory.spotlight.core

/** Platform-free timing state. Call on one thread; inject a monotonic nanosecond clock. */
class TimingTools(
    val mode: Mode,
    private val nanoTime: () -> Long,
    val durationNanos: Long = 25 * 60 * NANOS_PER_SECOND
) {
    enum class Mode { STOPWATCH, TIMER }
    enum class Status { IDLE, RUNNING, PAUSED, COMPLETE }

    data class Snapshot(
        val status: Status,
        val elapsedNanos: Long,
        val remainingNanos: Long?,
        val captureRemaining: Int,
        val waitingForRelease: Boolean
    )

    data class Completion(val mode: Mode)

    private var status = Status.IDLE
    private var elapsed = 0L
    private var lastNanos = 0L
    private var capture = 0
    private val held = mutableSetOf<Int>()
    private val openingKeys = mutableSetOf<Int>()
    private val notifications = mutableListOf<Completion>()

    init {
        require(durationNanos > 0) { "Duration must be positive" }
    }

    private fun update() {
        if (status != Status.RUNNING) return
        val now = nanoTime()
        // Subtraction also handles nanoTime's signed wrap, for intervals below 2^63 ns.
        val delta = now - lastNanos
        if (delta < 0) return // Ignore a regressing injected clock without double-counting later.
        lastNanos = now
        elapsed += minOf(delta, Long.MAX_VALUE - elapsed)
        if (mode == Mode.STOPWATCH || elapsed < durationNanos) return
        elapsed = durationNanos
        notifications.add(Completion(mode))
        status = Status.COMPLETE
    }

    /** Compatibility: observes the clock and updates state. Render with peek() instead. */
    fun snapshot(): Snapshot {
        tick()
        return peek()
    }

    /** Read cached state without reading the clock or producing completions. */
    fun peek(): Snapshot = Snapshot(status, elapsed,
        if (mode == Mode.STOPWATCH) null else durationNanos - elapsed,
        capture, openingKeys.isNotEmpty())

    /** Explicitly observe elapsed time and process timer completion. */
    fun tick() {
        update()
    }

    /** Poll from the platform tick; completion notifications are returned once, never callbacks. */
    fun drainNotifications(): List<Completion> {
        update()
        return notifications.toList().also { notifications.clear() }
    }

    /** Clear timing, capture and queued notifications. */
    fun reset() {
        status = Status.IDLE
        elapsed = 0
        cancelCapture()
        notifications.clear()
    }

    /** Fresh run; clears timing and notifications. Resume a paused run with resume(). */
    fun start() {
        reset()
        lastNanos = nanoTime()
        status = Status.RUNNING
    }

    fun pause() {
        update()
        if (status == Status.RUNNING) status = Status.PAUSED
    }

    fun resume() {
        if (status != Status.PAUSED) return
        lastNanos = nanoTime()
        status = Status.RUNNING
    }

    /** Prepare a fresh finite capture: two presses for stopwatch, one for countdowns.
     * All keys held when opening must be released before any press can count.
     */
    fun arm(heldKeys: Set<Int> = emptySet()) {
        reset()
        held.addAll(heldKeys)
        openingKeys.addAll(heldKeys)
        capture = if (mode == Mode.STOPWATCH) 2 else 1
    }

    /** True means consumed by capture, including repeats and opening-key release gating. */
    fun keyDown(key: Int, repeat: Boolean = false): Boolean {
        if (capture == 0) return false
        val fresh = held.add(key)
        if (repeat || !fresh || openingKeys.isNotEmpty()) return true
        if (capture == 2 || mode != Mode.STOPWATCH) {
            elapsed = 0
            lastNanos = nanoTime()
            status = Status.RUNNING
        } else {
            pause()
        }
        capture--
        if (capture == 0) cancelCapture()
        return true
    }

    fun keyUp(key: Int): Boolean {
        val consumed = capture > 0
        held.remove(key)
        openingKeys.remove(key)
        return consumed
    }

    /** Cancel input ownership without changing the timing run. */
    fun cancelCapture() {
        capture = 0
        held.clear()
        openingKeys.clear()
    }

    /** Release input ownership; real elapsed time keeps running while unfocused. */
    fun focusLost() {
        cancelCapture()
    }

    companion object {
        const val NANOS_PER_SECOND = 1_000_000_000L
        private val number = Regex("[0-9]+(?:\\.[0-9]{1,9})?")
        private val token = Regex("([0-9]+(?:\\.[0-9]{1,9})?)\\s*(ms|h|m|s)", RegexOption.IGNORE_CASE)

        private fun add(a: Long, b: Long): Long? = if (a > Long.MAX_VALUE - b) null else a + b
        private fun multiply(a: Long, b: Long): Long? = if (a > Long.MAX_VALUE / b) null else a * b

        private fun amount(text: String, unit: Long): Long? {
            if (!number.matches(text)) return null
            val parts = text.split('.')
            val whole = multiply(parts[0].toLongOrNull() ?: return null, unit) ?: return null
            if (parts.size == 1) return whole
            val fraction = parts[1].toLongOrNull() ?: return null
            var scale = 1L
            repeat(parts[1].length) { scale *= 10 }
            val remainder = fraction * (unit % scale)
            if (remainder % scale != 0L) return null
            val fractionalNanos = fraction * (unit / scale) + remainder / scale
            return add(whole, fractionalNanos)
        }

        /** Positive, exact nanoseconds or null. Bare numbers mean seconds. Accepts descending
         * h/m/s/ms tokens, MM:SS or HH:MM:SS (last component may have fractional seconds).
         * Rejects overflow, signs, non-finite values and sub-nanosecond precision.
         */
        fun parseDuration(text: String): Long? {
            if (text.length > 128) return null
            val input = text.trim()
            val result: Long? = when {
                ':' in input -> {
                    val parts = input.split(':')
                    if (parts.size !in 2..3) return null
                    var total = 0L
                    for ((index, part) in parts.withIndex()) {
                        if (index != parts.lastIndex && !part.all { it in '0'..'9' }) return null
                        val seconds = amount(part, NANOS_PER_SECOND) ?: return null
                        if (index > 0 && seconds >= 60 * NANOS_PER_SECOND) return null
                        total = add(multiply(total, 60) ?: return null, seconds) ?: return null
                    }
                    total
                }
                number.matches(input) -> amount(input, NANOS_PER_SECOND)
                else -> {
                    var total = 0L
                    var end = 0
                    var previous = Long.MAX_VALUE
                    for (match in token.findAll(input)) {
                        if (input.substring(end, match.range.first).isNotBlank()) return null
                        val unit = when (match.groupValues[2].lowercase()) {
                            "h" -> 3600 * NANOS_PER_SECOND
                            "m" -> 60 * NANOS_PER_SECOND
                            "s" -> NANOS_PER_SECOND
                            else -> 1_000_000L
                        }
                        if (unit >= previous) return null
                        total = add(total, amount(match.groupValues[1], unit) ?: return null) ?: return null
                        previous = unit
                        end = match.range.last + 1
                    }
                    if (end == 0 || input.substring(end).isNotBlank()) return null
                    total
                }
            }
            return result?.takeIf { it > 0 }
        }
    }
}
