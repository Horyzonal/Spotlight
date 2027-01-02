package zone.hory.spotlight.ui

import com.mojang.blaze3d.platform.InputConstants
import io.netty.channel.embedded.EmbeddedChannel
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.EditBox
import net.minecraft.client.gui.screens.Screen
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

object ItemQuickEditCheck {
    @JvmStatic fun main(args: Array<String>) {
        net.minecraft.SharedConstants.tryDetectVersion()
        net.minecraft.server.Bootstrap.bootStrap()
        fun rejects(action: () -> Any?) { check(runCatching(action).isFailure) }
        val food = linkedMapOf("nutrition" to "4", "saturation" to "0.3", "always_eat" to "false", "seconds" to "1.6")
        check(checkedQuickEdibleFields(food) == food) // 1.21.1 has no animation, sound or particle field.
        for ((key, bad) in listOf("nutrition" to "-1", "nutrition" to "1.5", "nutrition" to "2147483648",
            "saturation" to "NaN", "seconds" to "Infinity", "seconds" to "-1", "always_eat" to "yes",
            "particles" to "yes", "animation" to "", "sound" to "bad sound", "unknown" to "1")) {
            rejects { checkedQuickEdibleFields(food + (key to bad)) }
        }
        check(checkedQuickEdibleFields(food, food).isEmpty())
        check(checkedQuickEdibleFields(food + ("nutrition" to "8"), food) == mapOf("nutrition" to "8"))
        val silentFood = food + ("sound" to "")
        check(checkedQuickEdibleFields(silentFood, silentFood).isEmpty())
        check(checkedQuickEdibleFields(silentFood + ("nutrition" to "8"), silentFood) == mapOf("nutrition" to "8"))
        rejects { checkedQuickEdibleFields(silentFood) }
        rejects { checkedQuickEdibleFields(food + ("sound" to ""), food + ("sound" to "minecraft:entity.generic.eat")) }
        rejects { checkedQuickEdibleFields(food - "saturation") }
        for (bad in listOf("", "0", "100", "1.5", "2147483648")) rejects { checkedQuickStackSize(bad) }
        check(checkedQuickStackSize("1") == 1 && checkedQuickStackSize("99") == 99)
        for (bad in listOf("", "-1", "1.5", "2147483648")) rejects { checkedQuickDurability(mapOf("damage" to bad)) }
        rejects { checkedQuickDurability(mapOf("damage" to "0", "max_damage" to "0")) }
        rejects { checkedQuickDurability(mapOf("damage" to "0", "unknown" to "1")) }
        check(checkedQuickDurability(mapOf("damage" to "12", "max_damage" to "100"))["max_damage"] == 100)
        for (height in 160..720) {
            val top = if (height < 240) 32 else 70
            check(top + (quickEditRows(height) - 1) * 40 + 20 <= height - 84)
        }
        check(checkedQuickColor("#000000") == 0 && checkedQuickColor("#FFFFFF") == 0xFFFFFF)
        check(checkedQuickColor("255, 0, 128") == 0xFF0080)
        for (bad in listOf("#123", "#GG0000", "16777216", "256,0,0", "-1,0,0", "0,0", "0,0,0,0", "NaN,0,0")) rejects { checkedQuickColor(bad) }
        check(quickNativeColor("-1") == 0xFFFFFF)
        check(quickNativeColor("{rgb:1122867,show_in_tooltip:false}") == 0x112233)
        InventoryIndexClient(ContextHeadlessState.TestClient::class.java).use { fixture ->
            val client = fixture.client
            val player = fixture.player
            val level = fixture.level
            ContextHeadlessState.install(client)
            client.player = player
            client.level = level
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
            player.inventory.setItem(0, ItemStack(Items.APPLE))

            check(zone.hory.spotlight.commands.itemActionUnavailable(ItemStack.EMPTY, "dyed_color") == "Hold an item")
            check(zone.hory.spotlight.commands.itemActionUnavailable(ItemStack(Items.DIAMOND_SWORD), "dyed_color") != null)
            check(zone.hory.spotlight.commands.itemActionUnavailable(ItemStack(Items.STONE), "unbreakable") != null)
            check(zone.hory.spotlight.commands.itemActionUnavailable(ItemStack(Items.STONE), "durability") != null)
            val session = ItemNbtEditor.capture()
            val before = session.originalText
            val held = player.mainHandItem.copy()
            val parent = object : Screen(Component.literal("Parent")) {}
            var saved: String? = null
            fun open(kind: String, initial: String = before, save: ((String) -> Unit)? = { saved = it }): ItemQuickEditScreen {
                val screen = ItemQuickEditScreen(parent, session, kind, initial, save)
                client.setScreen(screen)
                return screen
            }
            fun key(screen: Screen, code: Int, modifiers: Int = 0) = screen.keyPressed(code, 0, modifiers)
            fun button(screen: Screen, label: String) = screen.children().filterIsInstance<Button>().single { it.message.string == label }
            fun press(screen: Screen, label: String) { button(screen, label).onPress() }
            val editable = open("edible")
            var nutrition = editable.children().filterIsInstance<EditBox>().first()
            nutrition.value = "not an integer"
            fixture.initScreen(editable, 800, 240)
            nutrition = editable.children().filterIsInstance<EditBox>().first()
            check(nutrition.value == "not an integer")
            if (editable.children().filterIsInstance<Button>().any { it.message.string == "Next" && it.active }) {
                press(editable, "Next")
                press(editable, "Previous")
                check(editable.children().filterIsInstance<EditBox>().first().value == "not an integer")
            }
            fixture.initScreen(editable, 800, 480)
            key(editable, InputConstants.KEY_RETURN)
            check(saved == null && client.screen === editable)
            check(editable.children().filterIsInstance<EditBox>().first().value == "not an integer")
            val firstFocus = editable.focused
            key(editable, InputConstants.KEY_TAB)
            check(editable.focused !== firstFocus)
            run {
                // These native screens read Shift from GLFW, unavailable in a headless fixture.
                val path = requireNotNull(editable.nextFocusPath(net.minecraft.client.gui.navigation.FocusNavigationEvent.TabNavigation(false)))
                Screen::class.java.getDeclaredMethod("changeFocus", net.minecraft.client.gui.ComponentPath::class.java)
                    .apply { isAccessible = true }.invoke(editable, path)
            }
            check(editable.focused === firstFocus)
            key(editable, InputConstants.KEY_ESCAPE)
            check(client.screen is ConfirmSpotlightScreen)
            client.screen!!.onClose()
            check(client.screen === editable)
            check(editable.children().filterIsInstance<EditBox>().first().value == "not an integer")
            editable.children().filterIsInstance<EditBox>().first().value = "8"
            key(editable, InputConstants.KEY_RETURN)
            check(saved != null && client.screen === parent)
            check(session.consumableFields(saved!!)["nutrition"] == "8")
            check(ItemStack.matches(player.mainHandItem, held)) // Embedded editor did not apply.
            check(channel.outboundMessages().isEmpty())
            val retained = saved!!
            val embedded = open("unbreakable", initial = retained)
            press(embedded, "Use draft")
            check(saved == retained && client.screen === parent)
            check(session.consumableFields(saved!!)["nutrition"] == "8")
            check(ItemStack.matches(player.mainHandItem, held) && channel.outboundMessages().isEmpty())
            val advancedParent = open("unbreakable", initial = saved!!)
            press(advancedParent, "Advanced")
            val advanced = client.screen!!
            check(advanced.children().filterIsInstance<Button>().none { it.message.string == "Apply" })
            press(advanced, "Set override")
            check(client.screen === advancedParent)
            press(advancedParent, "Use draft")
            check(client.screen === parent)
            check(ItemStack.matches(player.mainHandItem, held) && channel.outboundMessages().isEmpty())
            val childParent = open("unbreakable")
            press(childParent, "Advanced")
            val staleChild = client.screen!!
            val childCallback = staleChild.javaClass.getDeclaredField("saveDraft").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val staleSave = childCallback.get(staleChild) as (String) -> Unit
            client.setScreen(childParent)
            rejects { staleSave.invoke(before) }
            var attempts = 0
            val recoverable = open("unbreakable", save = {
                attempts++
                if (attempts == 1) error("Draft consumer unavailable")
                saved = it
            })
            press(recoverable, "Use draft")
            check(attempts == 1 && client.screen === recoverable)
            press(recoverable, "Use draft")
            press(recoverable, "Use draft")
            check(attempts == 2 && client.screen === parent)
            val durabilitySource = """{id:"minecraft:diamond_sword",count:1,components:{"minecraft:damage":500,"minecraft:max_damage":1000,"minecraft:custom_data":{keep:1b}}}"""
            val durability = open("durability", initial = durabilitySource)
            val durabilityBoxes = durability.children().filterIsInstance<EditBox>()
            check(durabilityBoxes.size == 2)
            durabilityBoxes[0].value = "50"
            durabilityBoxes[1].value = "100"
            press(durability, "Use draft")
            check(session.validate(saved!!).damageValue == 50 && session.validate(saved!!).maxDamage == 100)
            check(session.componentValue(saved!!, "minecraft:custom_data") == session.componentValue(durabilitySource, "minecraft:custom_data"))
            val nativeFood = """{id:"minecraft:apple",count:1,components:{"minecraft:consumable":{consume_seconds:2.0f,animation:eat,sound:"minecraft:entity.generic.eat",on_consume_effects:[{type:"minecraft:apply_effects",effects:[{id:"minecraft:speed",duration:120}],probability:0.75f}]},"minecraft:use_remainder":{id:"minecraft:bowl",count:1},"minecraft:use_cooldown":{seconds:1.0f,cooldown_group:"spotlight:test"}}}"""
            val foodForm = open("edible", initial = nativeFood)
            foodForm.children().filterIsInstance<EditBox>().first().value = "9"
            press(foodForm, "Use draft")
            val oldFood = net.minecraft.nbt.TagParser.parseTag(nativeFood).get("components") as net.minecraft.nbt.CompoundTag
            val newFood = net.minecraft.nbt.TagParser.parseTag(saved!!).get("components") as net.minecraft.nbt.CompoundTag
            check((oldFood.get("minecraft:consumable") as net.minecraft.nbt.CompoundTag).get("on_consume_effects") ==
                (newFood.get("minecraft:consumable") as net.minecraft.nbt.CompoundTag).get("on_consume_effects"))
            for (id in listOf("minecraft:use_remainder", "minecraft:use_cooldown")) check(oldFood.get(id) == newFood.get(id))
            val customModel = session.withComponent(before, "minecraft:custom_model_data", "{floats:[7.0f]}")
            val modelSources = listOf(customModel, session.withItemModel(customModel, "spotlight:old"), session.withoutComponent(customModel, "minecraft:item_model"))
            for (source in modelSources) {
                val noOp = open("item_model", initial = source)
                press(noOp, "Use draft")
                check(saved == source)
                val reset = open("item_model", initial = source)
                press(reset, "Reset to default")
                press(reset, "Use draft")
                val patch = net.minecraft.nbt.TagParser.parseTag(saved!!).get("components") as net.minecraft.nbt.CompoundTag
                check(patch.get("minecraft:item_model") == null && patch.get("!minecraft:item_model") == null)
                check(session.componentValue(saved!!, "minecraft:custom_model_data") == session.componentValue(source, "minecraft:custom_model_data"))
                val edit = open("item_model", initial = source)
                edit.children().filterIsInstance<EditBox>().single().value = "spotlight:new"
                press(edit, "Use draft")
                check(session.itemModel(saved!!) == "spotlight:new")
                check(session.componentValue(saved!!, "minecraft:custom_model_data") == session.componentValue(source, "minecraft:custom_model_data"))
            }
            val unsupportedModel = !session.supportsItemModel()
            val model = open("item_model")
            if (unsupportedModel) {
                check(!button(model, "Use draft").active)
                check(model.children().filterIsInstance<EditBox>().isEmpty())
            } else {
                model.children().filterIsInstance<EditBox>().single().value = "invalid model"
                press(model, "Use draft")
                check(client.screen === model)
                check(model.children().filterIsInstance<EditBox>().single().value == "invalid model")
            }
            val layout = open("durability", initial = durabilitySource)
            for (height in listOf(160, 180, 200, 240, 360, 480)) {
                fixture.initScreen(layout, 320, height)
                val widgets = layout.children().filterIsInstance<net.minecraft.client.gui.components.AbstractWidget>()
                check(widgets.all { it.x >= 0 && it.y >= 0 && it.x + it.width <= 320 && it.y + it.height <= height })
                for ((index, a) in widgets.withIndex()) for (b in widgets.drop(index + 1)) {
                    check(a.x + a.width <= b.x || b.x + b.width <= a.x || a.y + a.height <= b.y || b.y + b.height <= a.y)
                }
            }
            val resources = open("item_model")
            for (name in listOf("modelIds", "soundIds")) {
                ItemQuickEditScreen::class.java.getDeclaredField(name).apply { isAccessible = true }.set(resources, listOf("spotlight:stale_resource"))
            }
            fixture.initScreen(resources, 800, 480)
            for (name in listOf("modelIds", "soundIds")) {
                val ids = ItemQuickEditScreen::class.java.getDeclaredField(name).apply { isAccessible = true }.get(resources) as List<*>
                check("spotlight:stale_resource" !in ids)
            }
            val appearanceSource = """{id:"minecraft:leather_chestplate",count:1,components:{"minecraft:dyed_color":{rgb:1122867,show_in_tooltip:false},"minecraft:custom_data":{keep:1b},"minecraft:lore":['{"text":"Lore"}'],"minecraft:enchantments":{levels:{"minecraft:unbreaking":1},show_in_tooltip:false}}}"""
            fun dyeValue(source: String) = session.componentValue(source, "minecraft:dyed_color")
            fun appearanceData(source: String) = net.minecraft.nbt.TagParser.parseTag(source).copy().also {
                val components = it.get("components") as net.minecraft.nbt.CompoundTag
                for (id in listOf("minecraft:dyed_color", "!minecraft:dyed_color", "minecraft:enchantment_glint_override", "!minecraft:enchantment_glint_override")) components.remove(id)
            }
            val noOpDye = open("dyed_color", initial = appearanceSource)
            press(noOpDye, "Use draft")
            check(saved == appearanceSource)
            val dye = open("dyed_color", initial = appearanceSource)
            dye.children().filterIsInstance<EditBox>().single().value = "#oops"
            fixture.initScreen(dye, 320, 160)
            check(dye.children().filterIsInstance<EditBox>().single().value == "#oops")
            press(dye, "Use draft")
            check(client.screen === dye)
            fixture.initScreen(dye, 800, 480)
            dye.children().filterIsInstance<EditBox>().single().value = "255, 0, 128"
            press(dye, "Use draft")
            check(quickNativeColor(dyeValue(saved!!)) == 0xFF0080)
            check(appearanceData(saved!!) == appearanceData(appearanceSource))
            check((net.minecraft.nbt.TagParser.parseTag("{value:${dyeValue(saved!!)}}").get("value") as net.minecraft.nbt.CompoundTag).get("show_in_tooltip").toString() == "0b")
            for (action in listOf("Reset to default", "Remove color")) {
                val form = open("dyed_color", initial = appearanceSource)
                press(form, action)
                press(form, "Use draft")
                check(dyeValue(saved!!) == null)
                check(appearanceData(saved!!) == appearanceData(appearanceSource))
                val components = net.minecraft.nbt.TagParser.parseTag(saved!!).get("components") as net.minecraft.nbt.CompoundTag
                check((components.get("!minecraft:dyed_color") != null) == (action == "Remove color"))
                val unchanged = open("dyed_color", initial = saved!!)
                val exact = saved!!
                press(unchanged, "Use draft")
                check(saved == exact)
            }
            val pickerForm = open("dyed_color", initial = appearanceSource)
            press(pickerForm, "Color picker")
            check(client.screen is ColorPickerScreen)
            client.screen!!.onClose()
            check(client.screen === pickerForm)
            check(pickerForm.children().filterIsInstance<EditBox>().single().value == "#112233")
            press(pickerForm, "Color picker")
            val stalePicker = client.screen as ColorPickerScreen
            @Suppress("UNCHECKED_CAST")
            val staleColorSave = ColorPickerScreen::class.java.getDeclaredField("onApply").apply { isAccessible = true }.get(stalePicker) as (Int) -> Unit
            client.setScreen(pickerForm)
            rejects { staleColorSave.invoke(0xABCDEF) }
            press(pickerForm, "Color picker")
            val activePicker = client.screen as ColorPickerScreen
            @Suppress("UNCHECKED_CAST")
            val colorSave = ColorPickerScreen::class.java.getDeclaredField("onApply").apply { isAccessible = true }.get(activePicker) as (Int) -> Unit
            colorSave.invoke(0xABCDEF)
            activePicker.onClose()
            check(pickerForm.children().filterIsInstance<EditBox>().single().value == "#ABCDEF")
            check(ItemStack.matches(player.mainHandItem, held) && channel.outboundMessages().isEmpty())

            for (height in listOf(160, 180, 200, 240, 480)) {
                fixture.initScreen(pickerForm, 320, height)
                val widgets = pickerForm.children().filterIsInstance<net.minecraft.client.gui.components.AbstractWidget>()
                check(widgets.all { it.y >= 0 && it.y + it.height <= height })
                for ((index, a) in widgets.withIndex()) for (b in widgets.drop(index + 1)) {
                    check(a.x + a.width <= b.x || b.x + b.width <= a.x || a.y + a.height <= b.y || b.y + b.height <= a.y)
                }
                val next = widgets.filterIsInstance<Button>().firstOrNull { it.message.string == "Next" && it.active }
                if (next != null) press(pickerForm, "Next")
            }

            val inheritedDye = session.withComponent(appearanceSource, "minecraft:dyed_color", null)
            val inherited = open("dyed_color", initial = inheritedDye)
            press(inherited, "Use draft")
            check(saved == inheritedDye)
            val nativeRemoval = session.withoutComponent(appearanceSource, "minecraft:dyed_color")
            val removedDye = open("dyed_color", initial = nativeRemoval)
            press(removedDye, "Use draft")
            check(saved == nativeRemoval)
            val resetRemoval = open("dyed_color", initial = nativeRemoval)
            press(resetRemoval, "Reset to default")
            press(resetRemoval, "Use draft")
            check(session.componentValue(saved!!, "minecraft:dyed_color") == null)
            val glint = open("glint", initial = appearanceSource)
            val glintFocus = glint.focused
            key(glint, InputConstants.KEY_TAB)
            check(glint.focused !== glintFocus)
            run {
                val path = requireNotNull(glint.nextFocusPath(net.minecraft.client.gui.navigation.FocusNavigationEvent.TabNavigation(false)))
                Screen::class.java.getDeclaredMethod("changeFocus", net.minecraft.client.gui.ComponentPath::class.java)
                    .apply { isAccessible = true }.invoke(glint, path)
            }
            check(glint.focused === glintFocus)
            press(glint, "Glint: Item default")
            press(glint, "Glint: On")
            press(glint, "Use draft")
            check(session.componentValue(saved!!, "minecraft:enchantment_glint_override") == "0b")
            check(appearanceData(saved!!) == appearanceData(appearanceSource))
            val explicitFalse = saved!!
            val untouchedGlint = open("glint", initial = explicitFalse)
            press(untouchedGlint, "Use draft")
            check(saved == explicitFalse)
            val defaultGlint = open("glint", initial = explicitFalse)
            press(defaultGlint, "Glint: Off")
            press(defaultGlint, "Use draft")
            val patch = net.minecraft.nbt.TagParser.parseTag(saved!!).get("components") as net.minecraft.nbt.CompoundTag
            check(patch.get("minecraft:enchantment_glint_override") == null && patch.get("!minecraft:enchantment_glint_override") == null)
            check(appearanceData(saved!!) == appearanceData(appearanceSource))
            for (native in listOf("-1", "16777215")) {
                val nativeValue = "{rgb:$native,show_in_tooltip:false}"
                val accepted = runCatching { session.withComponent(appearanceSource, "minecraft:dyed_color", nativeValue) }.getOrNull()
                if (native == "16777215") check(accepted != null)
                if (accepted != null) {
                    val signed = open("dyed_color", initial = accepted)
                    press(signed, "Use draft")
                    check(saved == accepted)
                }
            }
            check(ItemStack.matches(player.mainHandItem, held) && channel.outboundMessages().isEmpty())
            val standalone = open("unbreakable", save = null)
            check(!button(standalone, "Apply to held item").active) // Survival never bypasses backend guards.
            check(ItemStack.matches(player.mainHandItem, held) && channel.outboundMessages().isEmpty())
            player.abilities.instabuild = true
            val guarded = open("unbreakable", save = null)
            press(guarded, "Apply to held item")
            check(client.screen === guarded) // Captured Survival mode rejects directly, without a confirmation popup.
            press(guarded, "Apply to held item")
            check(client.screen === guarded)
            check(ItemStack.matches(player.mainHandItem, held) && channel.outboundMessages().isEmpty())
            channel.finishAndReleaseAll()
        }
        println("ItemQuickEditCheck passed: validation, draft retention, embedded no-apply, capabilities, keyboard navigation")
    }
}
