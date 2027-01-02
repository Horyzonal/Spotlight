package zone.hory.spotlight.core

import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.util.Properties

/** Preferences only: running sessions are never reconstructed after a restart. */
data class ClockPreferences(
    var visible: Boolean = true,
    var anchor: String = "top_left",
    var x: Int = 8,
    var y: Int = 8,
    var scale: Int = 100,
) {
    fun validate() {
        require(anchor in listOf("top_left", "top_right", "bottom_left", "bottom_right")) { "Invalid overlay anchor" }
        require(x in 0..4096 && y in 0..4096) { "Offsets must be 0–4096" }
        require(scale in 50..200) { "Scale must be 50–200%" }
    }

    fun save(path: Path) {
        validate()
        val absolute = checkedPath(path)
        Files.createDirectories(absolute.parent)
        checkedPath(absolute)
        val props = Properties().apply {
            setProperty("visible", visible.toString()); setProperty("anchor", anchor)
            setProperty("x", x.toString()); setProperty("y", y.toString()); setProperty("scale", scale.toString())
        }
        val temp = Files.createTempFile(absolute.parent, ".clocks-", ".tmp")
        try {
            Files.newOutputStream(temp).use { props.store(it, "Spotlight clock preferences; sessions are not persisted") }
            FileChannel.open(temp, WRITE, NOFOLLOW_LINKS).use { it.force(true) }
            checkedPath(absolute)
            Files.move(temp, absolute, ATOMIC_MOVE, REPLACE_EXISTING)
            // A failure here means publication succeeded, but durability is unconfirmed.
            FileChannel.open(absolute.parent, READ, NOFOLLOW_LINKS).use { it.force(true) }
        } finally { Files.deleteIfExists(temp) }
    }

    companion object {
        private fun checkedPath(path: Path): Path {
            val absolute = path.toAbsolutePath()
            require(absolute.fileName != null && absolute.fileName.toString() !in listOf("", ".", "..")) {
                "Invalid clock preferences filename"
            }
            var current: Path? = absolute
            while (current != null) {
                require(!Files.isSymbolicLink(current)) { "Refusing symlink clock preferences" }
                current = current.parent
            }
            return absolute
        }

        fun load(path: Path): ClockPreferences {
            val absolute = checkedPath(path)
            if (!Files.exists(absolute, NOFOLLOW_LINKS)) return ClockPreferences()
            require(Files.isRegularFile(absolute, NOFOLLOW_LINKS) && Files.size(absolute) <= 8192) {
                "Invalid clock preferences file"
            }
            val bytes = Files.newInputStream(absolute, NOFOLLOW_LINKS).use { it.readNBytes(8193) }
            require(bytes.size <= 8192) { "Invalid clock preferences file" }
            val p = Properties().apply { bytes.inputStream().use(::load) }
            return ClockPreferences(
                p.getProperty("visible", "true").toBooleanStrict(), p.getProperty("anchor", "top_left"),
                p.getProperty("x", "8").toInt(), p.getProperty("y", "8").toInt(), p.getProperty("scale", "100").toInt(),
            ).also { it.validate() }
        }
    }
}
