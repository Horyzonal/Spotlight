package zone.hory.spotlight.ui

import net.minecraft.nbt.CompoundTag
import net.minecraft.world.SimpleContainer
import net.minecraft.world.entity.player.Player
import net.minecraft.world.inventory.AbstractContainerMenu
import net.minecraft.world.inventory.ClickType
import net.minecraft.world.inventory.Slot
import net.minecraft.world.item.ItemStack


class ClientChestMenu internal constructor(
    val actor: Player,
    private val decode: (CompoundTag) -> ItemStack,
    private val encode: (ItemStack) -> CompoundTag,
    val containerSlots: Int = 54,
    val columns: Int = 9,
    val preserveRaw: Boolean = false,
    internal var persist: (Map<Int, CompoundTag>, Map<Int, CompoundTag>, CompoundTag?) -> Unit,
) : AbstractContainerMenu(null, 0) {
    internal constructor(
        actor: Player,
        decode: (CompoundTag) -> ItemStack,
        encode: (ItemStack) -> CompoundTag,
        persist: (Map<Int, CompoundTag>, Map<Int, CompoundTag>, CompoundTag?) -> Unit,
    ) : this(actor, decode, encode, 54, 9, false, persist)

    init {
        require(containerSlots in 1..54) { "Container page must have 1..54 slots" }
        require(columns in 1..9) { "Container must have 1..9 columns" }
    }
    val rows = (containerSlots + columns - 1) / columns
    val imageHeight = rows * 18 + 114
    private val chest = SimpleContainer(containerSlots)
    private var pageRaw = emptyMap<Int, CompoundTag>()
    private var inventoryRaw = emptyMap<Int, CompoundTag>()
    private var cursorRaw: CompoundTag? = null
    val unavailable = mutableSetOf<Int>()
    /** Menu slot indices; unlike decode failures, padding survives load and rollback. */
    val blockedSlots = mutableSetOf<Int>()
    var readOnly = false
    init {
        repeat(containerSlots) { index -> addSlot(localSlot(chest, index, 8 + index % columns * 18, 18 + index / columns * 18, index)) }
        ((9..35).toList() + (0..8).toList()).forEachIndexed { index, slot ->
            addSlot(localSlot(actor.inventory, slot, 8 + index % 9 * 18, rows * 18 + 31 + index / 9 * 18 + if (index >= 27) 4 else 0, containerSlots + index))
        }
    }
    private fun localSlot(container: net.minecraft.world.Container, slot: Int, x: Int, y: Int, index: Int) = object : Slot(container, slot, x, y) {
        override fun mayPlace(stack: ItemStack) = !readOnly && index !in unavailable && index !in blockedSlots
        override fun mayPickup(player: Player) = !readOnly && index !in unavailable && index !in blockedSlots
        // Native shift-merge checks capacity, not mayPlace, for occupied targets.
        override fun getMaxStackSize(stack: ItemStack) = if (mayPlace(stack)) super.getMaxStackSize(stack) else 0
    }
    fun load(page: Map<Int, CompoundTag>, inventory: Map<Int, CompoundTag>, cursor: CompoundTag?) {
        require(page.keys.all { it in 0 until containerSlots }) { "Page slot outside container" }
        require(inventory.keys.all { it in 0..35 }) { "Inventory slot outside local inventory" }
        resetQuickCraft()
        pageRaw = page.mapValues { it.value.copy() }
        inventoryRaw = inventory.mapValues { it.value.copy() }
        cursorRaw = cursor?.copy()
        unavailable.clear()
        slots.forEachIndexed { index, slot ->
            val raw = if (index < containerSlots) page[index] else inventory[slot.containerSlot]
            slot.set(raw?.let { runCatching { decode(it) }.getOrElse { unavailable += index; ItemStack.EMPTY } } ?: ItemStack.EMPTY)
        }
        carried = cursor?.let { runCatching { decode(it) }.getOrElse { unavailable += -1; ItemStack.EMPTY } } ?: ItemStack.EMPTY
    }
    private class Origin(val reference: ItemStack, val raw: CompoundTag) {
        val before = reference.copy()
        fun matches(stack: ItemStack) = ItemStack.isSameItemSameTags(before, stack)
        fun withCount(count: Int) = raw.copy().apply { putByte("Count", count.toByte()) }
    }
    private fun stackAt(index: Int) = if (index == -1) carried else slots[index].item
    private fun snapshot(): Map<Int, Origin>? = if (!preserveRaw) null else buildMap {
        for (index in -1 until slots.size) {
            val stack = stackAt(index)
            if (stack.isEmpty) continue
            val raw = when {
                index == -1 -> cursorRaw
                index < containerSlots -> pageRaw[index]
                else -> inventoryRaw[slots[index].containerSlot]
            } ?: continue
            put(index, Origin(stack, raw))
        }
    }
    private fun preserved(before: Map<Int, Origin>): Map<Int, CompoundTag>? {
        val donors = before.filter { (index, origin) ->
            val stack = stackAt(index)
            !origin.matches(stack) || stack.count < origin.before.count
        }
        val result = mutableMapOf<Int, CompoundTag>()
        for (index in -1 until slots.size) {
            val stack = stackAt(index)
            if (stack.isEmpty) continue
            val local = before[index]?.takeIf { it.matches(stack) }
            // SWAP can exchange identical-looking stacks without changing either count.
            val moved = if (local?.reference === stack) null else before.values.singleOrNull { it.reference === stack && it.matches(stack) }
            var source = moved ?: local
            if (moved == null && stack.count > (local?.before?.count ?: 0)) {
                // Splits create new references. Only sources depleted by this click can contribute.
                for (donor in donors.values) {
                    if (!donor.matches(stack)) continue
                    if (source == null) source = donor
                    else if (source.withCount(1) != donor.withCount(1)) return null
                }
            }
            if (source != null) result[index] = if (stack.count == source.before.count) source.raw.copy() else source.withCount(stack.count)
        }
        return result
    }
    private fun rawSlots(from: Int, to: Int, original: Map<Int, CompoundTag>, retained: Map<Int, CompoundTag>): Map<Int, CompoundTag> = buildMap {
        for (index in from until to) {
            val slot = slots[index]
            val key = slot.containerSlot
            if (index in unavailable || index in blockedSlots) original[key]?.let { put(key, it.copy()) }
            else if (!slot.item.isEmpty) put(key, retained[index] ?: encode(slot.item))
        }
    }
    private fun commit(before: Map<Int, Origin>?) {
        // One native stack cannot represent two different opaque payloads. Reject the whole merge.
        val retained = if (before == null) emptyMap() else preserved(before) ?: return load(pageRaw, inventoryRaw, cursorRaw)
        val page = rawSlots(0, containerSlots, pageRaw, retained)
        val inventory = rawSlots(containerSlots, containerSlots + 36, inventoryRaw, retained)
        val cursor = if (-1 in unavailable) cursorRaw else retained[-1] ?: carried.takeUnless { it.isEmpty }?.let(encode)
        if (page == pageRaw && inventory == inventoryRaw && cursor == cursorRaw) return
        try { persist(page, inventory, cursor) }
        catch (e: Exception) { load(pageRaw, inventoryRaw, cursorRaw); throw e }
        pageRaw = page; inventoryRaw = inventory; cursorRaw = cursor
    }
    override fun clicked(slotId: Int, button: Int, input: ClickType, player: Player) {
        if (readOnly || -1 in unavailable || slotId in unavailable || slotId in blockedSlots || input == ClickType.THROW || input == ClickType.CLONE) return
        if (input == ClickType.SWAP && (button !in 0..8 || containerSlots + 27 + button in unavailable || containerSlots + 27 + button in blockedSlots)) return
        if (slotId !in slots.indices && input != ClickType.QUICK_CRAFT) return
        if (input == ClickType.QUICK_CRAFT && getQuickcraftType(button) !in 0..1) return
        val before = snapshot()
        try { super.clicked(slotId, button, input, actor); commit(before) }
        catch (e: Exception) { load(pageRaw, inventoryRaw, cursorRaw); throw e }
    }
    fun copySource(stack: ItemStack) {
        check(!readOnly && -1 !in unavailable && carried.isEmpty) { "Clear local cursor and search first" }
        require(!stack.isEmpty) { "Hold an item in real inventory first" }
        val before = snapshot()
        carried = stack.copy()
        commit(before)
    }
    override fun quickMoveStack(player: Player, index: Int): ItemStack {
        if (index !in slots.indices || readOnly || -1 in unavailable) return ItemStack.EMPTY
        val slot = slots[index]
        if (!slot.mayPickup(actor) || !slot.hasItem()) return ItemStack.EMPTY
        val stack = slot.item
        val original = stack.copy()
        val destinations = if (index < containerSlots) (containerSlots until slots.size).reversed() else 0 until containerSlots
        // 1.20.1's native occupied-slot merge ignores mayPlace and slot limits.
        for (merging in listOf(true, false)) for (destination in destinations) {
            if (stack.isEmpty) break
            val target = slots[destination]
            if (!target.mayPlace(stack)) continue
            val current = target.item
            if (merging) {
                if (current.isEmpty || !ItemStack.isSameItemSameTags(current, stack)) continue
                val amount = minOf(stack.count, minOf(stack.maxStackSize, target.getMaxStackSize(stack)) - current.count)
                if (amount <= 0) continue
                current.grow(amount)
                stack.shrink(amount)
                target.setChanged()
            } else if (current.isEmpty) {
                val amount = minOf(stack.count, stack.maxStackSize, target.getMaxStackSize(stack))
                if (amount > 0) target.set(stack.split(amount))
            }
        }
        if (stack.count == original.count) return ItemStack.EMPTY
        if (stack.isEmpty) slot.set(ItemStack.EMPTY) else slot.setChanged()
        return original
    }
    override fun canDragTo(slot: Slot) = slot.mayPlace(carried)
    override fun canTakeItemForPickAll(stack: ItemStack, slot: Slot) = slot.mayPickup(actor)
    override fun stillValid(player: Player) = true
    override fun removed(player: Player) {}
}
