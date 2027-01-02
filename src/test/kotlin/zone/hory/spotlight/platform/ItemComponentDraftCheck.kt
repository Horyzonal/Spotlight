package zone.hory.spotlight.platform

import net.minecraft.SharedConstants
import net.minecraft.core.component.DataComponents
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.data.registries.VanillaRegistries
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.NbtOps
import net.minecraft.nbt.TagParser
import net.minecraft.server.Bootstrap
import net.minecraft.world.flag.FeatureFlags
import net.minecraft.world.item.ItemStack
import zone.hory.spotlight.ui.ContextHeadlessState

object ItemComponentDraftCheck {
    @JvmStatic fun main(args: Array<String>) {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
        val registries = VanillaRegistries.createWorldLookup()
        BuiltInRegistries.DATA_COMPONENT_INITIALIZERS.build(registries).forEach { it.apply() }
        val ops = registries.createSerializationContext(NbtOps.INSTANCE)
        fun validate(text: String): ItemStack {
            ItemNbtInputGuard.validate(text)
            val tag = TagParser.parseCompoundFully(text)
            ItemNbtInputGuard.validateTag(tag, stack = true)
            val stack = ItemStack.CODEC.parse(ops, tag).getOrThrow()
            require(!stack.isEmpty)
            ItemStack.validateStrict(stack).getOrThrow()
            require(stack.count in 1..stack.maxStackSize && stack.isItemEnabled(FeatureFlags.DEFAULT_FLAGS))
            ItemNbtInputGuard.validate(ItemStack.CODEC.encodeStart(ops, stack).getOrThrow().toString())
            return stack
        }
        val draft = ItemNbtEditor.ItemComponentDraft(ops, ::validate)
        fun rejects(action: () -> Any?) { check(runCatching(action).isFailure) }
        fun root(text: String) = TagParser.parseCompoundFully(text)
        fun components(text: String) = root(text).get("components") as CompoundTag
        val source = """{id:"minecraft:apple",count:3,extra:{keep:[I;1,2]},components:{"minecraft:custom_data":{keep:"raw"},"!minecraft:lore":{},"minecraft:consumable":{consume_seconds:2.0f,animation:eat,sound:"minecraft:entity.generic.eat",on_consume_effects:[{type:"minecraft:apply_effects",effects:[{id:"minecraft:speed",duration:120,amplifier:1b}],probability:0.75f}],extra:"keep"}}}"""
        val before = root(source)
        val original = validate(source)
        val ids = draft.componentIds()
        check(ids == BuiltInRegistries.DATA_COMPONENT_TYPE.keySet().map { it.toString() }.sorted())
        check("minecraft:creative_slot_lock" in ids)
        for (id in ids) check(draft.componentEditable(id) ==
            (BuiltInRegistries.DATA_COMPONENT_TYPE.getValue(net.minecraft.resources.Identifier.parse(id))!!.codec() != null))
        check(!draft.componentEditable("minecraft:creative_slot_lock"))
        rejects { draft.withComponent(source, "minecraft:creative_slot_lock", "{}") }
        rejects { draft.withComponent(source, "minecraft:creative_slot_lock", null) }
        rejects { draft.withoutComponent(source, "minecraft:creative_slot_lock") }
        for (bad in listOf("not an id", "minecraft:not_registered", "!minecraft:food")) {
            rejects { draft.componentEditable(bad) }
            rejects { draft.componentValue(source, bad) }
            rejects { draft.withComponent(source, bad, "{}") }
            rejects { draft.withoutComponent(source, bad) }
        }
        check(draft.componentValue(source, "minecraft:food") != null) // Item default, not a patch.
        check(draft.componentValue(source, "minecraft:lore") == null)
        val flags = draft.withComponent(source, "enchantment_glint_override", "true")
        check(validate(flags).get(DataComponents.ENCHANTMENT_GLINT_OVERRIDE) == true)
        check(draft.componentValue(flags, "enchantment_glint_override") == "1b")
        val unit = draft.withComponent(flags, "minecraft:unbreakable", "{}")
        check(validate(unit).has(DataComponents.UNBREAKABLE))
        rejects { draft.withComponent(source, "minecraft:enchantment_glint_override", "{}") }
        rejects { draft.withComponent(source, "minecraft:food", "{nutrition:-1,saturation:0.3f}") }
        rejects { draft.withComponent(source, "minecraft:food", "{} trailing") }
        rejects { draft.withComponent(source, "minecraft:max_stack_size", "1") } // Count remains 3.

        val changed = draft.withConsumable(source, linkedMapOf("nutrition" to "8", "seconds" to "0.8", "particles" to "false"))
        check(validate(changed).get(DataComponents.FOOD)!!.nutrition() == 8)
        val consumable = validate(changed).get(DataComponents.CONSUMABLE)!!
        check(consumable.consumeSeconds() == 0.8f && !consumable.hasConsumeParticles())
        check(consumable.onConsumeEffects() == original.get(DataComponents.CONSUMABLE)!!.onConsumeEffects())
        check(draft.consumableFields(changed)["sound"] == "minecraft:entity.generic.eat")
        val oldPatch = components(source).get("minecraft:consumable") as CompoundTag
        val newPatch = components(changed).get("minecraft:consumable") as CompoundTag
        check(oldPatch.get("on_consume_effects") == newPatch.get("on_consume_effects"))
        check(oldPatch.get("extra") == newPatch.get("extra"))
        for ((field, bad) in listOf("nutrition" to "-1", "saturation" to "NaN", "seconds" to "Infinity",
            "seconds" to "-1", "always_eat" to "yes", "animation" to "not_an_animation",
            "sound" to "bad sound", "particles" to "yes", "unknown" to "1")) {
            rejects { draft.withConsumable(source, linkedMapOf("nutrition" to "12", field to bad)) }
            check(root(source) == before)
            check(original.get(DataComponents.FOOD)!!.nutrition() == 4)
        }

        val modelDefault = draft.itemModel(source)
        check(modelDefault != null)
        val override = draft.withItemModel(source, "spotlight:example")
        check(draft.itemModel(override) == "spotlight:example")
        val removed = draft.withoutComponent(override, "item_model")
        check(draft.componentValue(removed, "minecraft:item_model") == null)
        check(draft.itemModel(removed) == null)
        check(components(removed).get("!minecraft:item_model") == CompoundTag())
        val reset = draft.withItemModel(removed, null)
        check(draft.itemModel(reset) == modelDefault)
        check(components(reset).get("minecraft:item_model") == null && components(reset).get("!minecraft:item_model") == null)
        val aliases = """{id:"minecraft:apple",count:3,components:{item_model:"spotlight:example","!minecraft:item_model":{}}}"""
        rejects { draft.withComponent(aliases, "item_model", null) }
        rejects { draft.withoutComponent(aliases, "item_model") }
        check(draft.itemModel(draft.withItemModel(removed, "spotlight:restored")) == "spotlight:restored")
        val foodRemoved = draft.withoutComponent(changed, "minecraft:food")
        check(validate(foodRemoved).get(DataComponents.FOOD) == null)
        check(validate(draft.withComponent(foodRemoved, "food", null)).get(DataComponents.FOOD)!!.nutrition() == 4)

        for (result in listOf(flags, unit, changed, override, removed, reset, foodRemoved)) {
            check(root(result).get("extra") == before.get("extra"))
            check(root(result).get("count") == before.get("count"))
            check(components(result).get("minecraft:custom_data") == components(source).get("minecraft:custom_data"))
            check(components(result).get("!minecraft:lore") == CompoundTag())
            check(validate(result).count == 3)
            check(validate(result).get(DataComponents.CONSUMABLE)!!.onConsumeEffects() ==
                original.get(DataComponents.CONSUMABLE)!!.onConsumeEffects())
        }
        check(root(source) == before)
        check(ItemStack.matches(original, validate(source)))
        val customModel = draft.withComponent(source, "minecraft:custom_model_data", "{floats:[2.0f],flags:[true],strings:[test],colors:[16711680]}")
        check(draft.itemModel(customModel) == modelDefault)
        check(components(draft.withItemModel(customModel, "spotlight:other")).get("minecraft:custom_model_data") ==
            components(customModel).get("minecraft:custom_model_data"))
        for (bad in listOf("1.5f", "2147483648L", "1e100d")) {
            rejects { draft.withComponent(source, "minecraft:max_stack_size", bad) }
        }
        for (bad in listOf("NaN", "Infinity", "1e100", "-Infinity")) {
            rejects { draft.withConsumable(source, mapOf("saturation" to bad)) }
            rejects { draft.withConsumable(source, mapOf("seconds" to bad)) }
        }
        rejects { ItemNbtInputGuard.validateTag(net.minecraft.nbt.FloatTag.valueOf(Float.NaN)) }
        rejects { ItemNbtInputGuard.validateTag(net.minecraft.nbt.DoubleTag.valueOf(Double.POSITIVE_INFINITY)) }
        rejects { validate(source.replace("extra:{keep:[I;1,2]}", "extra:{bad:1e1000d}")) }
        rejects { draft.withItemModel(source, "bad model") }
        rejects { draft.withComponent(source, "minecraft:damage", "-1") }
        rejects { draft.withComponent(source, "minecraft:max_damage", "0") }
        val sword = "{id:'minecraft:diamond_sword',count:1}"
        rejects { draft.withComponent(sword, "minecraft:max_stack_size", "64") }
        val stone = "{id:'minecraft:stone',count:1}"
        val enabled = draft.withConsumable(stone, mapOf("nutrition" to "5"))
        check(validate(enabled).has(DataComponents.FOOD) && validate(enabled).has(DataComponents.CONSUMABLE))
        check(draft.consumableFields(enabled)["nutrition"] == "5")
        val unrelated = draft.withComponent(source, "minecraft:use_remainder", "{id:'minecraft:bowl',count:1}")
        val edited = draft.withConsumable(unrelated, mapOf("nutrition" to "6"))
        check(components(edited).get("minecraft:use_remainder") == components(unrelated).get("minecraft:use_remainder"))
        for (unchanged in listOf(source, stone, foodRemoved)) {
            check(draft.withConsumable(unchanged, emptyMap()) == unchanged)
        }
        for (bad in listOf("1.5f", "2147483648L", "1e100d")) {
            rejects { validate("{id:'minecraft:stone',count:$bad}") }
            rejects { draft.withComponent(source, "food", "{nutrition:$bad,saturation:0.3f}") }
            for (id in listOf("damage", "max_damage", "max_stack_size", "repair_cost")) {
                rejects { validate("{id:'minecraft:stone',count:1,components:{$id:$bad}}") }
                rejects { draft.withComponent(source, id, bad) }
            }
        }
        val preserved = draft.withComponent(source, "custom_data", "{count:1.5f,components:{damage:2.5f},damage:1.5f,nutrition:2.5f}")
        check(validate(preserved).has(DataComponents.CUSTOM_DATA))
        ItemNbtInputGuard.validateComponent("example:damage", net.minecraft.nbt.FloatTag.valueOf(1.5f))
        rejects { ItemNbtInputGuard.validateTag(TagParser.parseCompoundFully("{values:[" + "0,".repeat(8192) + "0]}")) }
        rejects { draft.withComponent(source, "custom_data", "{text:'" + "x".repeat(32768) + "'}") }
        val cooled = draft.withComponent(unrelated, "use_cooldown", "{seconds:1.0f,cooldown_group:'spotlight:test'}")
        val cooked = draft.withConsumable(cooled, mapOf("seconds" to "0.5"))
        check(components(cooked).get("minecraft:use_cooldown") == components(cooled).get("minecraft:use_cooldown"))
        val foodUnknown = draft.withComponent(source, "food", "{nutrition:7,saturation:0.5f,extra:{keep:[1,2]}}")
        check((components(draft.withConsumable(foodUnknown, mapOf("nutrition" to "9"))).get("minecraft:food") as CompoundTag)
            .get("extra") == (components(foodUnknown).get("minecraft:food") as CompoundTag).get("extra"))
        val inherited = "{id:'minecraft:apple',count:1}"
        val inheritedFields = draft.consumableFields(inherited)
        check(draft.withConsumable(inherited, emptyMap()) == inherited)
        val inheritedEdit = draft.withConsumable(inherited, mapOf("nutrition" to "10"))
        check(draft.consumableFields(inheritedEdit).filterKeys { it != "nutrition" } == inheritedFields.filterKeys { it != "nutrition" })
        val absent = draft.withoutComponent(draft.withoutComponent(cooled, "food"), "consumable")
        check(draft.withConsumable(absent, emptyMap()) == absent)
        val restored = draft.withConsumable(absent, mapOf("nutrition" to "11"))
        check(validate(restored).has(DataComponents.FOOD) && validate(restored).has(DataComponents.CONSUMABLE))
        check(components(restored).get("!minecraft:food") == null && components(restored).get("!minecraft:consumable") == null)
        for (id in listOf("minecraft:use_remainder", "minecraft:use_cooldown"))
            check(components(restored).get(id) == components(cooled).get(id))
        for (id in listOf("unbreakable", "hide_additional_tooltip").filter { "minecraft:$it" in ids && draft.componentEditable(it) }) {
            val marked = draft.withComponent(source, id, "{}")
            check(draft.componentValue(marked, id) != null)
            check(draft.componentValue(draft.withoutComponent(marked, id), id) == null)
            check(draft.componentValue(draft.withComponent(marked, id, null), id) == draft.componentValue(source, id))
        }
        rejects { draft.withComponent(source, "consumable", "{sound:'minecraft:not_a_registered_sound',animation:invalid}") }
        rejects { draft.withComponent(source, "enchantments", "{'minecraft:not_registered':1}") }
        rejects { draft.withComponent(source, "unbreakable", "true") }
        for (tag in listOf(net.minecraft.nbt.ByteArrayTag(ByteArray(8192)), net.minecraft.nbt.IntArrayTag(IntArray(8192)),
            net.minecraft.nbt.LongArrayTag(LongArray(8192)))) rejects { ItemNbtInputGuard.validateTag(tag) }
        val arrays = CompoundTag().also {
            it.put("a", net.minecraft.nbt.ByteArrayTag(ByteArray(4096)))
            it.put("b", net.minecraft.nbt.IntArrayTag(IntArray(4096)))
        }
        rejects { ItemNbtInputGuard.validateTag(arrays) }
        ItemNbtInputGuard.validateTag(net.minecraft.nbt.ByteArrayTag(ByteArray(8191)))
        val underBudget = CompoundTag().also {
            it.put("a", net.minecraft.nbt.ByteArrayTag(ByteArray(4094)))
            it.put("b", net.minecraft.nbt.IntArrayTag(IntArray(4095)))
        }
        ItemNbtInputGuard.validateTag(underBudget)
        underBudget.putInt("overflow", 0)
        rejects { ItemNbtInputGuard.validateTag(underBudget) }
        rejects { draft.withComponent(source, "custom_data", "{values:[B;" + "0b,".repeat(8192) + "0b]}") }
        val mixedAliases = "{id:'minecraft:apple',count:1,components:{item_model:'spotlight:one','minecraft:item_model':'spotlight:two','!item_model':{},'!minecraft:item_model':{},custom_data:{keep:true}}}"
        rejects { validate(mixedAliases) }
        rejects { draft.withItemModel(mixedAliases, "spotlight:clean") }
        rejects { draft.withItemModel(mixedAliases, null) }
        rejects { draft.withoutComponent(mixedAliases, "item_model") }
        val spaced = " { id : 'minecraft:apple', count : 1, components : { item_model : 'spotlight:unchanged', custom_data : { opaque:1.5f } } } "
        check(draft.withItemModel(spaced, "spotlight:unchanged") == spaced)
        check(draft.withComponent(spaced, "custom_data", "{opaque:1.5f}") == spaced)
        check(draft.withComponent(spaced, "lore", null) == spaced)
        val unchangedFields = draft.consumableFields(spaced).filterKeys { it in setOf("nutrition", "seconds", "saturation") }
        check(draft.withConsumable(spaced, unchangedFields) == spaced) { "No-op fields changed source: " + unchangedFields }
        val removedSpaced = " {id:'minecraft:apple',count:1,components:{'!item_model':{}}} "
        check(draft.withoutComponent(removedSpaced, "item_model") == removedSpaced)
        check(draft.withItemModel(removedSpaced, null) != removedSpaced)
        check(draft.withItemModel(" {id:'minecraft:apple',count:1} ", "minecraft:apple") != " {id:'minecraft:apple',count:1} ")
        val narrow = draft.withConsumable(source, mapOf("nutrition" to "9"))
        check(components(narrow).get("minecraft:consumable") == components(source).get("minecraft:consumable"))
        val opaque = "{id:'minecraft:apple',count:1,components:{custom_data:{id:stone,count:1.5f,components:{damage:1.5f,container:[{slot:1.5f,item:{count:1.5f}}]}}}}"
        check(validate(opaque).has(DataComponents.CUSTOM_DATA))
        check(draft.withConsumable(opaque, mapOf("nutrition" to "4")) == opaque)
        fun nested(component: String, item: String): String = when (component) {
            "container" -> "[{slot:0,item:$item}]"
            "use_remainder", "sulfur_cube_content" -> item
            else -> "[$item]"
        }
        val stackComponents = listOf("container", "bundle_contents", "charged_projectiles", "use_remainder", "sulfur_cube_content")
        for (component in stackComponents) {
            for (bad in listOf("1.5f", "2147483648L", "1e100d", "1e1000d", "-1e1000d")) {
                val invalidItems = listOf("{id:stone,count:$bad}") + listOf("damage", "max_damage", "max_stack_size", "repair_cost").map {
                    "{id:stone,count:1,components:{$it:$bad}}"
                } + "{id:apple,count:1,components:{food:{nutrition:$bad,saturation:0.3f}}}"
                for (item in invalidItems) {
                    val value = nested(component, item)
                    rejects { draft.withComponent(source, component, value) }
                    rejects { validate("{id:stone,count:1,components:{$component:$value}}") }
                }
            }
            // Integral floats are allowed as exact integers; native codecs retain range/cross constraints.
            ItemNbtInputGuard.validateComponent(component, TagParser.create(NbtOps.INSTANCE).parseFully(
                nested(component, "{id:stone,count:1.0f,components:{damage:0.0f,max_stack_size:64.0f,food:{nutrition:4.0f,saturation:0.3f}}}")))
            val bare = draft.withComponent(source, component, nested(component, "'minecraft:stone'"))
            check(draft.componentValue(bare, component) != null)
            val integral = draft.withComponent(source, component, nested(component, "{id:stone,count:1.0f}"))
            check(draft.componentValue(integral, component) != null)
            val nestedOpaque = draft.withComponent(source, component, nested(component,
                "{id:stone,count:1,components:{custom_data:{count:1.5f,components:{damage:2.5f}},'!lore':{}}}"))
            check(components(nestedOpaque).get("minecraft:$component") == TagParser.create(NbtOps.INSTANCE).parseFully(
                nested(component, "{id:stone,count:1,components:{custom_data:{count:1.5f,components:{damage:2.5f}},'!lore':{}}}")))
            val deep = nested(component, "{id:stone,count:1,components:{use_remainder:{id:stone,count:1.5f}}}")
            rejects { draft.withComponent(source, component, deep) }
        }
        for (bad in listOf("1.5f", "2147483648L", "1e100d", "1e1000d", "-1e1000d", "-1", "256"))
            rejects { draft.withComponent(source, "container", "[{slot:$bad,item:{id:stone,count:1}}]") }
        check(draft.componentValue(draft.withComponent(source, "container", "[{slot:0.0f,item:stone}]"), "container") != null)
        for (bad in listOf("{}", "[{slot:0,item:[]}]", "[1]"))
            rejects { draft.withComponent(source, "container", bad) }
        for (bad in listOf("1e1000d", "-1e1000d"))
            rejects { draft.withComponent(source, "use_remainder", "{id:stone,count:1,components:{custom_data:{value:$bad}}}") }
        val mixedBudget = "{id:stone,count:1,components:{container:[{slot:0,item:{id:stone,count:1,components:{custom_data:{a:[B;" +
            "0B,".repeat(4095) + "0B],b:[I;" + "0,".repeat(4095) + "0]}}}}]}}"
        rejects { validate(mixedBudget) }
        ItemNbtInputGuard.validateTag(TagParser.parseCompoundFully("{components:{'example:container':{slot:1.5f,item:{count:1.5f}}}}"), stack = true)
        for (component in stackComponents) {
            val ambiguous = nested(component, "{id:stone,count:1,components:{damage:0,'minecraft:damage':0}}")
            rejects { draft.withComponent(source, component, ambiguous) }
        }
        for (patch in listOf("{lore:[],'minecraft:lore':[]}", "{lore:[],'!lore':{}}", "{'!lore':{},'!minecraft:lore':{}}")) {
            val ambiguous = "{id:apple,count:1,components:$patch}"
            rejects { validate(ambiguous) }
            rejects { draft.withItemModel(ambiguous, "spotlight:other") }
        }
        rejects { validate("{id:stone,count:1,components:[]}") }
        // Same atomic raw-patch path as the durability form: validate only after both fields change.
        val durable = "{id:'minecraft:diamond_sword',count:1,extra:{keep:true},components:{max_damage:100,damage:80,custom_data:{keep:[I;1,2]},'!minecraft:lore':{}}}"
        validate(durable)
        val durabilityRoot = root(durable)
        val durabilityPatch = durabilityRoot.get("components") as CompoundTag
        durabilityPatch.putInt("max_damage", 50)
        durabilityPatch.putInt("damage", 20)
        val atomicDurability = durabilityRoot.toString()
        check(validate(atomicDurability).maxDamage == 50 && validate(atomicDurability).damageValue == 20)
        check(root(atomicDurability).get("extra") == root(durable).get("extra"))
        check(components(atomicDurability).get("custom_data") == components(durable).get("custom_data"))
        check(components(atomicDurability).get("!minecraft:lore") == CompoundTag())
        rejects { validate(durable.replace("damage:80", "damage:-1")) }
        sessionGuards(registries)
        println("ItemComponentDraftCheck passed")
    }

    private fun sessionGuards(registries: net.minecraft.core.HolderLookup.Provider) {
        InventoryIndexClient().use { fixture ->
            val client = fixture.client
            val player = fixture.player
            val level = fixture.level
            ContextHeadlessState.install(client)
            client.player = player
            client.level = level
            val builtIn = level.registryAccess()
            val access = java.lang.reflect.Proxy.newProxyInstance(
                net.minecraft.core.RegistryAccess.Frozen::class.java.classLoader,
                arrayOf(net.minecraft.core.RegistryAccess.Frozen::class.java)
            ) { _, method, arguments ->
                val lookup = net.minecraft.core.HolderLookup.Provider::class.java.methods.firstOrNull {
                    it.name == method.name && it.parameterCount == method.parameterCount
                }
                if (lookup != null && method.name != "registries") lookup.invoke(registries, *(arguments ?: emptyArray()))
                else method.invoke(builtIn, *(arguments ?: emptyArray()))
            } as net.minecraft.core.RegistryAccess.Frozen
            ContextHeadlessState.put(fixture.connection, "registryAccess", access)
            ContextHeadlessState.put(level, "registryAccess", access)
            ContextHeadlessState.put(fixture.connection, "enabledFeatures", FeatureFlags.DEFAULT_FLAGS)
            val connection = net.minecraft.network.Connection(net.minecraft.network.protocol.PacketFlow.CLIENTBOUND)
            val channel = io.netty.channel.embedded.EmbeddedChannel()
            try {
                ContextHeadlessState.put(connection, "channel", channel)
                ContextHeadlessState.put(fixture.connection, "connection", connection)
                val gameMode = ContextHeadlessState.allocate(net.minecraft.client.multiplayer.MultiPlayerGameMode::class.java)
                ContextHeadlessState.put(gameMode, "localPlayerMode", net.minecraft.world.level.GameType.CREATIVE)
                client.gameMode = gameMode
                ContextHeadlessState.put(player, "abilities", net.minecraft.world.entity.player.Abilities())
                player.abilities.instabuild = true
                ContextHeadlessState.linkEquipment(player)
                player.inventory.setItem(0, ItemStack(net.minecraft.world.item.Items.APPLE))
                val session = ItemNbtEditor.capture()
                check(session.validate(session.originalText).count == 1)
                val durability = TagParser.parseCompoundFully("{id:'minecraft:diamond_sword',count:1,components:{max_damage:100,damage:80,custom_data:{keep:true}}}")
                val durabilityPatch = durability.get("components") as CompoundTag
                durabilityPatch.putInt("damage", 20)
                durabilityPatch.putInt("max_damage", 50)
                check(session.validate(durability.toString()).damageValue == 20)
                check(channel.outboundMessages().isEmpty())
                check(ItemStack.matches(player.mainHandItem, session.original))
                var cases = 0
                fun rejected(label: String, action: () -> Unit = { session.apply(session.originalText) }) {
                    val inventory = (0 until player.inventory.containerSize).map { player.inventory.getItem(it).copy() }
                    val carried = player.containerMenu.carried.copy()
                    val outbound = channel.outboundMessages().toList()
                    val failure = runCatching(action).exceptionOrNull()
                    check(failure is IllegalStateException || failure is IllegalArgumentException) { "$label: unexpected result: $failure" }
                    val expected = when (label) {
                        "selected slot", "stale stack" -> "Held item changed"
                        "survival permission", "creative ability" -> "Creative mode required"
                        "real container" -> "Close the open container"
                        "carried stack" -> "Clear the carried stack"
                        "off thread apply", "off thread capture" -> "client thread"
                        "disabled features" -> "enabled features"
                        "invalid draft" -> "32-bit integer"
                        else -> "World, connection or game mode changed"
                    }
                    check(failure?.message.orEmpty().contains(expected)) { "$label: wrong rejection: $failure" }
                    check(inventory.indices.all { ItemStack.matches(inventory[it], player.inventory.getItem(it)) }) { "$label changed inventory" }
                    check(ItemStack.matches(carried, player.containerMenu.carried)) { "$label changed cursor" }
                    check(channel.outboundMessages().toList() == outbound) { "$label sent an outbound message" }
                    cases++
                }
                rejected("invalid draft") { session.apply("{id:'minecraft:apple',count:1.5f}") }
                player.inventory.selectedSlot = 1
                rejected("selected slot")
                player.inventory.selectedSlot = 0
                player.inventory.setItem(0, ItemStack(net.minecraft.world.item.Items.STONE))
                rejected("stale stack")
                player.inventory.setItem(0, session.original)
                client.level = ContextHeadlessState.allocate(net.minecraft.client.multiplayer.ClientLevel::class.java)
                rejected("world identity")
                client.level = level
                client.player = ContextHeadlessState.allocate(net.minecraft.client.player.LocalPlayer::class.java)
                rejected("player identity")
                client.player = player
                ContextHeadlessState.put(player, "connection", ContextHeadlessState.allocate(net.minecraft.client.multiplayer.ClientPacketListener::class.java))
                rejected("connection identity")
                ContextHeadlessState.put(player, "connection", fixture.connection)
                client.gameMode = ContextHeadlessState.allocate(net.minecraft.client.multiplayer.MultiPlayerGameMode::class.java)
                rejected("game mode identity")
                client.gameMode = gameMode
                ContextHeadlessState.put(gameMode, "localPlayerMode", net.minecraft.world.level.GameType.SURVIVAL)
                rejected("changed mode")
                val survival = ItemNbtEditor.capture()
                rejected("survival permission") { survival.apply(survival.originalText) }
                ContextHeadlessState.put(gameMode, "localPlayerMode", net.minecraft.world.level.GameType.CREATIVE)
                player.abilities.instabuild = false
                rejected("creative ability")
                player.abilities.instabuild = true
                fixture.openChest()
                rejected("real container")
                fixture.closeChest()
                player.containerMenu.carried = ItemStack(net.minecraft.world.item.Items.STONE)
                rejected("carried stack")
                player.containerMenu.carried = ItemStack.EMPTY
                rejected("off thread apply") {
                    val error = java.util.concurrent.atomic.AtomicReference<Throwable?>()
                    val worker = Thread { try { session.apply(session.originalText) } catch (failure: Throwable) { error.set(failure) } }
                    worker.start()
                    worker.join()
                    throw (error.get() ?: AssertionError("Off-thread apply succeeded"))
                }
                rejected("off thread capture") {
                    val error = java.util.concurrent.atomic.AtomicReference<Throwable?>()
                    val worker = Thread { try { ItemNbtEditor.capture() } catch (failure: Throwable) { error.set(failure) } }
                    worker.start()
                    worker.join()
                    throw (error.get() ?: AssertionError("Off-thread capture succeeded"))
                }
                ContextHeadlessState.put(fixture.connection, "enabledFeatures", net.minecraft.world.flag.FeatureFlagSet.of())
                rejected("disabled features") { session.validate(session.originalText) }
                ContextHeadlessState.put(fixture.connection, "enabledFeatures", FeatureFlags.DEFAULT_FLAGS)
                val second = ItemNbtEditor.Session(client) { player.inventory.setItem(0, ItemStack(net.minecraft.world.item.Items.STONE)) }
                val outboundBefore = channel.outboundMessages().toList()
                val failed = runCatching { second.apply(second.originalText) }.exceptionOrNull()
                check(failed is IllegalStateException && failed.message == "Held item changed; reopen the editor")
                check(player.inventory.getItem(0).`is`(net.minecraft.world.item.Items.STONE))
                check(channel.outboundMessages().toList() == outboundBefore)
                player.inventory.setItem(0, session.original)
                val contextSecond = ItemNbtEditor.Session(client) { client.level = null }
                val contextFailure = runCatching { contextSecond.apply(contextSecond.originalText) }.exceptionOrNull()
                check(contextFailure is IllegalStateException && contextFailure.message == "World, connection or game mode changed; reopen the editor")
                check(ItemStack.matches(player.inventory.getItem(0), session.original))
                check(channel.outboundMessages().toList() == outboundBefore)
                client.level = level
                println("Second preflight: 2 synchronous post-validation mutations rejected; no apply-side inventory/outbound changes")
                channel.close().syncUninterruptibly()
                rejected("disconnected")
                println("Session guards: $cases rejection cases, unchanged inventory/cursor/outbound")
            } finally {
                channel.finishAndReleaseAll()
            }
        }
    }
}
