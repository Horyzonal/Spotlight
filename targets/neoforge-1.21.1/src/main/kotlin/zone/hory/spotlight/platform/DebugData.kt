package zone.hory.spotlight.platform

import net.minecraft.client.Minecraft
import net.minecraft.network.chat.Component

internal fun localChat(message: String) {
    Minecraft.getInstance().gui.chat.addMessage(Component.literal("[Spotlight] $message"))
}

internal fun reportDebug(label: String, value: String) = localChat("$label: $value")
