package zone.hory.spotlight.platform

import zone.hory.spotlight.core.storage.ItemVault
import net.minecraft.nbt.*
import net.minecraft.resources.ResourceLocation
import net.minecraft.world.item.ItemStack

/** Selection from one PagesRevision; refresh entries after a committed page edit. */
internal data class ChestTemplate(val page: Int, val slot: Int, val collection: String, val raw: CompoundTag, val revision: Long) {
    val key: String get() = "$page:$slot"
}

internal object ClientChestLibrary {
    private val library get() = TemplateCollections(ClientItemStorage.templateVault())
    fun revision(): Long = library.revision()
    fun collections(): List<Pair<Int, String>> = library.collections()
    fun entries(): List<ChestTemplate> = library.entries()
    fun create(name: String): Int = library.create(name)
    fun create(name: String, stack: ItemStack): Int = library.create(name, stack, ClientItemStorage::encode)
    fun rename(page: Int, name: String) = library.rename(page, name)
    fun save(page: Int, stack: ItemStack): ChestTemplate = library.save(page, stack, ClientItemStorage::encode)
    fun move(entry: ChestTemplate, destination: Int) = library.move(entry, destination)
    fun duplicate(entry: ChestTemplate, destination: Int) = library.duplicate(entry, destination)
    fun remove(entry: ChestTemplate) = library.remove(entry)
    fun removeCollection(page: Int) = library.removeCollection(page)
    fun recoverLegacy(): Int = library.recoverLegacy()
    fun hasLegacy(): Boolean = library.hasLegacy()
    fun obtain(entry: ChestTemplate, count: Int) = library.obtain(entry, count, ClientItemStorage::decode, ClientItemStorage::give)
    fun export(page: Int, filename: String) = library.export(page, filename)
    fun importCollection(filename: String): Int = library.importCollection(filename)
    fun history(): List<String> = library.history()
}

/** Raw operations need no world/registries; existing undecodable templates remain editable and exportable. */
internal class TemplateCollections(private val vault: ItemVault) {
    fun revision(): Long = vault.revision()
    fun history(): List<String> = vault.history()
    private fun pages(root: CompoundTag): CompoundTag = requireNotNull(root.get("Pages") as? CompoundTag) { "Invalid Pages" }
    private fun page(root: CompoundTag, number: Int): CompoundTag {
        ItemVault.page(number)
        return requireNotNull(pages(root).get(number.toString()) as? CompoundTag) { "Unknown collection $number" }
    }
    private fun name(value: String): String {
        require(value.isNotBlank() && value.length <= 128 && value.none { Character.isISOControl(it) || Character.getType(it) == Character.FORMAT.toInt() }) { "Name must be 1..128 characters without controls" }
        return value.trim()
    }
    private fun label(page: CompoundTag, number: Int): String = (if (page.contains("Name", 8)) page.getString("Name") else "Page $number")
    private fun numbers(pages: CompoundTag): List<Int> = pages.allKeys.map { key ->
        val number = key.toIntOrNull()
        require(number != null && number > 0 && key == number.toString()) { "Invalid page key: $key" }
        number
    }.sorted()
    private fun allocate(pages: CompoundTag): Int {
        var candidate = 1
        for (number in numbers(pages)) {
            if (number != candidate) break
            check(candidate < Int.MAX_VALUE) { "No free collection number" }
            candidate++
        }
        return candidate
    }

    private fun raw(item: CompoundTag): CompoundTag = item.copy().apply { remove("Slot") }
    private fun validate(raw: CompoundTag) {
        val id = raw.getString("id")
        require(id.isNotEmpty() && ResourceLocation.tryParse(id) != null) { "Invalid item id" }
        require(raw.get("count") is IntTag && (if (raw.contains("count", 3)) raw.getInt("count") else 0) > 0) { "Invalid item count" }
        require(!raw.contains("components") || raw.get("components") is CompoundTag) { "Invalid components" }
        require(!raw.contains("Slot")) { "Slot is collection metadata" }
    }
    private fun current(root: CompoundTag, entry: ChestTemplate): CompoundTag {
        check(entry.revision == (if (root.contains("PagesRevision", 4)) root.getLong("PagesRevision") else 0L)) { "Stale template; refresh collection" }
        require(entry.slot in 0..53) { "Invalid Slot" }
        val saved = items(page(root, entry.page)).map { it as CompoundTag }.firstOrNull {
            ((requireNotNull(it.get("Slot") as? net.minecraft.nbt.ByteTag) { "Missing byte Slot" }.asByte).toInt() and 255) == entry.slot
        }
        check(saved != null && raw(saved) == entry.raw) { "Stale template; refresh collection" }
        return saved
    }
    private fun append(page: CompoundTag, raw: CompoundTag): Int {
        val items = items(page)
        val occupied = items.map { (requireNotNull((it as CompoundTag).get("Slot") as? net.minecraft.nbt.ByteTag) { "Missing byte Slot" }.asByte).toInt() and 255 }.toSet()
        val slot = (0..53).firstOrNull { it !in occupied } ?: error("Collection holds 54 templates")
        items.add(raw.copy().apply { putByte("Slot", slot.toByte()) })
        return slot
    }
    private fun container(name: String): CompoundTag = CompoundTag().apply {
        putString("Name", name)
        put("Items", ListTag())
    }
    fun collections(): List<Pair<Int, String>> {
        val root = vault.snapshot()
        return numbers(pages(root)).map { it to label(page(root, it), it) }
    }
    fun entries(): List<ChestTemplate> {
        val root = vault.snapshot()
        return numbers(pages(root)).flatMap { number ->
            val page = page(root, number)
            items(page).map { it as CompoundTag }.sortedBy { (requireNotNull(it.get("Slot") as? net.minecraft.nbt.ByteTag) { "Missing byte Slot" }.asByte).toInt() and 255 }.map {
                ChestTemplate(number, (requireNotNull(it.get("Slot") as? net.minecraft.nbt.ByteTag) { "Missing byte Slot" }.asByte).toInt() and 255, label(page, number), raw(it), (if (root.contains("PagesRevision", 4)) root.getLong("PagesRevision") else 0L))
            }
        }
    }
    fun create(name: String): Int = create(container(name(name)))
    fun create(name: String, stack: ItemStack, encode: (ItemStack) -> CompoundTag): Int = create(name, encodeStack(stack, encode))
    fun create(name: String, raw: CompoundTag): Int {
        val copy = raw.copy()
        validate(copy)
        return create(container(name(name)).apply { append(this, copy) })
    }
    private fun create(collection: CompoundTag): Int {
        var number = 0
        vault.mutate { root ->
            val pages = pages(root)
            number = allocate(pages)
            pages.put(number.toString(), collection)
        }
        return number
    }
    fun rename(page: Int, name: String) {
        val valid = name(name)
        vault.mutate { page(it, page).putString("Name", valid) }
    }
    private fun encodeStack(stack: ItemStack, encode: (ItemStack) -> CompoundTag): CompoundTag {
        val copy = stack.copy()
        require(!copy.isEmpty && copy.count in 1..copy.maxStackSize) { "Invalid stack count" }
        ItemStack.validateComponents(copy.components).getOrThrow { IllegalArgumentException(it) }
        return encode(copy)
    }
    fun save(page: Int, stack: ItemStack, encode: (ItemStack) -> CompoundTag): ChestTemplate = save(page, encodeStack(stack, encode))
    /** Exact raw saves select the existing slot, even in a full collection. */
    fun save(page: Int, raw: CompoundTag): ChestTemplate {
        val copy = raw.copy()
        validate(copy)
        var result: ChestTemplate? = null
        vault.mutate { root ->
            val target = page(root, page)
            val existing = items(target).map { it as CompoundTag }.firstOrNull { raw(it) == copy }
            val slot = existing?.getByte("Slot")?.toInt()?.and(255) ?: append(target, copy)
            result = ChestTemplate(page, slot, label(target, page), copy.copy(), (if (root.contains("PagesRevision", 4)) root.getLong("PagesRevision") else 0L))
        }
        return requireNotNull(result).copy(revision = vault.pagesRevision())
    }
    fun move(entry: ChestTemplate, destination: Int) = transfer(entry, destination, true)
    fun duplicate(entry: ChestTemplate, destination: Int) = transfer(entry, destination, false)
    private fun transfer(entry: ChestTemplate, destination: Int, move: Boolean) {
        vault.mutate { root ->
            val saved = current(root, entry)
            val target = page(root, destination)
            if (move && entry.page == destination) return@mutate
            append(target, raw(saved))
            if (move) items(page(root, entry.page)).remove(saved)
        }
    }
    fun remove(entry: ChestTemplate) {
        vault.mutate { root -> items(page(root, entry.page)).remove(current(root, entry)) }
    }
    fun removeCollection(page: Int) {
        vault.mutate { root ->
            val collection = page(root, page)
            require(items(collection).isEmpty()) { "Collection must be empty" }
            require(!collection.contains("LegacyRecovery")) { "Collection contains LegacyRecovery backup; deletion blocked. Export it for safekeeping; revision history is bounded." }
            pages(root).remove(page.toString())
        }
    }
    fun hasLegacy(): Boolean = vault.snapshot().let { root -> legacyKeys.any(root::contains) }
    /** Returns recovered template count. Malformed containers abort; undecodable item compounds do not. */
    fun recoverLegacy(): Int {
        var recovered = 0
        vault.mutate { root ->
            val legacy = mutableListOf<CompoundTag>()
            root.get("Cursor")?.let {
                require(it is CompoundTag && !it.contains("Slot")) { "Invalid legacy Cursor; original preserved" }
                legacy.add(it.copy())
            }
            root.get("LocalInventory")?.let { inventory ->
                require(inventory is CompoundTag && inventory.get("Items") is ListTag) { "Invalid legacy LocalInventory; original preserved" }
                for (item in inventory.getList("Items", 10)) {
                    require(item is CompoundTag && item.get("Slot") is ByteTag) { "Invalid legacy item; original preserved" }
                    legacy.add(raw(item))
                }
            }
            val originals = CompoundTag().apply {
                legacyKeys.forEach { key -> root.get(key)?.let { put(key, it.copy()) } }
            }
            val pages = pages(root)
            val chunks = legacy.chunked(54).ifEmpty { if (originals.allKeys.isEmpty()) emptyList() else listOf(emptyList()) }
            chunks.forEach { chunk ->
                val number = allocate(pages)
                val collection = container("Recovery $number")
                // Keep original slots, container metadata, and cursor provenance exportable after history eviction.
                collection.put("LegacyRecovery", originals.copy())
                chunk.forEach { append(collection, it) }
                pages.put(number.toString(), collection)
            }
            recovered = legacy.size
            legacyKeys.forEach(root::remove)
        }
        return recovered
    }
    fun obtain(entry: ChestTemplate, count: Int, decode: (CompoundTag) -> ItemStack, give: (Collection<CompoundTag>) -> Unit) {
        val copy = raw(current(vault.snapshot(), entry))
        validate(copy)
        val stack = decode(copy.copy())
        require(!stack.isEmpty && stack.count in 1..stack.maxStackSize) { "Invalid saved stack count" }
        ItemStack.validateComponents(stack.components).getOrThrow { IllegalArgumentException(it) }
        require(count in 1..stack.maxStackSize) { "Count must be 1..maxStackSize" }
        copy.putInt("count", count)
        give(listOf(copy))
    }
    fun export(page: Int, filename: String) {
        val collection = page(vault.snapshot(), page)
        items(collection)
        vault.export(filename, collection.copy().apply { putString("id", "minecraft:chest") })
    }
    fun importCollection(filename: String): Int {
        val imported = ItemVault.read(vault.localFile(filename))
        // Import is raw storage, like recovery; registry/stack validation belongs at obtain.
        items(imported)
        var number = 0
        vault.mutate { root ->
            val pages = pages(root)
            number = allocate(pages)
            pages.put(number.toString(), imported.copy().apply { putString("Name", "Imported $number") })
        }
        return number
    }
    companion object {
        private val legacyKeys = listOf("Cursor", "CursorSource", "LocalInventory")
        internal fun items(page: CompoundTag): ListTag {
            val items = page.get("Items")
            require(items is ListTag) { "Collection Items must be a list" }
            val slots = mutableSetOf<Int>()
            for (item in items) {
                require(item is CompoundTag && item.get("Slot") is ByteTag) { "Items need compounds with byte Slot" }
                val slot = (requireNotNull(item.get("Slot") as? net.minecraft.nbt.ByteTag) { "Missing byte Slot" }.asByte).toInt() and 255
                require(slot in 0..53 && slots.add(slot)) { "Duplicate or invalid Slot" }
            }
            return items
        }
    }
}
