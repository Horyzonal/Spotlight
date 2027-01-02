package zone.hory.spotlight.platform

import com.mojang.blaze3d.platform.InputConstants
import zone.hory.spotlight.ui.SpotlightScreen
import net.minecraft.client.KeyMapping
import net.minecraft.client.Minecraft
import net.minecraftforge.api.distmarker.Dist
import net.minecraftforge.client.event.RegisterKeyMappingsEvent
import net.minecraftforge.common.MinecraftForge
import net.minecraftforge.event.TickEvent
import net.minecraftforge.fml.DistExecutor
import net.minecraftforge.fml.common.Mod
import net.minecraftforge.fml.event.lifecycle.FMLClientSetupEvent
import thedarkcolour.kotlinforforge.forge.MOD_BUS

@Mod("spotlight")
class SpotlightClient {
    init {
        DistExecutor.safeRunWhenOn(Dist.CLIENT) { ClientHooks }
    }

    companion object {
        internal var openKeyMapping: KeyMapping? = null
        @JvmStatic
        fun shouldReplaceCommandKey(): Boolean = Spotlight.spotlightSettings?.replaceCommandKey == true
        internal fun releaseOpenKey() { openKeyMapping?.let { it.setDown(false); while (it.consumeClick()) { } } }
                internal fun isOpenKeyDown(): Boolean = openKeyMapping?.isDown == true
        internal fun matchesOpenKey(event: zone.hory.spotlight.ui.KeyEvent): Boolean = matchesOpenKey(event.key(), event.scancode())
        fun matchesOpenKey(keyCode: Int, scanCode: Int): Boolean = openKeyMapping?.matches(keyCode, scanCode) == true
    }

    private object ClientHooks : DistExecutor.SafeRunnable {
        private lateinit var key: KeyMapping

        override fun run() {
            MinecraftForge.EVENT_BUS.addListener<net.minecraftforge.event.TagsUpdatedEvent> { Spotlight.invalidateRegistry() }
            MinecraftForge.EVENT_BUS.addListener<net.minecraftforge.registries.IdMappingEvent> {
                Spotlight.invalidateRegistry()
                BlockPalette.invalidateRegistry()
            }
            MOD_BUS.addListener<net.minecraftforge.registries.RegisterEvent> { event ->
                if (event.registryKey == net.minecraft.core.registries.Registries.ITEM) Spotlight.invalidateRegistry()
                if (event.registryKey == net.minecraft.core.registries.Registries.BLOCK) BlockPalette.invalidateRegistry()
            }
            MOD_BUS.addListener<net.minecraftforge.client.event.RegisterClientReloadListenersEvent> { event ->
                event.registerReloadListener(object : net.minecraft.server.packs.resources.SimplePreparableReloadListener<Unit>() {
                    override fun prepare(resources: net.minecraft.server.packs.resources.ResourceManager, profiler: net.minecraft.util.profiling.ProfilerFiller) { BlockPalette.invalidateRegistry() }
                    override fun apply(value: Unit, resources: net.minecraft.server.packs.resources.ResourceManager, profiler: net.minecraft.util.profiling.ProfilerFiller) { BlockPalette.invalidateRegistry() }
                })
            }
            key = KeyMapping("key.spotlight.open", InputConstants.Type.KEYSYM, InputConstants.KEY_GRAVE,
                "key.category.spotlight.controls")
            MOD_BUS.addListener<RegisterKeyMappingsEvent> { it.register(key) }
            openKeyMapping = key
            MinecraftForge.EVENT_BUS.addListener<net.minecraftforge.client.event.ScreenEvent.Init.Post> { event ->
                zone.hory.spotlight.ui.InventoryStorageButtons.attach(event)
            }
            // Menu-open hook: Forge has no Fabric ScreenKeyboardEvents; KeyPressed.Pre cancels like allowKeyPress=false.
            MinecraftForge.EVENT_BUS.addListener<net.minecraftforge.client.event.ScreenEvent.KeyPressed.Pre> { event ->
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
            MinecraftForge.EVENT_BUS.addListener<net.minecraftforge.client.event.RenderGuiEvent.Post> { event ->
                val client = Minecraft.getInstance()
                ClockTools.render(event.guiGraphics)
                if (client.screen == null && !client.options.hideGui)
                    zone.hory.spotlight.ui.ToastManager.render(event.guiGraphics, client.font, client.window.guiScaledWidth, client.window.guiScaledHeight)
            }
            MinecraftForge.EVENT_BUS.addListener<net.minecraftforge.client.event.ScreenEvent.Render.Post> { event ->
                ClockTools.render(event.guiGraphics, menus = true)
                zone.hory.spotlight.ui.ToastManager.render(event.guiGraphics, Minecraft.getInstance().font, event.screen.width, event.screen.height)
            }
            MinecraftForge.EVENT_BUS.addListener<TickEvent.ClientTickEvent> { event ->
                if (event.phase == TickEvent.Phase.END) {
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
                    LocalUtilities.tick()
                    CustomCommands.tick()
                    while (key.consumeClick()) {
                        if (Minecraft.getInstance().screen !is SpotlightScreen) Spotlight.open(openedByKey = true)
                    }
                }
            }
            MOD_BUS.addListener<FMLClientSetupEvent> { event ->
                event.enqueueWork {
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
            }
        }
    }
}
