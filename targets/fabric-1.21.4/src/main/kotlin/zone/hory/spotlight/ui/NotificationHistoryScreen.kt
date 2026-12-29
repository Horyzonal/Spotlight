package zone.hory.spotlight.ui

import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component

class NotificationHistoryScreen(parent: Screen? = null) : StorageScreen(parent, "Notification history") {
    private var age = 0

    override fun build() {
        row("Back") { onClose() }
        val history = ToastManager.history()
        if (history.isEmpty()) text("No notifications this session")
        history.forEach { toast ->
            text("${toast.title} ${notificationAge(toast.createdMs)}")
            font.split(Component.literal(toast.message), 350).forEach { line ->
                val value = StringBuilder()
                line.accept { _, _, codePoint -> value.appendCodePoint(codePoint); true }
                text(value.toString())
            }
        }
    }

    override fun tick() {
        super.tick()
        if (++age % 20 == 0) rebuild()
    }
}
