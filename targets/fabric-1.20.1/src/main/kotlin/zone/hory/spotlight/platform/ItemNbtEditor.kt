package zone.hory.spotlight.platform

import net.minecraft.client.Minecraft
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.nbt.*
import net.minecraft.network.chat.Component
import net.minecraft.resources.ResourceLocation
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.GameType
import zone.hory.spotlight.core.ItemNbtSchema
import zone.hory.spotlight.core.NbtCandidate
import zone.hory.spotlight.core.NbtCompletion

import zone.hory.spotlight.core.NbtShape
import zone.hory.spotlight.core.StyledText

object ItemNbtEditor {
    fun capture(): Session = Session(Minecraft.getInstance())

    class Session internal constructor(
        private val client: Minecraft,
        private val afterDraftValidation: () -> Unit = {},
    ) {
        init { check(client.isSameThread) { "Item editing requires the client thread" } }
        private val player = requireNotNull(client.player) { "Join a world first" }
        private val level = requireNotNull(client.level) { "Join a world first" }
        private val connection = requireNotNull(client.connection) { "Server connection unavailable" }
        private val gameMode = requireNotNull(client.gameMode) { "Game mode unavailable" }
        private val capturedMode = gameMode.playerMode
        private val inventory = player.inventory
        private val slot = inventory.selected.also { check(it in 0..8) { "Select a hotbar slot" } }
        private val snapshot = player.mainHandItem.copy().also { require(!it.isEmpty) { "Hold an item in your main hand" } }
        private val originalTag = snapshot.save(CompoundTag())
        val originalText: String = originalTag.toString()
        val original: ItemStack get() { checkContext(); return snapshot.copy() }
        private val draft = ItemComponentDraft(::validate)
        private val tagShapes by lazy {
            fun quoted(values: Iterable<ResourceLocation>) = values.map { StringTag.valueOf(it.toString()).toString() }
            ItemNbtSchema.tags(quoted(BuiltInRegistries.ITEM.keySet()), quoted(BuiltInRegistries.ENTITY_TYPE.keySet()),
                quoted(BuiltInRegistries.BLOCK.keySet()), quoted(BuiltInRegistries.ENCHANTMENT.keySet()),
                BuiltInRegistries.MOB_EFFECT.map { net.minecraft.world.effect.MobEffect.getId(it).toString() + "b" }) +
                ("Potion" to NbtShape("string", choices = quoted(BuiltInRegistries.POTION.keySet())))
        }
        val tagKeys: List<String> get() { checkContext(); return tagShapes.keys.sorted() }
        private val completionShape by lazy {
            ItemNbtSchema.merge(shape(originalTag), NbtShape("compound", keys = mapOf(
                "id" to NbtShape("string", choices = BuiltInRegistries.ITEM.keySet().map { StringTag.valueOf(it.toString()).toString() }),
                "Count" to NbtShape("byte"), "tag" to NbtShape("compound", keys = tagShapes))))
        }

        private fun checkContext() {
            check(client.isSameThread) { "Item editing requires the client thread" }
            check(client.player === player && client.level === level && client.connection === connection &&
                client.gameMode === gameMode && connection.connection.isConnected && gameMode.playerMode == capturedMode) {
                "World, connection or game mode changed; reopen the editor"
            }
        }

        fun validate(text: String): ItemStack { checkContext(); return decode(text).also {
            require(it.isItemEnabled(level.enabledFeatures())) { "Item is not enabled for this server" }
        } }

        fun apply(text: String) {
            fun preflight() {
                checkContext()
                check(gameMode.playerMode == GameType.CREATIVE && player.abilities.instabuild) { "Creative mode required" }
                check(player.containerMenu === player.inventoryMenu) { "Close the open container first" }
                check(player.containerMenu.carried.isEmpty) { "Empty the carried stack first" }
                check(inventory.selected == slot && ItemStack.matches(inventory.getItem(slot), snapshot) &&
                    inventory.getItem(slot).save(CompoundTag()) == originalTag) { "Held item changed; reopen the editor" }
            }
            preflight()
            val changed = validate(text)
            afterDraftValidation()
            preflight()
            ClientItemStorage.archiveEditedItems(snapshot, changed)
            preflight()
            gameMode.handleCreativeModeItemAdd(changed, slot + 36)
            inventory.setItem(slot, changed)
            inventory.setChanged()
        }

        fun copyDraftToInventory(text: String, destination: Int) {
            fun preflight() {
                checkContext()
                require(destination in 0..35) { "Inventory slot out of range" }
                check(gameMode.playerMode == GameType.CREATIVE && player.abilities.instabuild) { "Creative mode required" }
                check(player.containerMenu === player.inventoryMenu && player.containerMenu.carried.isEmpty) { "Close the container and clear the carried stack first" }
                check(inventory.selected == slot && ItemStack.matches(inventory.getItem(slot), snapshot)) { "Held item changed; reopen the editor" }
                check(inventory.getItem(destination).isEmpty) { "Occupied inventory slot; overwrite blocked" }
            }
            preflight()
            val copied = validate(text)
            afterDraftValidation()
            preflight()
            ClientItemStorage.archiveEditedItems(copied)
            preflight()
            ClientItemStorage.giveToEmptySlot(TagParser.parseTag(text), destination)
        }

        fun inventoryDraft(slot: Int): Pair<String, ItemStack> {
            checkContext()
            require(slot in 0..35) { "Inventory slot out of range" }
            val stack = player.inventory.getItem(slot).copy()
            require(!stack.isEmpty) { "Inventory slot is empty" }
            val text = stack.save(CompoundTag()).toString()
            validate(text)
            return text to stack
        }

        fun formattedValueText(value: String): String {
            checkContext()
            ItemNbtInputGuard.validate(value)
            val tag = TagParser.parseTag("{value:" + value + "}").get("value")
            require(tag is StringTag) { "Legacy formatted text must be a JSON string" }
            return requireNotNull(net.minecraft.network.chat.Component.Serializer.fromJson(tag.asString)) { "Invalid formatted text" }.string
        }

        fun formattedValue(formatted: zone.hory.spotlight.core.StyledText): String {
            checkContext()
            val component = CreativeText.component(formatted)
            CreativeText.validateTextSize(listOf(component))
            return StringTag.valueOf(net.minecraft.network.chat.Component.Serializer.toJson(component)).toString()
        }

        fun textDraft(text: String, key: String): String {
            val display = validate(text).getTagElement("display") ?: return ""
            return when (key) {
                "Name" -> if (display.contains("Name", Tag.TAG_STRING.toInt()))
                    requireNotNull(Component.Serializer.fromJson(display.getString("Name"))) { "Invalid display.Name JSON" }.string else ""
                "Lore" -> display.getList("Lore", Tag.TAG_STRING.toInt()).map {
                    requireNotNull(Component.Serializer.fromJson((it as StringTag).asString)) { "Invalid display.Lore JSON" }.string
                }.joinToString("\n")
                else -> error("Not a legacy text tag")
            }
        }

        fun withText(text: String, key: String, formatted: StyledText): String {
            val stack = validate(text)
            when (key) {
                "Name" -> CreativeText.setName(stack, CreativeText.component(formatted))
                "Lore" -> CreativeText.setLore(stack, CreativeText.loreLines(formatted))
                else -> error("Not a legacy text tag")
            }
            // Preserve unrelated root data (including Forge capabilities) in the draft.
            val root = TagParser.parseTag(text)
            val tag = root.getCompound("tag")
            val display = requireNotNull(stack.getTagElement("display"))
            if (tag.get("display") == display) return text
            tag.put("display", display.copy())
            root.put("tag", tag)
            return root.toString().also { validate(it) }
        }

        fun componentIds(): List<String> { checkContext(); return draft.componentIds() }
        fun componentEditable(id: String): Boolean { checkContext(); return draft.componentEditable(id) }
        fun componentValue(text: String, id: String): String? = draft.componentValue(text, id)
        fun withComponent(text: String, id: String, value: String?): String = draft.withComponent(text, id, value)
        fun withoutComponent(text: String, id: String): String = draft.withoutComponent(text, id)
        fun supportsItemModel(): Boolean { checkContext(); return draft.supportsItemModel() }
        fun supportsConsumable(): Boolean { checkContext(); return draft.supportsConsumable() }
        fun itemModel(text: String): String? = draft.itemModel(text)
        fun consumableFields(text: String): Map<String, String> = draft.consumableFields(text)
        fun withItemModel(text: String, model: String?): String = draft.withItemModel(text, model)
        fun withConsumable(text: String, fields: Map<String, String>): String = draft.withConsumable(text, fields)

        fun tagHint(key: String, value: String, cursor: Int): String {
            checkContext()
            val shape = tagShapes[key]
            return NbtCompletion.typeHint(shape?.let { NbtCompletion.expectedType(value, it, cursor) ?: it.type })
        }
        fun componentFormShape(id: String): NbtShape? {
            checkContext()
            return tagShapes[id]
        }

        fun hint(text: String, cursor: Int): String { checkContext(); return NbtCompletion.typeHint(NbtCompletion.expectedType(text, completionShape, cursor)) }
        fun tagCandidates(key: String, value: String, cursor: Int): List<NbtCandidate> {
            checkContext()
            return tagShapes[key]?.let { NbtCompletion.complete(value, 0, it, cursor, maxCandidates = 4096, structures = true) } ?: emptyList()
        }
        fun candidates(text: String, cursor: Int): List<NbtCandidate> {
            checkContext()
            return NbtCompletion.complete(text, 0, completionShape, cursor, maxCandidates = 4096, structures = true)
        }
    }

    // Legacy tags are not a component registry; keep raw NBT editing separate.
    internal class ItemComponentDraft(private val validate: (String) -> ItemStack) {
        fun componentIds(): List<String> = emptyList()
        fun componentEditable(id: String): Boolean = false
        fun componentValue(text: String, id: String): String? { validate(text); unsupportedComponent(id) }
        fun withComponent(text: String, id: String, value: String?): String { validate(text); unsupportedComponent(id) }
        fun withoutComponent(text: String, id: String): String { validate(text); unsupportedComponent(id) }
        private fun unsupportedComponent(id: String): Nothing =
            error("Data component '$id' is unavailable in Minecraft 1.20.1; use legacy Count/tag NBT editing")

        fun supportsItemModel(): Boolean = false
        fun supportsConsumable(): Boolean = false
        fun itemModel(text: String): String? { validate(text); return null }
        fun consumableFields(text: String): Map<String, String> { validate(text); return emptyMap() }
        fun withItemModel(text: String, model: String?): String {
            validate(text)
            error("Item models require Minecraft 1.21.4 or newer; legacy CustomModelData is not item_model")
        }
        fun withConsumable(text: String, fields: Map<String, String>): String {
            validate(text)
            error("Custom consumables are not supported by vanilla Minecraft 1.20.1; food behavior belongs to the item type")
        }
    }

    internal fun decode(text: String): ItemStack {
        ItemNbtInputGuard.validate(text)
        val tag = TagParser.parseTag(text)
        ItemNbtInputGuard.validateTag(tag)
        require(!tag.contains("components") && !tag.contains("count")) { "1.20.1 uses legacy id, Count and tag; no data components" }
        require(tag.contains("id", Tag.TAG_STRING.toInt())) { "Full stack requires string id" }
        val id = requireNotNull(ResourceLocation.tryParse(tag.getString("id"))) { "Invalid item ID" }
        require(BuiltInRegistries.ITEM.containsKey(id)) { "Unknown item ID: $id" }
        require(tag.contains("Count", Tag.TAG_BYTE.toInt())) { "Full stack requires byte Count, e.g. 1b" }
        require(!tag.contains("tag") || tag.contains("tag", Tag.TAG_COMPOUND.toInt())) { "Legacy tag must be a compound" }
        validateNestedStacks(tag)
        val stack = ItemStack.of(tag)
        require(!stack.isEmpty && stack.count in 1..stack.maxStackSize) { "Empty stack or invalid item count" }
        val encoded = stack.save(CompoundTag())
        ItemNbtInputGuard.validateTag(encoded)
        ItemNbtInputGuard.validate(encoded.toString())
        return stack
    }

    // Follow only vanilla stack-bearing paths. Modded/unknown payloads stay opaque.
    private fun validateNestedStacks(root: CompoundTag) {
        fun contents(holder: CompoundTag, key: String, indexed: Boolean, visit: (CompoundTag) -> Unit) {
            val value = holder.get(key) ?: return
            require(value is ListTag && (value.isEmpty() || value.elementType.toInt() == Tag.TAG_COMPOUND.toInt())) {
                "Legacy $key must be a list of item compounds"
            }
            val slots = mutableSetOf<Int>()
            value.forEach { entry ->
                val stack = entry as CompoundTag
                if (indexed) {
                    require(stack.get("Slot") is ByteTag) { "Legacy Slot must be a byte" }
                    require(slots.add(stack.getByte("Slot").toInt() and 255)) { "Duplicate legacy Slot" }
                }
                visit(stack)
            }
        }
        fun visit(stack: CompoundTag) {
            require(stack.get("id") is StringTag) { "Nested stack requires string id" }
            val id = requireNotNull(ResourceLocation.tryParse(stack.getString("id"))) { "Invalid nested item ID" }
            require(BuiltInRegistries.ITEM.containsKey(id)) { "Unknown nested item ID: $id" }
            require(stack.get("Count") is ByteTag && stack.getByte("Count") > 0) { "Nested Count must be a positive byte" }
            require(!stack.contains("tag") || stack.get("tag") is CompoundTag) { "Nested legacy tag must be a compound" }
            val tag = stack.getCompound("tag")
            if (id.namespace != "minecraft") return
            when (id.path) {
                "bundle" -> contents(tag, "Items", false, ::visit)
                "crossbow" -> contents(tag, "ChargedProjectiles", false, ::visit)
                "chest", "trapped_chest", "barrel", "hopper", "dispenser", "dropper", "furnace",
                "blast_furnace", "smoker", "brewing_stand", "chiseled_bookshelf", "campfire", "soul_campfire",
                "shulker_box", "white_shulker_box", "orange_shulker_box", "magenta_shulker_box",
                "light_blue_shulker_box", "yellow_shulker_box", "lime_shulker_box", "pink_shulker_box",
                "gray_shulker_box", "light_gray_shulker_box", "cyan_shulker_box", "purple_shulker_box",
                "blue_shulker_box", "brown_shulker_box", "green_shulker_box", "red_shulker_box", "black_shulker_box" -> {
                    // An explicit modded block entity may use a different Items schema.
                    val blockEntity = tag.get("BlockEntityTag") as? CompoundTag ?: return
                    if (blockEntity.contains("id")) {
                        val blockId = ResourceLocation.tryParse(blockEntity.getString("id")) ?: return
                        if (blockId.namespace != "minecraft") return
                    }
                    contents(blockEntity, "Items", true, ::visit)
                }
            }
        }
        visit(root)
    }

    private fun shape(tag: Tag): NbtShape {
        var budget = 1024
        fun visit(value: Tag, depth: Int): NbtShape {
            val type = when (value) {
                is CompoundTag -> "compound"
                is ListTag -> "list"
                is ByteArrayTag -> "byte_array"
                is IntArrayTag -> "int_array"
                is LongArrayTag -> "long_array"
                else -> value.javaClass.simpleName.removeSuffix("Tag").lowercase()
            }
            if (depth >= NbtCompletion.MAX_DEPTH || --budget < 0) return NbtShape(type)
            return NbtShape(type,
                keys = if (value is CompoundTag) value.allKeys.asSequence().takeWhile { budget > 0 }
                    .associateWith { visit(value.get(it)!!, depth + 1) } else emptyMap(),
                element = if (value is ListTag && !value.isEmpty()) visit(value[0], depth + 1) else null)
        }
        return visit(tag, 0)
    }
}

internal object ItemNbtInputGuard {
    fun validate(text: String) {
        require(text.length <= 32 * 1024 && text.toByteArray(Charsets.UTF_8).size <= 32 * 1024) {
            "Item SNBT exceeds 32 KiB UTF-8"
        }
        val closers = CharArray(NbtCompletion.MAX_DEPTH)
        var depth = 0
        var quote: Char? = null
        var escaped = false
        for (c in text) {
            if (quote != null) {
                if (escaped) escaped = false else if (c == '\\') escaped = true else if (c == quote) quote = null
                continue
            }
            when (c) {
                '\'', '"' -> quote = c
                '{', '[' -> {
                    require(depth < closers.size) { "Item SNBT exceeds ${closers.size} nesting levels" }
                    closers[depth++] = if (c == '{') '}' else ']'
                }
                '}', ']' -> {
                    require(depth > 0 && closers[depth - 1] == c) { "Unbalanced item SNBT" }
                    depth--
                }
            }
        }
        require(depth == 0 && quote == null) { "Unterminated item SNBT" }
    }

    fun validateTag(tag: Tag) {
        var entries = 0
        fun arrayEntries(size: Int, depth: Int) {
            entries += size
            require(entries <= 8192 && (size == 0 || depth < NbtCompletion.MAX_DEPTH)) { "Item NBT exceeds structural limits" }
        }
        fun visit(value: Tag, depth: Int) {
            require(depth <= NbtCompletion.MAX_DEPTH && ++entries <= 8192) { "Item NBT exceeds structural limits" }
            when (value) {
                is NumericTag -> require(value.asDouble.isFinite()) { "Item numbers must be finite" }
                is CompoundTag -> value.allKeys.forEach { visit(requireNotNull(value.get(it)), depth + 1) }
                is ListTag -> value.forEach { visit(it, depth + 1) }
                is ByteArrayTag -> arrayEntries(value.size, depth)
                is IntArrayTag -> arrayEntries(value.size, depth)
                is LongArrayTag -> arrayEntries(value.size, depth)
            }
        }
        visit(tag, 0)
    }
}
