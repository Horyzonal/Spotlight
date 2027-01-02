package zone.hory.spotlight.commands

import zone.hory.spotlight.ui.DeveloperToolsScreen
import zone.hory.spotlight.ui.SpotlightScreen
import net.minecraft.client.Minecraft

internal fun registerDeveloperTools() {
    listOf(
        Triple("inspector", "Inspector · held item, looked block/entity", "Inspect held items and targeted blocks or entities."),
        Triple("registry", "Registry · blocks, items, sounds, effects, components", "Search loaded IDs and names."),
        Triple("components", "Components · default vs held item", "Compare held-item components with item defaults."),
        Triple("keybinds", "Keybinds · registered bindings and conflicts", "Find bindings, unbound actions, and conflicts."),
        Triple("translations", "Translations · keys and localized values", "Find translation keys, text, and resource providers."),
        Triple("resources", "Resources · texture and language providers", "Find which resource packs provide a resource ID."),
    ).forEach { (id, title, description) ->
        registerCommand(id, title, description) {
            val client = Minecraft.getInstance()
            DeveloperToolsScreen.open(id, client.gui.screen() ?: SpotlightScreen(null))
        }
    }
}
