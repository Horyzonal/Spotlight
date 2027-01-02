package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.worldUnavailable
import zone.hory.spotlight.ui.RecipeScreen
import net.minecraft.client.Minecraft

internal fun registerRecipes() {
    registerCommand("recipes", "Crafting recipes", "Find recipes, ingredients, and missing materials.", unavailable = ::worldUnavailable) {
        val client = Minecraft.getInstance()
        client.gui.setScreen(RecipeScreen(client.gui.screen()))
    }
}
