package zone.hory.spotlight.platform

import zone.hory.spotlight.commands.creativePlan
import zone.hory.spotlight.core.storage.ItemVault
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.client.Minecraft
import zone.hory.spotlight.ui.ConfirmSpotlightScreen
import net.minecraft.network.chat.Component
import net.minecraft.nbt.*
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.GameType
import java.security.MessageDigest

object ClientItemStorage {
    private val client get() = Minecraft.getInstance()
    private val vault by lazy { ItemVault(FabricLoader.getInstance().configDir.resolve("spotlight/item-storage")) }
    var failure: String? = null
        private set
    private var archiveStopped = false
    private var previousObserved = emptyList<ItemStack>()
    private var archivedIds: Set<String> = emptySet()
    private var archivedRevision = -1L
    private fun currentArchiveIds(): Set<String> {
        val rev = store().revision()
        if (rev != archivedRevision) { archivedRevision = rev; archivedIds = store().sectionKeys("Archive") }
        return archivedIds
    }
    fun initialize() { try { vault.revision() } catch (e: Exception) { failure = "Vault unavailable: ${e.message}. Original preserved." } }
    private fun store(): ItemVault { check(failure == null) { failure.orEmpty() }; return vault }
    internal fun templateVault(): ItemVault = store()
    fun revision() = store().revision()
    private fun ops() = requireNotNull(client.connection) { "Join a world first" }.registryAccess().createSerializationContext(NbtOps.INSTANCE)
    fun encode(stack: ItemStack): CompoundTag {
        require(!stack.isEmpty) { "Empty stack" }
        return ItemStack.CODEC.encodeStart(ops(), stack).getOrThrow { IllegalArgumentException(it) } as CompoundTag
    }
    fun decode(raw: CompoundTag): ItemStack = ItemStack.CODEC.parse(ops(), raw).getOrThrow { IllegalArgumentException("Cannot restore with current registries: $it. Raw NBT preserved.") }.also {
        require(!it.isEmpty && it.count in 1..it.maxStackSize) { "Invalid stack count; raw NBT preserved" }
    }
    private fun digest(raw: CompoundTag): String {
        fun canonical(tag: Tag): String = when (tag) {
            is CompoundTag -> tag.keySet().sorted().joinToString(prefix = "{", postfix = "}") { key -> StringTag.valueOf(key).toString() + ":" + canonical(requireNotNull(tag.get(key))) }
            is ListTag -> tag.joinToString(prefix = "[", postfix = "]") { canonical(it) }
            else -> tag.toString()
        }
        return MessageDigest.getInstance("SHA-256").digest(canonical(raw).toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
    fun kits(): Map<String, CompoundTag> = section("Kits")
    fun archive(): Map<String, CompoundTag> = section("Archive")
    fun archiveEditedItems(vararg stacks: ItemStack) {
        check(client.isSameThread) { "Item archive requires the client thread" }
        val saved = currentArchiveIds()
        val additions = stacks.map { encode(it.copy()) }.associateBy(::digest).filterKeys { it !in saved }
        if (additions.isNotEmpty()) store().mutate { root -> appendArchive(root, additions) }
    }
    private fun section(key: String): Map<String, CompoundTag> = store().snapshot().getCompoundOrEmpty(key).let { section -> section.keySet().associateWith { section.getCompoundOrEmpty(it).copy() } }
    fun pages(query: String = ""): List<Pair<Int, String>> = section("Pages").map { (key, tag) -> key.toInt() to tag.getStringOr("Name", "Page $key") }.filter { query.isBlank() || it.second.contains(query, true) || it.first.toString() == query }.sortedBy { it.first }
    fun page(number: Int): CompoundTag { ItemVault.page(number); return section("Pages")[number.toString()] ?: CompoundTag().apply { putString("Name", "Page $number"); put("Items", ListTag()) } }
    fun items(container: CompoundTag): Map<Int, CompoundTag> {
        val result = linkedMapOf<Int, CompoundTag>()
        // Unset local inventory has no Items; a present malformed tag must never become empty.
        val entries = container.get("Items") ?: return emptyMap()
        require(entries is ListTag) { "Items must be a list" }
        for (entry in entries) {
            require(entry is CompoundTag) { "Items must contain compounds" }
            val slot = entry.getByte("Slot").orElseThrow { IllegalArgumentException("Missing byte Slot") }.toInt() and 255
            require(slot in 0..53 && slot !in result) { "Duplicate or invalid Slot" }
            val raw = entry.copy().apply { remove("Slot") }
            require(raw.getString("id").isPresent && raw.getInt("count").orElse(0) > 0) { "Expected 26.3 ItemStack id/count/components" }
            require(!raw.contains("components") || raw.get("components") is CompoundTag) { "Invalid components" }
            result[slot] = raw
        }
        return result
    }
    private fun container(name: String, stacks: Map<Int, CompoundTag>): CompoundTag = CompoundTag().apply {
        putString("Name", name)
        put("Items", ListTag().apply { stacks.toSortedMap().forEach { (slot, raw) -> add(raw.copy().apply { putByte("Slot", slot.toByte()) }) } })
    }
    fun renamePage(number: Int, name: String) {
        require(name.isNotBlank() && name.length <= 128) { "Page name must be 1..128 characters" }
        val page = page(number).apply { putString("Name", name.trim()) }
        store().mutate { it.getCompoundOrEmpty("Pages").put(number.toString(), page) }
    }
    fun cursor(): CompoundTag? = store().snapshot().getCompound("Cursor").orElse(null)?.copy()
    fun cursorSource(): Pair<Int, Int>? = store().snapshot().getCompound("CursorSource").orElse(null)?.let {
        it.getIntOr("Page", 0) to it.getIntOr("Slot", -1)
    }?.takeIf { it.first > 0 && it.second in 0..53 }
    internal fun validatePageReplacement(previous: Map<Int, CompoundTag>, next: Map<Int, CompoundTag>, decodeStack: (CompoundTag) -> ItemStack) {
        require(next.size <= 54 && next.keys.all { it in 0..53 }) { "Page holds slots 0..53" }
        previous.forEach { (slot, raw) -> if (raw != next[slot]) decodeStack(raw) }
        next.forEach { (slot, raw) ->
            if (raw != previous[slot]) {
                val stack = decodeStack(raw)
                require(!stack.isEmpty && stack.count in 1..stack.maxStackSize) { "Invalid stack count" }
                ItemStack.validateStrict(stack).getOrThrow { IllegalArgumentException(it) }
            }
        }
    }
    fun localInventory(): Map<Int, CompoundTag> = items(store().snapshot().getCompoundOrEmpty("LocalInventory"))
        fun atomicReplacePageItems(number: Int, stacks: Map<Int, CompoundTag>, cursor: CompoundTag?, source: Pair<Int, Int>?, localInventory: Map<Int, CompoundTag>? = null) {
        val previous = page(number)
        localInventory?.let {
            require(it.keys.all { slot -> slot in 0..35 }) { "Local inventory holds slots 0..35" }
            validatePageReplacement(this.localInventory(), it, ::decode)
        }
        val oldCursor = this.cursor()
        if (oldCursor != null && cursor != oldCursor) decode(oldCursor)
        validatePageReplacement(items(previous), stacks, ::decode)
        if (cursor != null && cursor != oldCursor) decode(cursor).also { ItemStack.validateStrict(it).getOrThrow { IllegalArgumentException(it) } }
        source?.let { require(it.first > 0 && it.second in 0..53) { "Invalid cursor source" } }
        val updated = previous.copy().apply { put("Items", container("", stacks).getListOrEmpty("Items")) }
        store().mutatePage(number) { saved, root ->
            localInventory?.let { root.put("LocalInventory", container("Local inventory", it)) }
            if (updated != previous) saved.put("Items", updated.getListOrEmpty("Items"))
            if (cursor == null) { root.remove("Cursor"); root.remove("CursorSource") }
            else {
                root.put("Cursor", cursor.copy())
                if (source == null) root.remove("CursorSource") else root.put("CursorSource", CompoundTag().apply { putInt("Page", source.first); putInt("Slot", source.second) })
            }
        }
    }
    fun copyToPage(number: Int, slot: Int, stack: ItemStack) {
        require(slot in 0..53) { "Invalid slot" }
        val previous = page(number)
        val stacks = items(previous).toMutableMap()
        require(slot !in stacks) { "Slot occupied; remove saved copy first" }
        stacks[slot] = encode(stack.copy())
        store().mutate { it.getCompoundOrEmpty("Pages").put(number.toString(), container(previous.getStringOr("Name", "Page $number"), stacks)) }
    }
    fun copyArchivePage(number: Int, raw: List<CompoundTag>) {
        require(raw.size <= 54) { "Page holds 54 slots" }
        raw.forEach { tag -> decode(tag).also { ItemStack.validateStrict(it).getOrThrow { e -> IllegalArgumentException(e) } } }
        val previous = page(number)
        require(items(previous).isEmpty()) { "Destination page must be empty" }
        store().mutate { it.getCompoundOrEmpty("Pages").put(number.toString(), container(previous.getStringOr("Name", "Page $number"), raw.mapIndexed { index, tag -> index to tag.copy() }.toMap())) }
    }
    fun removeCopy(number: Int, slot: Int) {
        val previous = page(number)
        val stacks = items(previous).toMutableMap().apply { remove(slot) }
        store().mutate { it.getCompoundOrEmpty("Pages").put(number.toString(), container(previous.getStringOr("Name", "Page $number"), stacks)) }
    }
    internal fun canManageKits() = client.gameMode?.playerMode == GameType.CREATIVE && client.player?.abilities?.instabuild == true
    private fun requireCreativeKitAccess() = check(canManageKits()) { "Creative mode required" }
    fun saveKit(name: String): String {
        requireCreativeKitAccess()
        require(name.isNotBlank() && name.length <= 128) { "Kit name must be 1..128 characters" }
        val snapshot = captureKit(name.trim())
        val id = MessageDigest.getInstance("SHA-256").digest(name.trim().toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        check(id !in kits()) { "Kit name exists; original preserved" }
        store().mutate { it.getCompoundOrEmpty("Kits").put(id, snapshot) }
        return id
    }
    fun deleteKit(id: String) {
        requireCreativeKitAccess()
        store().mutate {
            val kits = it.getCompoundOrEmpty("Kits")
            check(kits.contains(id)) { "Kit no longer exists" }
            kits.remove(id)
        }
    }
    fun replaceKit(id: String) {
        requireCreativeKitAccess()
        val kit = requireNotNull(kits()[id]) { "Kit no longer exists" }
        val snapshot = captureKit(kit.getStringOr("Name", id))
        store().mutate {
            val kits = it.getCompoundOrEmpty("Kits")
            check(kits.contains(id)) { "Kit no longer exists" }
            kits.put(id, snapshot)
        }
    }
    internal fun planKit(existing: List<ItemStack>, incoming: List<ItemStack>, limit: (ItemStack) -> Int): List<ItemStack> {
        val planned = existing.map { it.copy() }.toMutableList()
        incoming.forEach { stack -> creativePlan(planned, stack, stack.count, limit).forEach { (slot, result) -> planned[slot] = result } }
        return planned
    }
    internal fun creativeInventoryReady(active: net.minecraft.world.inventory.AbstractContainerMenu, inventory: net.minecraft.world.inventory.InventoryMenu): Boolean =
        (active === inventory || active is net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen.ItemPickerMenu) &&
            active.carried.isEmpty && inventory.carried.isEmpty

    fun give(raw: Collection<CompoundTag>) {
        check(client.isSameThread) { "Client thread required" }
        val player = requireNotNull(client.player) { "Join a world first" }
        val gameMode = requireNotNull(client.gameMode)
        check(gameMode.playerMode == GameType.CREATIVE && player.abilities.instabuild) { "Creative mode required" }
        check(client.connection?.connection?.isConnected == true) { "Connection unavailable" }
        check(creativeInventoryReady(player.containerMenu, player.inventoryMenu)) { "Close container and clear carried stack first" }
        val inventory = player.inventory
        val original = (0 until 36).map { inventory.getItem(it).copy() }
        check(player.inventoryMenu.carried.isEmpty) { "Clear carried stack first" }
        val incoming = raw.map(::decode)
        incoming.forEach { require(it.isItemEnabled(requireNotNull(client.level).enabledFeatures())) { "Item disabled in this world" } }
        val planned = planKit(original, incoming) { inventory.getMaxStackSize(it) }
        planned.forEach { if (!it.isEmpty) ItemStack.validateStrict(it).getOrThrow { message -> IllegalArgumentException(message) } }
        check(client.player === player && creativeInventoryReady(player.containerMenu, player.inventoryMenu)) { "Inventory changed" }
        planned.forEachIndexed { slot, stack ->
            if (!ItemStack.matches(stack, original[slot])) {
                inventory.setItem(slot, stack.copy())
                gameMode.handleCreativeModeItemAdd(stack.copy(), if (slot < 9) slot + 36 else slot)
            }
        }
        inventory.setChanged()
    }
    fun giveToEmptySlot(raw: CompoundTag, slot: Int) {
        check(client.isSameThread) { "Client thread required" }
        require(slot in 0..35) { "Invalid inventory slot" }
        val player = requireNotNull(client.player) { "Join a world first" }
        val mode = requireNotNull(client.gameMode)
        val level = requireNotNull(client.level)
        check(mode.playerMode == GameType.CREATIVE && player.abilities.instabuild) { "Creative mode required" }
        check(client.connection?.connection?.isConnected == true) { "Connection unavailable" }
        check(creativeInventoryReady(player.containerMenu, player.inventoryMenu)) { "Close container and clear carried stack first" }
        val stack = decode(raw)
        val target = player.inventoryMenu.getSlot(kitMenuSlot(slot))
        require(target.mayPlace(stack) && stack.count <= target.getMaxStackSize(stack) && stack.isItemEnabled(level.enabledFeatures())) { "Item cannot occupy inventory slot" }
        ItemStack.validateStrict(stack).getOrThrow { IllegalArgumentException(it) }
        check(target.item.isEmpty) { "Occupied inventory slot; overwrite blocked" }
        mode.handleCreativeModeItemAdd(stack.copy(), kitMenuSlot(slot))
        target.set(stack.copy())
        player.inventory.setChanged()
    }
    internal fun kitMenuSlot(slot: Int): Int {
        require(slot in 0..40) { "Invalid kit slot" }
        return when (slot) { in 0..8 -> slot + 36; in 9..35 -> slot; in 36..39 -> 44 - slot; else -> 45 }
    }
    fun isFullKit(kit: CompoundTag) = kit.getIntOr("KitVersion", 0) == 1 && kit.getIntOr("SavedSlots", 0) == 41
    private fun captureKit(name: String): CompoundTag {
        val inventory = requireNotNull(client.player) { "Join a world first" }.inventory
        return container(name, (0..40).filter { !inventory.getItem(it).isEmpty }.associateWith { encode(inventory.getItem(it).copy()) }).apply {
            putInt("KitVersion", 1); putInt("SavedSlots", 41)
        }
    }
    internal fun kitRestorePlan(kit: CompoundTag, decodeStack: (CompoundTag) -> ItemStack, validate: (Int, ItemStack) -> Unit): Map<Int, ItemStack> {
        require((!kit.contains("KitVersion") && !kit.contains("SavedSlots")) ||
            (kit.get("KitVersion") is IntTag && kit.get("SavedSlots") is IntTag && isFullKit(kit))) { "Unsupported kit snapshot version or slot count" }
        val entries = kit.get("Items")
        require(entries is ListTag && entries.size <= 41 && entries.all {
            it is CompoundTag && it.get("Slot") is ByteTag && it.get("count") is IntTag
        }) { "Expected kit Items list with byte slots and integer counts" }
        val raw = items(kit)
        require(raw.keys.all { it in 0..40 }) { "Kit contains unsupported BODY/SADDLE or invalid slots" }
        val slots = if (isFullKit(kit)) (0..40).toList() else (0..35).toList() + raw.keys.filter { it in 36..40 }.sorted()
        return slots.associate { slot ->
            val stack = raw[slot]?.let { entry ->
                decodeStack(entry).also { require(!it.isEmpty && it.count == entry.getIntOr("count", 0)) { "Invalid kit stack in slot $slot" } }
            } ?: ItemStack.EMPTY
            val menuSlot = kitMenuSlot(slot)
            if (!stack.isEmpty) {
                require(stack.count in 1..stack.maxStackSize) { "Invalid kit stack count" }
                ItemStack.validateStrict(stack).getOrThrow { IllegalArgumentException(it) }
                validate(menuSlot, stack)
            }
            menuSlot to stack.copy()
        }
    }
    fun lastKitBackup(): CompoundTag? = store().snapshot().getCompound("LastKitRestoreBackup").orElse(null)?.copy()
    fun restoreLastKitBackup() = requestKitRestore { requireNotNull(lastKitBackup()) { "No rollback backup saved" } }
    fun restoreKit(id: String) = requestKitRestore { requireNotNull(kits()[id]) { "Kit not found" } }
    private fun requestKitRestore(readKit: () -> CompoundTag) {
        requireCreativeKitAccess()
        check(client.isSameThread) { "Client thread required" }
        val player = requireNotNull(client.player) { "Join a world first" }
        val level = client.level
        val connection = client.connection
        val parent = client.gui.screen()
        val snapshot = readKit().copy()
        val scope = if (isFullKit(snapshot)) "all 41 inventory, armor and offhand slots" else "36 main slots and any explicitly saved equipment; unsaved legacy armor/offhand stay unchanged"
        client.gui.setScreen(ConfirmSpotlightScreen(parent ?: net.minecraft.client.gui.screens.TitleScreen(), "Overwrite inventory: ${snapshot.getStringOr("Name", "kit")}?",
            "Replaces $scope, including empty slots. Current inventory is saved as last rollback backup before sending. Creative only. Server may reject some packets; this is not atomic.",
            "Overwrite inventory") {
            try {
                check(client.player === player && client.level === level && client.connection === connection) { "World changed; request restore again" }
                performKitRestore(snapshot)
            } catch (e: Exception) { notifySpotlight("Kit restore stopped: ${e.message}") }
        })
    }
    private fun performKitRestore(kit: CompoundTag) {
        check(client.isSameThread) { "Client thread required" }
        val player = requireNotNull(client.player) { "Join a world first" }
        val gameMode = requireNotNull(client.gameMode)
        val connection = client.connection
        val level = client.level
        val selected = player.inventory.selectedSlot
        fun preflight() {
            check(client.player === player && client.level === level && client.gameMode === gameMode && client.connection === connection && connection?.connection?.isConnected == true) { "World or connection changed" }
            requireCreativeKitAccess()
            check(player.containerMenu === player.inventoryMenu && player.inventoryMenu.carried.isEmpty) { "Close container and clear carried stack first" }
            check(player.inventory.selectedSlot == selected) { "Selected slot changed" }
        }
        preflight()
        val planned = kitRestorePlan(kit, ::decode) { slot, stack ->
            val target = player.inventoryMenu.getSlot(slot)
            require(target.mayPlace(stack) && stack.count <= target.getMaxStackSize(stack)) { "Item cannot occupy saved slot $slot" }
            require(stack.isItemEnabled(requireNotNull(level).enabledFeatures())) { "Item disabled in this world" }
        }
        preflight()
        val backup = captureKit("Before kit restore")
        store().mutate { it.put("LastKitRestoreBackup", backup) }
        preflight()
        try {
            planned.forEach { (slot, stack) ->
                gameMode.handleCreativeModeItemAdd(stack.copy(), slot)
                player.inventoryMenu.getSlot(slot).set(stack.copy())
            }
            player.inventory.setChanged()
        } catch (e: Exception) {
            throw IllegalStateException("Some slots may have changed; rollback backup saved. ${e.message}", e)
        }
        notifySpotlight("Kit replacement requested; server may reject individual slots. Rollback backup saved in Kits.")
    }
    fun kitCommands(): List<SpotlightCommand> = try {
        kits().map { (id, kit) -> SpotlightCommand("kit:$id", "Restore kit: ${kit.getStringOr("Name", id)}", "Confirm slot replacement in Creative; saves rollback backup", unavailable = ::worldUnavailable) { restoreKit(id) } }
    } catch (e: Exception) { failure = "Vault unavailable: ${e.message}. Original preserved."; emptyList() }
    fun exportPage(number: Int, filename: String) = store().export(filename, page(number).apply { putString("id", "minecraft:chest") })
    fun importPage(number: Int, filename: String) {
        ItemVault.page(number)
        val imported = ItemVault.read(store().localFile(filename))
        require(imported.get("Items") is ListTag) { "Expected vanilla chest Items list; mod-specific formats not supported" }
        val stacks = items(imported)
        stacks.values.forEach { raw -> decode(raw).also { ItemStack.validateStrict(it).getOrThrow { e -> IllegalArgumentException(e) } } }
        require(items(page(number)).isEmpty()) { "Import needs an empty page; original preserved" }
        store().mutate { it.getCompoundOrEmpty("Pages").put(number.toString(), container(imported.getStringOr("Name", "Imported page $number"), stacks)) }
    }
    fun history() = store().history()
    internal fun validateRevision(restored: CompoundTag, readStack: (CompoundTag) -> ItemStack = ::decode) {
        fun validateStack(raw: CompoundTag) {
            require(raw.getInt("count").orElse(0) > 0) { "Invalid restored stack count" }
            val stack = readStack(raw)
            require(!stack.isEmpty && stack.count in 1..stack.maxStackSize) { "Invalid restored stack count" }
            ItemStack.validateStrict(stack).getOrThrow { IllegalArgumentException(it) }
        }
        for (section in listOf("Pages", "Kits", "Archive")) {
            val entries = restored.get(section)
            require(entries is CompoundTag) { "Invalid revision $section" }
            for (key in entries.keySet()) {
                if (section == "Pages") {
                    val number = key.toIntOrNull()
                    require(number != null && number > 0 && key == number.toString()) { "Invalid page key: $key" }
                }
                val entry = entries.get(key)
                require(entry is CompoundTag) { "Invalid $section entry" }
                if (section == "Pages") {
                    // Pages also hold opaque recovery/import data; decode only when obtaining items.
                    TemplateCollections.items(entry)
                } else if (section == "Archive") validateStack(entry) else {
                    require(entry.get("Items") is ListTag) { "$section Items must be a list" }
                    items(entry).values.forEach(::validateStack)
                }
            }
        }
        restored.get("Cursor")?.let {
            require(it is CompoundTag) { "Invalid cursor" }
            validateStack(it)
        }
        restored.get("CursorSource")?.let {
            require(it is CompoundTag && restored.get("Cursor") is CompoundTag) { "Invalid cursor source" }
            require(it.get("Page") is IntTag && it.get("Slot") is IntTag) { "Invalid cursor source fields" }
            require(it.getIntOr("Page", 0) > 0 && it.getIntOr("Slot", -1) in 0..53) { "Invalid cursor source" }
        }
    }
    fun restoreRevision(name: String) {
        store().restoreRevision(name) { validateRevision(it) }
        previousObserved = emptyList()
    }
    fun tick() {
        if (archiveStopped || failure != null || client.player == null || client.connection == null) return
        try {
            val player = requireNotNull(client.player)
            val observed = (0 until player.inventory.containerSize).map { player.inventory.getItem(it) } + player.containerMenu.slots.map { it.item } + listOf(player.containerMenu.carried)
            val sameSize = observed.size == previousObserved.size
            if (sameSize && observed.indices.all { ItemStack.matches(observed[it], previousObserved[it]) }) return
            val saved = currentArchiveIds()
            val additions = linkedMapOf<String, CompoundTag>()
            observed.forEachIndexed { index, stack ->
                if (stack.isEmpty || stack.componentsPatch.isEmpty) return@forEachIndexed
                if (sameSize && ItemStack.matches(stack, previousObserved[index])) return@forEachIndexed
                val raw = encode(stack.copy())
                val id = digest(raw)
                if (id !in saved) additions[id] = raw
            }
            if (additions.isNotEmpty()) store().mutate { root -> appendArchive(root, additions) }
            previousObserved = observed.map { it.copy() }
        } catch (e: Exception) {
            archiveStopped = true
            notifySpotlight("Item archive stopped: ${e.message}. Originals preserved. Reopen archive to retry.")
        }
    }
    internal fun appendArchive(root: CompoundTag, additions: Map<String, CompoundTag>) {
        val archive = root.getCompoundOrEmpty("Archive")
        val order = root.getCompound("ArchiveOrder").orElse(null)?.copy() ?: CompoundTag()
        var sequence = maxOf(root.getLongOr("ArchiveSequence", 0), order.keySet().maxOfOrNull { order.getLongOr(it, 0) } ?: 0)
        additions.forEach { (id, raw) -> if (!archive.contains(id)) {
            sequence = Math.addExact(sequence, 1)
            archive.put(id, raw.copy()); order.putLong(id, sequence)
        } }
        root.put("ArchiveOrder", order); root.putLong("ArchiveSequence", sequence)
    }
    internal fun orderedArchive(root: CompoundTag): List<Pair<String, CompoundTag>> {
        val archive = root.getCompoundOrEmpty("Archive")
        val order = root.getCompoundOrEmpty("ArchiveOrder")
        return archive.keySet().sortedWith(compareByDescending<String> { order.getLongOr(it, 0) }.thenBy { it }).map { it to archive.getCompoundOrEmpty(it).copy() }
    }
    fun archiveNewest() = orderedArchive(store().snapshot())
    fun resumeArchive() { archiveStopped = false; previousObserved = emptyList() }
}
