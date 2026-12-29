package dev.spotlight.commands

import dev.spotlight.ui.NotificationHistoryScreen
import net.minecraft.client.Minecraft

fun registerNotifications() {
    registerCommand("notifications", "Notification history", "View recent Spotlight notifications") {
        val client = Minecraft.getInstance()
        client.setScreen(NotificationHistoryScreen(client.screen))
    }
}
