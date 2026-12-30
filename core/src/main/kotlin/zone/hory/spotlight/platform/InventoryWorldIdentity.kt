package zone.hory.spotlight.platform

import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.UUID

private const val inventoryWorldIdFile = ".spotlight-inventory-id"
private const val inventoryWorldIdMaxBytes = 128

/** Read-only; missing saves/sidecars return null. Invalid identities are never repaired implicitly. */
internal fun readInventoryWorldId(root: Path): String? = try {
    val absolute = inventoryIdentityAbsolute(root)
    inventoryIdentityDirectory(absolute) { directory -> inventoryReadIdentity(directory, absolute.resolve(inventoryWorldIdFile)) }
} catch (_: NoSuchFileException) {
    null
}

/** Call only after consent. Publishes a complete UUID atomically, without replacing any existing entry. */
internal fun createInventoryWorldId(root: Path): String {
    val absolute = inventoryIdentityAbsolute(root)
    return inventoryIdentityDirectory(absolute) { directory ->
        val name = absolute.resolve(inventoryWorldIdFile)
        inventoryReadIdentity(directory, name)?.let { return@inventoryIdentityDirectory it }
        val originalKey = inventoryDirectoryKey(directory, absolute)
        val id = UUID.randomUUID().toString()
        val temporary = absolute.resolve(".spotlight-inventory-id-${UUID.randomUUID()}.tmp")
        fun removeTemporary() {
            if (directory != null) directory.deleteFile(temporary.fileName)
            else {
                inventoryFilePath(temporary)
                Files.delete(temporary)
            }
        }
        val options = setOf(CREATE_NEW, WRITE, NOFOLLOW_LINKS)
        (directory?.newByteChannel(temporary.fileName, options) ?: Files.newByteChannel(temporary, options)).use { channel ->
            try {
                val bytes = ByteBuffer.wrap("$id\n".toByteArray(Charsets.US_ASCII))
                while (bytes.hasRemaining()) channel.write(bytes)
                require(channel is FileChannel) { "Inventory identity requires a forceable local file: $absolute" }
                channel.force(true)
            } catch (failure: Exception) {
                removeTemporary()
                throw failure
            }
        }
        try {
            // Recheck every ancestor immediately before path-based hard-link publication.
            inventoryIdentityDirectory(absolute) { current ->
                val currentKey = inventoryDirectoryKey(current, absolute)
                require(originalKey != null && originalKey == currentKey) { "Save directory changed while creating inventory identity: $absolute" }
                try { Files.createLink(name, temporary) }
                catch (_: FileAlreadyExistsException) { /* Another creator won; validate its complete identity below. */ }
            }
            FileChannel.open(absolute, READ, NOFOLLOW_LINKS).use { it.force(true) }
            inventoryReadIdentity(directory, name) ?: error("Inventory identity disappeared: $absolute")
        } finally {
            removeTemporary()
        }
    }
}

internal fun inventoryWorldScope(id: String): String {
    inventoryCanonicalWorldId(id)
    return MessageDigest.getInstance("SHA-256").digest("world-id:$id".toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}

/** configRoot is the loader config directory, not spotlight/inventory-index. Does not create directories. */
internal fun deleteInventoryWorldCache(configRoot: Path, worldRoot: Path, id: String?) {
    if (id == null) return
    val scope = inventoryWorldScope(id)
    val world = inventoryIdentityAbsolute(worldRoot)
    // Opening the parent rejects symlink ancestors; notExists fails closed on inaccessible paths.
    val deleted = try {
        inventoryIdentityDirectory(world.parent ?: error("Cannot delete a filesystem root's cache")) {
            Files.notExists(world, NOFOLLOW_LINKS)
        }
    } catch (_: NoSuchFileException) {
        Files.notExists(world, NOFOLLOW_LINKS)
    }
    if (!deleted) return
    val cache = inventoryIdentityAbsolute(configRoot).resolve("spotlight/inventory-index")
    require(!cache.startsWith(world) && !world.startsWith(cache)) { "Inventory cache and save paths must not overlap" }
    try {
        inventoryIdentityDirectory(cache) { directory ->
            val name = cache.fileSystem.getPath(scope)
            if (directory == null) {
                inventoryDeletePortableCache(cache.resolve(name), world)
                return@inventoryIdentityDirectory
            }
            val attributes = inventoryIdentityAttributes(directory, name) ?: return@inventoryIdentityDirectory
            require(attributes.isDirectory && !attributes.isSymbolicLink) { "Refusing non-directory inventory cache: ${cache.resolve(name)}" }
            directory.newDirectoryStream(name, NOFOLLOW_LINKS).use { contents ->
                inventoryDeleteCacheContents(contents, delete = false)
                if (!Files.notExists(world, NOFOLLOW_LINKS)) return@inventoryIdentityDirectory
                inventoryDeleteCacheContents(contents, delete = true)
            }
            directory.deleteDirectory(name)
        }
    } catch (_: NoSuchFileException) {
        // Already absent; never create a cache just to clean it up.
    }
}

private fun inventoryCanonicalWorldId(id: String): String {
    require(id.length == 36 && runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)) {
        "Invalid inventory world UUID; original preserved"
    }
    return id
}

private fun inventoryDirectoryKey(directory: SecureDirectoryStream<Path>?, path: Path) =
    (directory?.getFileAttributeView(BasicFileAttributeView::class.java)?.readAttributes()
        ?: Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)).fileKey()

private fun inventoryReadIdentity(directory: SecureDirectoryStream<Path>?, path: Path): String? {
    val name = path.fileName
    val attributes = if (directory != null) inventoryIdentityAttributes(directory, name) ?: return null
        else try { Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS) }
        catch (_: NoSuchFileException) { return null }
    require(attributes.isRegularFile && !attributes.isSymbolicLink && attributes.size() <= inventoryWorldIdMaxBytes) {
        "Invalid or oversized inventory world identity; original preserved: $name"
    }
    val options = setOf(READ, NOFOLLOW_LINKS)
    val bytes = (directory?.newByteChannel(name, options) ?: Files.newByteChannel(path, options)).use { channel ->
        Channels.newInputStream(channel).readNBytes(inventoryWorldIdMaxBytes + 1)
    }
    require(bytes.size <= inventoryWorldIdMaxBytes) { "Oversized inventory world identity; original preserved: $name" }
    return inventoryCanonicalWorldId(bytes.toString(Charsets.US_ASCII).removeSuffix("\n"))
}

private fun inventoryIdentityAbsolute(path: Path): Path {
    val absolute = path.toAbsolutePath()
    require(absolute.none { it.toString() == ".." }) { "Inventory paths cannot contain '..': $path" }
    return absolute.normalize()
}

/** Prefer handle-relative traversal. Older macOS JDKs only expose ordinary directory streams. */
private fun <T> inventoryIdentityDirectory(path: Path, action: (SecureDirectoryStream<Path>?) -> T): T {
    val absolute = inventoryIdentityAbsolute(path)
    val parts = absolute.toList()
    fun descend(directory: SecureDirectoryStream<Path>, index: Int): T {
        if (index == parts.size) return action(directory)
        return directory.newDirectoryStream(parts[index], NOFOLLOW_LINKS).use { descend(it, index + 1) }
    }
    return Files.newDirectoryStream(absolute.root).use { directory ->
        if (directory is SecureDirectoryStream<Path>) descend(directory, 0)
        else {
            inventoryFilePath(absolute, directory = true)
            if (Files.notExists(absolute, NOFOLLOW_LINKS)) throw NoSuchFileException(absolute.toString())
            action(null)
        }
    }
}

private fun inventoryIdentityAttributes(directory: SecureDirectoryStream<Path>, name: Path): BasicFileAttributes? = try {
    directory.getFileAttributeView(name, BasicFileAttributeView::class.java, NOFOLLOW_LINKS).readAttributes()
} catch (_: NoSuchFileException) {
    null
}

// Without directory handles, preflight the entire tree without following links, then recheck each
// entry and its ancestors before deletion. A changed entry aborts instead of deleting its replacement.
private fun inventoryDeletePortableCache(cache: Path, world: Path) {
    inventoryFilePath(cache, directory = true)
    if (Files.notExists(cache, NOFOLLOW_LINKS)) return
    fun key(path: Path): Any {
        val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        require(attrs.isDirectory || attrs.isRegularFile) { "Refusing symlink or special inventory entry: $path" }
        inventoryFilePath(path, directory = attrs.isDirectory)
        return requireNotNull(attrs.fileKey()) { "Cannot verify inventory entry identity: $path" }
    }
    val entries = Files.walk(cache).use { paths -> paths.toList().map { it to key(it) } }
    for ((path, expected) in entries.asReversed()) {
        if (!Files.notExists(world, NOFOLLOW_LINKS)) return
        check(key(path) == expected) { "Inventory cache changed during deletion: $path" }
        Files.delete(path)
    }
}

private fun inventoryDeleteCacheContents(directory: SecureDirectoryStream<Path>, delete: Boolean) {
    // A directory stream is single-use: open a fresh handle for each preflight/deletion pass.
    directory.newDirectoryStream(Path.of("."), NOFOLLOW_LINKS).use { entries ->
        for (entry in entries) {
            val name = entry.fileName
            val attributes = inventoryIdentityAttributes(entries, name) ?: continue
            require(!attributes.isSymbolicLink && (attributes.isDirectory || attributes.isRegularFile)) {
                "Refusing symlink or special inventory cache entry: $entry"
            }
            if (attributes.isDirectory) {
                entries.newDirectoryStream(name, NOFOLLOW_LINKS).use { inventoryDeleteCacheContents(it, delete) }
                if (delete) entries.deleteDirectory(name)
            } else if (delete) entries.deleteFile(name)
        }
    }
}
