package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.CommandInput
import net.minecraft.client.Minecraft
import zone.hory.spotlight.platform.Spotlight
import zone.hory.spotlight.platform.SpotlightClipboard
import net.minecraft.core.registries.BuiltInRegistries

internal fun registerCopyItem() {
    registerCommand("copy_item_id", "Copy item ID", "Copy the selected item’s registry ID.", input = CommandInput.ITEM) { context ->
        val item = Spotlight.stack(requireNotNull(context.itemId) { "Choose an item" })
        SpotlightClipboard.copy(BuiltInRegistries.ITEM.getKey(item.item).toString())
    }
}
