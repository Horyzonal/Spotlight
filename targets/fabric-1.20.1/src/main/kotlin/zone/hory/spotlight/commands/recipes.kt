package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.worldUnavailable
import zone.hory.spotlight.ui.RecipeScreen
import net.minecraft.client.Minecraft

internal fun registerRecipes() {
    registerCommand("recipes", "Crafting recipes", "Search crafting outputs and recipe IDs; preview ingredients and inventory availability", unavailable = ::worldUnavailable) {
        val client = Minecraft.getInstance()
        client.setScreen(RecipeScreen(client.screen))
    }
}
