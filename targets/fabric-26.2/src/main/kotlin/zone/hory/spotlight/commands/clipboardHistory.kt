package zone.hory.spotlight.commands

import zone.hory.spotlight.ui.ClipboardHistoryScreen
import net.minecraft.client.Minecraft

internal fun registerClipboardHistory() {
    registerCommand("clipboard_history", "Spotlight clipboard history", "Local history of Spotlight-origin copies only; external clipboard is never read") {
        Minecraft.getInstance().gui.setScreen(ClipboardHistoryScreen(Minecraft.getInstance().gui.screen()))
    }
}
