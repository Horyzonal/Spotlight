package zone.hory.spotlight.core

import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.ConcurrentHashMap
import java.util.UUID
import kotlin.math.floor

enum class LocalNoteKind { DEATH, WORLD, PLAYER }

data class LocalNote(
    val id: UUID,
    val kind: LocalNoteKind,
    val text: String,
    val time: Long,
    val location: SavedLocation? = null,
    val player: UUID? = null,
    val label: String = "",
)

/**
 * One scope per file; cooperating writers reload under a persistent sibling file lock.
 * Config/screenshots must be trusted local directories. Symlink checks do not defend
 * against hostile local writers replacing paths between checks or creating hard links.
 */
class LocalNotes(directory: Path, val scope: String) {
    private val path: Path
    private var records = linkedMapOf<UUID, LocalNote>()

    private companion object {
        val monitors = ConcurrentHashMap<Path, Any>()
    }

    init {
        require(scope.matches(Regex("[a-f0-9]{64}"))) { "Invalid world scope hash" }
        path = localDirectory(directory).resolve("local-notes-$scope.dat")
        locked { records = readRecords() }
    }

    private fun <T> locked(action: () -> T): T = synchronized(monitors.computeIfAbsent(path) { Any() }) {
        localDirectory(path.parent)
        val lockPath = path.resolveSibling("${path.fileName}.lock")
        require(!Files.isSymbolicLink(lockPath)) { "Notes lock cannot be a symlink" }
        // Never delete/replace this inode: all processes must lock the same file.
        FileChannel.open(lockPath, CREATE, WRITE, NOFOLLOW_LINKS).use { channel ->
            channel.lock().use { action() }
        }
    }

    private fun readRecords(): LinkedHashMap<UUID, LocalNote> {
        require(!Files.isSymbolicLink(path)) { "Notes file cannot be a symlink" }
        val loaded = linkedMapOf<UUID, LocalNote>()
        CoreStorage.read(path, "spotlight.local-notes.1") { input ->
            repeat(CoreStorage.count(input, 4096)) {
                val id = UUID.fromString(input.readUTF())
                val kind = LocalNoteKind.valueOf(input.readUTF())
                val text = input.readUTF()
                val time = input.readLong()
                val player = if (input.readBoolean()) UUID.fromString(input.readUTF()) else null
                val label = input.readUTF()
                val location = if (input.readBoolean()) SavedLocation(input.readUTF(), input.readUTF(),
                    input.readDouble(), input.readDouble(), input.readDouble(), input.readUTF(), scope) else null
                val note = LocalNote(id, kind, text, time, location, player, label)
                validate(note)
                require(loaded.put(id, note) == null) { "Duplicate local note ID" }
            }
        }
        return loaded
    }

    fun list(kind: LocalNoteKind): List<LocalNote> = locked {
        records = readRecords()
        records.values.filter { it.kind == kind }
            .sortedWith(compareByDescending<LocalNote> { it.time }.thenBy { it.id })
    }

    fun put(note: LocalNote) = locked {
        validate(note)
        val next = readRecords()
        require(next[note.id] == records[note.id] || next[note.id] == note) {
            "Note changed on disk; refresh before editing. No writes made."
        }
        next[note.id] = note
        require(next.size <= 4096) { "Local notes full (4096); existing records preserved" }
        CoreStorage.write(path, "spotlight.local-notes.1") { output ->
            output.writeInt(next.size)
            for (entry in next.values) {
                output.writeUTF(entry.id.toString())
                output.writeUTF(entry.kind.name)
                output.writeUTF(entry.text)
                output.writeLong(entry.time)
                output.writeBoolean(entry.player != null)
                entry.player?.let { output.writeUTF(it.toString()) }
                output.writeUTF(entry.label)
                output.writeBoolean(entry.location != null)
                entry.location?.let {
                    output.writeUTF(it.id); output.writeUTF(it.name)
                    output.writeDouble(it.x); output.writeDouble(it.y); output.writeDouble(it.z)
                    output.writeUTF(it.dimension)
                }
            }
        }
        // The atomic replacement already committed, even if directory fsync fails.
        records = next
        syncLocalDirectory(path.parent, "Notes published; directory fsync failed, crash durability unconfirmed")
    }

    private fun validate(note: LocalNote) {
        NoteMarkdown.validateDraft(note.text)
        require(note.time >= 0) { "Invalid note time" }
        if (note.kind == LocalNoteKind.PLAYER) {
            require(note.player == note.id) { "Player notes must be keyed by UUID" }
            CoreStorage.text(note.label, "Player label", 128)
            require(note.location == null) { "Player notes do not contain locations" }
        } else require(note.player == null && note.label.isEmpty()) { "Unexpected player identity" }
        if (note.kind == LocalNoteKind.DEATH) require(note.location != null) { "Death location required" }
        note.location?.let {
            validateLocation(it)
            require(it.scope == scope) { "World changed; reopen notes" }
            require(it.dimension.matches(Regex("[a-z0-9_.-]+:[a-z0-9/._-]+"))) { "Invalid dimension" }
        }
    }
}

private fun syncLocalDirectory(directory: Path, published: String) {
    try {
        FileChannel.open(directory, READ).use { it.force(true) }
    } catch (failure: Exception) {
        throw java.io.IOException("$published: ${failure.message}", failure)
    }
}

/** Reject symlinks in every existing component; assumes trusted local directory ownership. */
internal fun localDirectory(path: Path): Path {
    val absolute = path.toAbsolutePath().normalize()
    var part = absolute.root
    for (name in absolute) {
        part = part.resolve(name)
        require(!Files.isSymbolicLink(part)) { "Local directory cannot contain symlinks" }
    }
    Files.createDirectories(absolute)
    require(Files.isDirectory(absolute, NOFOLLOW_LINKS)) { "Not a local directory" }
    return absolute.toRealPath()
}

/** Authorized local PNG library; not a sandbox against hostile local hardlink/TOCTOU writers. */
class ScreenshotLibrary(directory: Path) {
    private val root = localDirectory(directory)

    fun list(query: String = ""): List<Path> {
        require(Files.isDirectory(root, NOFOLLOW_LINKS) && localDirectory(root) == root) { "Screenshot directory changed" }
        return Files.list(root).use { stream ->
            stream.filter { it.fileName.toString().endsWith(".png", ignoreCase = true) &&
                it.fileName.toString().contains(query, ignoreCase = true) &&
                Files.isRegularFile(it, NOFOLLOW_LINKS) && !Files.isSymbolicLink(it) }
                .sorted(compareByDescending<Path> { Files.getLastModifiedTime(it, NOFOLLOW_LINKS).toMillis() }
                    .thenBy { it.fileName.toString() }).toList()
        }
    }

    fun checked(path: Path): Path {
        require(Files.isDirectory(root, NOFOLLOW_LINKS) && localDirectory(root) == root) { "Screenshot directory changed" }
        val candidate = path.toAbsolutePath().normalize()
        require(candidate.parent == root && candidate.fileName.toString().endsWith(".png", true)) { "Not a library PNG" }
        require(!Files.isSymbolicLink(candidate) && Files.isRegularFile(candidate, NOFOLLOW_LINKS)) { "Not a regular PNG" }
        require(candidate.toRealPath().parent == root) { "Screenshot outside library" }
        return candidate
    }

    fun read(path: Path): ByteArray = Files.newByteChannel(checked(path), setOf(READ, NOFOLLOW_LINKS)).use { channel ->
        val size = channel.size()
        require(size in 24..32L * 1024 * 1024) { "PNG must be at most 32 MiB" }
        val buffer = java.nio.ByteBuffer.allocate(size.toInt())
        while (buffer.hasRemaining()) require(channel.read(buffer) >= 0) { "Screenshot changed while reading" }
        val bytes = buffer.array()
        require(bytes.copyOfRange(0, 8).contentEquals(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)) &&
            String(bytes, 12, 4, Charsets.US_ASCII) == "IHDR") { "Invalid PNG header" }
        val header = java.nio.ByteBuffer.wrap(bytes)
        val width = header.getInt(16)
        val height = header.getInt(20)
        require(width in 1..16384 && height in 1..16384 && width.toLong() * height <= 32_000_000) { "PNG too large to preview" }
        bytes
    }

    fun rename(path: Path, name: String): Path {
        require(name.length in 5..180 && name.endsWith(".png", true) &&
            name.none { it.isISOControl() || it in "/\\:*?\"<>|" } && !name.startsWith('.') &&
            name == name.trim()) { "Enter a safe filename ending in .png" }
        val source = checked(path)
        val target = root.resolve(name)
        if (target == source) return source
        require(!Files.exists(target, NOFOLLOW_LINKS)) { "Screenshot already exists" }
        // No ATOMIC_MOVE: its platform semantics may replace an existing destination.
        Files.move(source, target)
        syncLocalDirectory(root, "Screenshot renamed to $name; directory fsync failed, crash durability unconfirmed")
        return checked(target)
    }
}

enum class LocalLocationFormat(val title: String) {
    COORDINATES("Coordinates"), DIMENSION("Coordinates + dimension"), XAERO("Xaero waypoint"), JOURNEYMAP("JourneyMap waypoint");

    fun format(location: SavedLocation): String {
        validateLocation(location)
        fun number(value: Double) = java.math.BigDecimal.valueOf(value).stripTrailingZeros().toPlainString()
        val xyz = "${number(location.x)} ${number(location.y)} ${number(location.z)}"
        val x = floor(location.x).toLong(); val y = floor(location.y).toLong(); val z = floor(location.z).toLong()
        val name = location.name.replace(Regex("[^\\p{L}\\p{N} _.-]"), "_")
        return when (this) {
            COORDINATES -> xyz
            DIMENSION -> "$xyz [${location.dimension}]"
            XAERO -> "xaero-waypoint:$name:S:$x:$y:$z:6:false:0:Internal-${location.dimension.replace(':', '$')}"
            JOURNEYMAP -> {
                require(location.dimension in setOf("minecraft:overworld", "minecraft:the_nether", "minecraft:the_end")) {
                    "JourneyMap chat export supports vanilla dimensions only; use coordinates + dimension"
                }
                val dimension = when (location.dimension) { "minecraft:the_nether" -> -1; "minecraft:the_end" -> 1; else -> 0 }
                "[name:$name, x:$x, y:$y, z:$z, dim:$dimension]"
            }
        }
    }
}

/** An observed player session only; entering an already-dead session is not a new death. */
class LocalDeathTransition {
    private var session: Any? = null
    private var alive = false
    fun observe(session: Any?, nowAlive: Boolean): Boolean {
        val death = session != null && this.session === session && alive && !nowAlive
        this.session = session
        alive = session != null && nowAlive
        return death
    }
}
