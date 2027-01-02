package zone.hory.spotlight.platform

import net.minecraft.SharedConstants
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.TagParser
import net.minecraft.server.Bootstrap
import zone.hory.spotlight.ui.ContextHeadlessState as HeadlessState

object ItemComponentDraftCheck {
    @JvmStatic fun main(args: Array<String>) {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
        var validations = 0
        val draft = ItemNbtEditor.ItemComponentDraft { text ->
            validations++
            ItemNbtEditor.decode(text)
        }
        val source = """{id:"minecraft:diamond_sword",Count:1b,extra:{keep:[I;1,2]},tag:{Damage:7,Unbreakable:1b,CustomModelData:42,Enchantments:[{id:"minecraft:sharpness",lvl:3s}],custom:{keep:"raw"}}}"""
        val before = TagParser.parseTag(source)
        fun rejects(message: String, action: () -> Any?) {
            val failure = runCatching(action).exceptionOrNull()
            check(failure != null && failure.message.orEmpty().contains(message)) { "Expected $message; got $failure" }
            check(TagParser.parseTag(source) == before)
        }
        check(!draft.supportsConsumable() && !draft.supportsItemModel())
        check(draft.itemModel(source) == null) // CustomModelData is not item_model.
        check(draft.consumableFields(source).isEmpty())
        for (id in listOf("minecraft:food", "minecraft:item_model", "minecraft:unbreakable", "mod:custom", "!minecraft:food", "bad id")) {
            check(!draft.componentEditable(id))
            rejects("1.20.1") { draft.componentValue(source, id) }
            rejects("1.20.1") { draft.withComponent(source, id, "{}") }
            rejects("1.20.1") { draft.withComponent(source, id, null) }
            rejects("1.20.1") { draft.withoutComponent(source, id) }
        }
        rejects("CustomModelData") { draft.withItemModel(source, "spotlight:model") }
        rejects("CustomModelData") { draft.withItemModel(source, null) }
        rejects("food behavior") { draft.withConsumable(source, mapOf("nutrition" to "8")) }
        rejects("food behavior") { draft.withConsumable(source, emptyMap()) }
        check(validations == 30)

        // Draft NBT edits preserve unrelated root data; native serialization need not.
        val edited = before.copy()
        edited.getCompound("tag").putBoolean("Unbreakable", false)
        edited.getCompound("tag").putInt("Damage", 9)
        val stack = ItemNbtEditor.decode(edited.toString())
        check(stack.damageValue == 9 && !stack.tag!!.getBoolean("Unbreakable"))
        check(stack.tag!!.getInt("CustomModelData") == 42)
        check(stack.tag!!.get("Enchantments") == before.getCompound("tag").get("Enchantments"))
        check(stack.tag!!.get("custom") == before.getCompound("tag").get("custom"))
        check(edited.get("extra") == before.get("extra"))
        check(ItemNbtEditor.decode(stack.save(CompoundTag()).toString()).tag == stack.tag)
        val count = TagParser.parseTag("""{id:"minecraft:stone",Count:2b,tag:{custom:"keep"}}""")
        check(ItemNbtEditor.decode(count.toString()).count == 2)
        count.putByte("Count", 64.toByte())
        check(ItemNbtEditor.decode(count.toString()).count == 64)
        count.putByte("Count", 65.toByte())
        check(runCatching { ItemNbtEditor.decode(count.toString()) }.isFailure)
        rejects("no data components") { draft.withComponent("""{id:"minecraft:stone",Count:1b,components:{}}""", "food", "{}") }
        rejects("Full stack requires") { draft.itemModel("{}") }
        rejects("Full stack requires") { draft.consumableFields("{}") }
        val guarded = ItemNbtEditor.ItemComponentDraft { error("Context changed") }
        for (operation in listOf<() -> Any?>(
            { guarded.componentValue(source, "food") },
            { guarded.withComponent(source, "food", null) },
            { guarded.withoutComponent(source, "food") },
            { guarded.itemModel(source) },
            { guarded.consumableFields(source) },
            { guarded.withItemModel(source, null) },
            { guarded.withConsumable(source, emptyMap()) },
        )) rejects("Context changed", operation)
        checkNestedStacks()
        checkInputLimits()
        checkSessionRejections()
        println("ItemComponentDraftCheck passed: legacy NBT, preservation, unsupported modern operations, validation delegation, input limits, Session rejections")
    }

    private fun checkNestedStacks() {
        fun rejects(action: () -> Any?) { check(runCatching(action).isFailure) }
        fun nested(owner: String, entry: String, indexed: Boolean = false): String {
            val field = if (owner == "crossbow") "ChargedProjectiles" else "Items"
            val contents = "$field:[$entry]"
            val tag = if (indexed) "BlockEntityTag:{$contents}" else contents
            return "{id:'minecraft:$owner',Count:1b,tag:{$tag}}"
        }
        for ((owner, indexed) in listOf("bundle" to false, "crossbow" to false, "chest" to true,
            "shulker_box" to true, "campfire" to true, "chiseled_bookshelf" to true)) {
            val slot = if (indexed) ",Slot:0b" else ""
            val valid = nested(owner, "{id:'minecraft:stone',Count:1b$slot,tag:{custom:{Count:1.5d,Slot:9999999999L}}}", indexed)
            ItemNbtEditor.decode(valid)
            for (bad in listOf("1.5d", "1.0f", "128", "256L", "1e999d", "-1e999f", "0b", "-1b")) {
                rejects { ItemNbtEditor.decode(nested(owner, "{id:'minecraft:stone',Count:$bad$slot}", indexed)) }
            }
            if (indexed) {
                ItemNbtEditor.decode(valid.replace("Slot:0b", "Slot:-1b")) // Unsigned byte slot 255, not gameplay capacity.
                for (bad in listOf("0.5d", "0.0f", "256", "4294967296L", "1e999d")) {
                    rejects { ItemNbtEditor.decode(valid.replace("Slot:0b", "Slot:$bad")) }
                }
                rejects { ItemNbtEditor.decode(valid.replace(",Slot:0b", "")) }
                rejects { ItemNbtEditor.decode(nested(owner, "{id:'minecraft:stone',Count:1b,Slot:0b},{id:'minecraft:apple',Count:1b,Slot:0b}", true)) }
            }
            rejects { ItemNbtEditor.decode(nested(owner, "1", indexed)) }
            rejects { ItemNbtEditor.decode(nested(owner, "{id:'minecraft:stone'$slot}", indexed)) }
        }
        val recursive = nested("bundle", "{id:'minecraft:crossbow',Count:1b,tag:{ChargedProjectiles:[{id:'minecraft:arrow',Count:1.5d}]}}")
        rejects { ItemNbtEditor.decode(recursive) }
        val opaque = """{id:'minecraft:stone',Count:1b,tag:{Items:[{id:'minecraft:stone',Count:1.5d}],ChargedProjectiles:[{Count:256L}],custom_data:{id:'minecraft:chest',Count:1.5d,Slot:256L,components:{damage:1.5d}},BlockEntityTag:{Items:[{Count:1.5d,Slot:256L}]},"mod:payload":{Count:1.5d,Slot:256L}}}"""
        val raw = TagParser.parseTag(opaque).getCompound("tag")
        check(ItemNbtEditor.decode(opaque).tag == raw)
        val moddedBlock = """{id:'minecraft:chest',Count:1b,tag:{BlockEntityTag:{id:'mod:custom',Items:[{Count:1.5d,Slot:256L}]}}}"""
        check(ItemNbtEditor.decode(moddedBlock).tag == TagParser.parseTag(moddedBlock).getCompound("tag"))
        // Nonfinite numbers remain forbidden globally, including otherwise opaque data.
        rejects { ItemNbtEditor.decode(opaque.replace("Count:1.5d", "Count:1e999d")) }
        val mixed = nested("bundle", "{id:'minecraft:stone',Count:1b,tag:{a:[I;" + List(4090) { "0" }.joinToString(",") +
            "],b:[" + List(4091) { "0" }.joinToString(",") + "]}}")
        ItemNbtEditor.decode(mixed) // Eleven nodes plus 8,181 primitive entries.
        rejects { ItemNbtEditor.decode(mixed.replace("a:[I;", "a:[I;0,")) }
    }

    private fun checkSessionRejections() {
        InventoryIndexClient().use { fixture ->
            val client = fixture.client
            val player = fixture.player
            val inventory = player.inventory
            val channel = io.netty.channel.embedded.EmbeddedChannel()
            val transport = net.minecraft.network.Connection(net.minecraft.network.protocol.PacketFlow.CLIENTBOUND)
            HeadlessState.put(transport, "channel", channel)
            HeadlessState.put(fixture.connection, "connection", transport)
            val mode = HeadlessState.allocate(net.minecraft.client.multiplayer.MultiPlayerGameMode::class.java)
            HeadlessState.put(mode, "minecraft", client)
            HeadlessState.put(mode, "connection", fixture.connection)
            HeadlessState.put(mode, "localPlayerMode", net.minecraft.world.level.GameType.CREATIVE)
            client.gameMode = mode
            HeadlessState.put(player, "abilities", net.minecraft.world.entity.player.Abilities())
            player.abilities.instabuild = true
            inventory.selected = 0
            inventory.setItem(0, net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.STONE))
            inventory.setItem(1, net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.APPLE, 2))
            val session = ItemNbtEditor.capture()
            val draft = session.originalText
            check(channel.isActive && channel.outboundMessages().isEmpty())
            check(session.componentIds().isEmpty() && !session.supportsConsumable() && !session.supportsItemModel())
            fun inventoryState() = inventory.save(net.minecraft.nbt.ListTag()).copy()
            fun rejected(name: String, message: String, action: () -> Any? = { session.apply(draft) }) {
                val before = inventoryState()
                val selected = inventory.selected
                val revisions = inventory.timesChanged
                val menu = player.containerMenu
                val carried = menu.carried.copy()
                val inventoryCarried = player.inventoryMenu.carried.copy()
                val outbound = channel.outboundMessages().toList()
                val failure = runCatching(action).exceptionOrNull()
                check(failure is IllegalStateException && failure.message.orEmpty().contains(message)) {
                    "$name: expected $message, got $failure"
                }
                check(inventoryState() == before && inventory.selected == selected && inventory.timesChanged == revisions) { "$name mutated inventory" }
                check(player.containerMenu === menu && net.minecraft.world.item.ItemStack.matches(menu.carried, carried) &&
                    net.minecraft.world.item.ItemStack.matches(player.inventoryMenu.carried, inventoryCarried)) { "$name mutated cursor/menu" }
                check(channel.outboundMessages().toList() == outbound) { "$name sent a packet" }
            }
            try {
                inventory.selected = 1
                rejected("slot", "Held item changed")
                inventory.selected = 0
                val original = inventory.getItem(0).copy()
                inventory.setItem(0, net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.DIRT))
                rejected("stack", "Held item changed")
                inventory.setItem(0, original.copy().also { it.count = 2 })
                rejected("count", "Held item changed")
                inventory.setItem(0, original.copy().also { it.orCreateTag.putString("custom", "changed") })
                rejected("tag", "Held item changed")
                inventory.setItem(0, original)
                client.player = HeadlessState.allocate(net.minecraft.client.player.LocalPlayer::class.java)
                rejected("player", "World, connection or game mode changed")
                client.player = player
                client.level = HeadlessState.allocate(net.minecraft.client.multiplayer.ClientLevel::class.java)
                rejected("world", "World, connection or game mode changed")
                client.level = fixture.level
                val other = HeadlessState.allocate(net.minecraft.client.multiplayer.ClientPacketListener::class.java)
                HeadlessState.put(player, "connection", other)
                rejected("connection", "World, connection or game mode changed")
                HeadlessState.put(player, "connection", fixture.connection)
                client.gameMode = HeadlessState.allocate(net.minecraft.client.multiplayer.MultiPlayerGameMode::class.java)
                rejected("game mode object", "World, connection or game mode changed")
                client.gameMode = mode
                HeadlessState.put(mode, "localPlayerMode", net.minecraft.world.level.GameType.SURVIVAL)
                rejected("changed mode", "World, connection or game mode changed")
                val survival = ItemNbtEditor.capture()
                rejected("captured survival", "Creative mode required") { survival.apply(draft) }
                HeadlessState.put(mode, "localPlayerMode", net.minecraft.world.level.GameType.CREATIVE)
                player.abilities.instabuild = false
                rejected("permission", "Creative mode required")
                player.abilities.instabuild = true
                fixture.openChest()
                rejected("container", "Close the open container")
                fixture.closeChest()
                player.inventoryMenu.carried = net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.APPLE)
                rejected("carried", "Empty the carried stack")
                player.inventoryMenu.carried = net.minecraft.world.item.ItemStack.EMPTY
                HeadlessState.put(fixture.connection, "enabledFeatures", net.minecraft.world.flag.FeatureFlags.DEFAULT_FLAGS)
                fun secondPreflight(name: String, message: String, alter: () -> Unit) {
                    var callbacks = 0
                    lateinit var afterInventory: net.minecraft.nbt.ListTag
                    var afterSelected = -1
                    var afterRevisions = -1
                    val menu = player.containerMenu
                    lateinit var afterCarried: net.minecraft.world.item.ItemStack
                    var afterOutbound: List<Any> = emptyList()
                    var afterLevel = client.level
                    val guarded = ItemNbtEditor.Session(client) {
                        callbacks++
                        alter()
                        afterInventory = inventoryState()
                        afterSelected = inventory.selected
                        afterRevisions = inventory.timesChanged
                        afterCarried = menu.carried.copy()
                        afterOutbound = channel.outboundMessages().toList()
                        afterLevel = client.level
                    }
                    val failure = runCatching { guarded.apply(guarded.originalText) }.exceptionOrNull()
                    check(callbacks == 1) { "$name did not reach the post-validation seam: $failure" }
                    check(failure is IllegalStateException && failure.message == message) { "$name: unexpected rejection: $failure" }
                    check(inventoryState() == afterInventory && inventory.selected == afterSelected && inventory.timesChanged == afterRevisions) {
                        "$name mutated inventory after injection"
                    }
                    check(client.level === afterLevel && client.player === player && client.gameMode === mode) { "$name changed context after injection" }
                    check(player.containerMenu === menu && net.minecraft.world.item.ItemStack.matches(menu.carried, afterCarried)) {
                        "$name mutated menu/cursor after injection"
                    }
                    check(channel.outboundMessages().toList() == afterOutbound) { "$name sent a packet after injection" }
                }
                try {
                    secondPreflight("second preflight item", "Held item changed; reopen the editor") {
                        inventory.setItem(0, net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.DIRT))
                    }
                } finally {
                    inventory.setItem(0, original.copy())
                }
                try {
                    secondPreflight("second preflight world", "World, connection or game mode changed; reopen the editor") {
                        client.level = null
                    }
                } finally {
                    client.level = fixture.level
                }
                val workerFailure = java.util.concurrent.atomic.AtomicReference<Throwable>()
                val worker = Thread {
                    try {
                        rejected("off-thread apply", "client thread")
                        rejected("off-thread capture", "client thread") { ItemNbtEditor.capture() }
                        rejected("off-thread validate", "client thread") { session.validate(draft) }
                    } catch (failure: Throwable) { workerFailure.set(failure) }
                }
                worker.start()
                worker.join(5000)
                check(!worker.isAlive) { "Session worker did not terminate" }
                workerFailure.get()?.let { throw it }
                channel.close().syncUninterruptibly()
                rejected("disconnected", "World, connection or game mode changed")
            } finally {
                client.player = player
                client.level = fixture.level
                client.gameMode = mode
                HeadlessState.put(player, "connection", fixture.connection)
                channel.finishAndReleaseAll()
            }
        }
    }

    private fun checkInputLimits() {
        fun rejects(action: () -> Any?) { check(runCatching(action).isFailure) }
        for (value in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            rejects { ItemNbtInputGuard.validateTag(net.minecraft.nbt.DoubleTag.valueOf(value)) }
            rejects { ItemNbtInputGuard.validateTag(net.minecraft.nbt.FloatTag.valueOf(value.toFloat())) }
        }
        ItemNbtInputGuard.validateTag(net.minecraft.nbt.DoubleTag.valueOf(Double.MAX_VALUE))
        fun listStack(size: Int) = "{id:'minecraft:stone',Count:1b,tag:{values:[" + List(size) { "0" }.joinToString(",") + "]}}"
        ItemNbtEditor.decode(listStack(8187)) // Five container/metadata nodes plus 8,187 entries.
        rejects { ItemNbtEditor.decode(listStack(8188)) }
        for ((type, zero) in listOf("B" to "0b", "I" to "0", "L" to "0L")) {
            fun arrayStack(size: Int) = "{id:'minecraft:stone',Count:1b,tag:{values:[$type;" + List(size) { zero }.joinToString(",") + "]}}"
            ItemNbtEditor.decode(arrayStack(8187))
            val over = arrayStack(8188)
            ItemNbtInputGuard.validate(over) // Demonstrated gap: within 32 KiB, above aggregate entry budget.
            rejects { ItemNbtEditor.decode(over) }
        }
        val aggregate = "{id:'minecraft:stone',Count:1b,tag:{a:[I;" + List(4093) { "0" }.joinToString(",") +
            "],b:[B;" + List(4093) { "0b" }.joinToString(",") + "]}}"
        ItemNbtEditor.decode(aggregate) // Six nodes plus 8,186 array elements.
        rejects { ItemNbtEditor.decode(aggregate.replace("a:[I;", "a:[I;0,")) }
        rejects { ItemNbtEditor.decode("{id:'minecraft:stone',Count:1b,tag:{value:1e999d}}") }
        rejects { ItemNbtEditor.decode("{id:'minecraft:stone',Count:1b,tag:{value:-1e999f}}") }
        var nested = CompoundTag()
        repeat(33) { nested = CompoundTag().also { parent -> parent.put("child", nested) } }
        rejects { ItemNbtInputGuard.validateTag(nested) }
        rejects { ItemNbtEditor.decode("{id:'minecraft:stone',Count:1b,tag:" + "{child:".repeat(33) + "0" + "}".repeat(33) + "}") }
        ItemNbtInputGuard.validate(" ".repeat(32 * 1024))
        rejects { ItemNbtInputGuard.validate(" ".repeat(32 * 1024 + 1)) }
        rejects { ItemNbtInputGuard.validate("é".repeat(16 * 1024 + 1)) }
        rejects { ItemNbtEditor.decode("{id:'minecraft:stone',Count:1}") } // Byte Count remains mandatory.
        rejects { ItemNbtEditor.decode("{id:'minecraft:stone',Count:1.0d}") }
        ItemNbtEditor.decode("""{id:'minecraft:stone',Count:1b,tag:{text:'[{"quoted"}]',count:1.5d,components:{custom:2}}}""")
        val expanding = "{id:'minecraft:stone',Count:1b,tag:{text:'\\'" + "\"".repeat(17000) + "'}}"
        ItemNbtInputGuard.validate(expanding) // Input fits; native SNBT escapes each double quote.
        val native = net.minecraft.world.item.ItemStack.of(TagParser.parseTag(expanding)).save(CompoundTag()).toString()
        check(native.toByteArray(Charsets.UTF_8).size > 32 * 1024)
        rejects { ItemNbtEditor.decode(expanding) }
        val draft = ItemNbtEditor.ItemComponentDraft(ItemNbtEditor::decode)
        rejects { draft.itemModel(expanding) } // Fixture uses the same guarded decode as Session.validate.
    }
}
