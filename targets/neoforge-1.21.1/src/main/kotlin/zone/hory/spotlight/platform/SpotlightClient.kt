package zone.hory.spotlight.platform

import com.mojang.blaze3d.platform.InputConstants
import zone.hory.spotlight.ui.SpotlightScreen
import net.minecraft.client.KeyMapping
import net.minecraft.client.Minecraft
import net.neoforged.api.distmarker.Dist
import net.neoforged.bus.api.IEventBus
import net.neoforged.fml.common.Mod
import net.neoforged.fml.event.lifecycle.FMLClientSetupEvent
import net.neoforged.neoforge.client.event.ScreenEvent
import net.neoforged.neoforge.client.event.ClientTickEvent
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent
import net.neoforged.neoforge.common.NeoForge

@Mod(value = "spotlight", dist = [Dist.CLIENT])
class SpotlightClient(modEventBus: IEventBus) {
    companion object {
        internal var openKeyMapping: KeyMapping? = null
        @JvmStatic
        fun shouldReplaceCommandKey(): Boolean = Spotlight.spotlightSettings?.replaceCommandKey == true
        internal fun releaseOpenKey() { openKeyMapping?.let { it.setDown(false); while (it.consumeClick()) { } } }
        internal fun isOpenKeyDown(): Boolean = openKeyMapping?.isDown == true
        internal fun matchesOpenKey(event: zone.hory.spotlight.ui.KeyEvent): Boolean = matchesOpenKey(event.key(), event.scancode())
        fun matchesOpenKey(keyCode: Int, scanCode: Int): Boolean = openKeyMapping?.matches(keyCode, scanCode) == true
    }
    private val key by lazy {
        KeyMapping("key.spotlight.open", InputConstants.Type.KEYSYM, InputConstants.KEY_GRAVE,
            "key.category.spotlight.controls")
    }

    init {
        NeoForge.EVENT_BUS.addListener { _: net.neoforged.neoforge.event.TagsUpdatedEvent -> Spotlight.invalidateRegistry() }
        modEventBus.addListener { event: net.neoforged.neoforge.registries.RegisterEvent ->
            if (event.registryKey == net.minecraft.core.registries.Registries.ITEM) Spotlight.invalidateRegistry()
            if (event.registryKey == net.minecraft.core.registries.Registries.BLOCK) BlockPalette.invalidateRegistry()
        }
        modEventBus.addListener { event: net.neoforged.neoforge.client.event.RegisterClientReloadListenersEvent ->
            event.registerReloadListener(object : net.minecraft.server.packs.resources.SimplePreparableReloadListener<Unit>() {
                override fun prepare(resources: net.minecraft.server.packs.resources.ResourceManager, profiler: net.minecraft.util.profiling.ProfilerFiller) { BlockPalette.invalidateRegistry() }
                override fun apply(value: Unit, resources: net.minecraft.server.packs.resources.ResourceManager, profiler: net.minecraft.util.profiling.ProfilerFiller) { BlockPalette.invalidateRegistry() }
            })
        }
        // Open-path hooks/keybinds/ticks register FIRST so a bad config in initialize() cannot leave the mod half-armed.
        modEventBus.addListener { event: RegisterKeyMappingsEvent -> openKeyMapping = key; event.register(key) }
        modEventBus.addListener { event: FMLClientSetupEvent -> event.enqueueWork { initialize() } }
        NeoForge.EVENT_BUS.addListener { _: ClientTickEvent.Post -> tick() }
        NeoForge.EVENT_BUS.addListener { event: ScreenEvent.Init.Post -> zone.hory.spotlight.ui.InventoryStorageButtons.attach(event) }
        // NeoForge has no Fabric ScreenKeyboardEvents; KeyPressed.Pre is the equivalent cancelable menu-open hook.
        NeoForge.EVENT_BUS.addListener { event: ScreenEvent.KeyPressed.Pre ->
            val client = Minecraft.getInstance()
            if (client.player == null && event.screen !is SpotlightScreen &&
                event.screen.focused !is net.minecraft.client.gui.components.EditBox &&
                openKeyMapping?.matches(event.keyCode, event.scanCode) == true) {
                Spotlight.open(openedByKey = true, suppressOpeningCharacter = true)
                event.isCanceled = true
            } else if (!CommandHotkeys.onScreenKeyPress(zone.hory.spotlight.ui.KeyEvent(event.keyCode, event.scanCode, event.modifiers))) {
                event.isCanceled = true
            }
        }
        NeoForge.EVENT_BUS.addListener { event: net.neoforged.neoforge.client.event.RenderGuiEvent.Post ->
            val client = Minecraft.getInstance()
            ClockTools.render(event.guiGraphics)
            if (client.screen == null && !client.options.hideGui)
                zone.hory.spotlight.ui.ToastManager.render(event.guiGraphics, client.font, client.window.guiScaledWidth, client.window.guiScaledHeight)
        }
        NeoForge.EVENT_BUS.addListener { event: ScreenEvent.Render.Post ->
            ClockTools.render(event.guiGraphics, menus = true)
            zone.hory.spotlight.ui.ToastManager.render(event.guiGraphics, Minecraft.getInstance().font, event.screen.width, event.screen.height)
        }
    }

    private fun initialize() {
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
            "Extensions" to { Spotlight.loadExtensions() },
        ).forEach { (name, init) ->
            runCatching(init).onFailure { log.error("Spotlight init step {} failed; remaining steps continue", name, it) }
        }
    }

    private fun tick() {
        val client = Minecraft.getInstance()
        LocationActions.tick()
        FindTargets.tick()
        BackgroundTasks.tick()
        BlockPalette.tick()
        RegionSelection.tick()
        ClockTools.tick()
        ContextTools.tick()
        CommandHotkeys.tick()
        ClientItemStorage.tick()
        InventorySearchIndex.tick()
        CustomCommands.tick()
        LocalUtilities.tick()
        while (key.consumeClick()) {
            if (client.screen !is SpotlightScreen) Spotlight.open(openedByKey = true)
        }
    }
}
