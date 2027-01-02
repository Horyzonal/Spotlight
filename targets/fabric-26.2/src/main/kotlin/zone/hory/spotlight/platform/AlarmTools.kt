package zone.hory.spotlight.platform

import java.time.Clock
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import net.minecraft.client.Minecraft
import zone.hory.spotlight.core.AlarmSchedule

/** Local one-shot alarms. No server commands, OS alarms or restart replay. */
object AlarmTools {
    private val schedule = AlarmSchedule(Clock.systemUTC(), ZoneId.systemDefault())
    private var level: Any? = null

    private fun sync() {
        val current = Minecraft.getInstance().level
        if (current !== level) {
            level = current
            schedule.setScope(current)
        }
    }

    fun add(real: Boolean, value: String, expectedWorld: Any?) {
        sync()
        val client = Minecraft.getInstance()
        val alarm = if (real) {
            schedule.addReal(requireNotNull(AlarmSchedule.parseReal(value)) { "Choose a valid time, HH:mm:ss" })
        } else {
            require(client.level === expectedWorld) { "World changed; reopen alarm" }
            val world = requireNotNull(client.level) { "Join a world for Minecraft alarms" }
            schedule.addGame(requireNotNull(AlarmSchedule.parseGame(value)) { "Choose a valid Minecraft time or ticks 0..23999 (0 = 06:00)" }, world.overworldClockTime)
        }
        client.gui.setScreen(null)
        notifySpotlight("Alarm set · ${describe(alarm)} · active only while this client/session is running")
    }

    fun list(): List<AlarmSchedule.Alarm> { sync(); return schedule.alarms() }
    fun cancel(id: Long) { sync(); require(schedule.cancel(id)) { "Alarm already finished or removed" } }
    fun clear() { schedule.clear(); notifySpotlight("All alarms abandoned") }
    fun describe(alarm: AlarmSchedule.Alarm): String = when (alarm) {
        is AlarmSchedule.Alarm.Real -> "Local ${alarm.target.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss z"))}"
        is AlarmSchedule.Alarm.Game -> {
            val ticks = Math.floorMod(alarm.targetDayTime, 24000L)
            val seconds = ((ticks * 86400 / 24000 + 21600) % 86400).toInt()
            "Minecraft day ${alarm.targetDayTime / 24000} · %02d:%02d:%02d (%d ticks)".format(java.util.Locale.ROOT, seconds / 3600, seconds / 60 % 60, seconds % 60, ticks)
        }
    }

    fun tick() {
        sync()
        val client = Minecraft.getInstance()
        schedule.tick(level, client.level?.overworldClockTime, client.isPaused).forEach {
            notifySpotlight("Alarm · ${describe(it)}")
            if (client.player != null) reportDebug("Alarm", describe(it))
        }
    }
}
