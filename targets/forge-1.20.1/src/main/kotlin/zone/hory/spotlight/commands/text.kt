package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.CreativeText
import zone.hory.spotlight.ui.TextEditorScreen
import net.minecraft.client.Minecraft
import net.minecraft.network.chat.Component

internal fun registerText() {
    fun heldItemUnavailable(): String? = zone.hory.spotlight.platform.worldUnavailable()
        ?: if (Minecraft.getInstance().player?.mainHandItem?.isEmpty != false) "Hold an item" else null
    listOf(
        Triple("item_dyed_color", "Change held item dye color", "dyed_color"),
        Triple("item_durability", "Edit held item durability", "durability"),
    ).forEach { (id, title, kind) ->
        val description = when (kind) {
            "dyed_color" -> "Choose a color for a dyeable item."
            "glint" -> "Set visual glint without adding enchantments."
            "edible" -> "Make consumable; configure food, consume time, and effects."
            "item_model" -> "Choose an item model. Custom models need a resource pack."
            "stack_size" -> "Change the stack limit, not visual size."
            "durability" -> "Change current damage. Maximum durability cannot be changed."
            else -> "Prevent durability loss."
        }
        fun unavailable(): String? = heldItemUnavailable() ?: itemActionUnavailable(requireNotNull(Minecraft.getInstance().player).mainHandItem, kind)
        registerCommand(id, title, description, unavailable = ::unavailable) {
            unavailable()?.let { error(it) }
            val client = Minecraft.getInstance()
            zone.hory.spotlight.ui.openItemQuickEdit(client.screen, zone.hory.spotlight.platform.ItemNbtEditor.capture(), kind)
        }
    }
    registerCommand("nbt_editor", "Legacy item NBT editor", "Edit legacy item tags.", unavailable = ::heldItemUnavailable) {
        val client = Minecraft.getInstance()
        client.setScreen(zone.hory.spotlight.ui.ItemNbtTreeScreen(client.screen, zone.hory.spotlight.platform.ItemNbtEditor.capture()))
    }
    registerCommand("text_editor", "Text editor", "Format text with colors, gradients, and styles.") {
        val client = Minecraft.getInstance()
        client.setScreen(TextEditorScreen(client.screen))
    }
    registerCommand("copy_item_data", "Copy held item JSON", "Copy the held item’s data and count.", unavailable = ::heldItemUnavailable) {
        val client = Minecraft.getInstance()
        zone.hory.spotlight.platform.SpotlightClipboard.copy(CreativeText.copyItemData())
        client.gui.chat.addMessage(Component.literal("Held item JSON copied"))
    }
    registerCommand("clear_item_name", "Clear held item name", "Remove the held item’s custom name.", unavailable = ::heldItemUnavailable) {
        CreativeText.clearName()
        Minecraft.getInstance().gui.chat.addMessage(Component.literal("Item name clear requested"))
    }
    registerCommand("clear_item_lore", "Clear held item lore", "Remove the held item’s lore.", unavailable = ::heldItemUnavailable) {
        CreativeText.clearLore()
        Minecraft.getInstance().gui.chat.addMessage(Component.literal("Item lore clear requested"))
    }
}

internal fun itemActionUnavailable(stack: net.minecraft.world.item.ItemStack, kind: String): String? {
    if (stack.isEmpty) return "Hold an item"
    return when (kind) {
        "dyed_color" -> if (stack.item is net.minecraft.world.item.DyeableLeatherItem) null else "Held item does not support dye; custom model data can be edited in the NBT editor"
        "durability", "unbreakable" -> if (stack.maxDamage > 0) null else "Held item has no durability"

        else -> null
    }
}
