package zone.hory.spotlight.ui

import net.minecraft.nbt.CompoundTag
import net.minecraft.world.inventory.AbstractContainerMenu
import net.minecraft.world.inventory.ClickType
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items

object ClientChestMenuCheck {
    fun run(encode: (ItemStack) -> CompoundTag, decode: (CompoundTag) -> ItemStack) {
        val actor = LocalMenuActor.create()
        val outsider = LocalMenuActor.create()
        outsider.inventory.setItem(0, ItemStack(Items.DIAMOND, 17))
        var page = emptyMap<Int, CompoundTag>()
        var inventory = emptyMap<Int, CompoundTag>()
        var cursor: CompoundTag? = null
        var reject = false
        val menu = ClientChestMenu(actor, decode, encode) { p, i, c ->
            check(!reject) { "disk full" }
            page = p; inventory = i; cursor = c
        }
        val vanilla = net.minecraft.world.inventory.ChestMenu.sixRows(0, actor.inventory)
        check(menu.slots.size == vanilla.slots.size)
        menu.slots.zip(vanilla.slots).forEach { (local, native) ->
            check(local.x == native.x && local.y == native.y && local.containerSlot == native.containerSlot)
        }
        check(chestShortcut(com.mojang.blaze3d.platform.InputConstants.KEY_K, true, false, false, false, true) == ChestShortcut.MORE)
        check(chestShortcut(com.mojang.blaze3d.platform.InputConstants.KEY_DELETE, false, false, false, true, true) == null)
        fun piston(n: Int) = encode(ItemStack(Items.PISTON, n))
        fun click(slot: Int, button: Int = 0, input: ClickType = ClickType.PICKUP) = menu.clicked(slot, button, input, outsider)
        menu.load(mapOf(0 to piston(9)), emptyMap(), null)
        click(0, 1)
        check(menu.carried.count == 5 && menu.slots[0].item.count == 4 && decode(cursor!!).count == 5)
        click(1, 1)
        check(menu.slots[1].item.count == 1 && menu.carried.count == 4)
        click(0)
        check(menu.carried.isEmpty && menu.slots[0].item.count == 8)
        click(0, 0, ClickType.QUICK_MOVE)
        check(menu.slots[0].item.isEmpty && inventory.values.sumOf { decode(it).count } == 8)
        click(1, 0, ClickType.SWAP)
        check(actor.inventory.getItem(0).count == 1 && menu.slots[1].item.isEmpty)
        check(outsider.inventory.getItem(0).`is`(Items.DIAMOND) && outsider.inventory.getItem(0).count == 17)
        menu.load(emptyMap(), emptyMap(), piston(10))
        click(-999, AbstractContainerMenu.getQuickcraftMask(0, 0), ClickType.QUICK_CRAFT)
        for (slot in 0..2) click(slot, AbstractContainerMenu.getQuickcraftMask(1, 0), ClickType.QUICK_CRAFT)
        click(-999, AbstractContainerMenu.getQuickcraftMask(2, 0), ClickType.QUICK_CRAFT)
        check((0..2).all { menu.slots[it].item.count == 3 } && menu.carried.count == 1)
        menu.load(emptyMap(), emptyMap(), piston(10))
        click(-999, AbstractContainerMenu.getQuickcraftMask(0, 1), ClickType.QUICK_CRAFT)
        for (slot in 0..2) click(slot, AbstractContainerMenu.getQuickcraftMask(1, 1), ClickType.QUICK_CRAFT)
        click(-999, AbstractContainerMenu.getQuickcraftMask(2, 1), ClickType.QUICK_CRAFT)
        check((0..2).all { menu.slots[it].item.count == 1 } && menu.carried.count == 7)
        val persistedCursor = cursor!!.copy()
        click(-999)
        click(0, 0, ClickType.THROW)
        menu.removed(outsider)
        check(cursor == persistedCursor && menu.carried.count == 7)
        reject = true
        check(runCatching { click(3) }.isFailure)
        check(menu.slots[3].item.isEmpty && menu.carried.count == 7 && cursor == persistedCursor)
        reject = false
        val unknown = CompoundTag().apply { putString("id", "missing_mod:item"); putInt("count", 1) }
        menu.load(mapOf(53 to unknown), emptyMap(), null)
        click(53)
        check(53 in menu.unavailable && menu.carried.isEmpty)
        menu.copySource(ItemStack(Items.PISTON, 2))
        click(0)
        check(page[53] == unknown && decode(page.getValue(0)).count == 2)
        menu.load(page, emptyMap(), unknown)
        click(0)
        check(-1 in menu.unavailable && menu.slots[0].item.count == 2)
        menu.load(mapOf(0 to piston(2)), emptyMap(), null)
        menu.readOnly = true
        click(0); click(0, 0, ClickType.QUICK_MOVE); click(0, 0, ClickType.SWAP)
        check(menu.slots[0].item.count == 2 && menu.carried.isEmpty)
        check(menu.containerSlots == 54 && menu.columns == 9 && menu.rows == 6 && menu.imageHeight == 222)
        for (size in listOf(1, 3, 5, 6, 9, 27, 54)) for (width in listOf(9, 3)) {
            var savedPage = emptyMap<Int, CompoundTag>()
            var savedInventory = emptyMap<Int, CompoundTag>()
            var savedCursor: CompoundTag? = null
            var failSave = false
            val sized = ClientChestMenu(actor, decode, encode, containerSlots = size, columns = width) { p, i, c ->
                check(!failSave) { "disk full" }
                savedPage = p; savedInventory = i; savedCursor = c
            }
            val rows = (size + width - 1) / width
            check(sized.slots.size == size + 36 && sized.rows == rows && sized.imageHeight == rows * 18 + 114)
            for (index in 0 until size) {
                val slot = sized.slots[index]
                check(slot.containerSlot == index && slot.x == 8 + index % width * 18 && slot.y == 18 + index / width * 18)
            }
            ((9..35).toList() + (0..8).toList()).forEachIndexed { index, key ->
                val slot = sized.slots[size + index]
                check(slot.containerSlot == key && slot.x == 8 + index % 9 * 18)
                check(slot.y == rows * 18 + 31 + index / 9 * 18 + if (index >= 27) 4 else 0)
            }
            fun sizedClick(slot: Int, input: ClickType = ClickType.PICKUP) = sized.clicked(slot, 0, input, outsider)
            sized.load(mapOf(0 to piston(2)), mapOf(0 to piston(7)), null)
            sizedClick(0, ClickType.SWAP)
            check(decode(savedPage.getValue(0)).count == 7 && decode(savedInventory.getValue(0)).count == 2)
            check(sized.slots[size + 27].item.count == 2 && savedCursor == null)
            sized.load(mapOf(0 to piston(2)), mapOf(0 to unknown), null)
            sizedClick(0, ClickType.SWAP)
            check(size + 27 in sized.unavailable && sized.slots[0].item.count == 2)

            val padding = size - 1
            sized.blockedSlots += padding
            val original = mapOf(padding to piston(3))
            sized.load(original, mapOf(0 to piston(4)), null)
            check(padding in sized.blockedSlots && padding !in sized.unavailable)
            check(!sized.slots[padding].mayPlace(ItemStack(Items.PISTON)) && !sized.slots[padding].mayPickup(actor))
            sizedClick(padding); sizedClick(padding, ClickType.SWAP)
            sizedClick(padding, ClickType.QUICK_MOVE)
            check(sized.carried.isEmpty && sized.slots[padding].item.count == 3)
            sizedClick(size + 27, ClickType.QUICK_MOVE)
            check(sized.slots[padding].item.count == 3) // Occupied blocked targets must not merge.
            if (size > 1) check(decode(savedPage.getValue(padding)).count == 3 && sized.slots[size + 27].item.isEmpty)
            else check(sized.slots[size + 27].item.count == 4)
            sized.blockedSlots += size + 27
            sized.load(mapOf(0 to piston(2)), mapOf(0 to piston(4)), null)
            sizedClick(0, ClickType.SWAP)
            check(sized.slots[0].item.count == 2 && sized.slots[size + 27].item.count == 4)
            sized.blockedSlots -= size + 27
            sized.load(original, emptyMap(), piston(5))
            sizedClick(-999, ClickType.THROW)
            sizedClick(padding)
            sizedClick(-999, ClickType.QUICK_CRAFT)
            sized.clicked(padding, AbstractContainerMenu.getQuickcraftMask(1, 0), ClickType.QUICK_CRAFT, outsider)
            sized.clicked(-999, AbstractContainerMenu.getQuickcraftMask(2, 0), ClickType.QUICK_CRAFT, outsider)
            check(sized.slots[padding].item.count == 3 && sized.carried.count == 5)
            failSave = true
            check(runCatching { sizedClick(size + 27) }.isFailure)
            check(sized.slots[size + 27].item.isEmpty && sized.carried.count == 5 && padding in sized.blockedSlots)
            failSave = false
            sizedClick(size + 27)
            check(savedPage == original && decode(savedInventory.getValue(0)).count == 5 && savedCursor == null)
            check(runCatching { sized.load(mapOf(size to piston(1)), emptyMap(), null) }.isFailure)
            check(runCatching { sized.load(emptyMap(), mapOf(36 to piston(1)), null) }.isFailure)
            check(sized.slots[size + 27].item.count == 5)
            check(outsider.inventory.getItem(0).`is`(Items.DIAMOND) && outsider.inventory.getItem(0).count == 17)
        }
        val raw = ClientChestMenu(actor, decode, encode, containerSlots = 9, preserveRaw = true) { p, i, c ->
            page = p; inventory = i; cursor = c
        }
        fun stone(mark: String, count: Int = 8) = encode(ItemStack(Items.STONE, count)).apply { putString("opaque", mark) }
        fun rawClick(slot: Int, button: Int = 0, input: ClickType = ClickType.PICKUP) = raw.clicked(slot, button, input, actor)
        val a = stone("a"); val b = stone("b")
        raw.load(mapOf(0 to a, 1 to b, 2 to piston(2)), emptyMap(), null)
        rawClick(2); rawClick(3)
        check(page[0] == a && page[1] == b)
        rawClick(1)
        check(cursor == b && page[0] == a && 1 !in page)
        rawClick(0) // Incompatible opaque payloads cannot share a native stack.
        check(raw.carried.count == 8 && raw.slots[0].item.count == 8 && cursor == b && page[0] == a)
        rawClick(2); rawClick(2, 1)
        check(page[2] == stone("b", 4) && cursor == stone("b", 4) && page[0] == a)
        rawClick(-999, AbstractContainerMenu.getQuickcraftMask(0, 0), ClickType.QUICK_CRAFT)
        for (slot in 4..5) rawClick(slot, AbstractContainerMenu.getQuickcraftMask(1, 0), ClickType.QUICK_CRAFT)
        rawClick(-999, AbstractContainerMenu.getQuickcraftMask(2, 0), ClickType.QUICK_CRAFT)
        check(cursor == null && page[4] == stone("b", 2) && page[5] == stone("b", 2))
        rawClick(2, 0, ClickType.QUICK_MOVE)
        check(2 !in page && inventory.values.single() == stone("b", 4) && page[0] == a)
        raw.load(mapOf(0 to a), mapOf(0 to b), null)
        rawClick(0, 0, ClickType.SWAP)
        check(page[0] == b && inventory[0] == a && cursor == null)
        for ((size, width) in listOf(0 to 9, 55 to 9, 9 to 0, 9 to 10)) {
            check(runCatching { ClientChestMenu(actor, decode, encode, size, width) { _, _, _ -> } }.isFailure)
        }
        println("ClientChestMenuCheck passed: variable pages/columns, persistent padding, dynamic SWAP/shift ranges, invalid dimensions/keys, vanilla slot coordinates, 320x240+ layout bounds, native pickup/half/drag/shift/SWAP, detached inventory, drop blocking, atomic rollback, cursor recovery, opaque NBT, read-only search")
    }
}
