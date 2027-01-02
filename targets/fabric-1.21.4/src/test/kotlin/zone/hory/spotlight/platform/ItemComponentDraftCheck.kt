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

object ItemComponentDraftCheck {
    @JvmStatic fun main(args: Array<String>) {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
        val registries = VanillaRegistries.createLookup()
        val ops = registries.createSerializationContext(NbtOps.INSTANCE)
        fun validate(text: String): ItemStack {
            ItemNbtInputGuard.validate(text)
            val tag = TagParser.parseTag(text)
            ItemNbtInputGuard.validateTag(tag, stack = true)
            val stack = ItemStack.CODEC.parse(ops, tag).getOrThrow()
            require(!stack.isEmpty)
            ItemStack.STRICT_CODEC.encodeStart(ops, stack).getOrThrow()
            require(stack.count in 1..stack.maxStackSize && stack.isItemEnabled(FeatureFlags.DEFAULT_FLAGS))
            ItemNbtInputGuard.validate(ItemStack.CODEC.encodeStart(ops, stack).getOrThrow().toString())
            return stack
        }
        val draft = ItemNbtEditor.ItemComponentDraft(ops, ::validate)
        fun rejects(action: () -> Any?) { check(runCatching(action).isFailure) }
        fun root(text: String) = TagParser.parseTag(text)
        fun components(text: String) = root(text).get("components") as CompoundTag
        val source = """{id:"minecraft:apple",count:3,extra:{keep:[I;1,2]},components:{"minecraft:custom_data":{keep:"raw"},"!minecraft:lore":{},"minecraft:consumable":{consume_seconds:2.0f,animation:eat,sound:"minecraft:entity.generic.eat",on_consume_effects:[{type:"minecraft:apply_effects",effects:[{id:"minecraft:speed",duration:120,amplifier:1b}],probability:0.75f}],extra:"keep"}}}"""
        check(draft.withConsumable(source, emptyMap()) == source)
        val spaced = "  " + source + "  "
        val unchangedFields = draft.consumableFields(spaced).filterKeys { it in setOf("nutrition", "seconds", "saturation") }
        check(draft.withConsumable(spaced, unchangedFields) == spaced) { "No-op fields changed source: " + unchangedFields }
        val noFood = """{id:'minecraft:stone',count:1,components:{'!minecraft:food':{}}}"""
        check(draft.withConsumable(noFood, emptyMap()) == noFood)
        for (value in listOf("1.5f", "2147483648L")) {
            rejects { validate("{id:'minecraft:stone',count:$value}") }
            for (id in listOf("max_stack_size", "max_damage", "damage", "repair_cost")) {
                rejects { draft.withComponent(source, id, value) }
                rejects { validate("{id:'minecraft:stone',count:1,components:{'$id':$value}}") }
            }
            rejects { draft.withComponent(source, "food", "{nutrition:$value,saturation:0.3f}") }
            rejects { validate("{id:'minecraft:apple',count:1,components:{food:{nutrition:$value,saturation:0.3f}}}") }
        }
        for (number in listOf(net.minecraft.nbt.FloatTag.valueOf(Float.NaN),
            net.minecraft.nbt.FloatTag.valueOf(Float.POSITIVE_INFINITY),
            net.minecraft.nbt.DoubleTag.valueOf(Double.NEGATIVE_INFINITY))) {
            val nested = CompoundTag().also { it.put("number", number) }
            rejects { ItemNbtInputGuard.validateTag(nested) }
        }
        // Root compound, list and 8190 elements exactly fill the 8192-entry budget.
        val entries = "{x:[" + List(8190) { "0" }.joinToString(",") + "]}"
        ItemNbtInputGuard.validateTag(root(entries))
        val tooManyEntries = "{x:[" + List(8191) { "0" }.joinToString(",") + "]}"
        rejects { ItemNbtInputGuard.validateTag(root(tooManyEntries)) }
        rejects { draft.withComponent(source, "custom_data", tooManyEntries) }
        rejects { validate("{id:'minecraft:stone',count:1,components:{custom_data:$tooManyEntries}}") }
        val deep = CompoundTag()
        var child = deep
        repeat(zone.hory.spotlight.core.NbtCompletion.MAX_DEPTH + 1) {
            val next = CompoundTag()
            child.put("x", next)
            child = next
        }
        rejects { ItemNbtInputGuard.validateTag(deep) }
        for (array in listOf("[B;" + List(4094) { "0b" }.joinToString(",") + "]",
            "[I;" + List(4094) { "0" }.joinToString(",") + "]",
            "[L;" + List(4094) { "0L" }.joinToString(",") + "]")) {
            val aggregate = "{a:$array,b:$array,c:0}"
            ItemNbtInputGuard.validateTag(root(aggregate))
            rejects { ItemNbtInputGuard.validateTag(root("{a:$array,b:$array,c:0,d:0}")) }
            rejects { draft.withComponent(source, "custom_data", "{a:$array,b:$array,c:0,d:0}") }
        }
        for ((id, value) in listOf(
            "food" to "{nutrition:1,saturation:0.3f,effects:[{effect:{id:'spotlight:missing'},probability:1.0f}]}",
            "container" to "[{slot:0,item:{id:'spotlight:missing',count:1}}]",
            "enchantments" to "{levels:{'spotlight:missing':1}}")) {
            if (id != "food") rejects { draft.withComponent(source, id, value) }
        }
        rejects { validate("{id:'minecraft:apple',count:1,components:{'!minecraft:food':1}}") }
        rejects { draft.withComponent(source, "damage", "-1") }
        rejects { draft.withComponent(source, "max_damage", "0") }
        val aliasSource = """{id:'minecraft:apple',count:1,components:{food:{nutrition:2,saturation:0.1f},'!minecraft:food':{},'minecraft:custom_data':{keep:1}}}"""
        val aliasReset = draft.withComponent(aliasSource, "food", null)
        check(draft.componentValue(aliasReset, "food") == draft.componentValue("{id:'minecraft:apple',count:1}", "food"))
        val removedFood = draft.withoutComponent(source, "food")
        check(draft.withConsumable(removedFood, emptyMap()) == removedFood)
        check(validate(draft.withConsumable(removedFood, mapOf("nutrition" to "6"))).get(DataComponents.FOOD)!!.nutrition() == 6)
        val interactions = draft.withComponent(draft.withComponent(source, "use_remainder", "{id:'minecraft:bowl',count:1}"),
            "use_cooldown", "{seconds:2.0f,cooldown_group:'spotlight:food'}")
        val interactionsChanged = draft.withConsumable(interactions, mapOf("nutrition" to "9"))
        for (id in listOf("use_remainder", "use_cooldown")) {
            check(draft.componentValue(interactionsChanged, id) == draft.componentValue(interactions, id))
        }
        val noConsumable = draft.withoutComponent(interactions, "consumable")
        check(draft.withConsumable(noConsumable, emptyMap()) == noConsumable)
        check(draft.componentValue(draft.withConsumable(noConsumable, mapOf("seconds" to "1")), "consumable") != null)
        val exactPatch = """  {id:'minecraft:apple',count:1,components:{enchantment_glint_override:1b,custom_data:{count:1.5f,components:{damage:2.5f}}}}  """
        check(draft.withComponent(exactPatch, "enchantment_glint_override", "true") == exactPatch)
        val opaque = "{id:'minecraft:stone',count:1,components:{custom_data:{id:'minecraft:stone',count:1.5f,slot:2.5f,components:{damage:3.5f,max_damage:4.5f,max_stack_size:5.5f,food:{nutrition:6.5f}}}}}"
        check(draft.withConsumable(opaque, emptyMap()) == opaque)
        fun nested(component: String, item: String): String = when (component) {
            "container" -> "[{slot:0,item:$item}]"
            "bundle_contents", "charged_projectiles" -> "[$item]"
            "food" -> "{nutrition:1,saturation:0.3f,using_converts_to:$item}"
            else -> item
        }
        val stackComponents = listOf("container", "bundle_contents", "charged_projectiles", "use_remainder")
        for (component in stackComponents) {
            for (bad in listOf("{id:'minecraft:stone',count:1.5f}",
                "{id:'minecraft:stone',count:2147483648L}",
                "{id:'minecraft:stone',count:1,components:{damage:1.5f}}",
                "{id:'minecraft:stone',count:1,components:{max_damage:1.5f}}",
                "{id:'minecraft:stone',count:1,components:{max_stack_size:1.5f}}",
                "{id:'minecraft:stone',count:1,components:{food:{nutrition:1.5f,saturation:0.3f}}}")) {
                val value = nested(component, bad)
                rejects { draft.withComponent(source, component, value) }
                rejects { validate("{id:'minecraft:stone',count:1,components:{'$component':$value}}") }
            }
            val integral = nested(component, "{id:'minecraft:stone',count:1.0f}")
            ItemNbtInputGuard.validateComponent(component, TagParser(com.mojang.brigadier.StringReader(integral)).readValue())
        }
        for (slot in listOf("0.5f", "2147483648L")) {
            rejects { draft.withComponent(source, "container", "[{slot:$slot,item:{id:'minecraft:stone',count:1}}]") }
        }
        // Numeric policy accepts exactly integral finite floats; codecs still enforce native ranges.
        ItemNbtInputGuard.validateTag(root("{id:'minecraft:stone',count:1.0f,components:{damage:0.0f,max_damage:1.0f,max_stack_size:1.0f,food:{nutrition:1.0f,saturation:0.3f}}}"), stack = true)
        val before = root(source)
        val original = validate(source)
        val ids = draft.componentIds()
        check(ids == BuiltInRegistries.DATA_COMPONENT_TYPE.keySet().map { it.toString() }.sorted())
        check("minecraft:creative_slot_lock" in ids)
        for (id in ids) check(draft.componentEditable(id) ==
            (BuiltInRegistries.DATA_COMPONENT_TYPE.getOptional(net.minecraft.resources.ResourceLocation.parse(id)).orElseThrow().codec() != null))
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
        check(draft.componentValue(source, "minecraft:creative_slot_lock") == null)
        rejects { draft.withComponent(source, "minecraft:max_stack_size", "100") }
        rejects { draft.withComponent(source, "minecraft:custom_data", "{x:" + "[".repeat(33) + "]".repeat(33) + "}") }
        rejects { draft.withComponent(source, "minecraft:custom_data", "{x:'" + "é".repeat(17000) + "'}") }
        rejects { validate("{id:'minecraft:diamond_sword',count:1,components:{'minecraft:max_stack_size':2}}") }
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

        rejects { draft.withItemModel(source, "bad model") }
        val customModel = draft.withComponent(source, "custom_model_data", "{floats:[7.0f]}")
        check(draft.itemModel(customModel) == draft.itemModel(source))
        val customModelChanged = draft.withItemModel(customModel, "spotlight:independent")
        check(components(customModelChanged).get("minecraft:custom_model_data") == components(customModel).get("minecraft:custom_model_data"))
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
        check(draft.itemModel(draft.withComponent(aliases, "item_model", null)) == modelDefault)
        val aliasRemoved = components(draft.withoutComponent(aliases, "item_model"))
        check(aliasRemoved.get("item_model") == null && aliasRemoved.get("minecraft:item_model") == null)
        check(aliasRemoved.get("!minecraft:item_model") == CompoundTag())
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
        sessionGuards()
        println("ItemComponentDraftCheck passed")
    }
    private fun sessionGuards() {
        InventoryIndexClient().use { fixture ->
            val client = fixture.client
            val player = fixture.player
            val registries = VanillaRegistries.createLookup()
            val builtIn = fixture.level.registryAccess()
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
            zone.hory.spotlight.ui.ContextHeadlessState.put(fixture.connection, "registryAccess", access)
            zone.hory.spotlight.ui.ContextHeadlessState.put(fixture.level, "registryAccess", access)
            zone.hory.spotlight.ui.ContextHeadlessState.put(fixture.connection, "enabledFeatures", FeatureFlags.DEFAULT_FLAGS)
            val connection = net.minecraft.network.Connection(net.minecraft.network.protocol.PacketFlow.CLIENTBOUND)
            val channel = io.netty.channel.embedded.EmbeddedChannel()
            try {
                zone.hory.spotlight.ui.ContextHeadlessState.put(connection, "channel", channel)
                zone.hory.spotlight.ui.ContextHeadlessState.put(fixture.connection, "connection", connection)
                val mode = zone.hory.spotlight.ui.ContextHeadlessState.allocate(net.minecraft.client.multiplayer.MultiPlayerGameMode::class.java)
                zone.hory.spotlight.ui.ContextHeadlessState.put(mode, "localPlayerMode", net.minecraft.world.level.GameType.CREATIVE)
                client.gameMode = mode
                zone.hory.spotlight.ui.ContextHeadlessState.put(player, "abilities", net.minecraft.world.entity.player.Abilities())
                player.abilities.instabuild = true
                player.inventory.selected = 0
                player.inventory.setItem(0, ItemStack(net.minecraft.world.item.Items.APPLE))
                val session = ItemNbtEditor.capture()
                val draft = session.withComponent(session.originalText, "enchantment_glint_override", "true")
                fun rejected(label: String, action: () -> Unit) {
                    val inventory = (0 until player.inventory.containerSize).map { player.inventory.getItem(it).copy() }
                    val carried = player.containerMenu.carried.copy()
                    val outbound = channel.outboundMessages().toList()
                    val failure = runCatching(action).exceptionOrNull()
                    check(failure is IllegalStateException) { "$label: expected guard rejection, got $failure" }
                    check((inventory.indices).all { ItemStack.matches(inventory[it], player.inventory.getItem(it)) }) { "$label changed inventory" }
                    check(ItemStack.matches(carried, player.containerMenu.carried)) { "$label changed carried stack" }
                    check(channel.outboundMessages().toList() == outbound) { "$label sent outbound message" }
                }
                player.inventory.selected = 1
                rejected("hotbar") { session.apply(draft) }
                player.inventory.selected = 0
                player.inventory.setItem(0, ItemStack(net.minecraft.world.item.Items.STONE))
                rejected("stale stack") { session.apply(draft) }
                player.inventory.setItem(0, session.original)
                client.level = null
                rejected("world") { session.apply(draft) }
                client.level = fixture.level
                client.player = null
                rejected("player") { session.apply(draft) }
                client.player = player
                zone.hory.spotlight.ui.ContextHeadlessState.put(player, "connection",
                    zone.hory.spotlight.ui.ContextHeadlessState.allocate(net.minecraft.client.multiplayer.ClientPacketListener::class.java))
                rejected("connection") { session.apply(draft) }
                zone.hory.spotlight.ui.ContextHeadlessState.put(player, "connection", fixture.connection)
                client.gameMode = zone.hory.spotlight.ui.ContextHeadlessState.allocate(net.minecraft.client.multiplayer.MultiPlayerGameMode::class.java)
                rejected("mode identity") { session.apply(draft) }
                client.gameMode = mode
                zone.hory.spotlight.ui.ContextHeadlessState.put(mode, "localPlayerMode", net.minecraft.world.level.GameType.SURVIVAL)
                rejected("changed mode") { session.apply(draft) }
                val survival = ItemNbtEditor.capture()
                rejected("survival") { survival.apply(survival.originalText) }
                zone.hory.spotlight.ui.ContextHeadlessState.put(mode, "localPlayerMode", net.minecraft.world.level.GameType.CREATIVE)
                player.abilities.instabuild = false
                rejected("abilities") { session.apply(draft) }
                player.abilities.instabuild = true
                fixture.openChest()
                rejected("container") { session.apply(draft) }
                fixture.closeChest()
                player.containerMenu.carried = ItemStack(net.minecraft.world.item.Items.STONE)
                rejected("carried") { session.apply(draft) }
                player.containerMenu.carried = ItemStack.EMPTY
                val worker = Thread {
                    rejected("off-thread apply") { session.apply(draft) }
                    rejected("off-thread validate") { session.validate(draft) }
                    rejected("off-thread capture") { ItemNbtEditor.capture() }
                }
                val workerFailure = java.util.concurrent.atomic.AtomicReference<Throwable>()
                worker.uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, failure -> workerFailure.set(failure) }
                worker.start()
                worker.join()
                workerFailure.get()?.let { throw it }
                zone.hory.spotlight.ui.ContextHeadlessState.put(fixture.connection, "enabledFeatures", net.minecraft.world.flag.FeatureFlagSet.of())
                check(runCatching { session.validate(draft) }.isFailure) { "Disabled item features accepted" }
                zone.hory.spotlight.ui.ContextHeadlessState.put(fixture.connection, "enabledFeatures", FeatureFlags.DEFAULT_FLAGS)
                fun secondPreflight(label: String, message: String, alter: () -> Unit) {
                    var injected = false
                    var inventoryAfter: List<ItemStack> = emptyList()
                    var outboundAfter: List<Any> = emptyList()
                    var carriedAfter = ItemStack.EMPTY
                    val second = ItemNbtEditor.Session(client) {
                        alter()
                        injected = true
                        inventoryAfter = (0 until player.inventory.containerSize).map { player.inventory.getItem(it).copy() }
                        carriedAfter = player.containerMenu.carried.copy()
                        outboundAfter = channel.outboundMessages().toList()
                    }
                    val failure = runCatching { second.apply(second.originalText) }.exceptionOrNull()
                    check(injected) { "$label did not reach post-validation hook: $failure" }
                    check(failure is IllegalStateException && failure.message == message) { "$label: unexpected rejection: $failure" }
                    check(inventoryAfter.indices.all { ItemStack.matches(inventoryAfter[it], player.inventory.getItem(it)) }) {
                        "$label changed inventory after injection"
                    }
                    check(ItemStack.matches(carriedAfter, player.containerMenu.carried)) { "$label changed carried stack after injection" }
                    check(channel.outboundMessages().toList() == outboundAfter) { "$label sent outbound message after injection" }
                }
                secondPreflight("second preflight held item", "Held item changed; reopen the editor") {
                    player.inventory.setItem(0, ItemStack(net.minecraft.world.item.Items.STONE))
                }
                player.inventory.setItem(0, session.original)
                try {
                    secondPreflight("second preflight context", "World, connection or game mode changed; reopen the editor") {
                        client.level = null
                    }
                } finally {
                    client.level = fixture.level
                }
                channel.close().syncUninterruptibly()
                rejected("disconnected") { session.apply(draft) }
            } finally {
                channel.finishAndReleaseAll()
            }
        }
    }

}
