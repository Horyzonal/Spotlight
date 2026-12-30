package zone.hory.spotlight.ui

import zone.hory.spotlight.core.IndexedInventoryItem
import zone.hory.spotlight.core.InventorySearch
import zone.hory.spotlight.platform.ClientItemStorage
import zone.hory.spotlight.platform.indexedInventoryItem
import zone.hory.spotlight.platform.notifySpotlight
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screens.Screen
import net.minecraft.nbt.CompoundTag
import net.minecraft.world.item.ItemStack

internal fun openInventoryKitComparison(parent: Screen) {
    Minecraft.getInstance().setScreen(KitScreen(parent, comparisonOnly = true))
}

class KitScreen(parent: Screen? = null, private val comparisonOnly: Boolean = false) : StorageScreen(parent, "Saved kits · compare with player inventory") {
    private var offset = 0
    private var selected: String? = null
    private var query = ""
    override fun getNarrationMessage() = catalogText("${title.string}. $notice")
    override fun build() {
        val manage = !comparisonOnly && ClientItemStorage.canManageKits()
        row("Search kits", "Back") { index ->
            if (index == 0) prompt("Search kit names", query) { query = it; offset = 0; selected = null; rebuild() }
            else onClose()
        }
        if (manage) row("Save inventory as kit", "Last restore backup") { index ->
            if (index == 0) prompt("New kit name", hint = "Saves inventory and equipment copies; existing names never overwritten") { ClientItemStorage.saveKit(it); notifySpotlight("Saved kit $it") }
            else { ClientItemStorage.restoreLastKitBackup(); notifySpotlight("Kit backup restore requested") }
        } else text("Read only · save or manage kits in Creative")
        val kits = ClientItemStorage.kits().entries.filter { query.isBlank() || it.value.getString("Name").ifEmpty { it.key }.contains(query, true) }.sortedBy { it.value.getString("Name").ifEmpty { it.key } }
        notice = when {
            kits.isNotEmpty() -> ""
            query.isNotBlank() -> "No matches. Clear Search kits to see all kits."
            else -> "No saved kits. Save one in Creative using Saved kits."
        }
        kits.drop(offset).take(4).forEach { (id, kit) ->
            val name = kit.getString("Name").ifEmpty { id }
            val labels = if (manage) arrayOf("Compare: $name", "Manage: $name") else arrayOf("Compare: $name")
            row(*labels) { index ->
                if (index == 0) minecraft!!.setScreen(KitComparisonScreen(this, name, kit))
                else { selected = id; rebuild() }
            }
        }
        if (kits.size > 4) row("Previous", "Next") { if (it == 0) offset = (offset - 4).coerceAtLeast(0) else if (offset + 4 < kits.size) offset += 4; selected = null; rebuild() }
        if (!manage) return
        selected?.let { id -> kits.firstOrNull { it.key == id }?.let { (_, kit) ->
            text("${kit.getString("Name")} · read-only preview; hover for components")
            val full = ClientItemStorage.isFullKit(kit)
            text(if (full) "Full snapshot · empty slots clear on restore" else "Legacy partial · unsaved armor/offhand unchanged")
            val saved = ClientItemStorage.items(kit)
            val top = cursorY
            fun slot(index: Int, x: Int, y: Int, label: String, sprite: String? = null) {
                var error: String? = null
                val stack = saved[index]?.let { raw -> try { ClientItemStorage.decode(raw) } catch (e: Exception) { error = e.message; null } } ?: ItemStack.EMPTY
                addRenderableWidget(KitInventoryWidget(x, y, stack, error ?: label, sprite))
            }
            listOf("Head", "Chest", "Legs", "Feet").forEachIndexed { index, label ->
                slot(39 - index, left, top + index * 20, if (full || 39 - index in saved) label else "$label: not saved in legacy kit", listOf("helmet", "chestplate", "leggings", "boots")[index])
            }
            slot(40, left + 200, top + 60, if (full || 40 in saved) "Offhand" else "Offhand: not saved in legacy kit", "shield")
            repeat(27) { index -> slot(index + 9, left + 20 + index % 9 * 20, top + index / 9 * 20, "Storage slot ${index + 1}") }
            repeat(9) { index -> slot(index, left + 20 + index * 20, top + 64, "Hotbar slot ${index + 1}") }
            cursorY += 88
            row("Replace saved kit with current inventory") {
                minecraft!!.setScreen(ConfirmSpotlightScreen(this, "Replace saved kit: ${kit.getString("Name")}?",
                    "Overwrites this saved kit with your current inventory, armor and offhand. Your inventory and kit hotkeys stay unchanged.") {
                    attempt {
                        ClientItemStorage.replaceKit(id)
                        notice = "Saved kit replaced with current inventory"
                        notifySpotlight(notice)
                        rebuild()
                    }
                })
            }
            row("Restore kit (creative; overwrites slots)") { ClientItemStorage.restoreKit(id); notifySpotlight("Kit restore requested") }
            row("Delete kit") {
                minecraft!!.setScreen(ConfirmSpotlightScreen(this, "Delete kit: ${kit.getString("Name")}?",
                    "Deletes this saved kit and removes its restore command. Your current inventory is not changed.") {
                    attempt {
                        ClientItemStorage.deleteKit(id)
                        selected = null
                        offset = 0
                        notice = "Saved kit deleted"
                        notifySpotlight(notice)
                        rebuild()
                    }
                })
            }
        } }
        text("Each kit exposes kit:<SHA-256> command for existing hotkey settings.")
    }
}

internal class KitComparisonScreen(parent: Screen, name: String, private val kit: CompoundTag) :
    StorageScreen(parent, "Read only · compare: $name") {
    override fun build() {
        row("Refresh", "Back") { if (it == 0) rebuild() else onClose() }
        val report = try {
            compareKit(kit)
        } catch (e: Exception) {
            "Cannot compare. Check kit data and required mods, then refresh.\n${e.message?.take(240)}"
        }
        val body = addRenderableWidget(catalogDetails(left, cursorY, minOf(360, width - 16).coerceAtLeast(1),
            (height - cursorY - 24).coerceAtLeast(1), catalogText(report), font))
        setInitialFocus(body)
    }
}

internal fun compareKit(kit: CompoundTag): String {
    val client = Minecraft.getInstance()
    val inventory = checkNotNull(client.player) { "Join a world first" }.inventory
    checkNotNull(client.connection) { "Reconnect to the world" }
    val plan = ClientItemStorage.kitRestorePlan(kit, ClientItemStorage::decode) { _, _ -> }
    val variants = plan.values.filterNot { it.isEmpty }
    fun index(source: String, slot: Int, stack: ItemStack): IndexedInventoryItem? {
        if (stack.isEmpty) return null
        try {
            // Reading a malformed display name can remove it from the native stack.
            val copy = stack.copy()
            val item = requireNotNull(indexedInventoryItem(slot, copy))
            require(copy.tag == stack.tag)
            require(item.count == stack.count && item.variant.isNotBlank() && !item.variant.startsWith("unavailable:"))
            val variant = variants.indexOfFirst { ItemStack.isSameItemSameTags(it, stack) }
            return item.copy(variant = variant.toString())
        } catch (e: Exception) {
            throw IllegalArgumentException("Item metadata unavailable in $source slot $slot. Check this stack.", e)
        }
    }
    val required = (0..40).mapNotNull { slot -> plan[ClientItemStorage.kitMenuSlot(slot)]?.let { index("kit", slot, it) } }
    if (required.isEmpty()) return "Empty kit. No items required."
    val available = (0 until inventory.containerSize).mapNotNull { index("player", it, inventory.getItem(it)) }
    val missing = InventorySearch.missing(required, available)
    return buildString {
        appendLine("Player inventory only · exact NBT · any slot")
        if (missing.isEmpty()) append("All required items present.")
        else {
            appendLine("Missing ${missing.sumOf { it.count }} items:")
            // missing() splits large deficits at 99, retaining one template slot per variant.
            for ((slot, parts) in missing.groupBy { it.slot }) {
                val item = parts.first()
                val total = required.filter { it.id == item.id && it.variant == item.variant }.sumOf { it.count }
                val deficit = parts.sumOf { it.count }
                append("\n$deficit × ${item.name} · have ${total - deficit}/$total (${item.id}, kit slot $slot)")
                if (item.maxDamage > 0) append(" · durability ${item.maxDamage - item.damage}/${item.maxDamage}")
                if (item.enchantments.isNotEmpty()) append(" · ${item.enchantments.joinToString()}")
            }
        }
    }
}
