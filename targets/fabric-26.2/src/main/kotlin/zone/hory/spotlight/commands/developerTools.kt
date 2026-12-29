package zone.hory.spotlight.commands

import zone.hory.spotlight.ui.DeveloperToolsScreen
import zone.hory.spotlight.ui.SpotlightScreen
import net.minecraft.client.Minecraft

internal fun registerDeveloperTools() {
    listOf(
        Triple("inspector", "Inspector · held item, looked block/entity", "Inspect known client state; read-only, no server queries"),
        Triple("registry", "Registry · blocks, items, sounds, effects, components", "Search loaded registry IDs and localized names"),
        Triple("components", "Components · default vs held item", "Compare added, modified, removed and unchanged components; read-only"),
        Triple("keybinds", "Keybinds · registered bindings and conflicts", "Search effective bindings; distinguish unbound; open vanilla controls"),
        Triple("translations", "Translations · keys and localized values", "Search the current client language; inspect language resource providers"),
        Triple("resources", "Resources · texture and language providers", "Enter a resource ID; list actual resource pack providers, no extraction"),
    ).forEach { (id, title, description) ->
        registerCommand(id, title, description) {
            val client = Minecraft.getInstance()
            DeveloperToolsScreen.open(id, client.gui.screen() ?: SpotlightScreen(null))
        }
    }
}
