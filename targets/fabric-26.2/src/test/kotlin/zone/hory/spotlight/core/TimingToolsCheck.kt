package zone.hory.spotlight.core

/** Standalone: kotlinc TimingTools.kt TimingToolsCheck.kt -include-runtime -d /tmp/timing-check.jar
 * Then: java -jar /tmp/timing-check.jar. Uses check(), independent of JVM assertion flags.
 */
fun main() {
    check(TimingTools.Mode.entries == listOf(TimingTools.Mode.STOPWATCH, TimingTools.Mode.TIMER))
    val second = TimingTools.NANOS_PER_SECOND
    fun parses(text: String, nanos: Long) = check(TimingTools.parseDuration(text) == nanos) { text }
    parses("90", 90 * second)
    parses(" 1h 2m 3.25s ", 3723250000000L)
    parses("1H2M3S4ms", 3723004000000L)
    parses("1:30", 90 * second)
    parses("1:02:03.000000001", 3723000000001L)
    parses("120:00", 7200 * second)
    parses("0.000000001", 1)
    parses("0.000001ms", 1)
    parses("0.123456789h", 444444440400L)
    parses("9223372036.854775807", Long.MAX_VALUE)
    for (bad in listOf("", "0", "-1", "+1", "NaN", "Infinity", "1e3", "1:60", "1:2:60",
        "1.5:00", ":01", "1:", "1:2:3:4", "1s garbage", "garbage 1s", "1m1h", "1s1s",
        "1ms1s", "0.0000000001", "0.0000001ms", "9223372036.854775808", "999999999999h",
        "1".repeat(129))) check(TimingTools.parseDuration(bad) == null) { "Accepted $bad" }

    var now = 0L
    fun model(mode: TimingTools.Mode) = TimingTools(mode, { now }, 10 * second)
    fun rejects(action: () -> Unit) = check(runCatching(action).isFailure)
    rejects { TimingTools(TimingTools.Mode.TIMER, { now }, 0) }

    val watch = model(TimingTools.Mode.STOPWATCH)
    watch.arm(setOf(1, 2))
    check(watch.snapshot().captureRemaining == 2)
    check(watch.snapshot().waitingForRelease)
    check(watch.keyDown(1, repeat = true))
    watch.keyUp(1)
    watch.keyDown(3)
    watch.keyUp(2)
    check(watch.keyDown(3)) // Pressed during opening gate: still held, cannot start.
    check(watch.snapshot().status == TimingTools.Status.IDLE)
    watch.keyUp(3)
    watch.keyDown(3, repeat = true)
    check(watch.snapshot().status == TimingTools.Status.IDLE)
    watch.keyUp(3)
    watch.keyDown(3)
    now += 3 * second
    watch.keyDown(3)
    watch.keyDown(3, repeat = true)
    check(watch.snapshot().captureRemaining == 1)
    check(watch.snapshot().elapsedNanos == 3 * second)
    watch.keyUp(3)
    watch.keyDown(3)
    check(watch.snapshot().status == TimingTools.Status.PAUSED)
    check(watch.snapshot().captureRemaining == 0)
    now += second
    check(!watch.keyDown(4))
    check(!watch.keyUp(4))
    check(watch.snapshot().elapsedNanos == 3 * second)
    check(watch.snapshot().remainingNanos == null)
    check(watch.drainNotifications().isEmpty())
    watch.resume()
    now += second
    watch.focusLost()
    now += 100 * second
    check(watch.snapshot().elapsedNanos == 104 * second)
    check(watch.peek().status == TimingTools.Status.RUNNING)
    watch.arm()
    watch.keyDown(5)
    now += second
    watch.focusLost()
    check(watch.snapshot().captureRemaining == 0)
    check(watch.snapshot().elapsedNanos == second)
    check(watch.peek().status == TimingTools.Status.RUNNING)
    check(!watch.keyDown(6))
    check(!watch.keyUp(5))
    now += second
    watch.pause()
    check(watch.snapshot().elapsedNanos == 2 * second)
    watch.arm(setOf(1))
    watch.focusLost()
    check(!watch.snapshot().waitingForRelease)
    check(watch.snapshot().status == TimingTools.Status.IDLE)

    val timer = model(TimingTools.Mode.TIMER)
    timer.arm()
    timer.keyDown(1)
    check(timer.snapshot().captureRemaining == 0)
    check(!timer.keyDown(2))
    now += 3 * second
    timer.pause()
    now += 100 * second
    check(timer.snapshot().remainingNanos == 7 * second)
    timer.resume()
    now += 7 * second
    check(timer.snapshot().status == TimingTools.Status.COMPLETE)
    check(timer.snapshot().elapsedNanos == 10 * second)
    check(timer.snapshot().remainingNanos == 0L)
    timer.resume()
    timer.pause()
    now += 100 * second
    val done = timer.drainNotifications().single()
    check(done.mode == TimingTools.Mode.TIMER)
    check(timer.drainNotifications().isEmpty())
    timer.start()
    now += 20 * second
    timer.snapshot()
    timer.reset()
    check(timer.drainNotifications().isEmpty())
    check(timer.snapshot().status == TimingTools.Status.IDLE)

    // Rendering never reads the clock, changes state or creates notifications.
    var reads = 0
    val observed = TimingTools(TimingTools.Mode.TIMER, { reads++; now }, second)
    observed.start()
    val initial = observed.peek()
    val initialReads = reads
    now += 2 * second
    repeat(3) { check(observed.peek() == initial) }
    check(reads == initialReads)
    observed.tick()
    check(reads == initialReads + 1)
    check(observed.peek().status == TimingTools.Status.COMPLETE)
    check(observed.peek().remainingNanos == 0L)
    check(observed.drainNotifications().size == 1)
    observed.tick()
    check(observed.drainNotifications().isEmpty())
    observed.start()
    observed.focusLost()
    now += second
    observed.tick()
    check(observed.peek().status == TimingTools.Status.COMPLETE)
    check(observed.drainNotifications().size == 1)
    observed.start()
    observed.pause()
    observed.focusLost()
    now += second
    observed.tick()
    check(observed.peek().status == TimingTools.Status.PAUSED)
    check(observed.peek().elapsedNanos == 0L)

    val clock = model(TimingTools.Mode.STOPWATCH)
    now = 100
    clock.start()
    now = 110
    check(clock.snapshot().elapsedNanos == 10L)
    now = 105
    check(clock.snapshot().elapsedNanos == 10L)
    now = 115
    check(clock.snapshot().elapsedNanos == 15L)
    now = Long.MAX_VALUE - 5
    clock.start()
    now = Long.MIN_VALUE + 4
    check(clock.snapshot().elapsedNanos == 10L)
    now = 0
    clock.start()
    now = Long.MAX_VALUE
    check(clock.snapshot().elapsedNanos == Long.MAX_VALUE)
    now = Long.MIN_VALUE
    check(clock.snapshot().elapsedNanos == Long.MAX_VALUE)
    println("TimingTools checks passed")
}
