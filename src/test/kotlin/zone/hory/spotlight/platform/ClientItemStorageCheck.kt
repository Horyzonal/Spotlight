package zone.hory.spotlight.platform

import zone.hory.spotlight.core.storage.ItemVault
import zone.hory.spotlight.ui.KitComparisonScreen
import zone.hory.spotlight.ui.compareKit
import net.minecraft.client.gui.components.FittingMultiLineTextWidget
import net.minecraft.core.component.DataComponents
import net.minecraft.network.chat.Component
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.nbt.*
import java.nio.file.Files

/** Run with assertions or directly: all checks use check(), not JVM assert. */
object ClientItemStorageCheck {
    @JvmStatic fun main(args: Array<String>) {
        net.minecraft.SharedConstants.tryDetectVersion()
        net.minecraft.server.Bootstrap.bootStrap()
        val registries = net.minecraft.data.registries.VanillaRegistries.createWorldLookup()
        net.minecraft.core.registries.BuiltInRegistries.DATA_COMPONENT_INITIALIZERS.build(registries).forEach { it.apply() }
        zone.hory.spotlight.ui.StorageUICheck.main(emptyArray())
        check(ClientItemStorage.items(CompoundTag()).isEmpty())
        check(ClientItemStorage.items(CompoundTag().apply { put("Items", ListTag()) }).isEmpty())
        for (malformed in listOf(IntTag.valueOf(1), StringTag.valueOf("bad"), CompoundTag())) {
            val container = CompoundTag().apply { put("Items", malformed) }
            val before = container.copy()
            check(runCatching { ClientItemStorage.items(container) }.isFailure)
            check(container == before)
        }
        check(runCatching {
            ClientItemStorage.items(CompoundTag().apply { put("Items", ListTag().apply { add(StringTag.valueOf("bad")) }) })
        }.isFailure)
        val ops = registries.createSerializationContext(NbtOps.INSTANCE)
        val stack = net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.DIAMOND_SWORD)
        stack.damageValue = 7
        val encoded = net.minecraft.world.item.ItemStack.CODEC.encodeStart(ops, stack).getOrThrow() as CompoundTag
        val archivedOriginal = encoded.copy()
        val archivedEdited = encoded.copy().apply { putInt("count", 1) }
        val archiveRoot = CompoundTag().apply { put("Archive", CompoundTag()) }
        ClientItemStorage.appendArchive(archiveRoot, linkedMapOf("original" to archivedOriginal, "edited" to archivedEdited))
        check(archiveRoot.getCompoundOrEmpty("Archive").keySet() == setOf("original", "edited"))
        val archivedSnapshot = archiveRoot.copy()
        ClientItemStorage.appendArchive(archiveRoot, mapOf("original" to archivedEdited))
        check(archiveRoot == archivedSnapshot) // Repeated saves never overwrite an existing archive entry.
        archivedOriginal.putString("outside", "changed")
        check(!archiveRoot.getCompoundOrEmpty("Archive").getCompoundOrEmpty("original").contains("outside"))
        check(encoded.getCompoundOrEmpty("components").contains("minecraft:damage"))
        check(net.minecraft.world.item.ItemStack.matches(stack, net.minecraft.world.item.ItemStack.CODEC.parse(ops, encoded).getOrThrow()))
        check(!stack.componentsPatch.isEmpty)
        fun rawStack(item: net.minecraft.world.item.Item, count: Int = 1) = net.minecraft.world.item.ItemStack.CODEC.encodeStart(ops, net.minecraft.world.item.ItemStack(item, count)).getOrThrow() as CompoundTag
        fun kit(stacks: Map<Int, CompoundTag> = emptyMap(), fullSnapshot: Boolean = true) = CompoundTag().apply {
            if (fullSnapshot) { putInt("KitVersion", 1); putInt("SavedSlots", 41) }
            put("Items", ListTag().apply { stacks.forEach { (slot, raw) -> add(raw.copy().apply { putByte("Slot", slot.toByte()) }) } })
        }
        val readStack: (CompoundTag) -> net.minecraft.world.item.ItemStack = { net.minecraft.world.item.ItemStack.CODEC.parse(ops, it).getOrThrow() }

        InventoryIndexClient().use { fixture ->
            val player = fixture.player.inventory
            val chest = fixture.openChest()
            chest.menu.getSlot(0).set(ItemStack(Items.STONE, 64))
            check(!ClientItemStorage.canManageKits())
            fun blocked(action: () -> Unit) = check(runCatching(action).exceptionOrNull()?.message == "Creative mode required")
            blocked { ClientItemStorage.saveKit("blocked") }
            blocked { ClientItemStorage.replaceKit("blocked") }
            blocked { ClientItemStorage.deleteKit("blocked") }
            blocked { ClientItemStorage.restoreKit("blocked") }
            blocked { ClientItemStorage.restoreLastKitBackup() }
            val blocks = kit(mapOf(0 to rawStack(Items.STONE, 64), 40 to rawStack(Items.STONE, 64)))
            val original = blocks.copy()
            check(compareKit(kit()).contains("Empty kit"))
            check(compareKit(blocks).contains("128 ×"))
            player.setItem(2, ItemStack(Items.STONE, 55))
            player.setItem(10, ItemStack(Items.STONE, 64))
            player.setItem(3, ItemStack(Items.DIAMOND_SWORD))
            val beforeCompare = List(player.containerSize) { player.getItem(it).copy() }
            val screen = KitComparisonScreen(chest, "Blocks", blocks)
            fixture.initScreen(screen, 320, 240)
            val report = screen.children().filterIsInstance<FittingMultiLineTextWidget>().single()
            check(report.message.string.contains("9 ×") && report.message.string.contains("119/128"))
            val sword = kit(mapOf(0 to encoded), fullSnapshot = false)
            check(compareKit(sword).contains("1 ×"))
            check(runCatching { compareKit(CompoundTag()) }.isFailure)
            check(runCatching { compareKit(kit(mapOf(41 to encoded))) }.isFailure)
            check(runCatching { compareKit(kit(mapOf(0 to rawStack(Items.STONE, 65)))) }.isFailure)
            check(beforeCompare.indices.all { ItemStack.matches(beforeCompare[it], player.getItem(it)) })
            check(blocks == original && chest.menu.getSlot(0).item.count == 64)
            player.setItem(40, stack.copy())
            check(compareKit(sword).contains("All required items present"))
            player.setItem(2, ItemStack(Items.STONE, 64))
            check(compareKit(blocks).contains("All required items present"))
            player.getItem(2).set(DataComponents.CUSTOM_NAME, Component.literal("Named stone"))
            check(compareKit(blocks).contains("64/128"))
            fun tagged(data: CompoundTag) = ItemStack(Items.STONE).apply {
                set(DataComponents.CUSTOM_DATA, net.minecraft.world.item.component.CustomData.of(data))
            }
            val separate = tagged(CompoundTag().apply { putInt("a", 1); putInt("b", 2) })
            val joined = tagged(CompoundTag().apply { putInt("a:1, b", 2) })
            player.setItem(4, joined)
            val taggedKit = kit(mapOf(0 to (ItemStack.CODEC.encodeStart(ops, separate).getOrThrow() as CompoundTag)))
            check(compareKit(taggedKit).contains("1 ×"))
            player.setItem(4, separate)
            check(compareKit(taggedKit).contains("All required items present"))
            player.getItem(2).set(DataComponents.CUSTOM_NAME, Component.literal("x".repeat(70000)))
            check(runCatching { compareKit(blocks) }.exceptionOrNull()?.message?.contains("metadata unavailable") == true)
        }

        val actor = zone.hory.spotlight.ui.LocalMenuActor.create()
        val inventoryMenu = net.minecraft.world.inventory.InventoryMenu(actor.inventory, true, actor)
        // Creative picker captures and delegates its cursor to the player's inventory menu.
        net.minecraft.world.entity.player.Player::class.java.getDeclaredField("inventoryMenu").apply { isAccessible = true }.set(actor, inventoryMenu)
        val creativeMenu = net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen.ItemPickerMenu(actor)
        check(ClientItemStorage.creativeInventoryReady(inventoryMenu, inventoryMenu))
        check(ClientItemStorage.creativeInventoryReady(creativeMenu, inventoryMenu))
        val chestMenu = net.minecraft.world.inventory.ChestMenu.sixRows(1, actor.inventory)
        check(!ClientItemStorage.creativeInventoryReady(chestMenu, inventoryMenu))
        inventoryMenu.carried = net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.STONE)
        check(!ClientItemStorage.creativeInventoryReady(inventoryMenu, inventoryMenu))
        check(!ClientItemStorage.creativeInventoryReady(creativeMenu, inventoryMenu))
        inventoryMenu.carried = net.minecraft.world.item.ItemStack.EMPTY

        zone.hory.spotlight.ui.ClientChestMenuCheck.run({ net.minecraft.world.item.ItemStack.CODEC.encodeStart(ops, it).getOrThrow() as CompoundTag }, readStack)
                zone.hory.spotlight.ui.VaultInteractionCheck.run({ net.minecraft.world.item.ItemStack.CODEC.encodeStart(ops, it).getOrThrow() as CompoundTag }, readStack)

        val snapshot = kit(mapOf(
            0 to encoded, 9 to rawStack(net.minecraft.world.item.Items.ENDER_PEARL, 16),
            36 to rawStack(net.minecraft.world.item.Items.DIAMOND_BOOTS), 37 to rawStack(net.minecraft.world.item.Items.DIAMOND_LEGGINGS),
            38 to rawStack(net.minecraft.world.item.Items.DIAMOND_CHESTPLATE), 39 to rawStack(net.minecraft.world.item.Items.DIAMOND_HELMET),
            40 to rawStack(net.minecraft.world.item.Items.SHIELD)
        ))
        val replacement = ClientItemStorage.kitRestorePlan(snapshot, readStack) { _, _ -> }
        check(replacement.keys == (5..45).toSet())
        check(net.minecraft.world.item.ItemStack.matches(replacement.getValue(36), stack))
        check(replacement.getValue(9).count == 16)
        check(replacement.getValue(5).`is`(net.minecraft.world.item.Items.DIAMOND_HELMET))
        check(replacement.getValue(6).`is`(net.minecraft.world.item.Items.DIAMOND_CHESTPLATE))
        check(replacement.getValue(7).`is`(net.minecraft.world.item.Items.DIAMOND_LEGGINGS))
        check(replacement.getValue(8).`is`(net.minecraft.world.item.Items.DIAMOND_BOOTS))
        check(replacement.getValue(45).`is`(net.minecraft.world.item.Items.SHIELD))
        check(replacement.getValue(37).isEmpty && replacement.getValue(35).isEmpty)
        check(ClientItemStorage.kitRestorePlan(kit(), readStack) { _, _ -> }.values.all { it.isEmpty })
        val legacy = ClientItemStorage.kitRestorePlan(kit(fullSnapshot = false), readStack) { _, _ -> }
        check(legacy.keys == (9..44).toSet())
        check(runCatching { ClientItemStorage.kitMenuSlot(41) }.isFailure)
        check(runCatching { ClientItemStorage.kitRestorePlan(kit(mapOf(41 to encoded)), readStack) { _, _ -> } }.isFailure)
        val legacyEquipment = ClientItemStorage.kitRestorePlan(kit(mapOf(40 to encoded), false), readStack) { _, _ -> }
        check(legacyEquipment.size == 37 && net.minecraft.world.item.ItemStack.matches(legacyEquipment.getValue(45), stack))
        check(5 !in legacyEquipment && 8 !in legacyEquipment)
        check(net.minecraft.world.entity.player.Inventory.EQUIPMENT_SLOT_MAPPING[39] == net.minecraft.world.entity.EquipmentSlot.HEAD)
        check(net.minecraft.world.entity.player.Inventory.EQUIPMENT_SLOT_MAPPING[36] == net.minecraft.world.entity.EquipmentSlot.FEET)
        check(net.minecraft.world.entity.player.Inventory.EQUIPMENT_SLOT_MAPPING[40] == net.minecraft.world.entity.EquipmentSlot.OFFHAND)
        check(runCatching { ClientItemStorage.kitRestorePlan(snapshot.copy().apply { putInt("KitVersion", 2) }, readStack) { _, _ -> } }.isFailure)
        check(runCatching { ClientItemStorage.kitRestorePlan(CompoundTag(), readStack) { _, _ -> } }.isFailure)
        var sent = 0
        fun preflightThenSend(raw: CompoundTag, validate: (Int, net.minecraft.world.item.ItemStack) -> Unit = { _, _ -> }) {
            val plan = ClientItemStorage.kitRestorePlan(raw, readStack, validate)
            plan.forEach { _ -> sent++ }
        }
        check(runCatching { preflightThenSend(kit(mapOf(35 to CompoundTag().apply { putString("id", "missing_mod:item"); putInt("count", 1) }))) }.isFailure)
        check(runCatching { preflightThenSend(kit(mapOf(35 to rawStack(net.minecraft.world.item.Items.ENDER_PEARL).apply { putInt("count", 17) }))) }.isFailure)
        check(runCatching { preflightThenSend(snapshot) { slot, _ -> require(slot != 45) { "Slot rejected" } } }.isFailure)
        val malformed = snapshot.copy().apply { getListOrEmpty("Items").add(StringTag.valueOf("bad")) }
        check(runCatching { preflightThenSend(malformed) }.isFailure)
        check(sent == 0)
        val full = List(36) { net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.STONE, 64) }
        val almostFull = full.map { it.copy() }.toMutableList().apply { this[35] = net.minecraft.world.item.ItemStack.EMPTY }
        val incoming = listOf(net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.DIRT, 64), stack)
        check(runCatching { ClientItemStorage.planKit(almostFull, incoming) { 64 } }.isFailure)
        check(almostFull[35].isEmpty)
        val room = almostFull.toMutableList().apply { this[34] = net.minecraft.world.item.ItemStack.EMPTY }
        val planned = ClientItemStorage.planKit(room, incoming) { 64 }
        check(!planned[34].isEmpty && !planned[35].isEmpty)
        check(room[34].isEmpty && room[35].isEmpty)
        val directory = Files.createTempDirectory("spotlight-vault-check")
        try {
            val vault = ItemVault(directory)
            check(vault.revision() == 0L)
            val max = ItemVault.page(Int.MAX_VALUE)
            check(runCatching { ItemVault.page(0) }.isFailure)
            vault.mutate { it.getCompoundOrEmpty("Pages").put(max.toString(), CompoundTag().apply { putString("Name", "Far page"); put("Items", ListTag()) }) }
            check(vault.snapshot().getCompoundOrEmpty("Pages").size() == 1)
            check(ItemVault(directory).revision() == 1L)
            val firstRevision = vault.history().single()
            vault.mutate { it.put("LastKitRestoreBackup", snapshot) }
            check(ItemVault(directory).snapshot().getCompoundOrEmpty("LastKitRestoreBackup") == snapshot)
            check(vault.snapshot().getCompoundOrEmpty("Kits").isEmpty)
            val before = vault.snapshot()
            check(runCatching { vault.mutate { it.putString("Broken", "draft"); error("Edit rejected") } }.isFailure)
            check(vault.snapshot() == before)
            vault.export("chest.nbt", CompoundTag().apply { put("Items", ListTag()) })
            val originalExport = Files.readAllBytes(vault.localFile("chest.nbt"))
            check(runCatching { vault.export("chest.nbt", CompoundTag()) }.isFailure)
            check(Files.readAllBytes(vault.localFile("chest.nbt")).contentEquals(originalExport))
            check(runCatching { vault.localFile("../escape.nbt") }.isFailure)
            check(runCatching { vault.localFile("/tmp/escape.nbt") }.isFailure)
            val link = vault.localFile("link.nbt")
            Files.createSymbolicLink(link, vault.localFile("chest.nbt"))
            check(runCatching { ItemVault.read(link) }.isFailure)
            val root = directory.resolve("vault.nbt")
            val originalRoot = Files.readAllBytes(root)
            Files.delete(root)
            Files.createSymbolicLink(root, vault.localFile("chest.nbt"))
            check(runCatching { vault.mutate { it.putString("Attempt", "blocked") } }.isFailure)
            check(vault.snapshot() == before)
            check(Files.readAllBytes(vault.localFile("chest.nbt")).contentEquals(originalExport))
            Files.delete(root)
            Files.write(root, originalRoot)
            repeat(103) { index -> vault.mutate { it.putInt("Counter", index) } }
            check(vault.history().size == 100)
            check(ItemVault(directory).revision() == 105L)
            check(firstRevision !in vault.history())
            val restorePoint = vault.history().last()
            vault.mutate { it.getCompoundOrEmpty("Pages").put("1", CompoundTag().apply { putString("Name", "Temporary") }) }
            vault.restoreRevision(restorePoint)
            check(vault.revision() == 107L)
            check(!vault.snapshot().getCompoundOrEmpty("Pages").contains("1"))
            // Revision restore must move saved items back, not duplicate them in the newer local inventory.
            val revisionChecks = directory.resolve("restore-checks")
            val restoring = ItemVault(revisionChecks)
            val emptyInventory = kit(emptyMap(), fullSnapshot = false)
            val savedPage = kit(mapOf(0 to encoded), fullSnapshot = false)
            restoring.mutate {
                it.getCompoundOrEmpty("Pages").put("1", savedPage.copy())
                it.put("LocalInventory", emptyInventory.copy())
            }
            val pageRevision = restoring.history().single()
            restoring.mutate {
                it.getCompoundOrEmpty("Pages").put("1", emptyInventory.copy())
                it.put("LocalInventory", kit(mapOf(35 to encoded), fullSnapshot = false))
            }
            val inventoryRevision = restoring.history().last()
            val validateRevision: (CompoundTag) -> Unit = { ClientItemStorage.validateRevision(it, readStack) }
            restoring.restoreRevision(pageRevision, validateRevision)
            check(restoring.snapshot().getCompoundOrEmpty("Pages").getCompoundOrEmpty("1") == savedPage)
            check(ClientItemStorage.items(restoring.snapshot().getCompoundOrEmpty("LocalInventory")).isEmpty())
            restoring.restoreRevision(inventoryRevision, validateRevision)
            check(ClientItemStorage.items(restoring.snapshot().getCompoundOrEmpty("LocalInventory")).getValue(35) == encoded)
            check(ClientItemStorage.items(restoring.snapshot().getCompoundOrEmpty("Pages").getCompoundOrEmpty("1")).isEmpty())
            check(ItemVault(revisionChecks).snapshot() == restoring.snapshot())
            check(restoring.snapshot().getCompoundOrEmpty("Kits").isEmpty)

            fun rejectedRevision(edit: CompoundTag.() -> Unit) {
                val name = "revision-999-${java.util.UUID.randomUUID()}.nbt"
                val candidate = restoring.snapshot().apply {
                    getCompoundOrEmpty("Pages").put("1", savedPage.copy())
                    edit()
                }
                NbtIo.writeCompressed(candidate, revisionChecks.resolve(name))
                val beforeRestore = restoring.snapshot()
                fun disk() = Files.list(revisionChecks).use { paths ->
                    paths.toList().associate { it.fileName.toString() to Files.readAllBytes(it).toList() }
                }
                val beforeDisk = disk()
                val beforeHistory = restoring.history()
                check(runCatching { restoring.restoreRevision(name, validateRevision) }.isFailure) { "Accepted malformed revision: $candidate" }
                check(restoring.snapshot() == beforeRestore)
                check(restoring.revision() == beforeRestore.getLongOr("Revision", 0))
                check(ItemVault(revisionChecks).snapshot() == beforeRestore)
                check(disk() == beforeDisk)
                check(restoring.history() == beforeHistory)
            }
            fun rejectedInventory(tag: Tag) = rejectedRevision { put("LocalInventory", tag) }
            for (key in listOf("bad", "0", "-1", "2147483648", "999999999999999999999999", "01", "+1", " 1")) {
                rejectedRevision { getCompoundOrEmpty("Pages").put(key, savedPage.copy()) }
            }
            for (section in listOf("Pages", "Kits")) {
                for (entry in listOf(
                    StringTag.valueOf("bad"),
                    CompoundTag(),
                    CompoundTag().apply { putString("Items", "bad") },
                    CompoundTag().apply { put("Items", CompoundTag()) },
                    CompoundTag().apply { put("Items", ListTag().apply { add(StringTag.valueOf("bad")) }) }
                )) {
                    rejectedRevision { getCompoundOrEmpty(section).put("1", entry.copy()) }
                }
            }
            for (item in listOf(
                encoded.copy(),
                encoded.copy().apply { putInt("Slot", 0) },
                encoded.copy().apply { putByte("Slot", 54) }
            )) {
                rejectedRevision {
                    getCompoundOrEmpty("Pages").getCompoundOrEmpty("1").put("Items", ListTag().apply { add(item.copy()) })
                }
            }
            rejectedRevision {
                getCompoundOrEmpty("Pages").getCompoundOrEmpty("1").getListOrEmpty("Items").add(
                    savedPage.getListOrEmpty("Items")[0].copy()
                )
            }
            for (cursor in listOf(
                StringTag.valueOf("bad"),
                CompoundTag(),
                encoded.copy().apply { putInt("count", 0) },
                encoded.copy().apply { putInt("count", -1) },
                encoded.copy().apply { putString("components", "bad") },
                encoded.copy().apply { putString("id", "missing_mod:item") },
                rawStack(net.minecraft.world.item.Items.ENDER_PEARL).apply { putInt("count", 17) },
                encoded.copy().apply { put("components", CompoundTag().apply { putInt("minecraft:damage", -1) }) }
            )) {
                rejectedRevision { put("Cursor", cursor.copy()) }
            }
            fun source(page: Int = 1, slot: Int = 0) = CompoundTag().apply { putInt("Page", page); putInt("Slot", slot) }
            rejectedRevision { put("CursorSource", source()) }
            for (source in listOf(
                StringTag.valueOf("bad"), CompoundTag(), source(0), source(-1), source(slot = -1), source(slot = 54),
                source().apply { putString("Page", "1") }, source().apply { putByte("Page", 1) },
                source().apply { putString("Slot", "0") }, source().apply { remove("Slot") }
            )) {
                rejectedRevision { put("Cursor", encoded.copy()); put("CursorSource", source.copy()) }
            }
            rejectedInventory(StringTag.valueOf("bad"))
            rejectedInventory(CompoundTag())
            rejectedInventory(CompoundTag().apply { putString("Items", "bad") })
            rejectedInventory(CompoundTag().apply { put("Items", ListTag().apply { add(StringTag.valueOf("bad")) }) })
            rejectedInventory(kit(mapOf(36 to encoded), fullSnapshot = false))
            rejectedInventory(kit(mapOf(0 to encoded), fullSnapshot = false).apply {
                getListOrEmpty("Items").add(getListOrEmpty("Items")[0].copy())
            })
            rejectedInventory(kit(mapOf(0 to encoded), fullSnapshot = false).apply {
                (getListOrEmpty("Items")[0] as CompoundTag).putInt("Slot", 0)
            })
            rejectedInventory(kit(mapOf(35 to encoded.copy().apply { putInt("count", 0) }), fullSnapshot = false))
            rejectedInventory(kit(mapOf(35 to encoded.copy().apply { putString("components", "bad") }), fullSnapshot = false))
            rejectedInventory(kit(mapOf(35 to encoded.copy().apply { putString("id", "missing_mod:item") }), fullSnapshot = false))
            rejectedInventory(kit(mapOf(35 to rawStack(net.minecraft.world.item.Items.ENDER_PEARL).apply { putInt("count", 17) }), fullSnapshot = false))

            val legacyRevision = "revision-1000-legacy.nbt"
            NbtIo.writeCompressed(restoring.snapshot().apply {
                remove("LocalInventory")
                getCompoundOrEmpty("Pages").put("1", savedPage.copy())
            }, revisionChecks.resolve(legacyRevision))
            restoring.restoreRevision(legacyRevision, validateRevision)
            check(!restoring.snapshot().contains("LocalInventory"))
            check(restoring.snapshot().getCompoundOrEmpty("Pages").getCompoundOrEmpty("1") == savedPage)
            check(ItemVault(revisionChecks).snapshot() == restoring.snapshot())
            val cursorRevision = "revision-1001-cursor.nbt"
            val cursorCandidate = restoring.snapshot().apply {
                getCompoundOrEmpty("Pages").put(Int.MAX_VALUE.toString(), emptyInventory.copy())
                put("Cursor", encoded.copy())
                put("CursorSource", source(Int.MAX_VALUE, 53))
            }
            validateRevision(cursorCandidate.copy().apply { remove("CursorSource") })
            NbtIo.writeCompressed(cursorCandidate, revisionChecks.resolve(cursorRevision))
            restoring.restoreRevision(cursorRevision, validateRevision)
            check(restoring.snapshot().get("Cursor") == encoded)
            check(restoring.snapshot().get("CursorSource") == source(Int.MAX_VALUE, 53))
            check(ItemVault(revisionChecks).snapshot() == restoring.snapshot())

            val unknown = CompoundTag().apply { putByte("Slot", 53); putString("id", "missing_mod:item"); putInt("count", 3); put("components", CompoundTag().apply { putString("missing_mod:component", "opaque") }) }
            val container = CompoundTag().apply { put("Items", ListTag().apply { add(unknown) }) }
            val raw = ClientItemStorage.items(container).getValue(53)
            check(raw.getStringOr("id", "") == "missing_mod:item")
            check(raw.getCompoundOrEmpty("components").getStringOr("missing_mod:component", "") == "opaque")
            check(!raw.contains("Slot"))
            val duplicate = container.copy().apply { getListOrEmpty("Items").add(unknown.copy()) }
            check(runCatching { ClientItemStorage.items(duplicate) }.isFailure)
            val blocker = directory.resolve("cap-test.bin")
            java.io.RandomAccessFile(blocker.toFile(), "rw").use { it.setLength(ItemVault.DISK_CAP) }
            val beforeCap = vault.snapshot()
            check(runCatching { vault.mutate { it.putString("Cap", "rejected") } }.isFailure)
            check(vault.snapshot() == beforeCap)
            check(ItemVault(directory).snapshot() == beforeCap)
            Files.delete(blocker)
            Files.write(root, byteArrayOf(1, 2, 3))
            check(runCatching { ItemVault(directory) }.isFailure)
            check(Files.readAllBytes(root).contentEquals(byteArrayOf(1, 2, 3)))
            println("ClientItemStorageCheck passed: 41-slot replacement, armor/offhand mapping, empty clears, legacy scope, preflight failures without sends, persistent rollback, vault isolation, paths/revisions/corrupt originals")
        } finally {
            Files.walk(directory).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
        }
        ClientChestLibraryCheck.main(args)
    }
}
