package zone.hory.spotlight.platform

import zone.hory.spotlight.core.InventoryIndexStore
import zone.hory.spotlight.core.InventoryIndexStore.Companion.MAX_BYTES
import zone.hory.spotlight.core.InventoryIndexStore.Companion.MAX_GZIP_BYTES
import zone.hory.spotlight.core.InventoryIndexStore.Companion.MAX_JOURNAL_BYTES
import zone.hory.spotlight.core.InventoryIndexStore.Companion.MAX_JOURNAL_ENTRIES
import zone.hory.spotlight.core.InventoryIndexStore.Companion.MAX_SOURCES
import zone.hory.spotlight.core.InventorySource
import zone.hory.spotlight.core.InventoryUsage
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

private val inventoryScopeName = Regex("[0-9a-f]{64}")
private val inventoryOldFileName = Regex("[0-9a-f]{64}\\.bin(?:\\.gz)?")
private const val inventoryWarning = "Manual modification is not recommended"
private const val inventoryMigrationMarker = ".migration-complete"
private const val inventoryReadmeBytes = 64 * 1024
private const val inventoryScanEntries = 4 * MAX_SOURCES

private fun inventoryMigrationLimit(ok: Boolean, limit: String) {
    require(ok) { "Inventory migration exceeds $limit. Back up the cache, then reduce the input before retrying." }
}

internal fun inventoryPrepareConfig(configRoot: Path) {
    val root = configRoot.toAbsolutePath()
    inventoryDirectories(root)
    inventoryReadme(root)
}

/** configRoot is the inventory-index directory. Caller owns the single-writer lock. */
internal fun inventoryConfigStore(configRoot: Path, scope: String, legacyWorldRoot: Path? = null): InventoryIndexStore {
    require(inventoryScopeName.matches(scope)) { "Invalid inventory scope: $scope" }
    val root = configRoot.toAbsolutePath()
    val legacy = legacyWorldRoot?.toAbsolutePath()
    require(legacy == null || (!root.normalize().startsWith(legacy.normalize()) && !legacy.normalize().startsWith(root.normalize()))) {
        "Inventory config and legacy save directories must not overlap"
    }
    inventoryPrepareConfig(root)
    val directory = root.resolve(scope)
    inventoryDirectories(directory)
    val path = directory.resolve("world.bin")
    val gzip = directory.resolve("world.bin.gz")
    val marker = directory.resolve(inventoryMigrationMarker)
    inventoryFilePath(path)
    inventoryFilePath(gzip)
    inventoryFilePath(marker)
    val complete = Files.exists(marker, NOFOLLOW_LINKS) && Files.newInputStream(marker, NOFOLLOW_LINKS).use {
        it.readNBytes(3).contentEquals("1\n".toByteArray())
    }
    val missing = Files.notExists(path, NOFOLLOW_LINKS) && Files.notExists(gzip, NOFOLLOW_LINKS)
    val files = if (missing && !complete) inventoryMigrationFiles(listOfNotNull(directory, legacy)) else emptyList()
    // Preflight cleanup before publishing; never delete save originals or obsolete archives.
    val obsolete = if (missing && !complete) files.filter { it.parent == directory && it.fileName.toString().endsWith(".bin") }
        else legacyInventoryCaches(directory)
    if (missing) inventoryPublish(root, path, files)
    val store = inventoryOpenAndClean(path, obsolete)
    if (!complete) inventoryAtomicText(marker, "1\n")
    return store
}

/** Read-only discovery; validates paths, not snapshot contents. */
internal fun inventoryLegacyAvailable(root: Path): Boolean = inventoryMigrationFiles(listOf(root)).isNotEmpty()

/** Explicit user confirmation only. Caller owns the single-writer lock; destination must be disabled. */
internal fun inventoryImportLegacy(configRoot: Path, scope: String, legacyRoots: List<Path>): InventoryIndexStore {
    require(inventoryScopeName.matches(scope)) { "Invalid inventory scope: $scope" }
    val root = configRoot.toAbsolutePath().normalize()
    val directory = root.resolve(scope)
    inventoryMigrationLimit(legacyRoots.size <= MAX_SOURCES, "$MAX_SOURCES legacy roots")
    val legacy = legacyRoots.map { it.toAbsolutePath().normalize() }
    require(legacy.none { source ->
        directory.startsWith(source) || source.startsWith(directory) ||
            (root.startsWith(source) || source.startsWith(root)) &&
            !(source.parent == root && inventoryScopeName.matches(source.fileName.toString()))
    }) { "Legacy inventory paths must be separate saves or sibling cache scopes" }
    inventoryFilePath(directory, directory = true)
    val path = directory.resolve("world.bin")
    val marker = directory.resolve(inventoryMigrationMarker)
    inventoryFilePath(path)
    inventoryFilePath(directory.resolve("world.bin.gz"))
    inventoryFilePath(directory.resolve("world.bin.journal"), directory = true)
    inventoryFilePath(marker)
    val files = inventoryMigrationFiles(listOf(directory) + legacy)
    inventoryPrepareConfig(root)
    inventoryPublish(root, path, files, importing = true)
    inventoryAtomicText(marker, "1\n")
    return InventoryIndexStore(path)
}

private fun inventoryPublish(root: Path, path: Path, files: List<Path>, importing: Boolean = false) {
    // Reject orphan destination journals before a new snapshot could make them replayable.
    if (Files.notExists(path, NOFOLLOW_LINKS) && Files.notExists(path.resolveSibling("world.bin.gz"), NOFOLLOW_LINKS)) {
        InventoryIndexStore(path)
    }
    val staging = Files.createTempDirectory(root, ".spotlight-inventory-migration-")
    try {
        val copies = InventoryCopies()
        val merged = linkedMapOf<String, InventorySource>()
        val usage = InventoryUsage()
        var enabled = false
        for (file in files) {
            val store = copies.load(file, staging)
            if (importing && file.parent == path.parent) {
                check(!store.enabled) { "Disable inventory history before importing legacy sources" }
            }
            if (!importing && store.enabled) enabled = true
            for (source in store.sources) {
                val old = merged[source.key]
                if (old != null) {
                    if (source.observedAt <= old.observedAt) continue
                    usage.add(old, -1)
                } else inventoryMigrationLimit(merged.size < MAX_SOURCES, "$MAX_SOURCES sources")
                usage.add(source)
                usage.checkLimits()
                merged[source.key] = source
            }
        }
        val stagedPath = staging.resolve("world.bin")
        val staged = InventoryIndexStore(stagedPath)
        if (enabled || merged.isNotEmpty()) {
            staged.setEnabled(true)
            staged.replace(merged.values.toList())
            if (!enabled) staged.setEnabled(false)
        } else staged.clear()
        inventoryDirectories(path.parent)
        inventoryFilePath(path)
        // Only explicit import may replace an authoritative snapshot.
        if (importing && Files.exists(path, NOFOLLOW_LINKS)) Files.move(stagedPath, path, ATOMIC_MOVE, REPLACE_EXISTING)
        else Files.createLink(path, stagedPath)
        inventorySync(path.parent)
    } finally {
        inventoryRemoveStaging(staging)
    }
}

private fun inventoryRemoveStaging(directory: Path) {
    Files.walk(directory).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
}

// One full snapshot plus one full journal of headroom, shared across all roots, including the destination.
private class InventoryCopies {
    private var inputLeft = MAX_GZIP_BYTES + MAX_JOURNAL_BYTES
    private var decodedLeft = MAX_BYTES + MAX_JOURNAL_BYTES
    private var journalLeft = MAX_JOURNAL_BYTES
    private var entries = 0
    private var temporaries = 0
    private val buffer = ByteArray(DEFAULT_BUFFER_SIZE)

    fun load(file: Path, staging: Path): InventoryIndexStore {
        val copy = Files.createTempDirectory(staging, "read-")
        try {
            val snapshot = copy.resolve("world.bin")
            copyFile(file, snapshot, file.fileName.toString().endsWith(".gz"))
            val journal = file.resolveSibling(file.fileName.toString().removeSuffix(".gz") + ".journal")
            inventoryFilePath(journal, directory = true)
            if (Files.exists(journal, NOFOLLOW_LINKS)) {
                val destination = Files.createDirectory(copy.resolve("world.bin.journal"))
                Files.newDirectoryStream(journal).use { paths ->
                    for (entry in paths) {
                        val name = entry.fileName.toString()
                        if (name.startsWith(".spotlight-inventory-") && name.endsWith(".tmp")) {
                            inventoryMigrationLimit(++temporaries <= MAX_JOURNAL_ENTRIES, "$MAX_JOURNAL_ENTRIES journal temporary files")
                            inventoryFilePath(entry)
                            continue // Unpublished writes are never replayed or copied.
                        }
                        require(name.endsWith(".entry")) { "Unknown inventory journal file: $entry" }
                        inventoryMigrationLimit(++entries <= MAX_JOURNAL_ENTRIES, "$MAX_JOURNAL_ENTRIES journal entries")
                        copyFile(entry, destination.resolve(name), journal = true)
                    }
                }
            }
            return InventoryIndexStore(snapshot)
        } catch (failure: IOException) {
            throw IOException("Cannot read inventory $file. Check or restore the cache: ${failure.message ?: failure.javaClass.simpleName}", failure)
        } catch (failure: IllegalArgumentException) {
            throw IllegalArgumentException("${failure.message} Check inventory source: $file", failure)
        } finally {
            inventoryRemoveStaging(copy)
        }
    }

    private fun copyFile(file: Path, destination: Path, gzip: Boolean = false, journal: Boolean = false) {
        inventoryFilePath(file)
        val size = Files.size(file)
        val limit = if (gzip) MAX_GZIP_BYTES else MAX_BYTES
        inventoryMigrationLimit(size <= limit, "$limit bytes in $file")
        inventoryMigrationLimit(size <= inputLeft, "${MAX_GZIP_BYTES + MAX_JOURNAL_BYTES} total input bytes")
        inputLeft -= size
        if (journal) {
            inventoryMigrationLimit(size <= journalLeft, "$MAX_JOURNAL_BYTES journal bytes")
            journalLeft -= size
        }
        // Enforce both limits while inflating, before writing even one excess block to disk.
        if (!gzip) inventoryMigrationLimit(size <= decodedLeft, "${MAX_BYTES + MAX_JOURNAL_BYTES} total decoded bytes")
        Files.newInputStream(file, NOFOLLOW_LINKS).use { raw ->
            val input = if (gzip) GZIPInputStream(object : FilterInputStream(raw) {
                // A growing archive can consume input without producing any decoded bytes.
                private var left = size.toInt()
                override fun read(): Int = if (left == 0) -1 else super.read().also { if (it >= 0) left-- }
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
                    if (left == 0) -1 else super.read(bytes, offset, minOf(length, left)).also { if (it > 0) left -= it }
            }, buffer.size) else raw
            val copied = input.use { copyBounded(it, destination, if (gzip) MAX_BYTES else size) }
            require((gzip || copied == size) && Files.size(file) == size) { "Inventory changed during migration; retry: $file" }
            decodedLeft -= copied
        }
    }

    private fun copyBounded(input: InputStream, destination: Path, limit: Long): Long {
        var copied = 0L
        Files.newOutputStream(destination, CREATE_NEW, WRITE).use { output ->
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                copied += count
                inventoryMigrationLimit(copied <= limit, "$limit decoded bytes per file")
                inventoryMigrationLimit(copied <= decodedLeft, "${MAX_BYTES + MAX_JOURNAL_BYTES} total decoded bytes")
                output.write(buffer, 0, count)
            }
        }
        return copied
    }
}

/** Call only while no inactive scope has a writer; also folds orphan raw files left by a crash. */
internal fun inventoryCompressInactive(configRoot: Path, activeScope: String?) {
    require(activeScope == null || inventoryScopeName.matches(activeScope)) { "Invalid inventory scope: $activeScope" }
    val root = configRoot.toAbsolutePath()
    inventoryFilePath(root, directory = true)
    if (!Files.exists(root, NOFOLLOW_LINKS)) return
    Files.newDirectoryStream(root).use { entries ->
        for (directory in entries) {
            if (!inventoryScopeName.matches(directory.fileName.toString())) continue
            require(!Files.isSymbolicLink(directory)) { "Refusing symlink inventory path: $directory" }
            if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) continue
            inventoryFilePath(directory, directory = true)
            if (directory.fileName.toString() == activeScope) continue
            val path = directory.resolve("world.bin")
            inventoryFilePath(path)
            if (Files.exists(path, NOFOLLOW_LINKS)) InventoryIndexStore.compress(path)
        }
    }
}

private fun inventoryMigrationFiles(roots: List<Path>, cleanup: Boolean = false): List<Path> = buildList {
    var scanned = 0
    for (root in roots) {
        inventoryFilePath(root, directory = true)
        if (Files.notExists(root, NOFOLLOW_LINKS)) continue
        // Canonical history supersedes dimension files (including after clear); raw supersedes its archive.
        val canonical = if (cleanup) null else listOf(root.resolve("world.bin"), root.resolve("world.bin.gz"))
            .firstOrNull { Files.exists(it, NOFOLLOW_LINKS) }
        if (canonical != null) {
            inventoryMigrationLimit(size < MAX_SOURCES, "$MAX_SOURCES snapshots")
            inventoryFilePath(canonical)
            add(canonical)
            continue
        }
        val dimensions = sortedMapOf<String, Path>()
        Files.newDirectoryStream(root).use { entries ->
            for (file in entries) {
                inventoryMigrationLimit(++scanned <= inventoryScanEntries, "$inventoryScanEntries directory entries")
                val name = file.fileName.toString()
                if (!inventoryOldFileName.matches(name)) continue
                val key = name.removeSuffix(".gz")
                if (name != key && (cleanup || key in dimensions)) continue
                dimensions[key] = file
                inventoryMigrationLimit(size + dimensions.size <= MAX_SOURCES, "$MAX_SOURCES snapshots")
            }
        }
        for (file in dimensions.values) {
            inventoryFilePath(file)
            add(file)
        }
    }
}

internal fun inventoryFilePath(path: Path, directory: Boolean = false) {
    val target = path.toAbsolutePath()
    var current = target.root
    for (part in target) {
        current = current.resolve(part)
        require(!Files.isSymbolicLink(current)) { "Refusing symlink inventory path: $current" }
        if (Files.exists(current, NOFOLLOW_LINKS)) {
            require(if (current == target && !directory) Files.isRegularFile(current, NOFOLLOW_LINKS) else Files.isDirectory(current, NOFOLLOW_LINKS)) {
                "Invalid inventory path: $current"
            }
        }
    }
}

private fun inventoryDirectories(path: Path) {
    inventoryFilePath(path, directory = true)
    if (Files.exists(path, NOFOLLOW_LINKS)) return
    inventoryDirectories(path.parent)
    Files.createDirectory(path)
    inventorySync(path.parent)
}

private fun inventoryReadme(root: Path) {
    val path = root.resolve("README.txt")
    inventoryFilePath(path)
    val bytes = if (Files.notExists(path, NOFOLLOW_LINKS)) byteArrayOf() else Files.newInputStream(path, NOFOLLOW_LINKS).use {
        it.readNBytes(inventoryReadmeBytes + 1)
    }
    inventoryMigrationLimit(bytes.size <= inventoryReadmeBytes, "$inventoryReadmeBytes bytes in $path")
    val previous = try { bytes.decodeToString(throwOnInvalidSequence = true) }
    catch (failure: java.nio.charset.CharacterCodingException) {
        throw IOException("Invalid inventory README; restore UTF-8 text before retrying: $path", failure)
    }
    if (inventoryWarning !in previous) {
        val suffix = (if (previous.isNotEmpty() && !previous.endsWith('\n')) "\n" else "") + inventoryWarning
        inventoryMigrationLimit(bytes.size + suffix.length <= inventoryReadmeBytes, "$inventoryReadmeBytes bytes in $path including warning")
        inventoryAtomicText(path, previous + suffix)
    }
}

private fun inventoryAtomicText(path: Path, text: String) {
    inventoryFilePath(path)
    val temporary = Files.createTempFile(path.parent, ".spotlight-inventory-", ".tmp")
    try {
        Files.writeString(temporary, text)
        FileChannel.open(temporary, WRITE, NOFOLLOW_LINKS).use { it.force(true) }
        inventoryFilePath(path)
        Files.move(temporary, path, ATOMIC_MOVE, REPLACE_EXISTING)
        inventorySync(path.parent)
    } finally {
        Files.deleteIfExists(temporary)
    }
}

private fun inventorySync(directory: Path) {
    FileChannel.open(directory, READ, NOFOLLOW_LINKS).use { it.force(true) }
}

internal fun legacyInventoryCaches(root: Path): List<Path> = inventoryMigrationFiles(listOf(root), cleanup = true)

/** Confirmed recovery only. Move the whole store, including its journal, without decoding it. */
internal fun inventoryQuarantine(configRoot: Path, path: Path): Path {
    val directory = path.toAbsolutePath().normalize().parent
    require(directory.parent == configRoot.toAbsolutePath().normalize() && inventoryScopeName.matches(directory.fileName.toString())) {
        "Cannot identify inventory cache directory"
    }
    inventoryFilePath(directory, directory = true)
    return Files.move(directory, directory.resolveSibling("recovery-${directory.fileName}-${java.util.UUID.randomUUID()}"), ATOMIC_MOVE)
}

/** Publish only after every legacy cache validates. Existing world.bin is authoritative after a crash. */
internal fun inventoryWorldStore(root: Path): InventoryIndexStore {
    val path = root.resolve("world.bin")
    val legacy = legacyInventoryCaches(root)
    if (legacy.isNotEmpty() && Files.notExists(path, NOFOLLOW_LINKS) && Files.notExists(root.resolve("world.bin.gz"), NOFOLLOW_LINKS)) {
        inventoryPublish(root, path, legacy)
    }
    return inventoryOpenAndClean(path, legacy)
}

private fun inventoryOpenAndClean(path: Path, legacy: List<Path>): InventoryIndexStore {
    val store = InventoryIndexStore(path)
    // Commit precedes cleanup; otherwise off/clear could resurrect dimension-private history.
    for (file in legacy) {
        inventoryFilePath(file)
        Files.delete(file)
    }
    return store
}

internal fun inventoryServerScope(previousScope: String): String = MessageDigest.getInstance("SHA-256")
    .digest("consented-server:$previousScope".toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
