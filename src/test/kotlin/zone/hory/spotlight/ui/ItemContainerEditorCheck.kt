package zone.hory.spotlight.ui

import io.netty.channel.embedded.EmbeddedChannel
import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.multiplayer.MultiPlayerGameMode
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.data.registries.VanillaRegistries
import net.minecraft.network.Connection
import net.minecraft.network.chat.Component
import net.minecraft.network.protocol.PacketFlow
import net.minecraft.world.flag.FeatureFlags
import net.minecraft.world.inventory.ContainerInput
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.level.GameType
import zone.hory.spotlight.platform.ClientItemStorage
import zone.hory.spotlight.platform.ItemContainerDraft
import zone.hory.spotlight.platform.InventoryIndexClient
import zone.hory.spotlight.platform.ItemNbtEditor


object ItemContainerEditorCheck {
    @JvmStatic fun main(args: Array<String>) {
        check(containerSelection(0, -1, 256) == 0)
        check(containerSelection(255, 1, 256) == 255)
        check(containerSelection(8, 1, 256) == 9)
        check(containerSelection(9, -9, 256) == 0)
        check(containerSelection(0, 9, 1) == 0)
        var parent = "opening"
        val child = "child edit"
        var callbacks = 0
        // Cancelling a child means no callback: the caller-owned draft remains unchanged.
        check(parent == "opening" && callbacks == 0)
        check(runCatching { containerSaveDraft(child, { error("invalid") }) { parent = it; callbacks++ } }.isFailure)
        check(parent == "opening" && child == "child edit" && callbacks == 0)
        containerSaveDraft(child, { it }) { parent = it; callbacks++ }
        check(parent == child && callbacks == 1)
        check(runCatching { containerSaveDraft(child, { it }) { error("caller rejected") } }.isFailure)
        check(child == "child edit")
        check(containerChildResult(parent, parent) { "nested edit" } == "nested edit")
        check(runCatching { containerChildResult("old", parent) { error("must not run") } }.isFailure)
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
            player.inventory.setItem(0, ItemStack(Items.CHEST))
            val session = ItemNbtEditor.capture()
            val held = player.mainHandItem.copy()
            val parent = object : Screen(Component.literal("Parent")) {}
            val initial = """{id:"minecraft:chest",count:1,components:{"minecraft:container":[{slot:7,item:{id:"minecraft:stone",count:2,components:{"minecraft:custom_data":{keep:1}}}}]}}"""
            var saved: String? = null
            player.inventory.setItem(1, ItemStack(Items.DIAMOND, 3))
            val inventoryBefore = (0 until player.inventory.containerSize).map { player.inventory.getItem(it).copy() }
            val realMenu = player.containerMenu
            val realCursor = realMenu.carried.copy()
            var saveCalls = 0
            val contents = ItemContainerDraft(session, "minecraft:container")
            fun isolated() {
                check(inventoryBefore.indices.all { ItemStack.matches(player.inventory.getItem(it), inventoryBefore[it]) })
                check(ItemStack.matches(player.mainHandItem, held))
                check(player.containerMenu === realMenu && ItemStack.matches(realMenu.carried, realCursor))
                check(channel.outboundMessages().isEmpty())
            }
            fun open(
                text: String = initial, componentId: String = "minecraft:container",
                save: (String) -> Unit = { saved = it; saveCalls++ },
            ): ItemContainerEditorScreen {
                val actor = LocalMenuActor.create()
                val screen = ItemContainerEditorScreen(parent, session, text, componentId, save, actor)
                // Skip native renderer/slot-widget initialization; exercise the actual menu and save path.
                ContextHeadlessState.put(screen, "minecraft", client)
                ContextHeadlessState.put(screen, "font", client.font)
                ContextHeadlessState.put(client.gui, "current", screen)
                check(screen.menu.actor === actor && actor !== player && actor.inventory !== player.inventory)
                return screen
            }
            fun current() = client.gui.screen()
            fun click(screen: ItemContainerEditorScreen, slot: Int, button: Int = 0, input: ContainerInput = ContainerInput.PICKUP) =
                screen.menu.clicked(slot, button, input, player)
            fun move(screen: ItemContainerEditorScreen, from: Int, to: Int) { click(screen, from); click(screen, to) }
            fun snapshot(screen: ItemContainerEditorScreen) = screen.menu.slots.map { it.item.copy() }
            fun unchanged(screen: ItemContainerEditorScreen, before: List<ItemStack>) {
                check(before.indices.all { ItemStack.matches(screen.menu.slots[it].item, before[it]) })
            }
            fun count(text: String, slot: Int) = contents.preview(requireNotNull(contents.item(text, slot))).count

            ClientChestMenuCheck.run(ClientItemStorage::encode, ClientItemStorage::decode)
            isolated()

            val direct = open()
            val pickup = ItemContainerEditorScreen::class.java.getDeclaredMethod("localSlotClicked",
                Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, ContainerInput::class.java).apply { isAccessible = true }
            pickup.invoke(direct, 7, 0, ContainerInput.PICKUP)
            pickup.invoke(direct, 8, 0, ContainerInput.PICKUP)
            check(current() === direct && direct.menu.slots[8].item.count == 2 && direct.menu.carried.isEmpty)
            pickup.invoke(direct, 0, 0, ContainerInput.PICKUP)
            val picker = requireNotNull(current())
            check(picker !== direct)
            @Suppress("UNCHECKED_CAST")
            val choose = picker.javaClass.getDeclaredField("choose").apply { isAccessible = true }.get(picker) as (ItemStack) -> Unit
            choose(ItemStack(Items.DIRT))
            check(direct.menu.slots[0].item.`is`(Items.DIRT) && direct.menu.carried.isEmpty)
            check(runCatching { choose(ItemStack(Items.STONE)) }.isFailure)
            check(direct.menu.slots[0].item.`is`(Items.DIRT) && saveCalls == 0)
            isolated()

            val screen = open()
            check(screen.menu.slots[7].item.count == 2)
            click(screen, 7, 1)
            check(screen.menu.carried.count == 1 && screen.menu.slots[7].item.count == 1)
            click(screen, 0, 1)
            check(screen.menu.carried.isEmpty && screen.menu.slots[0].item.count == 1)
            move(screen, 7, 0)
            check(screen.menu.carried.isEmpty && screen.menu.slots[7].item.isEmpty && screen.menu.slots[0].item.count == 2)
            check(saved == null && saveCalls == 0 && current() === screen)
            isolated()
            screen.save()
            check(saveCalls == 1 && current() === parent)
            check(contents.item(saved!!, 7) == null && count(saved!!, 0) == 2)
            check(contents.item(saved!!, 0) == contents.item(initial, 7))
            screen.save()
            check(saveCalls == 1)

            val shifted = open()
            click(shifted, 7, input = ContainerInput.QUICK_MOVE)
            check(shifted.menu.slots[7].item.isEmpty && shifted.menu.carried.isEmpty)
            check((0..35).sumOf { index ->
                shifted.menu.actor.inventory.getItem(index).let { if (it.`is`(Items.STONE)) it.count else 0 }
            } == 2)
            isolated()
            shifted.save()
            check(saveCalls == 2 && contents.entries(saved!!).isEmpty())

            val swapped = open()
            check(swapped.menu.actor.inventory.getItem(1) !== player.inventory.getItem(1))
            player.inventory.getItem(1).count = 4
            try { check(swapped.menu.actor.inventory.getItem(1).count == 3) }
            finally { player.inventory.getItem(1).count = 3 }
            click(swapped, 7, 1, ContainerInput.SWAP)
            check(swapped.menu.slots[7].item.`is`(Items.DIAMOND) && swapped.menu.slots[7].item.count == 3)
            check(swapped.menu.actor.inventory.getItem(1).`is`(Items.STONE) && swapped.menu.actor.inventory.getItem(1).count == 2)
            isolated()
            swapped.save()
            check(saveCalls == 3 && contents.preview(contents.item(saved!!, 7)!!).`is`(Items.DIAMOND))

            val blocked = open()
            click(blocked, 7)
            val blockedSlots = snapshot(blocked)
            val beforeBlocked = saved
            blocked.save()
            check(current() === blocked && saveCalls == 3 && saved == beforeBlocked)
            check(blocked.menu.carried.count == 2)
            unchanged(blocked, blockedSlots)
            click(blocked, 8)
            blocked.save()
            check(saveCalls == 4 && count(saved!!, 8) == 2 && contents.item(saved!!, 7) == null)
            isolated()

            var reject = true
            val attempts = mutableListOf<String>()
            val retry = open(save = {
                attempts += it
                check(!reject) { "Caller rejected" }
                saved = it; saveCalls++
            })
            move(retry, 7, 8)
            val retrySlots = snapshot(retry)
            val beforeFailure = saved
            retry.save()
            check(current() === retry && attempts.size == 1 && saveCalls == 4 && saved == beforeFailure)
            check(retry.menu.carried.isEmpty)
            unchanged(retry, retrySlots)
            isolated()
            reject = false
            retry.save()
            check(current() === parent && attempts.size == 2 && attempts[0] == attempts[1] && saveCalls == 5)
            check(count(saved!!, 8) == 2 && contents.item(saved!!, 7) == null)
            retry.save()
            check(attempts.size == 2 && saveCalls == 5)

            val bundle = ItemContainerDraft(session, "minecraft:bundle_contents")
            val full = bundle.replace("""{id:"minecraft:bundle",count:1}""", 0, ClientItemStorage.encode(ItemStack(Items.STONE, 64)).toString())
            val overfull = open(full, "minecraft:bundle_contents")
            click(overfull, overfull.menu.containerSlots + 27 + 1, 1)
            click(overfull, 1)
            check(overfull.menu.carried.isEmpty && overfull.menu.slots[0].item.count == 64 && overfull.menu.slots[1].item.count == 2)
            val overfullSlots = snapshot(overfull)
            val beforeOverfull = saved
            overfull.save()
            check(current() === overfull && saveCalls == 5 && saved == beforeOverfull)
            unchanged(overfull, overfullSlots)
            isolated()
            click(overfull, 1, input = ContainerInput.QUICK_MOVE)
            move(overfull, 0, 1)
            // The final ordered draft fits: adding the destination before removing the source would not.
            overfull.save()
            check(current() === parent && saveCalls == 6 && bundle.entries(saved!!) == bundle.entries(full))

            val overflowInitial = initial.replace("[{slot:7", "[{slot:255s,item:{id:'minecraft:dirt',count:1,opaque:42},hidden:1},{slot:7")
            val overflowEntry = contents.entries(overflowInitial).single { it.slot == 255 }
            val overflow = open(overflowInitial)
            move(overflow, 7, 8)
            overflow.changePage(1)
            overflow.changePage(-1)
            check(overflow.menu.slots[7].item.isEmpty && overflow.menu.slots[8].item.count == 2)
            overflow.save()
            check(saveCalls == 7 && contents.entries(saved!!).single { it.slot == 255 } == overflowEntry)
            check(count(saved!!, 8) == 2 && contents.item(saved!!, 7) == null)
            isolated()

            val projectiles = ItemContainerDraft(session, "minecraft:charged_projectiles")
            val arrow = ClientItemStorage.encode(ItemStack(Items.ARROW)).toString()
            val pagedInitial = projectiles.withItems("""{id:"minecraft:crossbow",count:1}""", (0 until 60).associateWith { arrow })
            val paged = open(pagedInitial, "minecraft:charged_projectiles")
            val pageSize = paged.menu.containerSlots
            check(pageSize in 2..54)
            move(paged, 0, 1)
            paged.changePage(1)
            check(paged.menu.slots[0].item.`is`(Items.ARROW) && paged.menu.slots[0].item.count == 1)
            move(paged, 0, 1)
            paged.changePage(-1)
            check(paged.menu.slots[0].item.isEmpty && paged.menu.slots[1].item.count == 2)
            check(saveCalls == 7)
            paged.save()
            val expectedPages = projectiles.withItems(pagedInitial, mapOf(
                0 to null, 1 to projectiles.withCount(arrow, 2),
                pageSize to null, pageSize + 1 to projectiles.withCount(arrow, 2),
            ))
            check(saveCalls == 8 && projectiles.entries(saved!!) == projectiles.entries(expectedPages))
            isolated()

            val stale = open()
            move(stale, 7, 8)
            val staleSlots = snapshot(stale)
            val beforeStale = saved
            client.level = null
            try { stale.save() }
            finally { client.level = level }
            check(current() === stale && saveCalls == 8 && saved == beforeStale)
            unchanged(stale, staleSlots)
            stale.save()
            check(saveCalls == 9 && current() === parent && count(saved!!, 8) == 2)
            isolated()
            channel.finishAndReleaseAll()
        }
        println("ItemContainerEditorCheck passed: native menu interactions, detached snapshots, staged pages, single save, cursor/validation/context rejection, callback retry, overflow preservation, no inventory changes or packets")
    }
}
