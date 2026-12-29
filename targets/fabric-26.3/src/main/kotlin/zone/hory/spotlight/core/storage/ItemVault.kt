package zone.hory.spotlight.core.storage

import net.minecraft.nbt.*
import java.io.ByteArrayOutputStream
import java.nio.file.*
import java.util.UUID

class ItemVault(val directory: Path, private val diskCap: Long = DISK_CAP) {
    companion object {
        const val MAX_BYTES = 16 * 1024 * 1024
        const val DISK_CAP = 256L * 1024 * 1024
        const val MAX_PAGE = Int.MAX_VALUE
        fun page(number: Int): Int { require(number > 0) { "Page must be 1..2147483647" }; return number }
        fun read(path: Path): CompoundTag {
            require(!Files.isSymbolicLink(path) && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) { "Not a regular local NBT file" }
            require(Files.size(path) <= MAX_BYTES) { "NBT file exceeds 16 MiB" }
            return NbtIo.readCompressed(path, NbtAccounter.create(64L * 1024 * 1024))
        }
    }
    internal var beforeCurrentWrite: () -> Unit = {}
    private val current = directory.resolve("vault.nbt")
    private var state: CompoundTag
    init {
        Files.createDirectories(directory)
        require(!Files.isSymbolicLink(directory)) { "Vault directory cannot be a symlink" }
        state = if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) read(current) else CompoundTag().apply {
            putInt("Version", 1); putLong("Revision", 0)
            put("Pages", CompoundTag()); put("Kits", CompoundTag()); put("Archive", CompoundTag())
        }
        require(state.getIntOr("Version", 0) == 1) { "Unsupported vault version; original preserved" }
        listOf("Pages", "Kits", "Archive").forEach { require(state.get(it) is CompoundTag) { "Invalid vault $it; original preserved" } }
    }
    fun snapshot(): CompoundTag = state.copy()
    fun revision(): Long = state.getLongOr("Revision", 0)
    fun pagesRevision(): Long = state.getLongOr("PagesRevision", 0)
    fun sectionKeys(key: String): Set<String> = state.getCompoundOrEmpty(key).keySet().toSet()
    fun mutate(edit: (CompoundTag) -> Unit) {
        val next = state.copy()
        edit(next)
        if (next.get("Pages") != state.get("Pages")) {
            next.putLong("PagesRevision", Math.addExact(pagesRevision(), 1))
        }
        if (next == state) return
        next.putLong("Revision", Math.addExact(revision(), 1))
        require(next.sizeInBytes() <= 64 * 1024 * 1024) { "Vault capacity exceeded; edit not saved" }
        val bytes = ByteArrayOutputStream().also { NbtIo.writeCompressed(next, it) }.toByteArray()
        require(bytes.size <= MAX_BYTES) { "Vault capacity exceeded; edit not saved" }
        require(!Files.isSymbolicLink(directory) && Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) { "Vault directory must remain local" }
        require(!Files.exists(current, LinkOption.NOFOLLOW_LINKS) || Files.isRegularFile(current, LinkOption.NOFOLLOW_LINKS)) { "Vault must remain a regular local file" }
        val revisions = history().map { directory.resolve(it) }.filter {
            val number = it.fileName.toString().substringAfter("revision-").substringBefore('-').toLongOrNull()
            number != null && number <= revision() && Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS)
        }
        // Reserve revision publication and current's temporary replacement; never evict newest recovery copy.
        var projected = diskUsage() + bytes.size * 2L
        val evict = mutableListOf<Path>()
        for (path in revisions.dropLast(1)) {
            if (projected <= diskCap) break
            projected -= Files.size(path)
            evict.add(path)
        }
        check(projected <= diskCap) { "Vault disk cap $diskCap bytes reached; edit not saved" }
        // Keep recovery files until commit; publication can temporarily exceed the logical cap.
        val revision = directory.resolve("revision-${next.getLongOr("Revision", 0)}-${UUID.randomUUID()}.nbt")
        atomicWrite(revision, bytes, false)
        try {
            beforeCurrentWrite()
            atomicWrite(current, bytes, true)
        } catch (failure: Exception) {
            try { Files.deleteIfExists(revision) } catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
            throw failure
        }
        state = next
        evict.forEach { path ->
            try { Files.deleteIfExists(path) } catch (failure: Exception) {
                System.err.println("Vault committed, but could not delete $path: $failure")
            }
        }
        runCatching {
            history().dropLast(100).forEach { Files.delete(directory.resolve(it)) }
        }.onFailure { System.err.println("Vault committed, but history cleanup failed: $it") }
    }
    fun mutatePage(number: Int, edit: (CompoundTag, CompoundTag) -> Unit) {
        page(number)
        mutate { root ->
            val pages = root.getCompoundOrEmpty("Pages")
            val existing = pages.getCompound(number.toString()).orElse(null)
            val draft = existing?.copy() ?: CompoundTag().apply { putString("Name", "Page $number"); put("Items", ListTag()) }
            val before = draft.copy()
            edit(draft, root)
            if (draft != before) pages.put(number.toString(), draft)
        }
    }
    fun history(): List<String> = Files.list(directory).use { paths -> paths.filter { it.fileName.toString().startsWith("revision-") && it.fileName.toString().endsWith(".nbt") }.map { it.fileName.toString() }.sorted(compareBy<String> { it.substringAfter("revision-").substringBefore('-').toLongOrNull() ?: -1 }).toList() }
    fun restoreRevision(name: String, validate: (CompoundTag) -> Unit = {}) {
        check(!state.contains("Cursor")) { "Place saved local cursor before restoring revisions" }
        require(name in history()) { "Unknown revision" }
        val restored = read(directory.resolve(name))
        require(restored.getIntOr("Version", 0) == 1) { "Unsupported revision" }
        val inventory = restored.get("LocalInventory")
        if (inventory != null) {
            require(inventory is CompoundTag) { "Invalid local inventory" }
            val entries = inventory.get("Items")
            require(entries is ListTag) { "Local inventory Items must be a list" }
            val slots = mutableSetOf<Int>()
            for (entry in entries) {
                require(entry is CompoundTag) { "Local inventory Items must contain compounds" }
                require(entry.get("Slot") is ByteTag) { "Missing byte Slot" }
                val slot = entry.getByte("Slot").orElseThrow { IllegalArgumentException("Missing byte Slot") }.toInt() and 255
                require(slot in 0..35 && slots.add(slot)) { "Duplicate or invalid local inventory Slot" }
                require(entry.getString("id").isPresent && entry.getInt("count").orElse(0) > 0) { "Invalid local inventory stack" }
                require(!entry.contains("components") || entry.get("components") is CompoundTag) { "Invalid components" }
            }
        }
        // Include local stacks in the existing caller's registry-aware kit validation, without changing restored data.
        val validation = restored.copy()
        if (inventory != null) {
            val kits = requireNotNull(validation.getCompound("Kits").orElse(null))
            kits.put("local-inventory-${UUID.randomUUID()}", inventory.copy())
        }
        validate(validation)
        mutate { target ->
            listOf("Pages", "Kits", "Archive").forEach { key -> target.put(key, requireNotNull(restored.getCompound(key).orElse(null)).copy()) }
            // Old revisions have no local inventory: clear it rather than retain newer copies of restored items.
            listOf("LocalInventory", "Cursor", "CursorSource", "ArchiveOrder", "ArchiveSequence").forEach { key ->
                val value = restored.get(key)
                if (value == null) target.remove(key) else target.put(key, value.copy())
            }
        }
    }
    fun localFile(name: String): Path {
        require(name.matches(Regex("[a-zA-Z0-9_-]{1,80}\\.nbt"))) { "Use a local filename ending .nbt (letters, digits, _ or -)" }
        val exports = directory.resolve("exports")
        Files.createDirectories(exports)
        require(!Files.isSymbolicLink(exports)) { "Exports directory cannot be a symlink" }
        return exports.resolve(name)
    }
    fun export(name: String, tag: CompoundTag) {
        val bytes = ByteArrayOutputStream().also { NbtIo.writeCompressed(tag, it) }.toByteArray()
        require(bytes.size <= MAX_BYTES) { "Export exceeds 16 MiB" }
        check(diskUsage() + bytes.size <= diskCap) { "Vault disk cap $diskCap bytes reached" }
        atomicWrite(localFile(name), bytes, false)
    }
    private fun diskUsage(): Long = Files.walk(directory).use { paths -> paths.filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }.mapToLong { Files.size(it) }.sum() }
    private fun atomicWrite(path: Path, bytes: ByteArray, replace: Boolean) {
        require(!Files.isSymbolicLink(path)) { "Refusing symlink" }
        if (!replace) require(!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) { "File exists; choose another filename" }
        val temp = Files.createTempFile(path.parent, ".vault-", ".tmp")
        try {
            java.nio.channels.FileChannel.open(temp, StandardOpenOption.WRITE).use { channel ->
                val buffer = java.nio.ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            require(!Files.isSymbolicLink(path.parent) && !Files.isSymbolicLink(path)) { "Refusing symlink" }
            if (replace) Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            else {
                // Hard-link publication is atomic and cannot overwrite an existing export.
                Files.createLink(path, temp)
            }
        } finally {
            // Cleanup must not turn a committed atomic move into a reported failure with stale in-memory state.
            runCatching { Files.deleteIfExists(temp) }
        }
    }
}
