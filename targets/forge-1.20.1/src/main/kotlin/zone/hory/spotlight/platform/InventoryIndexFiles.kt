package zone.hory.spotlight.platform

import zone.hory.spotlight.core.InventoryIndexStore
import zone.hory.spotlight.core.InventorySource
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE

private val inventoryScopeName = Regex("[0-9a-f]{64}")
private val inventoryOldFileName = Regex("(?:world|[0-9a-f]{64})\\.bin(?:\\.gz)?")
private const val inventoryWarning = "Manual modification is not recommended"
private const val inventoryMigrationMarker = ".migration-complete"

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
    val complete = Files.exists(marker, NOFOLLOW_LINKS) && Files.size(marker) == 2L && Files.readString(marker) == "1\n"
    if (!Files.exists(path, NOFOLLOW_LINKS) && !Files.exists(gzip, NOFOLLOW_LINKS)) {
        val staging = Files.createTempDirectory(root, ".spotlight-inventory-migration-")
        try {
            val merged = linkedMapOf<String, InventorySource>()
            var enabled = false
            if (!complete) {
                val files = inventoryMigrationFiles(directory) + (legacy?.let(::inventoryMigrationFiles) ?: emptyList())
                for (file in files) {
                    // Loading gzip/journals can write recovery files: never open a save's store directly.
                    val copy = Files.createTempDirectory(staging, "read-")
                    val compressed = file.fileName.toString().endsWith(".gz")
                    val copiedPath = copy.resolve("world.bin")
                    Files.copy(file, if (compressed) copy.resolve("world.bin.gz") else copiedPath, NOFOLLOW_LINKS)
                    val journal = file.resolveSibling(file.fileName.toString().removeSuffix(".gz") + ".journal")
                    inventoryFilePath(journal, directory = true)
                    if (Files.exists(journal, NOFOLLOW_LINKS)) {
                        val copiedJournal = Files.createDirectory(copy.resolve("world.bin.journal"))
                        Files.newDirectoryStream(journal).use { entries ->
                            for (entry in entries) {
                                inventoryFilePath(entry)
                                Files.copy(entry, copiedJournal.resolve(entry.fileName.toString()), NOFOLLOW_LINKS)
                            }
                        }
                    }
                    val old = InventoryIndexStore(copiedPath)
                    enabled = enabled || old.enabled
                    for (source in old.sources) {
                        val previous = merged[source.key]
                        if (previous == null || source.observedAt > previous.observedAt) merged[source.key] = source
                    }
                }
            }
            val stagedPath = staging.resolve("world.bin")
            val staged = InventoryIndexStore(stagedPath)
            if (enabled) {
                staged.setEnabled(true)
                staged.replace(merged.values.toList())
            } else staged.clear()
            inventoryFilePath(path)
            // A hard link atomically publishes the complete, forced snapshot without overwriting a destination.
            Files.createLink(path, stagedPath)
            inventorySync(directory)
        } finally {
            Files.walk(staging).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
        }
    }
    // Config dimension migration is allowed to clean up config files, never save originals.
    val store = inventoryWorldStore(directory)
    if (!complete) inventoryAtomicText(marker, "1\n")
    return store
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

private fun inventoryMigrationFiles(root: Path): List<Path> {
    inventoryFilePath(root, directory = true)
    if (!Files.exists(root, NOFOLLOW_LINKS)) return emptyList()
    // Canonical clear/disable supersedes all dimension history; raw supersedes its archive.
    for (name in listOf("world.bin", "world.bin.gz")) {
        val canonical = root.resolve(name)
        if (Files.exists(canonical, NOFOLLOW_LINKS)) {
            inventoryFilePath(canonical)
            return listOf(canonical)
        }
    }
    return Files.newDirectoryStream(root).use { entries ->
        entries.filter { inventoryOldFileName.matches(it.fileName.toString()) }
            .groupBy { it.fileName.toString().removeSuffix(".gz") }.values
            .map { versions -> versions.firstOrNull { !it.fileName.toString().endsWith(".gz") } ?: versions.single() }
            .onEach { inventoryFilePath(it) }.sortedBy { it.fileName.toString() }
    }
}

private fun inventoryFilePath(path: Path, directory: Boolean = false) {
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
    val previous = if (Files.exists(path, NOFOLLOW_LINKS)) Files.readString(path) else ""
    if (inventoryWarning !in previous) {
        inventoryAtomicText(path, previous + (if (previous.isNotEmpty() && !previous.endsWith('\n')) "\n" else "") + inventoryWarning)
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
