package zone.hory.spotlight.commands

import net.minecraft.client.Minecraft
import zone.hory.spotlight.core.TimingTools
import zone.hory.spotlight.platform.ClockTools
import zone.hory.spotlight.platform.CommandAccess
import zone.hory.spotlight.ui.PromptScreen
import zone.hory.spotlight.ui.SpotlightScreen

internal fun registerClocks() {
    registerCommand("alarms", "Alarms · real or Minecraft time", "Manage one-time reminders while Minecraft is running.", access = CommandAccess(menuSafe = true)) {
        val client = Minecraft.getInstance()
        client.gui.setScreen(zone.hory.spotlight.ui.AlarmScreen(client.gui.screen()))
    }
    for ((id, real) in listOf("alarm_real" to true, "alarm_minecraft" to false)) {
        registerCommand(id, if (real) "Alarm · real-world local time" else "Alarm · Minecraft time", if (real) "Choose a local time for a one-time reminder." else "Choose a world-clock time for a one-time reminder.", access = CommandAccess(menuSafe = real)) {
            val client = Minecraft.getInstance()
            client.gui.setScreen(zone.hory.spotlight.ui.AlarmTimeScreen(client.gui.screen(), real))
        }
    }

    registerCommand("clock_settings", "Clock settings", "Adjust overlays and stopwatch controls.", access = CommandAccess(menuSafe = true)) {
        val client = Minecraft.getInstance()
        client.gui.setScreen(zone.hory.spotlight.ui.ClockSettingsScreen(client.gui.screen()))
    }
    registerCommand("stopwatch", "Stopwatch", "Shift+Spotlight starts and stops; stopping copies the time.", access = CommandAccess(menuSafe = true)) {
        ClockTools.arm(TimingTools.Mode.STOPWATCH)
    }
    registerCommand("abandon_clock_capture", "Abandon clock capture", "Release Shift+Spotlight without stopping running clocks.", access = CommandAccess(menuSafe = true)) {
        ClockTools.cancel()
        Minecraft.getInstance().gui.setScreen(null)
    }
    registerCommand("abandon_all_clocks", "Abandon all clocks", "Cancel all clocks and release their shortcut.", access = CommandAccess(menuSafe = true)) {
        ClockTools.abandonAll()
        Minecraft.getInstance().gui.setScreen(null)
    }
    registerCommand("timer", "Timer", "Choose a duration; Shift+Spotlight starts or pauses it.", access = CommandAccess(menuSafe = true)) {
        val client = Minecraft.getInstance()
        val expectedSession = ClockTools.sessionToken(TimingTools.Mode.TIMER)
        val expectedWorld = ClockTools.worldToken()
        client.gui.setScreen(PromptScreen(client.gui.screen() ?: SpotlightScreen(null), "Timer duration", "10m", "10m · 90s · 1h 30m") {
            ClockTools.arm(TimingTools.Mode.TIMER, it, expectedSession, expectedWorld)
        })
    }
    registerCommand("timer_duration", "Timer · edit duration and restart", "Restart with a new duration.", access = CommandAccess(menuSafe = true)) {
        val client = Minecraft.getInstance()
        val expectedSession = ClockTools.sessionToken(TimingTools.Mode.TIMER)
        val expectedWorld = ClockTools.worldToken()
        client.gui.setScreen(PromptScreen(client.gui.screen() ?: SpotlightScreen(null), "Timer duration · restart run", "10m", "10m · 90s · 1h 30m") {
            ClockTools.restart(TimingTools.Mode.TIMER, it, expectedSession, expectedWorld)
        })
    }
    for (action in listOf("pause", "resume", "reset", "restart", "cancel", "copy")) {
        val description = when (action) {
            "pause" -> "Pause the current interval."
            "resume" -> "Continue the paused interval."
            "reset" -> "Reset this clock without starting it."
            "restart" -> "Start this clock again from the beginning."
            "cancel" -> "Remove this clock."
            "copy" -> "Copy the current time and status."

            else -> action
        }
        registerCommand("timer_$action", "Timer · $action", description, access = CommandAccess(menuSafe = true)) { ClockTools.control(TimingTools.Mode.TIMER, action) }
    }
}
