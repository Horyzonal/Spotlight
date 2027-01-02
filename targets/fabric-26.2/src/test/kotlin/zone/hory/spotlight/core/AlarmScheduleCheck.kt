package zone.hory.spotlight.core

import java.time.Clock
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime

/** Runnable without a test framework: zone.hory.spotlight.core.AlarmScheduleCheck. */
object AlarmScheduleCheck {
    @JvmStatic
    fun main(args: Array<String>) {
        check(AlarmSchedule.parseReal(" 09:05 ") == LocalTime.of(9, 5))
        check(AlarmSchedule.parseReal("09:05:07") == LocalTime.of(9, 5, 7))
        check(AlarmSchedule.parseReal("09:05:60") == null)
        check(AlarmSchedule.parseGame("06:00:36") == 10)
        check(AlarmSchedule.parseGame("23:59:59") == 17999)
        for (bad in listOf("9:05", "24:00", "12:60", "-1:00", "", "１２:００")) {
            check(AlarmSchedule.parseReal(bad) == null) { bad }
        }
        for ((input, tick) in listOf("06:00" to 0, "12:00" to 6000, "18:00" to 12000,
            "00:00" to 18000, "06:01" to 16, "05:59" to 23983, "23999" to 23999, "0" to 0)) {
            check(AlarmSchedule.parseGame(input) == tick) { input }
        }
        for (bad in listOf("24000", "-1", "+1", "1.0", "1e3", "9999999999999", "24:00")) {
            check(AlarmSchedule.parseGame(bad) == null) { bad }
        }

        val utc = ZoneOffset.UTC
        fun next(time: String, now: String) = AlarmSchedule.nextReal(LocalTime.parse(time), ZonedDateTime.parse(now))
        check(next("10:00", "2026-01-01T09:00Z").toInstant() == Instant.parse("2026-01-01T10:00:00Z"))
        check(next("10:00", "2026-01-01T10:00Z").dayOfMonth == 2)
        // Nonexistent spring wall time is skipped, never shifted to 03:30.
        check(next("02:30", "2026-03-08T00:00-05:00[America/New_York]") ==
            ZonedDateTime.parse("2026-03-09T02:30-04:00[America/New_York]"))
        check(next("01:30", "2026-11-01T00:00-04:00[America/New_York]").offset == ZoneOffset.ofHours(-4))
        check(next("01:30", "2026-11-01T01:45-04:00[America/New_York]") ==
            ZonedDateTime.parse("2026-11-01T01:30-05:00[America/New_York]"))
        check(next("01:30", "2026-11-01T01:30-05:00[America/New_York]").dayOfMonth == 2)

        val secondsClock = MutableClock(Instant.parse("2026-01-01T09:00:00Z"))
        val secondsSchedule = AlarmSchedule(secondsClock, utc)
        val secondsAlarm = secondsSchedule.addReal(LocalTime.of(9, 0, 5))
        secondsClock.now = Instant.parse("2026-01-01T09:00:04Z")
        check(secondsSchedule.tick(null).isEmpty())
        secondsClock.now = Instant.parse("2026-01-01T09:00:05Z")
        check(secondsSchedule.tick(null) == listOf(secondsAlarm))
        check(secondsSchedule.tick(null).isEmpty())

        val clock = MutableClock(Instant.parse("2026-01-01T09:00:00Z"))
        val schedule = AlarmSchedule(clock, utc)
        val world = Any()
        schedule.setScope(world)
        val real = schedule.addReal(LocalTime.of(10, 0))
        check(schedule.tick(world).isEmpty())
        clock.now = Instant.parse("2026-01-01T08:00:00Z")
        check(schedule.tick(world).isEmpty())
        clock.now = Instant.parse("2026-01-01T11:00:00Z")
        check(schedule.tick(world, paused = true) == listOf(real))
        check(schedule.tick(world).isEmpty())
        val zoned = AlarmSchedule(clock, ZoneId.of("Asia/Tokyo")).addReal(LocalTime.of(21, 0))
        check(zoned.target.toInstant() == Instant.parse("2026-01-01T12:00:00Z"))

        val game = schedule.addGame(1000, 500)
        check(game.targetDayTime == 1000L)
        check(schedule.tick(world, 999).isEmpty())
        check(schedule.tick(world, 1500) == listOf(game)) // Command forward crossing.
        check(schedule.tick(world, 500).isEmpty())
        check(schedule.tick(world, 25000).isEmpty()) // Never repeat next day.
        val backward = schedule.addGame(2000, 1500)
        check(schedule.tick(world, 100).isEmpty())
        check(schedule.tick(world, 1999).isEmpty())
        check(schedule.tick(world, 2000) == listOf(backward))
        val rollover = schedule.addGame(0, 23999)
        check(rollover.targetDayTime == 24000L)
        check(schedule.tick(world, 24000) == listOf(rollover))
        val equal = schedule.addGame(0, 24000)
        check(equal.targetDayTime == 48000L)
        schedule.cancel(equal.id)
        val explicit = schedule.addGame(100, 200, targetDay = 3)
        check(explicit.targetDayTime == 72100L)
        check(schedule.tick(world, 100000) == listOf(explicit))

        val paused = schedule.addGame(1000, 500)
        repeat(3) { check(schedule.tick(world, 500, paused = true).isEmpty()) }
        check(schedule.tick(world, 500).isEmpty())
        check(schedule.tick(world, 1000) == listOf(paused))
        val pausedJump = schedule.addGame(1000, 500)
        check(schedule.tick(world, 1500, paused = true).isEmpty())
        check(schedule.tick(world, 1500).isEmpty()) // No delayed false crossing.
        check(schedule.cancel(pausedJump.id))
        check(!schedule.cancel(pausedJump.id))
        val missing = schedule.addGame(1000, 500)
        check(schedule.tick(world).isEmpty())
        check(schedule.tick(world, 1000) == listOf(missing))

        schedule.addGame(1000, 500)
        val surviving = schedule.addReal(LocalTime.NOON)
        val otherWorld = Any()
        check(schedule.tick(otherWorld, 2000).isEmpty())
        check(schedule.alarms() == listOf(surviving))
        schedule.addGame(3000, 2000)
        schedule.setScope(otherWorld)
        check(schedule.alarms().size == 2) // Same world/dimension keeps game alarms.
        val otherDimension = Any()
        schedule.setScope(otherDimension)
        check(schedule.alarms() == listOf(surviving))
        schedule.addGame(1000, 500)
        schedule.setScope(null)
        check(schedule.alarms() == listOf(surviving))
        check(schedule.tick(null).isEmpty())
        clock.now = Instant.parse("2026-01-01T12:00:00Z")
        check(schedule.tick(null, paused = true) == listOf(surviving))
        check(schedule.tick(null).isEmpty())

        val menuSchedule = AlarmSchedule(clock, utc)
        val menuAlarm = menuSchedule.addReal(LocalTime.of(13, 0))
        menuSchedule.setScope(null) // Initial main-menu scope is already null.
        check(menuSchedule.tick(null).isEmpty())
        clock.now = Instant.parse("2026-01-01T13:00:00Z")
        check(menuSchedule.tick(null) == listOf(menuAlarm))
        check(menuSchedule.tick(null).isEmpty())

        repeat(32) { schedule.addReal(LocalTime.NOON) }
        check(runCatching { schedule.addReal(LocalTime.NOON) }.isFailure)
        check(runCatching { schedule.addGame(0, 0) }.isFailure)
        check(schedule.alarms().size == AlarmSchedule.MAX_ALARMS)
        check(schedule.cancel(schedule.alarms().first().id))
        schedule.addGame(0, 0)
        schedule.clear()
        check(schedule.alarms().isEmpty())
        for (invalid in listOf<() -> Unit>(
            { schedule.addGame(-1, 0) }, { schedule.addGame(24000, 0) },
            { schedule.addGame(0, -1) }, { schedule.addGame(0, 0, -1) },
            { schedule.addGame(0, 0, 0) }, { schedule.addGame(0, 0, Long.MAX_VALUE) },
            { schedule.addGame(0, Long.MAX_VALUE) }, { schedule.tick(null, -1) }
        )) check(runCatching(invalid).isFailure)
        check(schedule.alarms().isEmpty())
        println("AlarmScheduleCheck passed")
    }

    private class MutableClock(var now: Instant) : Clock() {
        override fun instant(): Instant = now
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = object : Clock() {
            override fun instant(): Instant = now
            override fun getZone(): ZoneId = zone
            override fun withZone(zone: ZoneId): Clock = this@MutableClock.withZone(zone)
        }
    }
}
