package zone.hory.spotlight.platform

import zone.hory.spotlight.core.storage.ItemVault
import net.minecraft.nbt.*
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/** Standalone main; no client, world, UI, or test framework. */
object ClientChestLibraryCheck {
    @JvmStatic fun main(args: Array<String>) {
        net.minecraft.SharedConstants.tryDetectVersion()
        net.minecraft.server.Bootstrap.bootStrap()
        val registries = net.minecraft.data.registries.VanillaRegistries.createWorldLookup()
        net.minecraft.core.registries.BuiltInRegistries.DATA_COMPONENT_INITIALIZERS.build(registries).forEach { it.apply() }
        val ops = registries.createSerializationContext(NbtOps.INSTANCE)
        val encode: (ItemStack) -> CompoundTag = { ItemStack.CODEC.encodeStart(ops, it).getOrThrow() as CompoundTag }
        val decode: (CompoundTag) -> ItemStack = { ItemStack.CODEC.parse(ops, it).getOrThrow() }
        val directory = Files.createTempDirectory("spotlight-template-check")
        try {
            val vault = ItemVault(directory.resolve("library"))
            val library = TemplateCollections(vault)
            fun raw(id: String = "missing_mod:item", count: Int = 1) = CompoundTag().apply {
                putString("id", id)
                putInt("count", count)
                put("components", CompoundTag().apply { putString("missing_mod:component", "opaque") })
                put("Unknown", CompoundTag().apply { putLong("Preserve", 42) })
            }
            fun disk(path: Path): Map<String, List<Byte>> = Files.walk(path).use { paths ->
                paths.filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }.toList().associate {
                    path.relativize(it).toString() to Files.readAllBytes(it).toList()
                }
            }
            fun rejected(message: String? = null, action: () -> Unit) {
                val before = vault.snapshot()
                val bytes = disk(vault.directory)
                val failure = runCatching(action).exceptionOrNull()
                check(failure != null)
                if (message != null) check(failure.message == message)
                check(vault.snapshot() == before && ItemVault(vault.directory).snapshot() == before)
                check(disk(vault.directory) == bytes)
            }
            check(library.collections().isEmpty() && library.entries().isEmpty() && !library.hasLegacy())
            for (name in listOf("", " ", "a".repeat(129), "a\nb", "a\u0000b", "a\u007fb", "a\u202eb")) {
                rejected { library.create(name) }
            }
            val source = library.create(" Tools ")
            val target = library.create("Other")
            check(source == 1 && target == 2)
            check(library.collections() == listOf(1 to "Tools", 2 to "Other"))
            vault.mutate { root ->
                root.getCompoundOrEmpty("Pages").put(Int.MAX_VALUE.toString(), CompoundTag().apply {
                    putString("Name", "Far")
                    put("Items", ListTag())
                })
                root.putString("Unrelated", "keep")
            }
            val gap = library.create("Gap")
            check(gap == 3)
            library.removeCollection(target)
            check(library.create("Reused") == target)
            val supplied = raw()
            val original = supplied.copy()
            val entry = library.save(source, supplied)
            check(entry.key == "1:0" && entry.raw == original && entry.revision == vault.snapshot().getLongOr("PagesRevision", 0))
            supplied.putInt("count", 9)
            check(library.entries().single().raw == original)
            entry.raw.putInt("count", 7)
            check(library.entries().single().raw == original)
            val selected = library.entries().single()
            val revision = library.revision()
            check(library.save(source, original) == selected && library.revision() == revision)
            library.rename(source, "Renamed")
            check(library.entries().single().collection == "Renamed")
            rejected { library.removeCollection(source) }
            rejected { library.rename(source, "bad\nname") }
            rejected { library.save(0, original) }
            rejected { library.save(999, original) }
            for (bad in listOf(
                raw("bad id"), raw(""), raw(count = 0), raw(count = -1),
                raw().apply { putByte("count", 1) }, raw().apply { putString("components", "bad") },
                raw().apply { putByte("Slot", 0) }, raw().apply { remove("id") }
            )) {
                rejected { library.save(source, bad) }
                rejected { library.create("Invalid item", bad) }
            }

            // Unknown page/stack fields survive edits, moves, duplicates, and export/import.
            vault.mutate { it.getCompoundOrEmpty("Pages").getCompoundOrEmpty(source.toString()).putString("PageMetadata", "keep") }
            rejected("Stale template; refresh collection") { library.move(selected, target) }
            library.move(library.entries().single(), target)
            check(library.entries().single().page == target && library.entries().single().raw == original)
            rejected { library.remove(selected) }
            rejected { library.move(selected, target) }
            rejected { library.duplicate(selected, source) }
            var moved = library.entries().single()
            library.duplicate(moved, source)
            check(library.entries().size == 2 && library.entries().all { it.raw == original })
            moved = library.entries().first { it.key == moved.key }
            library.duplicate(moved, target)
            check(library.entries().count { it.page == target } == 2)
            moved = library.entries().first { it.key == moved.key }
            val beforeSelfMove = library.revision()
            library.move(moved, target)
            check(library.revision() == beforeSelfMove)
            library.remove(moved)
            rejected { library.remove(moved) }
            // A different raw value reusing the same slot must not be overwritten by an old selection.
            val replacement = library.save(target, raw(count = 2))
            check(replacement.slot == moved.slot)
            rejected { library.move(moved, source) }
            rejected { library.duplicate(moved, source) }
            rejected { library.remove(moved) }
            rejected { library.obtain(moved, 1, decode) { error("Stale obtain sent") } }
            check(vault.snapshot().getCompoundOrEmpty("Pages").getCompoundOrEmpty(source.toString()).getStringOr("PageMetadata", "") == "keep")
            check(vault.snapshot().getStringOr("Unrelated", "") == "keep")

            // Identical raw NBT in a reused slot (or reused page) must not revive an old selection.
            val reusePage = library.create("Reuse")
            val stale = library.save(reusePage, original)
            library.remove(stale)
            val reused = library.save(reusePage, original)
            check(reused.key == stale.key && reused.raw == stale.raw && reused.revision > stale.revision)
            fun rejectsStale(entry: ChestTemplate) {
                rejected("Stale template; refresh collection") { library.move(entry, entry.page) }
                rejected("Stale template; refresh collection") { library.duplicate(entry, source) }
                rejected("Stale template; refresh collection") { library.remove(entry) }
                rejected("Stale template; refresh collection") { library.obtain(entry, 1, decode) { error("Stale obtain sent") } }
            }
            rejectsStale(stale)
            library.remove(reused)
            library.removeCollection(reusePage)
            check(library.create("Reuse again") == reusePage)
            val recreated = library.save(reusePage, original)
            check(recreated.key == reused.key && recreated.raw == reused.raw)
            rejectsStale(reused)

            val full = library.create("Full")
            repeat(54) { library.save(full, raw(count = it + 1)) }
            val fullEntry = library.entries().first { it.page == full }
            check(library.save(full, fullEntry.raw) == fullEntry)
            val fullRevision = library.revision()
            library.move(fullEntry, full)
            check(library.revision() == fullRevision)
            rejected { library.duplicate(fullEntry, full) }
            rejected { library.save(full, raw(count = 55)) }
            rejected { library.move(library.entries().first { it.key == replacement.key }, full) }
            rejected { library.duplicate(library.entries().first { it.key == replacement.key }, full) }

            // Real stack save/obtain are copy-only, including a deliberately mutating callback.
            val stack = ItemStack(Items.DIAMOND_SWORD)
            stack.damageValue = 7
            val beforeStack = encode(stack)
            val savedStack = library.save(gap, stack) { copy ->
                val encoded = encode(copy)
                copy.count = 0
                encoded
            }
            check(encode(stack) == beforeStack && savedStack.raw == beforeStack)
            check(decode(savedStack.raw).damageValue == 7)
            rejected { library.save(gap, ItemStack.EMPTY, encode) }
            rejected { library.save(gap, ItemStack(Items.ENDER_PEARL, 17), encode) }
            val pearl = library.save(gap, ItemStack(Items.ENDER_PEARL, 3), encode)
            var given = 0
            for (count in listOf(0, -1, 17, Int.MAX_VALUE)) {
                rejected { library.obtain(pearl, count, decode) { given++ } }
            }
            library.obtain(pearl, 16, decode) { copies ->
                check(copies.single().getIntOr("count", 0) == 16)
                copies.single().putInt("count", 1)
                given++
            }
            check(given == 1 && library.entries().first { it.key == pearl.key }.raw == pearl.raw)
            check(encode(stack) == beforeStack)
            rejected { library.obtain(pearl, 1, { ItemStack(Items.ENDER_PEARL, 17) }) { error("Oversized stack sent") } }
            val invalidStack = ItemStack(Items.DIAMOND_SWORD).apply {
                set(net.minecraft.core.component.DataComponents.MAX_STACK_SIZE, 2)
            }
            check(ItemStack.validateStrict(invalidStack).error().isPresent)
            rejected { library.obtain(library.entries().first { it.key == savedStack.key }, 1, { invalidStack }) { error("Invalid components sent") } }

            library.export(source, "templates.nbt")
            val exported = ItemVault.read(vault.localFile("templates.nbt"))
            check(exported.getStringOr("id", "") == "minecraft:chest")
            check(exported.getStringOr("PageMetadata", "") == "keep")
            rejected { library.export(source, "templates.nbt") }
            rejected { library.export(source, "../escape.nbt") }
            rejected { library.importCollection("../escape.nbt") }
            rejected { library.importCollection("/tmp/escape.nbt") }
            val link = vault.localFile("link.nbt")
            Files.createSymbolicLink(link, vault.localFile("templates.nbt"))
            rejected { library.importCollection("link.nbt") }
            rejected { library.export(source, "link.nbt") }
            val imported = library.importCollection("templates.nbt")
            check(library.collections().contains(imported to "Imported $imported"))
            check(library.entries().single { it.page == imported }.raw == original)
            check(vault.snapshot().getCompoundOrEmpty("Pages").getCompoundOrEmpty(imported.toString()).getStringOr("PageMetadata", "") == "keep")
            vault.export("empty.nbt", CompoundTag().apply { put("Items", ListTag()) })
            val emptyImport = library.importCollection("empty.nbt")
            check(library.entries().none { it.page == emptyImport })
            for ((index, malformed) in listOf(
                CompoundTag(),
                CompoundTag().apply { putString("Items", "bad") },
                CompoundTag().apply { put("Items", CompoundTag()) },
                CompoundTag().apply { put("Items", ListTag().apply { add(StringTag.valueOf("bad")) }) },
                exported.copy().apply { (getListOrEmpty("Items")[0] as CompoundTag).remove("Slot") },
                exported.copy().apply { (getListOrEmpty("Items")[0] as CompoundTag).putInt("Slot", 0) },
                exported.copy().apply { (getListOrEmpty("Items")[0] as CompoundTag).putByte("Slot", 54) },
                exported.copy().apply { (getListOrEmpty("Items")[0] as CompoundTag).putByte("Slot", (-1).toByte()) },
                exported.copy().apply { getListOrEmpty("Items").add(getListOrEmpty("Items")[0].copy()) }
            ).withIndex()) {
                val file = "invalid-$index.nbt"
                vault.export(file, malformed)
                rejected { library.importCollection(file) }
            }
            // Raw import must round-trip opaque recovery data, without permitting unsafe obtain.
            for ((index, opaqueRaw) in listOf(
                raw(count = 0), raw().apply { putString("components", "bad") },
                CompoundTag().apply { putString("Unknown", "not a decodable stack") }
            ).withIndex()) {
                val file = "opaque-$index.nbt"
                vault.export(file, CompoundTag().apply {
                    put("Items", ListTag().apply { add(opaqueRaw.copy().apply { putByte("Slot", 0) }) })
                })
                val opaquePage = library.importCollection(file)
                check(library.entries().single { it.page == opaquePage }.raw == opaqueRaw)
                rejected { library.obtain(library.entries().single { it.page == opaquePage }, 1, decode) { error("Opaque stack sent") } }
            }
            val oldPages = vault.snapshot().getCompoundOrEmpty("Pages").copy()
            // Recovery intentionally preserves even structurally invalid/unavailable item NBT.
            val cursor = raw("missing_mod:cursor").apply { putString("components", "undecodable") }
            val legacy = (0 until 60).map { raw("missing_mod:item_$it", -it).apply { putByte("Slot", it.toByte()) } }
            vault.mutate { it.put("Cursor", cursor.copy()) }
            val restorePoint = library.history().last()
            vault.mutate {
                it.put("CursorSource", CompoundTag().apply { putInt("Page", source); putInt("Slot", 0); putString("Unknown", "source") })
                it.put("LocalInventory", CompoundTag().apply {
                    put("Items", ListTag().apply { legacy.forEach { add(it.copy()) } })
                    putString("Unknown", "inventory")
                })
            }
            val legacyOriginals = CompoundTag().apply {
                val snapshot = vault.snapshot()
                listOf("Cursor", "CursorSource", "LocalInventory").forEach { put(it, snapshot.get(it)!!.copy()) }
            }
            check(library.hasLegacy())
            rejected { vault.restoreRevision(restorePoint) }
            vault.beforeCurrentWrite = { throw IOException("Injected current write failure") }
            rejected { library.recoverLegacy() }
            rejected("Injected current write failure") { library.move(library.entries().first { it.key == replacement.key }, gap) }
            rejected("Injected current write failure") { library.duplicate(library.entries().first { it.key == replacement.key }, target) }
            rejected("Injected current write failure") { library.remove(library.entries().first { it.key == replacement.key }) }
            rejected { library.rename(source, "Disk failure") }
            rejected { library.removeCollection(emptyImport) }
            rejected { library.save(source, raw(count = 12)) }
            rejected { library.create("Disk failure") }
            rejected { library.importCollection("templates.nbt") }
            vault.beforeCurrentWrite = {}
            val beforeRecovery = library.revision()
            check(library.recoverLegacy() == 61 && !library.hasLegacy())
            check(library.revision() == beforeRecovery + 1)
            val recoveredPages = library.collections().filter { it.second.startsWith("Recovery ") }.map { it.first }
            check(recoveredPages.size == 2)
            for (number in recoveredPages) {
                check(vault.snapshot().getCompoundOrEmpty("Pages").getCompoundOrEmpty(number.toString()).get("LegacyRecovery") == legacyOriginals)
                library.export(number, "recovery-$number.nbt")
                check(ItemVault.read(vault.localFile("recovery-$number.nbt")).get("LegacyRecovery") == legacyOriginals)
            }
            library.export(recoveredPages[0], "recovery.nbt")
            val recoveryExport = ItemVault.read(vault.localFile("recovery.nbt"))
            check(recoveryExport.get("LegacyRecovery") == legacyOriginals)
            val recoveryImport = library.importCollection("recovery.nbt")
            check(vault.snapshot().getCompoundOrEmpty("Pages").getCompoundOrEmpty(recoveryImport.toString()) == recoveryExport.copy().apply { putString("Name", "Imported $recoveryImport") })
            val recovered = library.entries().filter { it.page in recoveredPages }
            check(recovered.count { it.page == recoveredPages[0] } == 54)
            check(recovered.count { it.page == recoveredPages[1] } == 7)
            check(recovered.map { it.raw } == listOf(cursor) + legacy.map { it.copy().apply { remove("Slot") } })
            for (key in oldPages.keySet()) check(vault.snapshot().getCompoundOrEmpty("Pages").get(key) == oldPages.get(key))
            val afterRecovery = vault.snapshot()
            check(library.recoverLegacy() == 0 && vault.snapshot() == afterRecovery)
            check(ItemVault(vault.directory).snapshot() == afterRecovery)
            val recoveryRevision = library.history().last()
            library.rename(source, "Temporary")
            val beforeRestore = library.entries().first()
            // Opaque pages and every page's recovery metadata survive registry-aware restoration.
            vault.restoreRevision(recoveryRevision) { restored ->
                ClientItemStorage.validateRevision(restored) { error("Raw page decoded during restoration") }
            }
            check(vault.snapshot().get("Pages") == afterRecovery.get("Pages"))
            check(vault.pagesRevision() == beforeRestore.revision + 1)
            check(ItemVault(vault.directory).snapshot() == vault.snapshot())
            rejectsStale(beforeRestore)
            // Once the current cursor is recovered, core restore can read an opaque legacy cursor.
            vault.restoreRevision(restorePoint)
            check(library.hasLegacy())
            check(library.recoverLegacy() == 1)
            val opaque = library.entries().first { it.raw == cursor }
            library.duplicate(opaque, source)
            library.move(library.entries().first { it.key == opaque.key }, source)
            check(library.entries().count { it.page == source && it.raw == cursor } == 2)
            val recoveryDeleteError = "Collection contains LegacyRecovery backup; deletion blocked. Export it for safekeeping; revision history is bounded."
            check(library.entries().none { it.page == opaque.page })
            rejected(recoveryDeleteError) { library.removeCollection(opaque.page) }
            val removedRecoveryEntry = library.save(opaque.page, original)
            library.remove(removedRecoveryEntry)
            rejected(recoveryDeleteError) { library.removeCollection(opaque.page) }
            val opaqueCopy = library.entries().first { it.page == source && it.raw == cursor }
            library.remove(opaqueCopy)
            rejected { library.remove(opaqueCopy) }
            val onlySource = vault.snapshot()
            vault.mutate { it.put("CursorSource", CompoundTag()) }
            check(library.hasLegacy() && library.recoverLegacy() == 0 && !library.hasLegacy())
            val sourceOnlyRecovery = library.collections().last { it.second.startsWith("Recovery ") }.first
            check(vault.snapshot().getCompoundOrEmpty("Pages").getCompoundOrEmpty(sourceOnlyRecovery.toString())
                .getCompoundOrEmpty("LegacyRecovery").get("CursorSource") == CompoundTag())
            for (key in onlySource.getCompoundOrEmpty("Pages").keySet()) {
                check(vault.snapshot().getCompoundOrEmpty("Pages").get(key) == onlySource.getCompoundOrEmpty("Pages").get(key))
            }
            check(library.entries().none { it.page == sourceOnlyRecovery })
            rejected(recoveryDeleteError) { library.removeCollection(sourceOnlyRecovery) }
            library.export(sourceOnlyRecovery, "metadata-recovery.nbt")
            val metadataExport = ItemVault.read(vault.localFile("metadata-recovery.nbt"))
            check(metadataExport.getCompoundOrEmpty("LegacyRecovery").get("CursorSource") == CompoundTag())
            val metadataImport = library.importCollection("metadata-recovery.nbt")
            check(library.entries().none { it.page == metadataImport })
            rejected(recoveryDeleteError) { library.removeCollection(metadataImport) }
            // Presence, not type or contents, protects even opaque imported backup metadata.
            vault.export("opaque-metadata.nbt", CompoundTag().apply {
                put("Items", ListTag())
                putString("LegacyRecovery", "opaque")
            })
            val opaqueMetadata = library.importCollection("opaque-metadata.nbt")
            rejected(recoveryDeleteError) { library.removeCollection(opaqueMetadata) }
            library.removeCollection(emptyImport)
            check(library.collections().none { it.first == emptyImport })
            // A malformed container aborts rather than silently dropping legacy data.
            vault.mutate {
                it.put("Cursor", cursor.copy())
                it.put("LocalInventory", CompoundTag().apply { putString("Items", "bad") })
            }
            rejected { library.recoverLegacy() }
            check(library.hasLegacy())
            check(library.history() == vault.history())

            // Legacy roots default to generation zero; Archive writes must not stale selections.
            val legacyDirectory = Files.createDirectories(directory.resolve("pages-generation"))
            val known = encode(ItemStack(Items.ENDER_PEARL, 3))
            val legacyRoot = CompoundTag().apply {
                putInt("Version", 1)
                putLong("Revision", 7)
                put("Pages", CompoundTag().apply {
                    put("1", CompoundTag().apply {
                        put("Items", ListTag().apply { add(known.copy().apply { putByte("Slot", 0) }) })
                    })
                })
                put("Kits", CompoundTag())
                put("Archive", CompoundTag())
            }
            NbtIo.writeCompressed(legacyRoot, legacyDirectory.resolve("vault.nbt"))
            val generationVault = ItemVault(legacyDirectory)
            val generations = TemplateCollections(generationVault)
            val legacySelection = generations.entries().single()
            check(legacySelection.revision == 0L)
            fun archiveWrite() {
                val generation = generationVault.snapshot().getLongOr("PagesRevision", 0)
                val revision = generations.revision()
                generationVault.mutate { root ->
                    ClientItemStorage.appendArchive(root, mapOf("archive-$revision" to known.copy()))
                }
                check(generations.revision() == revision + 1)
                check(generationVault.snapshot().getLongOr("PagesRevision", 0) == generation)
            }
            archiveWrite()
            check(generations.save(1, known) == legacySelection)
            generations.move(legacySelection, 1)
            generations.obtain(legacySelection, 1, decode) { check(it.single().getIntOr("count", 0) == 1) }
            val other = generations.create("Other")
            var selection = generations.entries().single()
            archiveWrite()
            generations.duplicate(selection, other)
            selection = generations.entries().first { it.page == 1 }
            archiveWrite()
            generations.move(selection, other)
            selection = generations.entries().first()
            archiveWrite()
            generations.remove(selection)
            check(ItemVault(legacyDirectory).snapshot() == generationVault.snapshot())

            // Create-and-save validates before committing one revision, with no orphan on failure.
            fun rejectedCreate(action: () -> Unit) {
                val before = generationVault.snapshot()
                val bytes = disk(legacyDirectory)
                check(runCatching(action).isFailure)
                check(generationVault.snapshot() == before && ItemVault(legacyDirectory).snapshot() == before)
                check(disk(legacyDirectory) == bytes)
            }
            rejectedCreate { generations.create(" ", known) }
            rejectedCreate { generations.create("Empty", ItemStack.EMPTY, encode) }
            rejectedCreate { generations.create("Oversized", ItemStack(Items.ENDER_PEARL, 17), encode) }
            rejectedCreate { generations.create("Invalid", invalidStack, encode) }
            rejectedCreate { generations.create("Encoding failure", ItemStack(Items.ENDER_PEARL)) { error("Injected encode failure") } }
            generationVault.beforeCurrentWrite = { throw IOException("Injected current write failure") }
            rejectedCreate { generations.create("No orphan", known) }
            rejectedCreate { generations.create("No stack orphan", ItemStack(Items.ENDER_PEARL), encode) }
            generationVault.beforeCurrentWrite = {}
            val beforeCreate = generationVault.snapshot()
            val input = ItemStack(Items.ENDER_PEARL, 3)
            val created = generations.create(" Atomic ", input) { copy ->
                encode(copy).also { copy.count = 0 }
            }
            check(input.count == 3)
            check(generations.collections().contains(created to "Atomic"))
            check(generations.entries().single { it.page == created }.raw == known)
            check(generations.revision() == beforeCreate.getLongOr("Revision", 0) + 1)
            check(generationVault.snapshot().getLongOr("PagesRevision", 0) == beforeCreate.getLongOr("PagesRevision", 0) + 1)
            val rawInput = known.copy()
            val rawCreated = generations.create("Raw atomic", rawInput)
            rawInput.putInt("count", 9)
            check(generations.entries().single { it.page == rawCreated }.raw == known)
            println("ClientChestLibraryCheck passed: collections, page generations, stale guards, Archive isolation, atomic create/save, copy-only, raw preservation, atomic recovery, disk rollback, safe import/export")
        } finally {
            Files.walk(directory).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
        }
    }
}
