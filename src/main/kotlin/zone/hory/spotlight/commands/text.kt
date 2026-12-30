package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.CreativeText
import zone.hory.spotlight.ui.TextEditorScreen
import net.minecraft.client.Minecraft
import net.minecraft.network.chat.Component

internal fun registerText() {
    registerCommand("nbt_editor", "Item NBT & components editor", "Edit held item SNBT with autocomplete; Creative Apply, Survival inspect/copy") {
        val client = Minecraft.getInstance()
        client.gui.setScreen(zone.hory.spotlight.ui.ItemNbtTreeScreen(client.gui.screen(), zone.hory.spotlight.platform.ItemNbtEditor.capture()))
    }
    registerCommand("text_editor", "Text editor", "Formatted text, gradient, rainbow, interleaved colors, item name and lore") {
        val client = Minecraft.getInstance()
        client.gui.setScreen(TextEditorScreen(client.gui.screen()))
    }
    registerCommand("copy_item_data", "Copy held item JSON", "Copy main-hand item components and count") {
        val client = Minecraft.getInstance()
        zone.hory.spotlight.platform.SpotlightClipboard.copy(CreativeText.copyItemData())
        client.gui.hud.chat.addClientSystemMessage(Component.literal("Held item JSON copied"))
    }
    registerCommand("clear_item_name", "Clear held item name", "Requires Creative; preserve other item data") {
        CreativeText.clearName()
        Minecraft.getInstance().gui.hud.chat.addClientSystemMessage(Component.literal("Item name clear requested"))
    }
    registerCommand("clear_item_lore", "Clear held item lore", "Requires Creative; preserve other item data") {
        CreativeText.clearLore()
        Minecraft.getInstance().gui.hud.chat.addClientSystemMessage(Component.literal("Item lore clear requested"))
    }
}
