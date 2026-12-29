package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.CommandAccess
import zone.hory.spotlight.platform.worldUnavailable
import zone.hory.spotlight.ui.EnchantsMenuScreen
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
