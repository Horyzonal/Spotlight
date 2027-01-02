package zone.hory.spotlight.ui

import com.mojang.blaze3d.platform.InputConstants
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.input.KeyEvent
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.TagParser
import net.minecraft.world.entity.player.Player
import net.minecraft.world.inventory.ContainerInput
import net.minecraft.world.item.ItemStack
import zone.hory.spotlight.LocalContainerScreen
import zone.hory.spotlight.LocalItemMenuActor
import zone.hory.spotlight.platform.ClientItemStorage
import zone.hory.spotlight.platform.ItemContainerDraft
import zone.hory.spotlight.platform.ItemNbtEditor

internal fun openItemContainerEditor(
    parent: Screen?, session: ItemNbtEditor.Session,
    initial: String, componentId: String, saveDraft: (String) -> Unit,
) {
    ItemContainerDraft(session, componentId).entries(initial)
    Minecraft.getInstance().gui.setScreen(ItemContainerEditorScreen(parent, session, initial, componentId, saveDraft))
}

internal fun containerSelection(selected: Int, delta: Int, size: Int): Int =
    (selected + delta).coerceIn(0, (size - 1).coerceAtLeast(0))

internal fun containerChildResult(expected: String, current: String, replace: () -> String): String {
    require(current == expected) { "Parent draft changed; reopen the nested editor" }
    return replace()
}

internal fun containerSaveDraft(draft: String, validate: (String) -> String, save: (String) -> Unit) {
    save(validate(draft))
}

private class ItemContainerState(val session: ItemNbtEditor.Session, val initial: String, componentId: String, actor: Player) {
    val contents = ItemContainerDraft(session, componentId)
    private val originals = contents.entries(initial).associate { it.slot to it.item }
    val capacity = if (contents.indexed) contents.usableSlots(initial) ?: 256 else 256
    val pageSize = minOf(capacity, 54)

    val items = originals.toMutableMap()
    private var inventoryItems = (0 until 36).mapNotNull { slot ->
        Minecraft.getInstance().player?.inventory?.getItem(slot)?.takeUnless { it.isEmpty }?.copy()
            ?.let { slot to ClientItemStorage.encode(it) }
    }.toMap()
    private var cursorItem: CompoundTag? = null
    var offset = 0
        private set
    var revision = 0
        private set

    val menu = ClientChestMenu(actor, ClientItemStorage::decode, ClientItemStorage::encode,
        containerSlots = pageSize, preserveRaw = true) { page, inventory, cursor ->
        items.keys.removeAll { it in offset until offset + pageSize }
        page.forEach { (slot, raw) -> items[offset + slot] = raw.toString() }
        inventoryItems = inventory
        cursorItem = cursor
        revision++
    }

    init { load() }

    private fun load() {
        menu.blockedSlots.clear()
        for (slot in 0 until pageSize) if (offset + slot >= capacity) menu.blockedSlots += slot
        menu.load(items.filterKeys { it in offset until offset + pageSize }.mapKeys { it.key - offset }
            .mapValues { TagParser.parseCompoundFully(it.value) }, inventoryItems, cursorItem)
    }

    fun changePage(delta: Int) {
        val next = (offset / pageSize + delta).coerceIn(0, (capacity - 1) / pageSize) * pageSize
        if (next == offset) return
        offset = next
        load()
    }

    fun encoded(): String {
        require(menu.carried.isEmpty && -1 !in menu.unavailable) { "Place the carried item in a slot first" }
        val keys = originals.keys + items.keys
        return contents.withItems(initial, keys.associateWith { items[it] }, preserveItemText = true)
    }

    fun replace(slot: Int, item: String) {
        require(slot in 0 until capacity) { "Slot outside container" }
        contents.preview(item)
        items[slot] = item
        revision++
        load()
    }

    fun recoverOverflow(slot: Int) {
        val raw = items[slot] ?: error("Overflow entry unavailable")
        val destination = (0 until capacity).firstOrNull { it !in items } ?: error("No empty container slot")
        items.remove(slot)
        items[destination] = raw
        revision++
        load()
    }

    fun changed() = items != originals || cursorItem != null

    fun overflowCount() = items.keys.count { it >= capacity }
}

internal class ItemContainerEditorScreen private constructor(
    private val parent: Screen?, private val state: ItemContainerState, private val saveDraft: (String) -> Unit,
) : LocalContainerScreen(state.menu, catalogText("Item contents")) {
    internal constructor(parent: Screen?, session: ItemNbtEditor.Session, initial: String,
        componentId: String, saveDraft: (String) -> Unit, actor: Player = LocalItemMenuActor.create()) :
        this(parent, ItemContainerState(session, initial, componentId, actor), saveDraft)

    private var completed = false
    private var notice = ""
    private var selected = state.items.keys.firstOrNull { it < state.pageSize } ?: 0
    private var saveKey: Int? = null
    private val actions = mutableListOf<Pair<net.minecraft.client.gui.components.Button, () -> Boolean>>()

    override fun init() {
        super.init()
        inventoryLabelY = state.menu.rows * 18 + 19
        actions.clear()
        val side = leftPos >= 70
        val w = if (side) minOf(92, leftPos - 8) else minOf(76, (width - 12) / 3)
        val x = if (side) leftPos + imageWidth + 4 else (width - 3 * w - 8) / 2
        fun action(label: String, index: Int, available: () -> Boolean = { true }, run: () -> Unit) {
            val column = index % 3
            val bx = if (side) { if (index < 3) x else leftPos - w - 4 } else x + column * (w + 4)
            val by = if (side) topPos + column * 24 else if (index < 3) topPos + imageHeight + 4 else topPos - 24
            val button = addRenderableWidget(catalogButton(label, bx, by, w) { attempt(run) })
            actions += button to available
        }
        action("Add item", 0, { menu.carried.isEmpty && emptySlot() != null }) { browse(requireNotNull(emptySlot())) }
        action("Save", 1, { menu.carried.isEmpty }) { save() }
        action("Cancel", 2) { onClose() }
        action("Edit item", 3, { menu.carried.isEmpty && selectedItem() != null }) { nested() }
        action("Copy NBT", 4, { selectedItem() != null }) {
            minecraft.keyboardHandler.clipboard = requireNotNull(selectedItem())
            ToastManager.show("Item editor", "Copied item NBT")
        }
        if (Minecraft.getInstance().player?.abilities?.instabuild == true) {
            action("Give copy", 5, { selectedItem() != null || !menu.carried.isEmpty }) { giveCopy() }
        }
        if (state.capacity > state.pageSize) {
            val y = if (side) topPos + 76 else topPos - 46
            val px = if (side) x else leftPos
            actions += addRenderableWidget(catalogButton("←", px, y, 26) { changePage(-1) }) to { state.offset > 0 }
            actions += addRenderableWidget(catalogButton("→", px + w - 26, y, 26) { changePage(1) }) to { state.offset + state.pageSize < state.capacity }
        }
        if (state.overflowCount() > 0) {
            val button = addRenderableWidget(catalogButton("Recover", if (side) x else leftPos, if (side) topPos + 76 else topPos - 46, w) {
                attempt { recover() }
            })
            actions += button to { menu.carried.isEmpty && state.overflowCount() > 0 && emptySlot() != null }
        }
        refreshActions()
    }

    private fun selectedItem() = state.items[state.offset + selected]
    private fun emptySlot() = (0 until menu.containerSlots).firstOrNull { it !in menu.blockedSlots && state.offset + it !in state.items }
    private fun refreshActions() { actions.forEach { (button, available) -> button.active = available() } }

    override fun mouseClicked(event: net.minecraft.client.input.MouseButtonEvent, doubleClick: Boolean): Boolean {
        if (event.hasAltDown() && event.button() == InputConstants.MOUSE_BUTTON_LEFT && menu.carried.isEmpty) {
            val index = menu.slots.indexOfFirst { slot ->
                event.x() - leftPos - slot.x in -1.0..16.0 && event.y() - topPos - slot.y in -1.0..16.0
            }
            if (index in 0 until menu.containerSlots && state.offset + index in state.items) {
                selected = index
                attempt { nested() }
                return true
            }
        }
        return super.mouseClicked(event, doubleClick)
    }

    override fun localSlotClicked(slotId: Int, button: Int, input: ContainerInput) {
        if (completed) return
        if (slotId in 0 until menu.containerSlots) selected = slotId
        attempt {
            state.session.validate(state.initial)
            if (input == ContainerInput.PICKUP && button == 0 && menu.carried.isEmpty &&
                slotId in 0 until menu.containerSlots && slotId !in menu.blockedSlots && selectedItem() == null) {
                browse(slotId)
            } else menu.clicked(slotId, button, input, menu.actor)
        }
    }

    internal fun changePage(delta: Int) { attempt {
        state.changePage(delta)
        selected = (0 until menu.containerSlots).firstOrNull { state.offset + it in state.items } ?: 0
    } }

    private fun attempt(action: () -> Unit) {
        try { notice = ""; action() }
        catch (failure: Exception) { notice = failure.message ?: "Unable to edit; contents retained" }
        finally { refreshActions() }
    }

    internal fun save() {
        if (completed || Minecraft.getInstance().gui.screen() !== this) return
        attempt {
            containerSaveDraft(state.encoded(), state.contents::validated, saveDraft)
            completed = true
            minecraft.gui.setScreen(containerSavedParent(parent))
        }
    }

    private fun browse(index: Int) {
        val slot = state.offset + index
        val revision = state.revision
        minecraft.gui.setScreen(ContainerItemPicker(this) { stack ->
            require(!completed && menu.carried.isEmpty && state.revision == revision && slot !in state.items) {
                "Container changed; choose an empty slot again"
            }
            state.replace(slot, ClientItemStorage.encode(stack).toString())
            selected = index
        })
    }

    private fun nested() {
        require(menu.carried.isEmpty) { "Place the carried item in a slot first" }
        val slot = state.offset + selected
        val original = state.items[slot] ?: error("Select a populated slot")
        val revision = state.revision
        minecraft.gui.setScreen(ItemNbtTreeScreen(this, state.session, original) { changed ->
            require(state.revision == revision && state.items[slot] == original) { "Container changed; reopen the item editor" }
            state.replace(slot, changed)
        })
    }

    private fun giveCopy() {
        val inventory = requireNotNull(Minecraft.getInstance().player).inventory
        val destination = (0..35).firstOrNull { inventory.getItem(it).isEmpty } ?: error("Inventory full")
        val raw = if (menu.carried.isEmpty) requireNotNull(selectedItem()) else ClientItemStorage.encode(menu.carried).toString()
        state.session.copyDraftToInventory(raw, destination)
        ToastManager.show("Item editor", "Copied to inventory")
    }

    private fun recover() {
        val slots = state.items.keys.filter { it >= state.capacity }.sorted()
        if (slots.size == 1) state.recoverOverflow(slots.single())
        else minecraft.gui.setScreen(CommandMenuScreen(this, slots.map { slot ->
            PaletteMenuAction("Recover slot $slot") { attempt { state.recoverOverflow(slot) } }
        }, "Overflow items"))
    }

    override fun onClose() {
        if (completed || !state.changed()) minecraft.gui.setScreen(parent)
        else minecraft.gui.setScreen(ConfirmSpotlightScreen(this, "Discard container changes?",
            "Unsaved item contents will be lost.", "Discard") { minecraft.gui.setScreen(parent) })
    }

    override fun keyPressed(event: KeyEvent): Boolean {
        if (event.key() == InputConstants.KEY_RETURN || event.key() == InputConstants.KEY_NUMPADENTER) {
            if (focused == null || primaryModifier(event)) { saveKey = event.key(); save(); return true }
        }
        return super.keyPressed(event)
    }

    override fun keyReleased(event: KeyEvent): Boolean {
        if (saveKey == event.key()) { saveKey = null; return true }
        return super.keyReleased(event)
    }

    override fun extractBackground(g: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, delta: Float) {
        g.fill(0, 0, width, height, SpotlightTheme.color(0xEE101722))
        g.fill(leftPos, topPos, leftPos + imageWidth, topPos + imageHeight, SpotlightTheme.color(0xFF161D29))
        menu.slots.forEachIndexed { index, slot ->
            val x = leftPos + slot.x - 1
            val y = topPos + slot.y - 1
            g.fill(x, y, x + 18, y + 18, SpotlightTheme.color(if (index == selected) 0xFF81B8FF else 0xFF415877))
            g.fill(x + 1, y + 1, x + 17, y + 17, SpotlightTheme.color(if (index in menu.blockedSlots) 0xFF161D29 else 0xFF101722))
        }
    }

    override fun extractLabels(g: GuiGraphicsExtractor, mouseX: Int, mouseY: Int) {
        g.themeText(font, title, titleLabelX, titleLabelY, SpotlightTheme.color(0xFFF2F5FC))
        g.themeText(font, catalogText("Inventory copies"), inventoryLabelX, inventoryLabelY, SpotlightTheme.color(0xFF9DADC3))
    }

    override fun extractRenderState(g: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, delta: Float) {
        super.extractRenderState(g, mouseX, mouseY, delta)
        val overflow = state.overflowCount()
        val status = notice.ifEmpty {
            val page = if (state.capacity > state.pageSize) "Page ${state.offset / state.pageSize + 1}/${(state.capacity + state.pageSize - 1) / state.pageSize} · " else ""
            page + if (overflow > 0) "$overflow overflow entries · Recover" else "Alt+click Edit · ${primaryModifierLabel}+Enter Save"
        }
        catalogHints(g, font, width, height, status)
    }
}

private class ContainerItemPicker(parent: Screen, private val choose: (ItemStack) -> Unit) : StorageScreen(parent, "Choose item") {
    private var query = ""
    private var renderedQuery = ""
    private val stacks by lazy { BuiltInRegistries.ITEM.associate { item ->
        BuiltInRegistries.ITEM.getKey(item).toString() to ItemStack(item)
    }.filterValues { !it.isEmpty } }
    private val entries by lazy { stacks.map { (id, stack) ->
        zone.hory.spotlight.core.Entry(id, stack.hoverName.string, id)
    } }
    private var offset = 0
    override fun build() {
        val search = addRenderableWidget(SpotlightEditBox(font, left, cursorY, 358, 20, catalogText("Search items")))
        search.setMaxLength(256)
        search.value = query
        search.setResponder { query = it; offset = 0 }
        renderedQuery = query
        cursorY += 26
        val matches = zone.hory.spotlight.core.Fuzzy.search(query, entries, limit = entries.size)
        val size = 9 * ((height - 126) / 20).coerceIn(1, 6)
        offset = (offset / size * size).coerceIn(0, ((matches.size - 1).coerceAtLeast(0) / size) * size)
        matches.drop(offset).take(size).forEachIndexed { index, entry ->
            val stack = stacks.getValue(entry.id)
            addRenderableWidget(CopySlot(left + index % 9 * 20, cursorY + index / 9 * 20, stack, entry.id) {
                attempt { choose(stack); onClose() }
            })
        }
        cursorY += ((minOf(size, (matches.size - offset).coerceAtLeast(0)) + 8) / 9) * 20 + 4
        row("←", "→", "Back") { action ->
            when (action) {
                0 -> offset = (offset - size).coerceAtLeast(0)
                1 -> offset = (offset + size).coerceAtMost(((matches.size - 1).coerceAtLeast(0) / size) * size)
                else -> { onClose(); return@row }
            }
            rebuild()
        }
        setInitialFocus(search)
    }
    override fun tick() {
        super.tick()
        if (query != renderedQuery) rebuild()
    }
}
