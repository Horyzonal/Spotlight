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
        private val snapshot = player.mainHandItem.copy().also {
            require(!it.isEmpty) { "Hold an item in your main hand" }
        }
        private val ops = level.registryAccess().createSerializationContext(NbtOps.INSTANCE)
        private val originalTag = ItemStack.CODEC.encodeStart(ops, snapshot).getOrThrow()
        private val drafts = ItemComponentDraft(ops, ::validate)
        val originalText: String = originalTag.toString()
        val original: ItemStack get() = snapshot.copy()

        private val componentShapes by lazy {
            val access = level.registryAccess() as net.minecraft.core.HolderLookup.Provider
            val schemas = zone.hory.spotlight.core.ItemNbtSchema.components(
                BuiltInRegistries.ITEM.keySet().map { it.toString() },
                BuiltInRegistries.ENTITY_TYPE.keySet().map { it.toString() },
                BuiltInRegistries.BLOCK.keySet().map { it.toString() },
                access.lookupOrThrow(net.minecraft.core.registries.Registries.ENCHANTMENT).listElements().toList().map { it.key().location().toString() },
                BuiltInRegistries.MOB_EFFECT.keySet().map { it.toString() })
            val keys = schemas.toMutableMap()
            fun enumStrings(values: Array<out net.minecraft.util.StringRepresentable>) = NbtShape("string",
                choices = values.map { StringTag.valueOf(it.serializedName).toString() })
            keys["minecraft:consumable"] = zone.hory.spotlight.core.ItemNbtSchema.merge(
                NbtShape("compound", keys = mapOf("animation" to enumStrings(net.minecraft.world.item.ItemUseAnimation.values()))),
                keys.getValue("minecraft:consumable"))
            for (entry in BuiltInRegistries.DATA_COMPONENT_TYPE.entrySet()) {
                if (entry.value.codec() != null) keys.putIfAbsent(entry.key.location().toString(), NbtShape("tag"))
            }
            // 1.21.4 stores text as JSON strings and wraps tooltip-bearing components.
            keys["minecraft:custom_name"] = NbtShape("string")
            keys["minecraft:item_name"] = NbtShape("string")
            keys["minecraft:lore"] = NbtShape("list", element = NbtShape("string"))
            val tooltip = NbtShape("boolean", choices = listOf("false", "true", "0b", "1b"))
            for (id in listOf("minecraft:enchantments", "minecraft:stored_enchantments"))
                keys[id] = NbtShape("compound", keys = mapOf("levels" to keys.getValue(id), "show_in_tooltip" to tooltip))
            keys["minecraft:attribute_modifiers"] = NbtShape("compound", keys = mapOf(
                "modifiers" to keys.getValue("minecraft:attribute_modifiers"), "show_in_tooltip" to tooltip))
            keys["minecraft:dyed_color"] = NbtShape("compound", keys = mapOf("rgb" to NbtShape("int"), "show_in_tooltip" to tooltip))
            for (id in listOf("minecraft:unbreakable", "minecraft:can_break", "minecraft:can_place_on"))
                keys[id] = keys.getValue(id).copy(keys = keys.getValue(id).keys + ("show_in_tooltip" to tooltip))
            // Codec-derived defaults include modded components without guessing their representation.
            for (item in BuiltInRegistries.ITEM) {
                val stack = runCatching { item.defaultInstance }.getOrNull() ?: continue
                for (component in stack.components) {
                    val id = BuiltInRegistries.DATA_COMPONENT_TYPE.getKey(component.type()).toString()
                    val observed = runCatching { NbtSuggestions.componentShape(component, access) }.getOrNull() ?: continue
                    keys[id] = keys[id]?.let { zone.hory.spotlight.core.ItemNbtSchema.merge(observed, it) } ?: observed
                }
            }
            keys.filterKeys { id -> BuiltInRegistries.DATA_COMPONENT_TYPE.keySet().any { it.toString() == id } }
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
                if (entry.value.codec() != null) keys.putIfAbsent(entry.key.location().toString(), NbtShape("tag"))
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
            val tag = TagParser.parseTag(text)
            ItemNbtInputGuard.validateTag(tag, stack = true)
            val stack = ItemStack.CODEC.parse(ops, tag).getOrThrow()
            require(!stack.isEmpty) { "Empty stacks cannot be applied" }
            ItemStack.STRICT_CODEC.encodeStart(ops, stack).getOrThrow()
            require(stack.count in 1..stack.maxStackSize && stack.isItemEnabled(level.enabledFeatures())) {
                "Item count or enabled features are not valid for this server"
            }
            ItemNbtInputGuard.validate(ItemStack.CODEC.encodeStart(ops, stack).getOrThrow().toString())
            return stack
        }

        fun apply(text: String) {
            fun preflight() {
                checkContext()
                check(gameMode.playerMode == GameType.CREATIVE && player.abilities.instabuild) { "Creative mode required" }
                check(player.containerMenu === player.inventoryMenu) { "Close the open container first" }
                check(player.containerMenu.carried.isEmpty) { "Clear the carried stack first" }
                check(inventory.selected == slot && ItemStack.matches(inventory.getItem(slot), snapshot)) {
                    "Held item changed; reopen the editor"
                }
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
            val text = ItemStack.CODEC.encodeStart(ops, stack).getOrThrow().toString()
            validate(text)
            return text to stack
        }

        fun formattedValueText(value: String): String {
            checkContext()
            ItemNbtInputGuard.validate(value)
            val tag = requireNotNull(TagParser.parseTag("{value:" + value + "}").get("value")) { "Missing formatted text" }
            return net.minecraft.core.component.DataComponents.CUSTOM_NAME.codecOrThrow().parse(ops, tag).getOrThrow().string
        }

        fun formattedValue(formatted: zone.hory.spotlight.core.StyledText): String {
            checkContext()
            val component = CreativeText.component(formatted)
            CreativeText.validateTextSize(listOf(component), level.registryAccess())
            return net.minecraft.core.component.DataComponents.CUSTOM_NAME.codecOrThrow().encodeStart(ops, component).getOrThrow().toString()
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
            validate(text)
            val lines = if (id == "minecraft:lore") CreativeText.loreLines(formatted) else listOf(CreativeText.component(formatted))
            CreativeText.validateTextSize(lines, level.registryAccess())
            val value = when (id) {
                "minecraft:custom_name", "minecraft:item_name" -> net.minecraft.core.component.DataComponents.CUSTOM_NAME.codecOrThrow()
                    .encodeStart(ops, lines.single()).getOrThrow()
                "minecraft:lore" -> net.minecraft.core.component.DataComponents.LORE.codecOrThrow()
                    .encodeStart(ops, net.minecraft.world.item.component.ItemLore(lines)).getOrThrow()
                else -> error("Not a text component")
            }
            return withComponent(text, id, value.toString())
        }

        fun supportsItemModel(): Boolean = true
        fun supportsConsumable(): Boolean = true

        fun componentIds(): List<String> { checkContext(); return drafts.componentIds() }
        fun componentEditable(id: String): Boolean { checkContext(); return drafts.componentEditable(id) }
        fun componentValue(text: String, id: String): String? = drafts.componentValue(text, id)
        fun withComponent(text: String, id: String, value: String?): String = drafts.withComponent(text, id, value)
        fun withoutComponent(text: String, id: String): String = drafts.withoutComponent(text, id)
        fun itemModel(text: String): String? = drafts.itemModel(text)
        fun withItemModel(text: String, model: String?): String = drafts.withItemModel(text, model)
        fun consumableFields(text: String): Map<String, String> = drafts.consumableFields(text)
        fun withConsumable(text: String, fields: Map<String, String>): String = drafts.withConsumable(text, fields)

        fun toggleFlag(text: String, flag: String): Pair<String, Boolean> {
            checkContext()
            return when (flag) {
                "gliding" -> {
                    val enabled = componentValue(text, "minecraft:glider") == null
                    (if (enabled) withComponent(text, "minecraft:glider", "{}") else withoutComponent(text, "minecraft:glider")) to enabled
                }
                "tooltip" -> {
                    if ("minecraft:tooltip_display" in componentIds()) {
                        val (next, hidden) = toggleBooleanField(text, "minecraft:tooltip_display", "hide_tooltip", false, allowAbsent = true)
                        next to !hidden
                    } else {
                        val visible = componentValue(text, "minecraft:hide_tooltip") != null
                        (if (visible) withoutComponent(text, "minecraft:hide_tooltip") else withComponent(text, "minecraft:hide_tooltip", "{}")) to visible
                    }
                }
                "always_edible" -> toggleBooleanField(text, "minecraft:food", "can_always_eat", false)
                "consume_particles" -> toggleBooleanField(text, "minecraft:consumable", "has_consume_particles", true)
                else -> error("Unknown item toggle: $flag")
            }
        }

        private fun toggleBooleanField(text: String, id: String, key: String, default: Boolean, allowAbsent: Boolean = false): Pair<String, Boolean> {
            val effective = componentValue(text, id)
            require(allowAbsent || effective != null) { "Held item needs " + id.removePrefix("minecraft:").replace('_', ' ') + " first" }
            val component = effective?.let { TagParser.parseTag(it) } ?: CompoundTag()
            val current = component.get(key)?.toString()?.let { it in listOf("true", "1b", "1") } ?: default
            val patches = TagParser.parseTag(text).get("components") as? CompoundTag
            val override = patches?.get(id) ?: patches?.get(id.removePrefix("minecraft:"))
            if (override is CompoundTag) component.merge(override)
            component.putBoolean(key, !current)
            return withComponent(text, id, component.toString()) to !current
        }

        fun componentSuitability(text: String, id: String): String? {
            val stack = validate(text)
            val itemId = BuiltInRegistries.ITEM.getKey(stack.item).toString()
            // Modded behavior is unknown unless its own defaults already establish support.
            if (!itemId.startsWith("minecraft:") || !id.startsWith("minecraft:")) return null
            if (stack.item.defaultInstance.components.any { BuiltInRegistries.DATA_COMPONENT_TYPE.getKey(it.type()).toString() == id }) return null
            val item = itemId.removePrefix("minecraft:")
            val block = (stack.item as? net.minecraft.world.item.BlockItem)?.block
            val storage = item in setOf("chest", "trapped_chest", "barrel", "hopper", "dispenser", "dropper", "crafter",
                "furnace", "blast_furnace", "smoker", "brewing_stand", "chiseled_bookshelf", "decorated_pot", "shulker_box") || item.endsWith("_shulker_box")
            val sign = item.endsWith("_sign")
            val banner = item.endsWith("_banner") || item == "shield"
            val dyeable = item in setOf("leather_helmet", "leather_chestplate", "leather_leggings", "leather_boots", "leather_horse_armor", "wolf_armor")
            return when (id.removePrefix("minecraft:")) {
                "block_state" -> if (block == null) "Normally used on block items" else null
                "block_entity_data" -> if (block !is net.minecraft.world.level.block.EntityBlock) "This item does not place a native block entity" else null
                "container", "container_loot", "lock" -> if (!storage) "This item has no known vanilla container behavior" else null
                "charged_projectiles" -> if (stack.item !is net.minecraft.world.item.CrossbowItem) "Normally used on crossbows" else null
                "bundle_contents" -> if (stack.item !is net.minecraft.world.item.BundleItem) "Normally used on bundles" else null
                "damage", "unbreakable" -> if (stack.maxDamage <= 0) "Needs a damageable item; configure maximum durability first" else null
                "dyed_color" -> if (!dyeable) "This vanilla item model does not normally render dye; a custom model may" else null
                "entity_data" -> if (!item.endsWith("_spawn_egg") && item !in setOf("armor_stand", "item_frame", "glow_item_frame", "painting")) "Normally used on entity-spawning items" else null
                "bucket_entity_data" -> if (item !in setOf("cod_bucket", "salmon_bucket", "pufferfish_bucket", "tropical_fish_bucket", "axolotl_bucket", "tadpole_bucket")) "Normally used on buckets containing creatures" else null
                "profile" -> if (item != "player_head") "Normally used on player heads" else null
                "note_block_sound" -> if (!item.endsWith("_head") && !item.endsWith("_skull")) "Normally used on heads placed above note blocks" else null
                "writable_book_content" -> if (item != "writable_book") "Normally used on writable books" else null
                "written_book_content" -> if (item != "written_book") "Normally used on written books" else null
                "recipes" -> if (item != "knowledge_book") "Normally used on knowledge books" else null
                "map_id", "map_decorations", "map_color", "map_post_processing" -> if (item != "filled_map") "Normally used on filled maps" else null
                "lodestone_tracker" -> if (item != "compass") "Normally used on compasses" else null
                "fireworks" -> if (item != "firework_rocket") "Normally used on firework rockets" else null
                "firework_explosion" -> if (item != "firework_star") "Normally used on firework stars" else null
                "suspicious_stew_effects" -> if (item != "suspicious_stew") "Normally used on suspicious stew" else null
                "ominous_bottle_amplifier" -> if (item != "ominous_bottle") "Normally used on ominous bottles" else null
                "bees" -> if (item !in setOf("beehive", "bee_nest")) "Normally used on beehives and bee nests" else null
                "pot_decorations" -> if (item != "decorated_pot") "Normally used on decorated pots" else null
                "banner_patterns", "base_color" -> if (!banner) "Normally used on banners and shields" else null
                "sign_text_front", "sign_text_back", "waxed" -> if (!sign) "Normally used on signs" else null
                "instrument" -> if (item != "goat_horn") "Normally used on goat horns" else null
                "debug_stick_state" -> if (item != "debug_stick") "Normally used on debug sticks" else null
                // General-purpose and newly configured behaviors are intentionally not discouraged.
                else -> null
            }
        }

        fun componentFormShape(id: String): NbtShape? {
            checkContext()
            return componentShapes[id]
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

    // Shared native draft path: no client/world needed by the executable fixture.
    internal class ItemComponentDraft(
        private val ops: com.mojang.serialization.DynamicOps<Tag>,
        private val validate: (String) -> ItemStack,
    ) {
        fun componentIds(): List<String> = BuiltInRegistries.DATA_COMPONENT_TYPE.keySet().map { it.toString() }.sorted()

        private fun componentType(id: String): net.minecraft.core.component.DataComponentType<*> =
            requireNotNull(BuiltInRegistries.DATA_COMPONENT_TYPE.getOptional(
                requireNotNull(net.minecraft.resources.ResourceLocation.tryParse(id)) { "Invalid component ID: $id" }
            ).orElse(null)) { "Unknown component ID: $id" }

        fun componentEditable(id: String): Boolean = componentType(id).codec() != null

        private fun editableId(id: String): String {
            require(componentEditable(id)) { "Read-only component: $id" }
            return BuiltInRegistries.DATA_COMPONENT_TYPE.getKey(componentType(id)).toString()
        }

        fun componentValue(text: String, id: String): String? {
            val type = componentType(id)
            val stack = validate(text)
            return encodeComponent(stack, type)
        }

        private fun <T : Any> encodeComponent(stack: ItemStack, type: net.minecraft.core.component.DataComponentType<T>): String? =
            type.codec()?.let { codec -> stack.get(type)?.let { codec.encodeStart(ops, it).getOrThrow().toString() } }

        fun withComponent(text: String, id: String, value: String?): String {
            val key = editableId(id)
            validate(text)
            val tag = value?.let {
                ItemNbtInputGuard.validate(it)
                parseValue(it).also { parsed ->
                    ItemNbtInputGuard.validateTag(parsed)
                    ItemNbtInputGuard.validateComponent(key, parsed)
                    componentType(key).codecOrThrow().parse(ops, parsed).getOrThrow()
                }
            }
            return patch(text, key, tag)
        }

        fun withoutComponent(text: String, id: String): String {
            val key = editableId(id)
            validate(text)
            return patch(text, key, CompoundTag(), remove = true)
        }

        private fun patch(text: String, id: String, value: Tag?, remove: Boolean = false): String {
            val root = TagParser.parseTag(text)
            val components = (root.get("components") as? CompoundTag) ?: CompoundTag()
            // Only the edited component's aliases are normalized. Reset/removal stay deliberate.
            val aliases = if (id.startsWith("minecraft:")) listOf(id, id.removePrefix("minecraft:")) else listOf(id)
            val present = aliases.flatMap { listOf(it, "!$it") }.filter { components.contains(it) }
            if (!remove && value != null && present.size == 1 && present.single() in aliases &&
                components.get(present.single()) == value) return text
            clearComponent(components, id)
            if (value != null) components.put(if (remove) "!$id" else id, value)
            root.put("components", components)
            return root.toString().also { validate(it) }
        }

        fun itemModel(text: String): String? =
            validate(text).get(net.minecraft.core.component.DataComponents.ITEM_MODEL)?.toString()

        fun withItemModel(text: String, model: String?): String =
            withComponent(text, "minecraft:item_model", model?.let { StringTag.valueOf(resourceId(it)).toString() })

        fun consumableFields(text: String): Map<String, String> {
            val stack = validate(text)
            val food = stack.get(net.minecraft.core.component.DataComponents.FOOD)
            val consumable = stack.get(net.minecraft.core.component.DataComponents.CONSUMABLE)
            return linkedMapOf(
                "nutrition" to (food?.nutrition() ?: 4).toString(),
                "saturation" to (food?.saturation() ?: 0.3f).toString(),
                "always_eat" to (food?.canAlwaysEat() ?: false).toString(),
                "seconds" to (consumable?.consumeSeconds() ?: 1.6f).toString(),
                "animation" to (consumable?.animation()?.serializedName ?: "eat"),
                "sound" to (consumable?.sound()?.value()?.location()?.toString() ?: "minecraft:entity.generic.eat"),
                "particles" to (consumable?.hasConsumeParticles() ?: true).toString())
        }

        fun withConsumable(text: String, fields: Map<String, String>): String {
            val stack = validate(text)
            if (fields.isEmpty()) return text
            val root = TagParser.parseTag(text)
            val components = (root.get("components") as? CompoundTag) ?: CompoundTag()
            val food = componentDraft(stack, components, net.minecraft.core.component.DataComponents.FOOD,
                "minecraft:food", "{nutrition:4,saturation:0.3f,can_always_eat:false}")
            val consumable = componentDraft(stack, components, net.minecraft.core.component.DataComponents.CONSUMABLE,
                "minecraft:consumable", "{consume_seconds:1.6f,animation:eat,sound:\"minecraft:entity.generic.eat\",has_consume_particles:true}")
            for ((key, value) in fields) when (key) {
                "nutrition" -> food.putInt("nutrition", requireNotNull(value.toIntOrNull()?.takeIf { it >= 0 }) {
                    "nutrition must be a non-negative integer"
                })
                "saturation" -> food.putFloat("saturation", nonNegativeFloat(key, value))
                "always_eat" -> food.putBoolean("can_always_eat", booleanField(key, value))
                "seconds" -> consumable.putFloat("consume_seconds", nonNegativeFloat(key, value))
                "animation" -> consumable.putString("animation", value)
                "sound" -> consumable.putString("sound", resourceId(value))
                "particles" -> consumable.putBoolean("has_consume_particles", booleanField(key, value))
                else -> error("Unsupported consumable field: $key")
            }
            // Keep untouched component patches byte-for-byte, including codec-omitted unknown fields.
            val foodFields = setOf("nutrition", "saturation", "always_eat")
            val oldFields = consumableFields(text)
            val foodChanged = stack.get(net.minecraft.core.component.DataComponents.FOOD) == null ||
                fields.any { (key, _) -> key in foodFields && oldFields[key] != when (key) {
                    "nutrition" -> food.get("nutrition")?.let { (it as NumericTag).asInt.toString() }
                    "saturation" -> food.get("saturation")?.let { (it as NumericTag).asFloat.toString() }
                    else -> fields[key]
                } }
            val consumableChanged = stack.get(net.minecraft.core.component.DataComponents.CONSUMABLE) == null ||
                fields.any { (key, _) -> key !in foodFields && oldFields[key] != when (key) {
                    "seconds" -> consumable.get("consume_seconds")?.let { (it as NumericTag).asFloat.toString() }
                    "sound" -> resourceId(fields.getValue(key))
                    else -> fields[key]
                } }
            if (!foodChanged && !consumableChanged) return text
            if (foodChanged) {
                clearComponent(components, "minecraft:food")
                components.put("minecraft:food", food)
            }
            if (consumableChanged) {
                clearComponent(components, "minecraft:consumable")
                components.put("minecraft:consumable", consumable)
            }
            root.put("components", components)
            return root.toString().also { validate(it) }
        }

        private fun <T : Any> componentDraft(stack: ItemStack, components: CompoundTag,
            type: net.minecraft.core.component.DataComponentType<T>, id: String, defaults: String): CompoundTag {
            val result = stack.get(type)?.let {
                requireNotNull(type.codec()).encodeStart(ops, it).getOrThrow() as CompoundTag
            } ?: TagParser.parseTag(defaults)
            // Keep native-accepted fields omitted by codec re-encoding, including nested effect data.
            val patch = components.get(id) ?: components.get(id.removePrefix("minecraft:"))
            if (patch is CompoundTag) result.merge(patch)
            return result
        }

        private fun clearComponent(components: CompoundTag, id: String) {
            for (key in if (id.startsWith("minecraft:")) listOf(id, id.removePrefix("minecraft:")) else listOf(id)) {
                components.remove(key)
                components.remove("!$key")
            }
        }

        private fun resourceId(value: String): String =
            requireNotNull(net.minecraft.resources.ResourceLocation.tryParse(value)) { "Invalid resource ID: $value" }.toString()

        private fun nonNegativeFloat(key: String, value: String): Float =
            requireNotNull(value.toFloatOrNull()?.takeIf { it.isFinite() && it >= 0 }) {
                "$key must be a finite non-negative number"
            }

        private fun booleanField(key: String, value: String): Boolean =
            requireNotNull(value.toBooleanStrictOrNull()) { "$key must be true or false" }

        private fun parseValue(text: String): Tag {
            val reader = com.mojang.brigadier.StringReader(text)
            val tag = TagParser(reader).readValue()
            reader.skipWhitespace()
            require(!reader.canRead()) { "Trailing component data" }
            return tag
        }
    }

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
                keys = if (value is CompoundTag) value.allKeys.asSequence().takeWhile { budget > 0 }
                    .associateWith { visit(requireNotNull(value.get(it)), depth + 1) } else emptyMap(),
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

    fun validateTag(tag: Tag, stack: Boolean = false) {
        var entries = 0
        fun visit(value: Tag, depth: Int) {
            require(depth <= NbtCompletion.MAX_DEPTH && ++entries <= 8192) { "Item NBT exceeds structural limits" }
            when (value) {
                is NumericTag -> require(value.asDouble.isFinite()) { "Item numbers must be finite" }
                is CompoundTag -> value.allKeys.forEach { visit(requireNotNull(value.get(it)), depth + 1) }
                is ListTag -> value.forEach { visit(it, depth + 1) }
                is ByteArrayTag, is IntArrayTag, is LongArrayTag -> {
                    val size = when (value) {
                        is ByteArrayTag -> value.asByteArray.size
                        is IntArrayTag -> value.asIntArray.size
                        is LongArrayTag -> value.asLongArray.size
                        else -> 0
                    }
                    require(size <= 8192 - entries) { "Item NBT exceeds structural limits" }
                    entries += size
                }
            }
        }
        visit(tag, 0)
        if (stack) validateStack(tag)
    }

    private fun validateStack(tag: Tag) {
        if (tag !is CompoundTag) return // Native codec diagnoses malformed wrappers.
        tag.get("count")?.let { integer("count", it) }
        (tag.get("components") as? CompoundTag)?.let { components ->
            for (id in components.allKeys) {
                if (!id.startsWith("!")) validateComponent(id, requireNotNull(components.get(id)))
            }
        }
    }

    private fun integer(name: String, value: Tag) {
        require(value is NumericTag && value.asDouble == value.asInt.toDouble()) {
            "$name must be a 32-bit integer"
        }
    }

    fun validateComponent(id: String, value: Tag) {
        if (':' in id && !id.startsWith("minecraft:")) return
        when (id.removePrefix("minecraft:")) {
            "max_stack_size", "max_damage", "damage", "repair_cost" -> integer(id, value)
            "food" -> (value as? CompoundTag)?.let { food ->
                food.get("nutrition")?.let { integer("nutrition", it) }
            }
            "container" -> (value as? ListTag)?.forEach { entry ->
                (entry as? CompoundTag)?.let {
                    it.get("slot")?.let { slot -> integer("slot", slot) }
                    it.get("item")?.let { item -> validateStack(item) }
                }
            }
            "bundle_contents", "charged_projectiles" -> (value as? ListTag)?.forEach { validateStack(it) }
            "use_remainder" -> validateStack(value)
        }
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
