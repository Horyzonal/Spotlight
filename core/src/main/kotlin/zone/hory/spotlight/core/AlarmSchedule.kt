package zone.hory.spotlight.core

import java.time.Clock
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/** Session-only, single-threaded one-shot alarms. No persistence, callbacks or game dependencies. */
class AlarmSchedule(private val clock: Clock, private val zone: ZoneId = clock.zone) {
    sealed class Alarm {
        abstract val id: Long
        data class Real(override val id: Long, val target: ZonedDateTime) : Alarm()
        data class Game(override val id: Long, val targetDayTime: Long) : Alarm()
    }

    private data class Pending(val alarm: Alarm, var previousDayTime: Long? = null)
    private val pending = mutableListOf<Pending>()
    private var nextId = 0L
    private var scope: Any? = null

    fun alarms(): List<Alarm> = pending.map { it.alarm }
    fun cancel(id: Long): Boolean = pending.removeAll { it.alarm.id == id }
    fun clear() = pending.clear()

    /** Use a fresh token per world/dimension (null when disconnected). Cancels only game alarms on change. */
    fun setScope(token: Any?) {
        if (scope == token) return
        pending.removeAll { it.alarm is Alarm.Game }
        scope = token
    }

    /** Strictly future local occurrence. Gaps are skipped; either overlap offset can be selected. */
    fun addReal(time: LocalTime): Alarm.Real {
        requireRoom()
        val alarm = Alarm.Real(newId(), nextReal(time, ZonedDateTime.now(clock.withZone(zone))))
        pending.add(Pending(alarm))
        return alarm
    }

    /**
     * dayTime is absolute world time, NOT time modulo 24000. Default: next strictly future
     * occurrence; targetDay optionally chooses an explicit absolute day (day zero starts at 06:00).
     * Call setScope before adding. Reuse the same token in tick until leaving that world.
     */
    fun addGame(tick: Int, dayTime: Long, targetDay: Long? = null): Alarm.Game {
        requireRoom()
        require(tick in 0 until TICKS_PER_DAY) { "Game tick must be 0..23999" }
        require(dayTime >= 0) { "World dayTime must be non-negative" }
        val day = targetDay ?: (dayTime / TICKS_PER_DAY +
            if (tick <= dayTime % TICKS_PER_DAY) 1 else 0)
        require(day >= 0) { "Target day must be non-negative" }
        val target = Math.addExact(Math.multiplyExact(day, TICKS_PER_DAY.toLong()), tick.toLong())
        require(target > dayTime) { "Target must be strictly after current dayTime" }
        val alarm = Alarm.Game(newId(), target)
        pending.add(Pending(alarm, dayTime))
        return alarm
    }

    /**
     * Returns and removes due alarms once. Real alarms run while paused or disconnected. Game alarms require
     * a forward crossing, including command jumps; backward jumps only rebase the observation.
     * Paused/missing world samples never fire game alarms; paused samples rebase, not catch up.
     * Pass null dayTime only when unavailable; use a changed scope token on disconnect.
     */
    fun tick(scopeToken: Any?, dayTime: Long? = null, paused: Boolean = false): List<Alarm> {
        require(dayTime == null || dayTime >= 0) { "World dayTime must be non-negative" }
        setScope(scopeToken)
        val now = clock.instant()
        val due = mutableListOf<Alarm>()
        val iterator = pending.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val fire = when (val alarm = entry.alarm) {
                is Alarm.Real -> !now.isBefore(alarm.target.toInstant())
                is Alarm.Game -> {
                    val previous = entry.previousDayTime
                    if (dayTime != null) entry.previousDayTime = dayTime
                    !paused && dayTime != null && previous != null &&
                        previous < alarm.targetDayTime && dayTime >= alarm.targetDayTime
                }
            }
            if (fire) {
                due.add(entry.alarm)
                iterator.remove()
            }
        }
        return due
    }

    private fun requireRoom() = require(pending.size < MAX_ALARMS) { "At most 32 pending alarms" }
    private fun newId(): Long = Math.incrementExact(nextId).also { nextId = it }

    companion object {
        const val MAX_ALARMS = 32
        const val TICKS_PER_DAY = 24000
        private val hhmm = Regex("[0-9]{2}:[0-9]{2}(?::[0-9]{2})?")
        private val ticks = Regex("[0-9]{1,5}")

        /** HH:mm or HH:mm:ss, optionally surrounded by whitespace. */
        fun parseReal(text: String): LocalTime? {
            val input = text.trim()
            if (!hhmm.matches(input)) return null
            val hour = input.substring(0, 2).toInt()
            val minute = input.substring(3, 5).toInt()
            val second = if (input.length == 8) input.substring(6, 8).toInt() else 0
            return if (hour < 24 && minute < 60 && second < 60) LocalTime.of(hour, minute, second) else null
        }

        /** Clock time or numeric 0..23999. Clock conversion floors to a whole game tick. */
        fun parseGame(text: String): Int? {
            val input = text.trim()
            if (ticks.matches(input)) return input.toInt().takeIf { it < TICKS_PER_DAY }
            val time = parseReal(input) ?: return null
            val seconds = Math.floorMod(time.toSecondOfDay() - 21600, 86400)
            return (seconds.toLong() * TICKS_PER_DAY / 86400).toInt()
        }

        /** No silent DST gap adjustment. During overlaps, compare instants rather than local times. */
        fun nextReal(time: LocalTime, now: ZonedDateTime): ZonedDateTime {
            var date = now.toLocalDate()
            while (true) {
                val local = date.atTime(time)
                val next = now.zone.rules.getValidOffsets(local)
                    .map { ZonedDateTime.ofStrict(local, it, now.zone) }
                    .filter { it.toInstant().isAfter(now.toInstant()) }
                    .minByOrNull { it.toInstant() }
                if (next != null) return next
                date = date.plusDays(1)
            }
        }
    }
}
