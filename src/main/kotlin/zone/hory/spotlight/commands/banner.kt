package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.CommandAccess
import zone.hory.spotlight.ui.BannerEditorScreen
import zone.hory.spotlight.platform.worldUnavailable
import net.minecraft.client.Minecraft
import net.minecraft.world.level.GameType

internal fun registerBanner() {
    registerCommand("banner_editor", "Banner editor", "Design banners and shields.", unavailable = ::worldUnavailable, access = CommandAccess(gamemode = GameType.CREATIVE)) {
        worldUnavailable()?.let { error(it) }
        val client = Minecraft.getInstance()
        client.gui.setScreen(BannerEditorScreen(client.gui.screen()))
    }
}
