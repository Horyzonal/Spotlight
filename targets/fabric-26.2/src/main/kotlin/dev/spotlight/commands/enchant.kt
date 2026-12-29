package dev.spotlight.commands

import dev.spotlight.platform.CommandAccess
import dev.spotlight.platform.worldUnavailable
import dev.spotlight.ui.EnchantsMenuScreen
import net.minecraft.client.Minecraft
import net.minecraft.world.level.GameType

fun registerCustomEnchantments() {
    fun unavailable(): String? = worldUnavailable()
        ?: if (Minecraft.getInstance().player?.mainHandItem?.isEmpty != false) "Hold an item" else null
    registerCommand("enchants", "Enchantments", "Set enchantments on held item at levels 1..255, past vanilla limits; primary / secondary / unsupported highlighted; Creative mode required", unavailable = ::unavailable, access = CommandAccess(gamemode = GameType.CREATIVE)) {
        unavailable()?.let { error(it) }
        val client = Minecraft.getInstance()
        client.gui.setScreen(EnchantsMenuScreen(client.gui.screen()))
    }
}
