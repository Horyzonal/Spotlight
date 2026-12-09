package dev.spotlight.commands

import dev.spotlight.platform.worldUnavailable
import dev.spotlight.ui.EnchantsMenuScreen
import net.minecraft.client.Minecraft

fun registerCustomEnchantments() {
    fun unavailable(): String? = worldUnavailable()
        ?: if (Minecraft.getInstance().player?.mainHandItem?.isEmpty != false) "Hold an item" else null
    registerCommand("enchants", "Enchantments", "Set enchantments on held item at levels 1..255, past vanilla limits; primary / secondary / unsupported highlighted; Creative mode required", unavailable = ::unavailable) {
        unavailable()?.let { error(it) }
        val client = Minecraft.getInstance()
        client.gui.setScreen(EnchantsMenuScreen(client.gui.screen()))
    }
}
