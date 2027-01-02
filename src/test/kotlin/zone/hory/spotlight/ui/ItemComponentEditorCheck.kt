package zone.hory.spotlight.ui

import com.mojang.blaze3d.platform.InputConstants
import io.netty.channel.embedded.EmbeddedChannel
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.EditBox
import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.input.KeyEvent
import net.minecraft.client.multiplayer.MultiPlayerGameMode
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.data.registries.VanillaRegistries
import net.minecraft.network.Connection
import net.minecraft.network.chat.Component
import net.minecraft.network.protocol.PacketFlow
import net.minecraft.world.flag.FeatureFlags
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.level.GameType
import zone.hory.spotlight.platform.InventoryIndexClient
import zone.hory.spotlight.platform.ItemNbtEditor


object ItemComponentEditorCheck {
    @JvmStatic fun main(args: Array<String>) {
        val ids = listOf("minecraft:food", "minecraft:enchantment_glint_override", "minecraft:custom_name")
        check(searchComponentIds("glint overide", ids).first() == "minecraft:enchantment_glint_override")
        check(searchComponentIds("custm name", ids).first() == "minecraft:custom_name")
        check(searchComponentIds("", ids) == ids)
        val calls = mutableListOf<String>()
        val set: (String, String, String?) -> String = { draft, id, value -> calls += "set:$draft:$id:$value"; "next" }
        val remove: (String, String) -> String = { draft, id -> calls += "remove:$draft:$id"; "removed" }
        check(componentActionDraft(ItemComponentAction.SET, "draft", "id", "1b", set, remove) == "next")
        check(calls.removeLast() == "set:draft:id:1b")
        check(componentActionDraft(ItemComponentAction.REMOVE, "draft", "id", "invalid", set, remove) == "removed")
        check(calls.removeLast() == "remove:draft:id")
        componentActionDraft(ItemComponentAction.RESET, "draft", "id", "invalid", set, remove)
        check(calls.removeLast() == "set:draft:id:null")
        check(runCatching { componentActionDraft(ItemComponentAction.SET, "draft", "runtime", "{}", set, remove, editable = false) }.isFailure)
        check(calls.isEmpty())
        check(runCatching { requireCurrentComponentDraft("old", "new") }.isFailure)
        requireCurrentComponentDraft("same", "same")
        var draft = "{unknown:1s}"
        val field = "not an integer"
        runCatching { draft = ItemComponentForms.scalar("int", field) }
        check(draft == "{unknown:1s}" && field == "not an integer")
        fixtureChecks()
        println("ItemComponentEditorCheck passed")
    }

    private fun fixtureChecks() {
        net.minecraft.SharedConstants.tryDetectVersion()
        net.minecraft.server.Bootstrap.bootStrap()
        InventoryIndexClient().use { fixture ->
            val client = fixture.client
            val player = fixture.player
            val level = fixture.level
            ContextHeadlessState.install(client)
            client.player = player
            client.level = level
            val registries = VanillaRegistries.createWorldLookup()
            BuiltInRegistries.DATA_COMPONENT_INITIALIZERS.build(registries).forEach { it.apply() }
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
            ContextHeadlessState.put(fixture.connection, "registryAccess", access)
            ContextHeadlessState.put(level, "registryAccess", access)
            ContextHeadlessState.put(fixture.connection, "enabledFeatures", FeatureFlags.DEFAULT_FLAGS)
            val connection = Connection(PacketFlow.CLIENTBOUND)
            val channel = EmbeddedChannel()
            ContextHeadlessState.put(connection, "channel", channel)
            ContextHeadlessState.put(fixture.connection, "connection", connection)
            val gameMode = ContextHeadlessState.allocate(MultiPlayerGameMode::class.java)
            ContextHeadlessState.put(gameMode, "localPlayerMode", GameType.SURVIVAL)
            client.gameMode = gameMode
            ContextHeadlessState.put(player, "abilities", net.minecraft.world.entity.player.Abilities())
            ContextHeadlessState.linkEquipment(player)
            player.inventory.setItem(0, ItemStack(Items.APPLE))
            val session = ItemNbtEditor.capture()
            val original = session.originalText
            val swordDraft = "{id:\"minecraft:diamond_sword\",count:1}"
            check(session.componentSuitability(swordDraft, "minecraft:block_state") != null)
            check(session.componentSuitability(swordDraft, "minecraft:block_entity_data") != null)
            check(session.componentSuitability(swordDraft, "minecraft:container") != null)
            check(session.componentEditable("minecraft:container"))
            check(session.componentSuitability("{id:\"minecraft:chest\",count:1}", "minecraft:container") == null)
            check(session.componentEditable("minecraft:block_entity_data"))
            check(session.componentSuitability(original, "minecraft:custom_name") == null)
            for (component in listOf("container_loot", "lock", "profile", "written_book_content", "map_id", "fireworks", "bees", "pot_decorations", "banner_patterns", "dyed_color")) {
                check(session.componentSuitability(swordDraft, "minecraft:" + component) != null) { "Missing suitability hint: " + component }
            }
            for (component in listOf("custom_data", "lore", "food", "max_damage", "attribute_modifiers")) {
                check(session.componentSuitability(swordDraft, "minecraft:" + component) == null) { "General-purpose component incorrectly discouraged: " + component }
            }
            check(session.componentSuitability("{id:\"minecraft:enchanting_table\",count:1}", "minecraft:container") != null)
            check(session.componentSuitability("{id:\"minecraft:leather_chestplate\",count:1}", "minecraft:dyed_color") == null)
            check(session.componentSuitability("{id:\"minecraft:oak_sign\",count:1}", "minecraft:block_entity_data") == null)



            val preservationSource = session.withComponent(original, "minecraft:custom_data", "{untouched:7}")
            val toggledPreservingData = session.toggleFlag(preservationSource, "always_edible").first
            check(session.componentValue(toggledPreservingData, "minecraft:custom_data") == session.componentValue(preservationSource, "minecraft:custom_data"))
            check(session.validate(toggledPreservingData).count == session.validate(preservationSource).count)
            val (alwaysDraft, alwaysEnabled) = session.toggleFlag(original, "always_edible")
            check(alwaysEnabled && session.consumableFields(alwaysDraft)["always_eat"] == "true")
            val (ordinaryDraft, ordinaryEnabled) = session.toggleFlag(alwaysDraft, "always_edible")
            check(!ordinaryEnabled && session.consumableFields(ordinaryDraft)["always_eat"] == "false")
            val (hiddenDraft, tooltipVisible) = session.toggleFlag(original, "tooltip")
            check(!tooltipVisible)
            check(session.toggleFlag(hiddenDraft, "tooltip").second)
            val notFood = "{id:\"minecraft:stone\",count:1}"
            check(runCatching { session.toggleFlag(notFood, "always_edible") }.isFailure)
            check(runCatching { session.toggleFlag(original, "unknown") }.isFailure)
            val (glidingDraft, glidingEnabled) = session.toggleFlag(original, "gliding")
            check(glidingEnabled && session.componentValue(glidingDraft, "minecraft:glider") != null)
            val (notGlidingDraft, notGlidingEnabled) = session.toggleFlag(glidingDraft, "gliding")
            check(!notGlidingEnabled && session.componentValue(notGlidingDraft, "minecraft:glider") == null)
            val (particlesDraft, particlesEnabled) = session.toggleFlag(original, "consume_particles")
            check(!particlesEnabled && session.consumableFields(particlesDraft)["particles"] == "false")
            check(session.toggleFlag(particlesDraft, "consume_particles").second)
            check(runCatching { session.toggleFlag(notFood, "consume_particles") }.isFailure)

            val held = player.mainHandItem.copy()
            val parent = object : Screen(Component.literal("Parent")) {}
            var saved: String? = null
            var saves = 0
            fun key(screen: Screen, code: Int, modifiers: Int = 0) = screen.keyPressed(KeyEvent(code, when (code) { InputConstants.KEY_TAB -> InputConstants.KEYCODE_TAB; InputConstants.KEY_RETURN -> InputConstants.KEYCODE_RETURN; InputConstants.KEY_NUMPADENTER -> InputConstants.KEYCODE_NUMPADENTER; else -> 0 }, modifiers, false))
            fun button(screen: Screen, label: String) = screen.children().filterIsInstance<Button>().single { it.message.string == label }
            fun press(screen: Screen, label: String) { button(screen, label).onPress(KeyEvent(InputConstants.KEY_RETURN, 0, 0, false)) }
            fun open(id: String, initial: String = original): Screen {
                openItemComponentEditor(parent, session, initial, id) { saved = it; saves++ }
                return client.gui.screen()!!
            }
            val glint = open("minecraft:enchantment_glint_override")
            check(glint is ItemQuickEditScreen)
            check(glint.children().filterIsInstance<EditBox>().isEmpty())
            check(glint.children().filterIsInstance<Button>().any { it.message.string.startsWith("Glint: ") })
            glint.onClose()
            val tree = ItemNbtTreeScreen(parent, session, original) {}
            fixture.initScreen(tree, 800, 480)
            val treeField = tree.children().filterIsInstance<EditBox>().first()
            val treeFieldName = treeField.message.string
            treeField.value = "invalid["
            check(tree.children().filterIsInstance<Button>().none { it.message.string in listOf("Previous", "Next") })
            fixture.initScreen(tree, 800, 240)
            key(tree, InputConstants.KEY_PAGEDOWN)
            key(tree, InputConstants.KEY_PAGEUP)
            fixture.initScreen(tree, 800, 480)
            check(tree.children().filterIsInstance<EditBox>().single { it.message.string == treeFieldName }.value == "invalid[")
            press(tree, "Collapse all")
            check(tree.children().filterIsInstance<EditBox>().isEmpty())
            press(tree, "▶ Item /")
            press(tree, "Expand all")
            check(tree.children().filterIsInstance<EditBox>().single { it.message.string == treeFieldName }.value == "invalid[")
            val rootBranch = button(tree, "▼ Item /")
            tree.setFocused(rootBranch)
            key(tree, InputConstants.KEY_LEFT)
            check(tree.children().filterIsInstance<EditBox>().isEmpty())
            key(tree, InputConstants.KEY_RIGHT)
            press(tree, "Expand all")
            check(tree.children().filterIsInstance<EditBox>().any { it.value == "invalid[" })
            val browser = open("")
            val search = browser.children().filterIsInstance<EditBox>().single()
            search.value = "minecraft:repair_cost"
            check(browser.children().filterIsInstance<Button>().none { it.message.string == "Search" })
            check(browser.children().filterIsInstance<EditBox>().single() === search)
            search.value = "repair cst"
            check(browser.children().filterIsInstance<Button>().any { it.message.string == "minecraft:repair_cost" })
            search.value = "minecraft:repair_cost"
            check(browser.children().filterIsInstance<EditBox>().single() === search)
            press(browser, "minecraft:repair_cost")
            val child = client.gui.screen()!!
            child.onClose()
            if (client.gui.screen() is ConfirmSpotlightScreen) press(client.gui.screen()!!, "Discard")
            check(client.gui.screen() === browser && saves == 0)
            check(browser.children().filterIsInstance<EditBox>().single().value == "minecraft:repair_cost")
            press(browser, "minecraft:repair_cost")
            val edit = client.gui.screen()!!
            fixture.initScreen(edit, 320, 240)
            val controls = edit.children().filterIsInstance<net.minecraft.client.gui.components.AbstractWidget>()
            check(controls.any { it.message.string == "Set override" })
            check(controls.any { it.message.string == "Back" })
            controls.forEachIndexed { index, widget ->
                check(widget.x >= 0 && widget.y >= 0 && widget.x + widget.width <= 320 && widget.y + widget.height <= 240)
                controls.drop(index + 1).forEach { other ->
                    check(widget.x + widget.width <= other.x || other.x + other.width <= widget.x ||
                        widget.y + widget.height <= other.y || other.y + other.height <= widget.y) { "Overlapping compact component controls" }
                }
            }
            check(edit.children().filterIsInstance<EditBox>().isNotEmpty()) {
                edit.javaClass.declaredFields.filter { it.name in listOf("error", "value", "advanced", "id") }.joinToString { it.isAccessible = true; it.name + "=" + it.get(edit) } +
                    " controls=" + edit.children().filterIsInstance<Button>().map { it.message.string }
            }
            check(edit.children().filterIsInstance<Button>().none {
                it.message.string == "Add typed value" || it.message.string.startsWith("Type:") || it.message.string.startsWith("Field:")
            })
            val raw = edit.children().filterIsInstance<EditBox>().first()
            val guard = edit.javaClass.getDeclaredMethod("childGuard").apply { isAccessible = true }.invoke(edit) as Function0<*>
            guard.invoke()
            val previous = raw.value
            raw.value = "3"
            raw.value = previous
            check(runCatching { guard.invoke() }.isFailure) { "Child picker accepted an outdated revision" }
            raw.value = "invalid["
            fixture.initScreen(edit, 800, 360)
            check(edit.children().filterIsInstance<EditBox>().first().value == "invalid[")
            fixture.initScreen(edit, 320, 200)
            fixture.initScreen(edit, 800, 360)
            check(edit.children().filterIsInstance<EditBox>().first().value == "invalid[")
            press(edit, "Set override")
            check(saves == 0 && client.gui.screen() === edit)
            val input = edit.children().filterIsInstance<EditBox>().first()
            edit.setFocused(input)
            val first = edit.focused
            key(edit, InputConstants.KEY_TAB)
            check(edit.focused !== first)
            key(edit, InputConstants.KEY_TAB, 1)
            check(edit.focused === first)
            edit.onClose()
            val confirm = client.gui.screen()!!
            confirm.onClose()
            check(client.gui.screen() === edit && edit.children().filterIsInstance<EditBox>().first().value == "invalid[")
            edit.children().filterIsInstance<EditBox>().first().value = "2"
            edit.setFocused(edit.children().filterIsInstance<EditBox>().first())
            key(edit, InputConstants.KEY_RETURN)
            check(saves == 1 && client.gui.screen() === parent)
            press(edit, "Set override")
            check(saves == 1)
            check(session.componentValue(saved!!, "minecraft:repair_cost") != null)
            saved = null
            val missing = open("minecraft:use_cooldown")
            check(missing.children().filterIsInstance<EditBox>().any { it.value == "1" || it.value == "1.0" })
            press(missing, "Set override")
            check(session.componentValue(saved!!, "minecraft:use_cooldown") != null && client.gui.screen() === parent)
            val rawSource = "{id:\"minecraft:apple\",count:1,components:{\"minecraft:consumable\":{consume_seconds:1f,extra:\"keep\"}}}"
            val preserving = open("minecraft:consumable", rawSource)
            press(preserving, "Use draft")
            check(ItemComponentForms.componentOverride(saved!!, "minecraft:consumable")?.contains("extra") == true)
            val loadedDefault = open("minecraft:tool")
            check(loadedDefault.children().filterIsInstance<Button>().none { it.message.string in listOf("Add entry", "Add named entry", "×") })
            check(loadedDefault.children().filterIsInstance<Button>().any { it.message.string == "rules" })
            press(loadedDefault, "rules")
            check(loadedDefault.children().filterIsInstance<Button>().any { it.message.string == "Add rule" })
            press(loadedDefault, "Add rule")
            check(loadedDefault.children().filterIsInstance<Button>().none { it.message.string == "×" })
            check(loadedDefault.children().filterIsInstance<Button>().any { it.message.string == "blocks" })
            check(loadedDefault.children().filterIsInstance<Button>().any { it.message.string == "speed · not set" })
            check(loadedDefault.children().filterIsInstance<Button>().any { it.message.string == "correct for drops · not set" })
            press(loadedDefault, "Up")
            check(loadedDefault.children().filterIsInstance<Button>().any { it.message.string == "Rule 1" })
            press(loadedDefault, "Set override")
            check(session.componentValue(saved!!, "minecraft:tool") != null)
            check(ItemStack.matches(player.mainHandItem, held) && channel.outboundMessages().isEmpty())
            val optionalSource = session.withComponent(original, "minecraft:potion_contents", "{}")
            var optionalSaved: String? = null
            openItemComponentFields(parent, session, optionalSource, "minecraft:potion_contents") { optionalSaved = it }
            val optionalEditor = client.gui.screen()!!
            check(optionalEditor.children().filterIsInstance<Button>().any { it.message.string == "custom color · not set" })
            check(optionalEditor.javaClass.getDeclaredField("value").apply { isAccessible = true }.get(optionalEditor) == "{}")
            press(optionalEditor, "custom color · not set")
            val optionalValue = optionalEditor.javaClass.getDeclaredField("value").apply { isAccessible = true }.get(optionalEditor) as String
            check(zone.hory.spotlight.core.NbtEditorTree.parse(optionalValue).single { it.path == listOf("custom_color") }.type == "int")
            check(optionalSaved == null && channel.outboundMessages().isEmpty())
            val firstLine = zone.hory.spotlight.core.StyledText(listOf(zone.hory.spotlight.core.ColoredRun("first", 0xFF0000)))
            val secondLine = zone.hory.spotlight.core.StyledText(listOf(zone.hory.spotlight.core.ColoredRun("keep sibling", 0x00FF00)))
            val firstEncoded = session.formattedValue(firstLine)
            val secondEncoded = session.formattedValue(secondLine)
            check(session.formattedValueText(firstEncoded) == "first")
            val loreValue = "[" + firstEncoded + "," + secondEncoded + "]"
            val loreDraft = session.withComponent(original, "minecraft:lore", loreValue)
            var loreSaved: String? = null
            openItemComponentFields(parent, session, loreDraft, "minecraft:lore") { loreSaved = it }
            val loreEditor = client.gui.screen()!!
            loreEditor.javaClass.getDeclaredMethod("editFormattedField", List::class.java).apply { isAccessible = true }
                .invoke(loreEditor, listOf("0"))
            val formatter = client.gui.screen()!!
            check(formatter is TextEditorScreen)
            val callback = TextEditorScreen::class.java.getDeclaredField("useDraft").apply { isAccessible = true }.get(formatter)
            @Suppress("UNCHECKED_CAST")
            (callback as (zone.hory.spotlight.core.StyledText) -> Unit)(zone.hory.spotlight.core.StyledText(listOf(zone.hory.spotlight.core.ColoredRun("replacement", 0x0000FF))))
            val editedLore = loreEditor.javaClass.getDeclaredField("value").apply { isAccessible = true }.get(loreEditor) as String
            val sibling = zone.hory.spotlight.core.NbtEditorTree.parse(editedLore).single { it.path == listOf("1") }
            check(editedLore.substring(sibling.start, sibling.end) == secondEncoded)
            check(loreSaved == null && channel.outboundMessages().isEmpty())
            player.inventory.setItem(0, ItemStack(Items.OAK_LOG))
            val blockSession = ItemNbtEditor.capture()
            val blockDraft = blockSession.withComponent(blockSession.originalText, "minecraft:block_state", "{axis:\"x\"}")
            var blockSaved: String? = null
            openItemComponentFields(parent, blockSession, blockDraft, "minecraft:block_state") { blockSaved = it }
            val blockEditor = client.gui.screen()!!
            press(blockEditor, "axis")
            val blockChoices = client.gui.screen()!!
            blockChoices.children().filterIsInstance<EditBox>().single().value = "z"
            key(blockChoices, InputConstants.KEY_RETURN)
            check(client.gui.screen() === blockEditor)
            press(blockEditor, "Set override")
            check(blockSaved?.contains("z") == true && client.gui.screen() === parent)
            check(player.mainHandItem.item === Items.OAK_LOG && channel.outboundMessages().isEmpty())
            channel.finishAndReleaseAll()
        }
    }

}
