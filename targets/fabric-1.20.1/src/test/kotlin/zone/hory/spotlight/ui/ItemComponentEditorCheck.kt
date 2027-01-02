package zone.hory.spotlight.ui

import com.mojang.blaze3d.platform.InputConstants
import io.netty.channel.embedded.EmbeddedChannel
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.EditBox
import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.multiplayer.MultiPlayerGameMode
import net.minecraft.network.Connection
import net.minecraft.network.chat.Component
import net.minecraft.network.protocol.PacketFlow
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
        InventoryIndexClient(ContextHeadlessState.TestClient::class.java).use { fixture ->
            val client = fixture.client
            val player = fixture.player
            val level = fixture.level
            ContextHeadlessState.install(client)
            client.player = player
            client.level = level
            ContextHeadlessState.put(fixture.connection, "enabledFeatures", net.minecraft.world.flag.FeatureFlags.DEFAULT_FLAGS)
            val connection = Connection(PacketFlow.CLIENTBOUND)
            val channel = EmbeddedChannel()
            ContextHeadlessState.put(connection, "channel", channel)
            ContextHeadlessState.put(fixture.connection, "connection", connection)
            val gameMode = ContextHeadlessState.allocate(MultiPlayerGameMode::class.java)
            ContextHeadlessState.put(gameMode, "localPlayerMode", GameType.SURVIVAL)
            client.gameMode = gameMode
            ContextHeadlessState.put(player, "abilities", net.minecraft.world.entity.player.Abilities())
            player.inventory.setItem(0, ItemStack(Items.APPLE))
            val session = ItemNbtEditor.capture()
            val original = session.originalText
            val held = player.mainHandItem.copy()
            val parent = object : Screen(Component.literal("Parent")) {}
            var saved: String? = null
            var saves = 0
            fun key(screen: Screen, code: Int, modifiers: Int = 0) = screen.keyPressed(code, 0, modifiers)
            fun button(screen: Screen, label: String) = screen.children().filterIsInstance<Button>().single { it.message.string == label }
            fun press(screen: Screen, label: String) { button(screen, label).onPress() }
            fun open(id: String, initial: String = original): Screen {
                openItemComponentEditor(parent, session, initial, id) { saved = it; saves++ }
                return client.screen!!
            }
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
            search.value = "RepairCost"
            check(browser.children().filterIsInstance<Button>().none { it.message.string == "Search" })
            check(browser.children().filterIsInstance<EditBox>().single() === search)
            search.value = "repair cst"
            check(browser.children().filterIsInstance<Button>().any { it.message.string == "RepairCost" })
            search.value = "RepairCost"
            check(browser.children().filterIsInstance<EditBox>().single() === search)
            press(browser, "RepairCost")
            val child = client.screen!!
            child.onClose()
            if (client.screen is ConfirmSpotlightScreen) press(client.screen!!, "Discard")
            check(client.screen === browser && saves == 0)
            check(browser.children().filterIsInstance<EditBox>().single().value == "RepairCost")
            press(browser, "RepairCost")
            val edit = client.screen!!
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
            check(saves == 0 && client.screen === edit)
            val input = edit.children().filterIsInstance<EditBox>().first()
            edit.setFocused(input)
            val first = edit.focused
            key(edit, InputConstants.KEY_TAB)
            check(edit.focused !== first)
            run {
                // These native screens read Shift from GLFW, unavailable in a headless fixture.
                val path = requireNotNull(edit.nextFocusPath(net.minecraft.client.gui.navigation.FocusNavigationEvent.TabNavigation(false)))
                Screen::class.java.getDeclaredMethod("changeFocus", net.minecraft.client.gui.ComponentPath::class.java)
                    .apply { isAccessible = true }.invoke(edit, path)
            }
            check(edit.focused === first)
            edit.onClose()
            val confirm = client.screen!!
            confirm.onClose()
            check(client.screen === edit && edit.children().filterIsInstance<EditBox>().first().value == "invalid[")
            edit.children().filterIsInstance<EditBox>().first().value = "2"
            edit.setFocused(edit.children().filterIsInstance<EditBox>().first())
            key(edit, InputConstants.KEY_RETURN)
            check(saves == 1 && client.screen === parent)
            press(edit, "Set override")
            check(saves == 1)
            check(net.minecraft.nbt.TagParser.parseTag(saved!!).getCompound("tag").get("RepairCost") != null)
            check(ItemStack.matches(player.mainHandItem, held) && channel.outboundMessages().isEmpty())
            val firstLine = zone.hory.spotlight.core.StyledText(listOf(zone.hory.spotlight.core.ColoredRun("first", 0xFF0000)))
            val secondLine = zone.hory.spotlight.core.StyledText(listOf(zone.hory.spotlight.core.ColoredRun("keep sibling", 0x00FF00)))
            val firstEncoded = session.formattedValue(firstLine)
            val secondEncoded = session.formattedValue(secondLine)
            check(session.formattedValueText(firstEncoded) == "first")
            val loreValue = "[" + firstEncoded + "," + secondEncoded + "]"
            val loreDraft = session.validate(original).save(net.minecraft.nbt.CompoundTag()).apply { if (!contains("tag")) put("tag", net.minecraft.nbt.CompoundTag()); getCompound("tag").apply { if (!contains("display")) put("display", net.minecraft.nbt.CompoundTag()) }.getCompound("display").put("Lore", net.minecraft.nbt.TagParser.parseTag("{value:" + loreValue + "}").get("value")) }.toString()
            var loreSaved: String? = null
            openItemComponentFields(parent, session, loreDraft, "Lore") { loreSaved = it }
            val loreEditor = client.screen!!
            loreEditor.javaClass.getDeclaredMethod("editFormattedField", List::class.java).apply { isAccessible = true }
                .invoke(loreEditor, listOf("0"))
            val formatter = client.screen!!
            check(formatter is TextEditorScreen) { loreEditor.javaClass.declaredFields.filter { it.name in listOf("value", "error", "advanced") }.joinToString { it.isAccessible = true; it.name + "=" + it.get(loreEditor) } }
            val callback = TextEditorScreen::class.java.getDeclaredField("saveDraft").apply { isAccessible = true }.get(formatter)
            @Suppress("UNCHECKED_CAST")
            (callback as (zone.hory.spotlight.core.StyledText) -> Unit)(zone.hory.spotlight.core.StyledText(listOf(zone.hory.spotlight.core.ColoredRun("replacement", 0x0000FF))))
            val editedLore = loreEditor.javaClass.getDeclaredField("value").apply { isAccessible = true }.get(loreEditor) as String
            val sibling = zone.hory.spotlight.core.NbtEditorTree.parse(editedLore).single { it.path == listOf("1") }
            check(editedLore.substring(sibling.start, sibling.end) == secondEncoded)
            check(loreSaved == null && channel.outboundMessages().isEmpty())
            player.inventory.setItem(0, ItemStack(Items.OAK_LOG))
            val blockSession = ItemNbtEditor.capture()
            val blockDraft = net.minecraft.nbt.TagParser.parseTag(blockSession.originalText).apply { put("tag", net.minecraft.nbt.CompoundTag().apply { put("BlockStateTag", net.minecraft.nbt.TagParser.parseTag("{axis:\"x\"}")) }) }.toString()
            var blockSaved: String? = null
            openItemComponentFields(parent, blockSession, blockDraft, "BlockStateTag") { blockSaved = it }
            val blockEditor = client.screen!!
            check(blockEditor.children().filterIsInstance<Button>().none { it.message.string == "×" })
            press(blockEditor, "axis")
            val blockChoices = client.screen!!
            blockChoices.children().filterIsInstance<EditBox>().single().value = "z"
            key(blockChoices, InputConstants.KEY_RETURN)
            check(client.screen === blockEditor)
            press(blockEditor, "Set override")
            check(blockSaved?.contains("z") == true && client.screen === parent)
            check(player.mainHandItem.item === Items.OAK_LOG && channel.outboundMessages().isEmpty())
            channel.finishAndReleaseAll()
        }
    }

}
