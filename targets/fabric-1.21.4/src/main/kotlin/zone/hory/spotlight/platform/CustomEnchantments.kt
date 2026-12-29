package zone.hory.spotlight.platform

import com.mojang.serialization.JsonOps
import zone.hory.spotlight.commands.creativePlan
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.client.multiplayer.ClientPacketListener
import net.minecraft.client.multiplayer.MultiPlayerGameMode
import net.minecraft.client.player.LocalPlayer
import net.minecraft.core.Holder
import net.minecraft.core.HolderLookup
import net.minecraft.core.component.DataComponents
import net.minecraft.core.registries.Registries
import net.minecraft.world.entity.player.Inventory
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.item.enchantment.Enchantment
import net.minecraft.world.item.enchantment.ItemEnchantments
import net.minecraft.world.level.GameType

object CustomEnchantments {

    class HeldSelection(val slot: Int, stack: ItemStack) {
        private val original = stack.copy()

        fun matches(slot: Int, stack: ItemStack): Boolean =
            this.slot in 0..8 && this.slot == slot && ItemStack.matches(original, stack)

        fun requireMatches(slot: Int, stack: ItemStack) {
            check(matches(slot, stack)) { "Held item changed; review refreshed editor and confirm again" }
        }
    }

    fun parseLevel(text: String): Int? = text.takeIf { it.isNotEmpty() && it.all { c -> c in '0'..'9' } }
        ?.toIntOrNull()?.takeIf { it in 1..255 }

    fun registered(registries: HolderLookup.Provider): List<Holder.Reference<Enchantment>> =
        registries.lookupOrThrow(Registries.ENCHANTMENT).listElements().toList()
            .sortedBy { it.key().location().toString() }

    fun component(stack: ItemStack) =
        if (stack.`is`(Items.ENCHANTED_BOOK)) DataComponents.STORED_ENCHANTMENTS else DataComponents.ENCHANTMENTS

    fun enchantments(stack: ItemStack): ItemEnchantments = stack.getOrDefault(component(stack), ItemEnchantments.EMPTY)

    fun build(source: ItemStack, updates: Map<Holder<Enchantment>, Int>): ItemStack {
        require(!source.isEmpty) { "Hold an item" }
        require(updates.values.all { it in 1..255 }) { "Level must be an ASCII integer from 1 to 255" }
        val mutable = ItemEnchantments.Mutable(enchantments(source))
        updates.forEach { (holder, level) -> mutable.set(holder, level) }
        return source.copy().also { it.set(component(source), mutable.toImmutable()) }
    }

    fun buildWithout(source: ItemStack, holder: Holder<Enchantment>): ItemStack {
        require(!source.isEmpty) { "Hold an item" }
        val mutable = ItemEnchantments.Mutable(enchantments(source))
        mutable.set(holder, 0)
        return source.copy().also { it.set(component(source), mutable.toImmutable()) }
    }

    fun duplicatedBook(source: ItemStack): ItemStack {
        val ench = enchantments(source)
        require(!ench.isEmpty) { "No enchantments to duplicate" }
        return ItemStack(Items.ENCHANTED_BOOK).also { it.set(DataComponents.STORED_ENCHANTMENTS, ench) }
    }

    fun apply(holder: Holder<Enchantment>, enchantmentLevel: Int, selection: HeldSelection): String {
        val c = ctx(selection)
        require(holder in registered(c.connection.registryAccess())) { "Enchantment registry changed; reopen editor" }
        return deliverHeld(c, build(c.original, mapOf(holder to enchantmentLevel)))
    }

    fun remove(holder: Holder<Enchantment>, selection: HeldSelection): String {
        val c = ctx(selection)
        check(enchantments(c.original).getLevel(holder) > 0) { "Enchantment not on held item" }
        return deliverHeld(c, buildWithout(c.original, holder))
    }

    fun duplicateToBook(selection: HeldSelection): String {
        val c = ctx(selection)
        val book = duplicatedBook(c.original)
        // 1.21.4 has no ItemStack.validateStrict; validateComponents is the branch equivalent (see 1.1.1 ports).
        ItemStack.validateComponents(book.components).getOrThrow()
        ItemStack.CODEC.encodeStart(c.connection.registryAccess().createSerializationContext(JsonOps.INSTANCE), book).getOrThrow()
        check(c.unavailableReason() == null) { c.unavailableReason().orEmpty() }
        val changes = creativePlan((0 until 36).map { c.inventory.getItem(it).copy() }, book, 1) { c.inventory.getMaxStackSize(it) }
        for ((slot, stack) in changes) {
            c.inventory.setItem(slot, stack)
            c.gameMode.handleCreativeModeItemAdd(stack.copy(), if (slot < 9) slot + 36 else slot)
        }
        c.inventory.setChanged()
        return book.hoverName.string
    }

    private class Ctx(
        val client: Minecraft, val player: LocalPlayer, val level: ClientLevel,
        val connection: ClientPacketListener, val gameMode: MultiPlayerGameMode,
        val inventory: Inventory, val slot: Int, val original: ItemStack,
    ) {
        fun unavailableReason(): String? = when {
            client.player !== player || client.level !== level || client.connection !== connection ||
                client.gameMode !== gameMode || player.inventory !== inventory || !connection.connection.isConnected ->
                "World or connection changed"
            gameMode.playerMode != GameType.CREATIVE || !player.abilities.instabuild -> "Creative mode required"
            player.containerMenu !== player.inventoryMenu -> "Close the open container first"
            slot !in 0..8 || inventory.selected != slot || !ItemStack.matches(player.mainHandItem, original) ->
                "Held item changed; try again"
            else -> null
        }
    }

    private fun ctx(selection: HeldSelection): Ctx {
        val client = Minecraft.getInstance()
        val player = requireNotNull(client.player) { "Join a world first" }
        val level = requireNotNull(client.level) { "Join a world first" }
        val connection = requireNotNull(client.connection) { "Server connection unavailable" }
        val gameMode = requireNotNull(client.gameMode) { "Game mode unavailable" }
        val inventory = player.inventory
        val slot = inventory.selected
        check(client.isSameThread) { "Enchantment editing requires the client thread" }
        val original = player.mainHandItem.copy()
        selection.requireMatches(slot, original)
        require(!original.isEmpty) { "Hold an item" }
        val c = Ctx(client, player, level, connection, gameMode, inventory, slot, original)
        check(c.unavailableReason() == null) { c.unavailableReason().orEmpty() }
        return c
    }

    private fun deliverHeld(c: Ctx, changed: ItemStack): String {
        ItemStack.validateComponents(changed.components).getOrThrow()
        require(changed.count in 1..changed.maxStackSize && changed.isItemEnabled(c.level.enabledFeatures())) {
            "Held item is not valid for this server"
        }
        ItemStack.CODEC.encodeStart(c.connection.registryAccess().createSerializationContext(JsonOps.INSTANCE), changed).getOrThrow()
        check(c.unavailableReason() == null) { c.unavailableReason().orEmpty() }
        c.gameMode.handleCreativeModeItemAdd(changed.copy(), c.slot + 36)
        c.inventory.setItem(c.slot, changed)
        c.inventory.setChanged()
        return changed.hoverName.string
    }
}
