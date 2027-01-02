package zone.hory.spotlight.ui

import net.minecraft.client.gui.screens.Screen
import zone.hory.spotlight.platform.AlarmTools

class AlarmScreen(parent: Screen?) : StorageScreen(parent, "Alarms · local session") {
    override fun build() {
        text("Real time: local timezone · Minecraft: world clock, not real minutes")
        text("One-shot; world changes clear Minecraft alarms only. Real alarms last until client exit. No OS/background alarm.")
        row("Add real-time alarm", "Add Minecraft alarm") { index ->
            minecraft!!.setScreen(AlarmTimeScreen(this, index == 0))
        }
        row("Abandon all alarms", "Back") {
            if (it == 0) { AlarmTools.clear(); rebuild() } else onClose()
        }
        val alarms = AlarmTools.list()
        if (alarms.isEmpty()) text("No active alarms")
        alarms.forEach { alarm -> row("Cancel · ${AlarmTools.describe(alarm)}") { AlarmTools.cancel(alarm.id); rebuild() } }
    }
}
