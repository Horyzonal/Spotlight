package zone.hory.spotlight.platform

import net.minecraft.client.Minecraft
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.nbt.*
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.GameType
import zone.hory.spotlight.core.NbtCandidate
import zone.hory.spotlight.core.NbtCompletion
import zone.hory.spotlight.core.NbtShape

object ItemNbtEditor {
    fun capture(): Session = Session(Minecraft.getInstance())

    class Session internal constructor(private val client: Minecraft) {
        init { check(client.isSameThread) { "Item editing requires the client thread" } }

        private val player = requireNotNull(client.player) { "Join a world first" }
        private val level = requireNotNull(client.level) { "Join a world first" }
        private val connection = requireNotNull(client.connection) { "Server connection unavailable" }
        private val gameMode = requireNotNull(client.gameMode) { "Game mode unavailable" }
        private val capturedMode = gameMode.playerMode
        private val inventory = player.inventory
        private val slot = inventory.selectedSlot.also { check(it in 0..8) { "Select a hotbar slot" } }
        private val snapshot = player.mainHandItem.copy().also {
            require(!it.isEmpty) { "Hold an item in your main hand" }
        }
        private val ops = level.registryAccess().createSerializationContext(NbtOps.INSTANCE)
        private val originalTag = ItemStack.CODEC.encodeStart(ops, snapshot).getOrThrow()
        val originalText: String = originalTag.toString()
        val original: ItemStack get() = snapshot.copy()

        private val componentShapes by lazy {
            val access = level.registryAccess()
            val schemas = zone.hory.spotlight.core.ItemNbtSchema.components(
                BuiltInRegistries.ITEM.keySet().map { it.toString() },
                BuiltInRegistries.ENTITY_TYPE.keySet().map { it.toString() },
                BuiltInRegistries.BLOCK.keySet().map { it.toString() },
                access.lookupOrThrow(net.minecraft.core.registries.Registries.ENCHANTMENT).listElements().toList().map { it.key().identifier().toString() },
                BuiltInRegistries.MOB_EFFECT.keySet().map { it.toString() })
            val keys = schemas.toMutableMap()
            fun enumStrings(values: Array<out net.minecraft.util.StringRepresentable>) = NbtShape("string",
                choices = values.map { StringTag.valueOf(it.serializedName).toString() })
            val swing = animationShape()
            keys["minecraft:attack_animation"] = swing
            keys["minecraft:interact_animation"] = swing
            keys["minecraft:consumable"] = zone.hory.spotlight.core.ItemNbtSchema.merge(
                NbtShape("compound", keys = mapOf("animation" to enumStrings(net.minecraft.world.item.ItemUseAnimation.values()))),
                keys.getValue("minecraft:consumable"))
            for (entry in BuiltInRegistries.DATA_COMPONENT_TYPE.entrySet()) {
                if (entry.value.codec() != null) keys.putIfAbsent(entry.key.identifier().toString(), NbtShape("tag"))
            }
            // Codec-derived defaults include modded components without guessing their representation.
            for (item in BuiltInRegistries.ITEM) {
                val stack = runCatching { item.defaultInstance }.getOrNull() ?: continue
                for (component in stack.components) {
                    val id = BuiltInRegistries.DATA_COMPONENT_TYPE.getKey(component.type()).toString()
                    val observed = runCatching { NbtSuggestions.componentShape(component, access) }.getOrNull() ?: continue
                    keys[id] = keys[id]?.let { zone.hory.spotlight.core.ItemNbtSchema.merge(observed, it) } ?: observed
                }
            }
            keys
        }

        private val completionShape by lazy {
            val root = shape(originalTag)
            val components = root.keys["components"] ?: NbtShape("compound")
            val keys = componentShapes.toMutableMap()
                        for ((id, observed) in components.keys) keys[id] = keys[id]?.let { zone.hory.spotlight.core.ItemNbtSchema.merge(observed, it) } ?: observed
            for (component in snapshot.components) {
                NbtSuggestions.componentShape(component, level.registryAccess())?.let {
                    val id = BuiltInRegistries.DATA_COMPONENT_TYPE.getKey(component.type()).toString()
                                        keys[id] = keys[id]?.let { known -> zone.hory.spotlight.core.ItemNbtSchema.merge(it, known) } ?: it
                }
            }
            for (entry in BuiltInRegistries.DATA_COMPONENT_TYPE.entrySet()) {
                if (entry.value.codec() != null) keys.putIfAbsent(entry.key.identifier().toString(), NbtShape("tag"))
            }
            root.copy(keys = root.keys + mapOf(
                            "id" to NbtShape("string", choices = BuiltInRegistries.ITEM.keySet().map { StringTag.valueOf(it.toString()).toString() }),
                            "count" to NbtShape("int"), "components" to components.copy(keys = keys)))
        }

        private fun checkContext() {
            check(client.isSameThread) { "Item editing requires the client thread" }
            check(client.player === player && client.level === level && client.connection === connection &&
                client.gameMode === gameMode && connection.connection.isConnected && gameMode.playerMode == capturedMode) {
                "World, connection or game mode changed; reopen the editor"
            }
        }

        fun validate(text: String): ItemStack {
            checkContext()
            ItemNbtInputGuard.validate(text)
            val tag = TagParser.parseCompoundFully(text)
            val stack = ItemStack.CODEC.parse(ops, tag).getOrThrow()
            require(!stack.isEmpty) { "Empty stacks cannot be applied" }
            ItemStack.validateStrict(stack).getOrThrow()
            require(stack.count in 1..stack.maxStackSize && stack.isItemEnabled(level.enabledFeatures())) {
                "Item count or enabled features are not valid for this server"
            }
            return stack
        }

        fun apply(text: String) {
            fun preflight() {
                checkContext()
                check(gameMode.playerMode == GameType.CREATIVE && player.abilities.instabuild) { "Creative mode required" }
                check(player.containerMenu === player.inventoryMenu) { "Close the open container first" }
                check(inventory.selectedSlot == slot && ItemStack.matches(inventory.getItem(slot), snapshot)) {
                    "Held item changed; reopen the editor"
                }
            }
            preflight()
            val changed = validate(text)
            preflight()
            gameMode.handleCreativeModeItemAdd(changed, slot + 36)
            inventory.setItem(slot, changed)
            inventory.setChanged()
        }

        fun textDraft(text: String, id: String): String {
            val stack = validate(text)
            return when (id) {
                "minecraft:custom_name" -> stack.get(net.minecraft.core.component.DataComponents.CUSTOM_NAME)?.string.orEmpty()
                "minecraft:item_name" -> stack.get(net.minecraft.core.component.DataComponents.ITEM_NAME)?.string.orEmpty()
                "minecraft:lore" -> stack.get(net.minecraft.core.component.DataComponents.LORE)?.lines()?.joinToString("\n") { it.string }.orEmpty()
                else -> error("Not a text component")
            }
        }

        fun withText(text: String, id: String, formatted: zone.hory.spotlight.core.StyledText): String {
            val stack = validate(text)
            val lines = if (id == "minecraft:lore") CreativeText.loreLines(formatted) else listOf(CreativeText.component(formatted))
            CreativeText.validateTextSize(lines, level.registryAccess())
            when (id) {
                "minecraft:custom_name" -> stack.set(net.minecraft.core.component.DataComponents.CUSTOM_NAME, lines.single())
                "minecraft:item_name" -> stack.set(net.minecraft.core.component.DataComponents.ITEM_NAME, lines.single())
                "minecraft:lore" -> stack.set(net.minecraft.core.component.DataComponents.LORE, net.minecraft.world.item.component.ItemLore(lines))
                else -> error("Not a text component")
            }
            return ItemStack.CODEC.encodeStart(ops, stack).getOrThrow().toString().also { validate(it) }
        }

        fun componentHint(id: String, value: String, cursor: Int): String {
            checkContext()
            val shape = componentShapes[id]
            return NbtCompletion.typeHint(shape?.let { NbtCompletion.expectedType(value, it, cursor) ?: it.type })
        }

        fun hint(text: String, cursor: Int): String {
            checkContext()
            return NbtCompletion.typeHint(NbtCompletion.expectedType(text, completionShape, cursor))
        }

        fun componentCandidates(id: String, value: String, cursor: Int): List<NbtCandidate> {
            checkContext()
            val component = componentShapes[id] ?: return emptyList()
            return NbtCompletion.complete(value, 0, component, cursor, maxCandidates = 4096, structures = true)
        }

        fun candidates(text: String, cursor: Int): List<NbtCandidate> {
            checkContext()
            return NbtCompletion.complete(text, 0, completionShape, cursor, maxCandidates = 4096, structures = true)
        }
    }

    internal fun animationShape(): NbtShape = NbtShape("compound", keys = mapOf(
        "type" to NbtShape("string", choices = net.minecraft.world.item.SwingAnimationType.values().map {
            StringTag.valueOf(it.serializedName).toString()
        }), "duration" to NbtShape("int")))

    private fun shape(tag: Tag): NbtShape {
        var budget = 1024
        fun visit(value: Tag, depth: Int): NbtShape {
            val type = when (value) {
                is CompoundTag -> "compound"
                is ListTag -> "list"
                is ByteArrayTag -> "byte array"
                is IntArrayTag -> "int array"
                is LongArrayTag -> "long array"
                else -> value.javaClass.simpleName.removeSuffix("Tag").lowercase()
            }
            if (depth >= NbtCompletion.MAX_DEPTH || --budget < 0) return NbtShape(type)
            return NbtShape(type,
                keys = if (value is CompoundTag) value.entrySet().asSequence().takeWhile { budget > 0 }
                    .associate { it.key to visit(it.value, depth + 1) } else emptyMap(),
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
                // Native SNBT also accepts function syntax; bound its parentheses before parsing.
                '{', '[', '(' -> {
                    require(depth < closers.size) { "Item SNBT exceeds ${closers.size} nesting levels" }
                    closers[depth++] = when (c) { '{' -> '}'; '[' -> ']'; else -> ')' }
                }
                '}', ']', ')' -> {
                    require(depth > 0 && closers[depth - 1] == c) { "Unbalanced item SNBT" }
                    depth--
                }
            }
        }
        require(depth == 0 && quote == null) { "Unterminated item SNBT" }
    }

    // Runnable source check; intentionally not invoked during normal client use.
    @JvmStatic
    fun main(args: Array<String>) {
        validate("{id:\"minecraft:stone\",components:{\"minecraft:custom_data\":{text:\"[{(\\\"\"}}}")
        validate("[".repeat(32) + "]".repeat(32))
        validate(" ".repeat(32 * 1024))
        for (bad in listOf("[".repeat(33) + "]".repeat(33), "(".repeat(33) + ")".repeat(33),
            "{]", "{", "\"unterminated", "é".repeat(16 * 1024 + 1), " ".repeat(32 * 1024 + 1))) {
            check(runCatching { validate(bad) }.isFailure) { "Guard accepted invalid input" }
        }
    }
}
