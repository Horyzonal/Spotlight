package zone.hory.spotlight.platform

import com.mojang.blaze3d.platform.InputConstants
import zone.hory.spotlight.ui.SpotlightScreen
import net.fabricmc.api.ClientModInitializer
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper
import net.fabricmc.fabric.api.event.lifecycle.v1.CommonLifecycleEvents
import net.fabricmc.fabric.api.event.registry.RegistryEntryAddedCallback
import net.fabricmc.fabric.api.event.registry.RegistryIdRemapCallback
import net.minecraft.core.Registry
import net.minecraft.core.registries.BuiltInRegistries
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.client.KeyMapping
import net.minecraft.resources.Identifier


class SpotlightClient : ClientModInitializer {
    companion object {
        private var openKeyMapping: KeyMapping? = null
        @JvmStatic
        fun shouldReplaceCommandKey(): Boolean = Spotlight.spotlightSettings?.replaceCommandKey == true
        internal fun releaseOpenKey() { openKeyMapping?.let { it.setDown(false); while (it.consumeClick()) { } } }
        internal fun isOpenKeyDown(): Boolean = openKeyMapping?.isDown == true
        fun matchesOpenKey(event: net.minecraft.client.input.KeyEvent): Boolean = openKeyMapping?.matches(event) == true
    }
    override fun onInitializeClient() {
        CommonLifecycleEvents.TAGS_LOADED.register { _, client -> if (client) Spotlight.invalidateRegistry() }
        fun <T : Any> watch(registry: Registry<T>, invalidate: () -> Unit) {
            RegistryEntryAddedCallback.event(registry).register { _, _, _ -> invalidate() }
            RegistryIdRemapCallback.event(registry).register { invalidate() }
        }
        watch(BuiltInRegistries.ITEM, Spotlight::invalidateRegistry)
        watch(BuiltInRegistries.BLOCK, BlockPalette::invalidateRegistry)
        net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry.addLast(Identifier.parse("spotlight:toasts")) { graphics, _ ->
            val client = net.minecraft.client.Minecraft.getInstance()
            ClockTools.render(graphics)
            if (client.gui.screen() == null)
                zone.hory.spotlight.ui.ToastManager.render(graphics, client.font, client.window.guiScaledWidth, client.window.guiScaledHeight)
        }
        net.fabricmc.fabric.api.client.screen.v1.ScreenEvents.AFTER_INIT.register { _, screen, _, _ ->
            zone.hory.spotlight.ui.InventoryStorageButtons.attach(screen)
            net.fabricmc.fabric.api.client.screen.v1.ScreenEvents.afterExtract(screen).register { s, graphics, _, _, _ ->
                ClockTools.render(graphics, menus = true)
                zone.hory.spotlight.ui.ToastManager.render(graphics, net.minecraft.client.Minecraft.getInstance().font, s.width, s.height)
            }
            net.fabricmc.fabric.api.client.screen.v1.ScreenKeyboardEvents.allowKeyPress(screen).register { s, event ->
                val client = net.minecraft.client.Minecraft.getInstance()
                if (client.player == null && s !is SpotlightScreen &&
                    s.focused !is net.minecraft.client.gui.components.EditBox &&
                    openKeyMapping?.matches(event) == true) {
                    Spotlight.open(openedByKey = true, suppressOpeningCharacter = true)
                    false
                } else {
                    CommandHotkeys.onScreenKeyPress(event)
                }
            }
        }

        val key = KeyMappingHelper.registerKeyMapping(KeyMapping(
            "key.spotlight.open", InputConstants.Type.KEYSYM, InputConstants.KEY_GRAVE,
            KeyMapping.Category.register(Identifier.parse("spotlight:controls")),
        ))
        openKeyMapping = key
        ClientTickEvents.END_CLIENT_TICK.register { client ->
            ClockTools.tick()
            ContextTools.tick()
            LocationActions.tick()
            FindTargets.tick()
            BackgroundTasks.tick()
            BlockPalette.tick()
            RegionSelection.tick()
            CommandHotkeys.tick()
            ClientItemStorage.tick()
            InventorySearchIndex.tick()
            CustomCommands.tick()
            LocalUtilities.tick()

            while (key.consumeClick()) {
                if (client.gui.screen() !is SpotlightScreen) Spotlight.open(openedByKey = true)
            }
        }

        val log = org.slf4j.LoggerFactory.getLogger("spotlight")
        listOf<Pair<String, () -> Unit>>(
            "ExtendedOptions" to { ExtendedOptions.initialize() },
            "BlockHitActions" to { BlockHitActions.initialize() },
            "ChatHistory" to { ChatHistory.initialize() },
            "InventorySearchIndex" to { InventorySearchIndex.initialize() },
            "BuiltInCommands" to { registerBuiltIns() },
            "SpotlightSettings" to { Spotlight.initializeSpotlightSettings() },
            "Settings" to { Spotlight.settings() },
            "Locations" to { Spotlight.locations() },
            "FindTargets" to { FindTargets.initialize() },
            "RegionSelection" to { RegionSelection.initialize() },
            "Extensions" to { FabricLoader.getInstance().getEntrypoints("spotlight", SpotlightExtension::class.java).forEach { it.registerCommands() } },
        ).forEach { (name, init) ->
            runCatching(init).onFailure { log.error("Spotlight init step {} failed; remaining steps continue", name, it) }
        }
    }
}
