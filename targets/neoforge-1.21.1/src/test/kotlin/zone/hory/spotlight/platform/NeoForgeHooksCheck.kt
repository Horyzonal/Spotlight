package zone.hory.spotlight.platform

import zone.hory.spotlight.ui.InventoryStorageButtons
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.events.GuiEventListener
import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.gui.screens.inventory.InventoryScreen
import net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen
import net.neoforged.neoforge.client.event.ScreenEvent
import sun.misc.Unsafe

object NeoForgeHooksCheck {
    @JvmStatic fun main(args: Array<String>) {
        val access = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = access.get(null) as Unsafe
        val listeners = mutableListOf<GuiEventListener>()
        val inventory = unsafe.allocateInstance(InventoryScreen::class.java) as InventoryScreen
        InventoryStorageButtons.attach(ScreenEvent.Init.Post(inventory, listeners, { error("Survival inventory button") }, {}))
        check(listeners.isEmpty())
        InventoryIndexClient().use { fixture ->
            val gameMode = unsafe.allocateInstance(net.minecraft.client.multiplayer.MultiPlayerGameMode::class.java) as net.minecraft.client.multiplayer.MultiPlayerGameMode
            val mode = net.minecraft.client.multiplayer.MultiPlayerGameMode::class.java.getDeclaredField("localPlayerMode")
            unsafe.putObject(gameMode, unsafe.objectFieldOffset(mode), net.minecraft.world.level.GameType.CREATIVE)
            fixture.client.gameMode = gameMode
            val creative = unsafe.allocateInstance(CreativeModeInventoryScreen::class.java) as CreativeModeInventoryScreen
            val event = ScreenEvent.Init.Post(creative, listeners, { listeners.add(it) }, { listeners.remove(it) })
            InventoryStorageButtons.attach(event)
            check(listeners.filterIsInstance<Button>().map { it.message.string } == listOf("Client chest", "Saved kits", "Item archive"))
            check(listeners.filterIsInstance<Button>().all { it.active && it.visible && it.width == 104 })
            InventoryStorageButtons.attach(event)
            check(listeners.size == 3)
        }
        val other = unsafe.allocateInstance(net.minecraft.client.gui.screens.TitleScreen::class.java) as Screen
        InventoryStorageButtons.attach(ScreenEvent.Init.Post(other, listeners, { error("Non-inventory button") }, {}))
        val spotlight = InstalledMods.search("spotlight").single { it.id == "spotlight" }
        val metadata = net.neoforged.fml.ModList.get().getModContainerById("spotlight").orElseThrow().modInfo
        check(spotlight.version == metadata.version.toString())
        check(spotlight.homepage.toString() == "https://codeberg.org/horyzon/Spotlight/")
        check(metadata.config.getConfigElement<String>("authors").orElseThrow() == "Horyzon")
        check(InstalledMods.search("SPOTLIGHT").any { it.id == "spotlight" })
        check(!InstalledMods.hasConfigScreen("missing:mod"))
        check(InstalledMods.configScreen("missing:mod", other) == null)
        check(InstalledMods.webLink("https://example.com/path") != null)
        for (link in listOf("file:///tmp/test", "javascript:alert(1)", "https://user@example.com", "https:///path")) check(InstalledMods.webLink(link) == null)
        println("NeoForge hooks passed: inventory injection, duplicate guard, screen isolation, native mod metadata, absent configs and safe links")
    }
}
