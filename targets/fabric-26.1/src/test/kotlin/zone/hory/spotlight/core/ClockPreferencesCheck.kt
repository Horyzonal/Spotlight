package zone.hory.spotlight.core

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties

/** Standalone: compile with ClockPreferences.kt and ClockOverlayLayout.kt; run this object. */
object ClockPreferencesCheck {
    @JvmStatic
    fun main(args: Array<String>) {
        for (width in listOf(1, 40, 320, 800)) for (height in listOf(1, 12, 13, 25, 240)) {
            for (anchor in listOf("top_left", "top_right", "bottom_left", "bottom_right")) {
                val layout = ClockOverlayLayout.fit(width, height, 600, 30, anchor, 4096, 4096)
                check(layout.x >= 0 && layout.x + layout.width <= width)
                check(layout.rows * 13 <= height)
                if (layout.rows > 0) {
                    check(layout.top - 2 >= 0)
                    check(layout.top + layout.rows * 13 - 2 <= height)
                }
            }
        }
        val root = Files.createTempDirectory("clock-preferences-check-").toRealPath()
        fun rejects(action: () -> Unit) {
            check(runCatching(action).exceptionOrNull() is IllegalArgumentException)
        }
        try {
            val file = root.resolve("nested/clocks.properties")
            check(ClockPreferences.load(file) == ClockPreferences())
            val preferences = ClockPreferences(false, "bottom_right", 4096, 0, 200)
            preferences.save(file)
            check(ClockPreferences.load(file) == preferences)
            val original = Files.readAllBytes(file)
            val properties = Properties().apply { original.inputStream().use(::load) }
            val overlayKeys = setOf("visible", "anchor", "x", "y", "scale")
            check(properties.stringPropertyNames() == overlayKeys)
            // Obsolete values are ignored, even when invalid under the old settings schema.
            for ((key, value) in mapOf("focus" to "0", "shortBreak" to "-1s", "longBreak" to "NaN",
                "cadence" to "no", "autoAdvance" to "yes")) properties.setProperty(key, value)
            Files.newOutputStream(file).use { properties.store(it, "Legacy preferences") }
            check(ClockPreferences.load(file) == preferences)
            ClockPreferences.load(file).save(file)
            val migrated = Properties().apply { Files.newInputStream(file).use { load(it) } }
            check(migrated.stringPropertyNames() == overlayKeys)

            val migratedBytes = Files.readAllBytes(file)
            val invalid = listOf(
                preferences.copy(anchor = "middle"), preferences.copy(x = -1), preferences.copy(y = 4097),
                preferences.copy(scale = 49), preferences.copy(scale = 201),
            )
            for (bad in invalid) {
                rejects { bad.save(file) }
                check(Files.readAllBytes(file).contentEquals(migratedBytes))
            }
            for (bad in listOf("visible=maybe", "x=no", "x=-1", "y=4097", "anchor=middle",
                "scale=49", "scale=201", "#".repeat(8193), "anchor=\\uXXXX")) {
                Files.writeString(file, bad)
                val bytes = Files.readAllBytes(file)
                rejects { ClockPreferences.load(file) }
                check(Files.readAllBytes(file).contentEquals(bytes))
            }
            Files.writeString(file, "status=RUNNING\nelapsedNanos=123\nremainingNanos=456\n")
            check(ClockPreferences.load(file) == ClockPreferences())
            ClockPreferences.load(file).save(file)
            check(!Files.readString(file).contains("RUNNING"))
            rejects { preferences.save(root.resolve(".")) }
            rejects { ClockPreferences.load(root.resolve("..")) }
            rejects { ClockPreferences.load(root) }

            val link = root.resolve("linked-parent")
            val supported = try {
                Files.createSymbolicLink(link, file.parent)
                true
            } catch (_: UnsupportedOperationException) {
                false
            } catch (_: IOException) {
                false
            } catch (_: SecurityException) {
                false
            }
            if (supported) {
                val before = Files.readAllBytes(file)
                for (path in listOf(link.resolve(file.fileName), link.resolve("missing.properties"))) {
                    rejects { ClockPreferences.load(path) }
                    rejects { preferences.save(path) }
                }
                val leaf = Files.createSymbolicLink(root.resolve("leaf.properties"), file)
                rejects { ClockPreferences.load(leaf) }
                rejects { preferences.save(leaf) }
                val dangling = Files.createSymbolicLink(root.resolve("dangling.properties"), root.resolve("missing"))
                rejects { ClockPreferences.load(dangling) }
                rejects { preferences.save(dangling) }
                check(Files.readAllBytes(file).contentEquals(before))
                check(!Files.exists(file.parent.resolve("missing.properties")))
            } else {
                println("ClockPreferencesCheck: symlinks unsupported; skipped")
            }
            Files.list(file.parent).use { paths -> check(paths.noneMatch { it.fileName.toString().endsWith(".tmp") }) }
            println("ClockPreferencesCheck passed")
        } finally {
            Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder<Path>()).forEach { Files.deleteIfExists(it) } }
        }
    }
}
