package zone.hory.spotlight.commands

import zone.hory.spotlight.ui.ChatScreen
import zone.hory.spotlight.platform.worldUnavailable
import net.minecraft.client.Minecraft

internal fun registerChat() {
    registerCommand("chat", "Chat", "Browse chat and conversations.", unavailable = ::worldUnavailable) {
        val client = Minecraft.getInstance()
        client.gui.setScreen(ChatScreen(client.gui.screen()))
    }
}
