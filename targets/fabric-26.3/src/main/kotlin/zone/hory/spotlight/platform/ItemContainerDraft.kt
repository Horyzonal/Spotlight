package zone.hory.spotlight.platform

import net.minecraft.nbt.*
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.component.BundleContents
import org.apache.commons.lang3.math.Fraction

/** Immutable edits: validation completes before the caller replaces its draft. */
internal class ItemContainerDraft(
    val componentId: String,
    private val value: (String) -> String?,
    private val patch: (String, String) -> String,
    private val decode: (String) -> ItemStack,
) {
    constructor(session: ItemNbtEditor.Session, componentId: String) : this(componentId,
        { session.componentValue(it, componentId) },
        { text, contents -> session.withComponent(text, componentId, contents) }, session::validate)

    val indexed = componentId == "minecraft:container"
    val description = when (componentId) {
        "minecraft:container" -> "Indexed container · native slots 0–255 (not a chest-size promise)"
        "minecraft:bundle_contents" -> "Ordered bundle · native weight limit, not chest slots"
        "minecraft:charged_projectiles" -> "Ordered loaded projectiles · not ordinary storage"
        else -> error("Unsupported container component: $componentId")
    }

    // Gameplay capacity is separate from the native byte-sized serialized slot range.
    fun usableSlots(text: String): Int? {
        if (!indexed) return null
        val id = checkedTag(text).get("id")?.toString()?.removeSurrounding("\"")?.let { if (":" in it) it else "minecraft:$it" } ?: return null
        if (!id.startsWith("minecraft:")) return null
        return when (id.removePrefix("minecraft:")) {
            "chest", "trapped_chest", "barrel", "shulker_box" -> 27
            "hopper" -> 5
            "dispenser", "dropper", "crafter" -> 9
            "furnace", "blast_furnace", "smoker" -> 3
            "brewing_stand" -> 5
            "chiseled_bookshelf" -> 6
            "decorated_pot" -> 1
            "white_shulker_box", "orange_shulker_box", "magenta_shulker_box", "light_blue_shulker_box",
            "yellow_shulker_box", "lime_shulker_box", "pink_shulker_box", "gray_shulker_box",
            "light_gray_shulker_box", "cyan_shulker_box", "purple_shulker_box", "blue_shulker_box",
            "brown_shulker_box", "green_shulker_box", "red_shulker_box", "black_shulker_box" -> 27
            else -> null
        }
    }

    fun slotCount(text: String): Int {
        val entries = entries(text)
        return if (indexed) maxOf(usableSlots(text) ?: 256, (entries.maxOfOrNull { it.slot } ?: -1) + 1)
        else (entries.size + 1).coerceAtMost(256)
    }

    fun capacityDescription(text: String): String {
        if (!indexed) return description
        val capacity = usableSlots(text) ?: return "Native slots 0–255 · gameplay capacity unknown; no storage behavior implied"
        val overflow = entries(text).count { it.slot >= capacity }
        return "$capacity usable slots · native range 0–255 · $overflow preserved overflow entries"
    }

    fun facts(text: String): String {
        val entries = entries(text)
        if (indexed) {
            val usable = usableSlots(text)
            return if (usable == null) "${entries.size} occupied · native slots 0–255 · gameplay capacity unknown; no storage behavior implied"
            else "${entries.count { it.slot < usable }}/$usable usable occupied · ${entries.count { it.slot >= usable }} preserved overflow"
        }
        return "${entries.size} ordered entries · " + if (componentId == "minecraft:bundle_contents") bundleFullness(text) else "loaded projectiles, not storage"
    }

    private fun bundleFullness(text: String): String {
        val stacks = entries(text).map { preview(it.item) }
        return "${BundleContents(stacks.map { net.minecraft.world.item.ItemStackTemplate.fromNonEmptyStack(it) }).weight().getOrThrow()} native weight / 1"
    }

    data class Entry(val slot: Int, val item: String, val wrapper: String)

    fun entries(text: String): List<Entry> {
        checkedTag(text)
        val root = TagParser.parseCompoundFully(text)
        val components = root.get("components") as? CompoundTag
        val encoded = (components?.get(componentId) ?: components?.get(componentId.removePrefix("minecraft:")))?.toString()
            ?: value(text) ?: "[]"
        checkedTag("{contents:$encoded}")
        val list = TagParser.create(NbtOps.INSTANCE).parseFully(encoded) as? ListTag
            ?: error("Native contents must be a list")
        require(list.size <= 256) { "At most 256 entries may be edited" }
        val entries = list.mapIndexed { index, tag ->
            val compound = tag as? CompoundTag ?: error("Expected an item compound")
            if (indexed) {
                val number = compound.get("slot") as? NumericTag ?: error("Missing slot index")
                val slot = number.intValue()
                require(number.doubleValue() == slot.toDouble()) { "Slot index must be an integer" }
                val item = compound.get("item") as? CompoundTag ?: error("Missing nested item")
                Entry(slot, item.toString(), compound.toString())
            } else Entry(index, compound.toString(), compound.toString())
        }
        require(entries.all { it.slot in 0..255 } && entries.map { it.slot }.distinct().size == entries.size) {
            "Duplicate or out-of-range slot index"
        }
        return entries
    }

    private fun checkedTag(text: String): CompoundTag {
        ItemNbtInputGuard.validate(text)
        val tag = TagParser.parseCompoundFully(text)
        var nodes = 0
        fun visit(value: Tag, depth: Int) {
            require(depth <= 32 && ++nodes <= 8192) { "Nested item exceeds editor structural limits" }
            when (value) {
                is CompoundTag -> {
                    if (value.get("id") is StringTag) value.get("count")?.let { number ->
                        require(number is NumericTag && number.doubleValue() == number.intValue().toDouble() && number.intValue() in 1..99) {
                            "Invalid nested item count"
                        }
                    }
                    if (value.get("item") is CompoundTag) value.get("slot")?.let { number ->
                        require(number is NumericTag && number.doubleValue() == number.intValue().toDouble() && number.intValue() in 0..255) {
                            "Invalid nested slot index"
                        }
                    }
                    value.keySet().forEach { visit(requireNotNull(value.get(it)), depth + 1) }
                }
                is ListTag -> value.forEach { visit(it, depth + 1) }
                else -> Unit
            }
        }
        visit(tag, 0)
        return tag
    }

    fun preview(item: String): ItemStack {
        val tag = checkedTag(item)
        val count = tag.get("count")
        require(count == null || count is NumericTag && count.doubleValue() == count.intValue().toDouble() && count.intValue() in 1..99) { "Invalid nested item count" }
        val stack = decode(item)
        require(!stack.isEmpty && stack.count in 1..stack.maxStackSize) { "Invalid nested item count" }
        return stack.copy()
    }

    fun validated(text: String): String {
        checkedTag(text)
        validateContents(entries(text))
        decode(text)
        return text
    }

    fun item(text: String, slot: Int): String? = entries(text).firstOrNull { it.slot == slot }?.item

    /** Slots address the original snapshot; null clears, omitted slots survive, ordered empties compact. */
    fun withItems(text: String, items: Map<Int, String?>, preserveItemText: Boolean = false): String {
        require(items.keys.all { it in 0..255 }) { "Slot must be 0–255" }
        val original = entries(text)
        val bySlot = original.associateBy { it.slot }
        if (indexed) {
            val capacity = usableSlots(text) ?: 256
            require(items.all { (slot, item) -> item == null || slot in bySlot || slot < capacity }) {
                "Slot exceeds known gameplay capacity; existing overflow is retained"
            }
        }
        val incoming = items.filterValues { it != null }.mapValues { preview(it.value!!) }
        val stacks = mutableMapOf<Int, ItemStack>()
        fun stack(entry: Entry) = stacks.getOrPut(entry.slot) { preview(entry.item) }
        val sources = mutableMapOf<Int, Entry>()
        val available = original.filter { it.slot in items }.toMutableList()
        // Exact stacks move first; count-only edits then retain their original raw fields.
        for (sameCount in listOf(true, false)) {
            fun matches(entry: Entry, item: ItemStack) = ItemStack.isSameItemSameComponents(stack(entry), item) &&
                (!sameCount || stack(entry).count == item.count)
            for ((slot, item) in incoming) {
                if (slot in sources) continue
                val old = bySlot[slot] ?: continue
                if (old in available && matches(old, item)) {
                    sources[slot] = old
                    available.remove(old)
                }
            }
            for ((slot, item) in incoming.toSortedMap()) {
                if (slot in sources) continue
                val source = available.firstOrNull { matches(it, item) } ?: continue
                sources[slot] = source
                available.remove(source)
            }
        }
        val replacements = incoming.mapValues { (slot, item) ->
            val source = sources[slot]
            val raw = if (preserveItemText || source == null) items[slot]!! else withCount(source.item, item.count)
            Entry(slot, raw, source?.wrapper ?: bySlot[slot]?.wrapper ?: "{}")
        }
        val result = original.mapNotNull { if (it.slot in items) replacements[it.slot] else it } +
            replacements.filterKeys { it !in bySlot }.toSortedMap().values
        val compacted = if (indexed) result else result.sortedBy { it.slot }.mapIndexed { index, entry -> entry.copy(slot = index) }
        if (compacted == original) return validated(text)
        return commit(text, compacted)
    }

    fun replace(text: String, slot: Int, item: String?): String {
        require(slot in 0..255) { "Slot must be 0–255" }
        val entries = entries(text).toMutableList()
        if (!indexed) require(slot <= entries.size) { "Select an existing entry or the append slot" }
        val old = entries.indexOfFirst { it.slot == slot }
        if (item == (if (old >= 0) entries[old].item else null)) return validated(text)
        if (indexed && item != null && old < 0) require(slot < (usableSlots(text) ?: 256)) {
            "Slot exceeds known gameplay capacity; existing overflow is retained"
        }
        if (item == null) {
            if (old >= 0) entries.removeAt(old)
        } else {
            checkedTag(item)
            val wrapper = if (old >= 0) entries[old].wrapper else "{}"
            val entry = Entry(slot, item, wrapper)
            if (old >= 0) entries[old] = entry else entries.add(entry)
        }
        return commit(text, if (indexed) entries else entries.mapIndexed { index, entry -> entry.copy(slot = index) })
    }

    fun move(text: String, from: Int, to: Int): String {
        require(from in 0..255 && to in 0..255) { "Slot must be 0–255" }
        if (from == to) return validated(text)
        val entries = entries(text).toMutableList()
        val source = entries.indexOfFirst { it.slot == from }
        require(source >= 0) { "Select a populated slot" }
        if (indexed) {
            val destination = entries.indexOfFirst { it.slot == to }
            require(to < (usableSlots(text) ?: 256) || destination >= 0) {
                "Destination exceeds known gameplay capacity; move overflow into a usable slot"
            }
            entries[source] = entries[source].copy(slot = to)
            if (destination >= 0) entries[destination] = entries[destination].copy(slot = from)
        } else {
            require(to in entries.indices) { "Reorder within populated entries" }
            entries.add(to, entries.removeAt(source))
        }
        return commit(text, if (indexed) entries else entries.mapIndexed { index, entry -> entry.copy(slot = index) })
    }

    fun withCount(item: String, count: Int): String {
        require(count in 1..99) { "Count must be 1–99 and fit the native stack limit" }
        val tag = checkedTag(item)
        if (preview(item).count == count) return item
        tag.putInt("count", count)
        return tag.toString().also { preview(it) }
    }

    private fun validateContents(entries: List<Entry>) {
        val stacks = entries.map { preview(it.item) }
        if (componentId == "minecraft:bundle_contents") {
            require(stacks.all { it.item.canFitInsideContainerItems() }) { "This item cannot fit inside a bundle" }
            require(BundleContents(stacks.map { net.minecraft.world.item.ItemStackTemplate.fromNonEmptyStack(it) }).weight().getOrThrow().compareTo(Fraction.ONE) <= 0) { "Bundle exceeds native weight capacity" }
        }
    }

    private fun commit(text: String, entries: List<Entry>): String {
        require(entries.size <= 256) { "At most 256 entries may be edited" }
        require(entries.sumOf { it.item.length + it.wrapper.length } <= 64 * 1024) { "Contents exceed editor size budget" }
        val list = ListTag()
        for (entry in entries) {
            val item = TagParser.parseCompoundFully(entry.item)
            if (indexed) {
                // The SNBT parser can return the same mutable tag for every empty compound.
                val wrapper = if (entry.wrapper == "{}") CompoundTag() else TagParser.parseCompoundFully(entry.wrapper)
                if ((wrapper.get("slot") as? NumericTag)?.intValue() != entry.slot) wrapper.putInt("slot", entry.slot)
                wrapper.put("item", item)
                list.add(wrapper)
            } else list.add(item)
        }
        val contents = list.toString()
        checkedTag("{contents:$contents}")
        ItemNbtInputGuard.validate(text)
        val root = TagParser.parseCompoundFully(text)
        val components = (root.get("components") as? CompoundTag)?.copy() ?: CompoundTag()
        for (key in listOf(componentId, componentId.removePrefix("minecraft:"))) {
            components.remove(key)
            components.remove("!$key")
        }
        components.put(componentId, list)
        root.put("components", components)
        checkedTag(root.toString())
        checkedTag(text)
        validateContents(entries)
        return patch(text, contents).also { checkedTag(it); decode(it) }
    }
}
