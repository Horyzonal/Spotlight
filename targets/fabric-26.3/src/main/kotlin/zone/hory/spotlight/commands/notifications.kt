package zone.hory.spotlight.commands

import zone.hory.spotlight.ui.NotificationHistoryScreen
import net.minecraft.client.Minecraft

fun registerNotifications() {
    registerCommand("notifications", "Notification history", "Browse recent Spotlight notifications.") {
        val client = Minecraft.getInstance()
        client.gui.setScreen(NotificationHistoryScreen(client.gui.screen()))
    }
}
