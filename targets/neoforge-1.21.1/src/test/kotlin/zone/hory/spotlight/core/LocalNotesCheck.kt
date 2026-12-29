package zone.hory.spotlight.core

import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/** Run zone.hory.spotlight.core.LocalNotesCheck; no game, display or test framework required. */
object LocalNotesCheck {
    @JvmStatic fun main(args: Array<String>) {
        val directory = Files.createTempDirectory(Files.createDirectories(Path.of("build")),  "local-notes-check-").toRealPath()
        fun rejected(action: () -> Unit) { check(runCatching(action).isFailure) }
        try {
            val scope = "a".repeat(64)
            val other = "b".repeat(64)
            val location = SavedLocation("test", "A:B [C]", -0.5, 64.0, 12.25, "minecraft:overworld", scope)
            val store = LocalNotes(directory, scope)
            val death = LocalNote(UUID.randomUUID(), LocalNoteKind.DEATH, "Unknown", 1234, location)
            store.put(death)
            store.put(death)
            check(LocalNotes(directory, scope).list(LocalNoteKind.DEATH) == listOf(death))
            val uuid = UUID.randomUUID()
            val player = LocalNote(uuid, LocalNoteKind.PLAYER, "Private", 1235, player = uuid, label = "Label")
            store.put(player)
            store.put(player.copy(text = "Updated", label = "Renamed"))
            check(LocalNotes(directory, scope).list(LocalNoteKind.PLAYER).single().text == "Updated")
            val world = LocalNote(UUID.randomUUID(), LocalNoteKind.WORLD, "Base at -0.5 64 12.25", 1236, location)
                        store.put(world)
                        store.put(world.copy(text = "Edited base"))
                        check(LocalNotes(directory, scope).list(LocalNoteKind.WORLD) == listOf(world.copy(text = "Edited base")))
                        check(LocalNotes(directory, other).list(LocalNoteKind.DEATH).isEmpty())
            val first = LocalNotes(directory, other)
            val second = LocalNotes(directory, other)
            val left = world.copy(id = UUID.randomUUID(), location = location.copy(scope = other))
            val right = left.copy(id = UUID.randomUUID(), text = "Another client's note")
            first.put(left)
            second.put(right)
            check(first.list(LocalNoteKind.WORLD).toSet() == setOf(left, right))
            val stale = LocalNotes(directory, other)
            second.put(right.copy(text = "Newer edit"))
            rejected { stale.put(right.copy(text = "Stale edit")) }
            check(stale.list(LocalNoteKind.WORLD).first { it.id == right.id }.text == "Newer edit")

            val start = java.util.concurrent.CountDownLatch(1)
            val failure = java.util.concurrent.atomic.AtomicReference<Throwable>()
            val writers = listOf(first, second).map { writer ->
                Thread {
                    try {
                        start.await()
                        repeat(8) { writer.put(left.copy(id = UUID.randomUUID())) }
                    } catch (problem: Throwable) { failure.set(problem) }
                }.also { it.start() }
            }
            start.countDown()
            writers.forEach { it.join(10_000); check(!it.isAlive) }
            failure.get()?.let { throw AssertionError("Concurrent writer failed", it) }
            check(LocalNotes(directory, other).list(LocalNoteKind.WORLD).size == 18)
            check(Files.isRegularFile(directory.resolve("local-notes-$other.dat.lock")))

            rejected { LocalNotes(directory, "../escape") }
            rejected { store.put(death.copy(location = location.copy(scope = other))) }
            rejected { store.put(death.copy(location = location.copy(x = Double.NaN))) }
            rejected { store.put(player.copy(id = UUID.randomUUID())) }
            val multiline = "# Base\n**Bold** and _italic_\n" + "x".repeat(2048)
            store.put(player.copy(text = multiline))
            check(LocalNotes(directory, scope).list(LocalNoteKind.PLAYER).single().text == multiline)
            rejected { store.put(player.copy(text = "bad\u0000text")) }
            rejected { store.put(player.copy(text = "x".repeat(8193))) }
            check(LocalLocationFormat.COORDINATES.format(location) == "-0.5 64 12.25")
            check(LocalLocationFormat.XAERO.format(location).contains(":-1:64:12:"))
            check(LocalLocationFormat.XAERO.format(location).endsWith("Internal-minecraft\$overworld"))
            check(LocalLocationFormat.JOURNEYMAP.format(location).endsWith("dim:0]"))
            rejected { LocalLocationFormat.JOURNEYMAP.format(location.copy(dimension = "custom:test")) }

            val tracker = LocalDeathTransition()
            val session = Any()
            check(!tracker.observe(session, false))
            check(!tracker.observe(session, true))
            check(tracker.observe(session, false))
            check(!tracker.observe(session, false))
            check(!tracker.observe(null, false))
            check(!tracker.observe(Any(), false))
            check(!tracker.observe(session, true))
            check(tracker.observe(session, false))

            val screenshots = Files.createDirectory(directory.resolve("screenshots"))
            val library = ScreenshotLibrary(screenshots)
            val png = ByteArray(24)
            byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10).copyInto(png)
            "IHDR".toByteArray().copyInto(png, 12)
            ByteBuffer.wrap(png).putInt(16, 10).putInt(20, 10)
            val original = Files.write(screenshots.resolve("original.png"), png)
            val occupied = Files.write(screenshots.resolve("occupied.png"), png)
            Files.writeString(screenshots.resolve("ignored.jpg"), "not a PNG")
            check(library.list("ORIGINAL") == listOf(original))
            check(library.read(original).contentEquals(png))
            for (name in listOf("../escape.png", "bad/name.png", ".hidden.png", "bad\\name.png", "bad.jpg", "bad\n.png", "occupied.png")) {
                rejected { library.rename(original, name) }
            }
            check(Files.readAllBytes(original).contentEquals(png) && Files.readAllBytes(occupied).contentEquals(png))
            val outside = Files.write(directory.resolve("outside.png"), png)
            rejected { library.checked(outside) }
            Files.createSymbolicLink(screenshots.resolve("link.png"), outside)
            rejected { library.checked(screenshots.resolve("link.png")) }
            check(library.list().none { it.fileName.toString() == "link.png" })
            Files.createSymbolicLink(directory.resolve("linked"), screenshots)
            rejected { ScreenshotLibrary(directory.resolve("linked")) }
            val renamed = library.rename(original, "renamed.png")
            check(!Files.exists(original) && library.read(renamed).contentEquals(png))
            Files.write(screenshots.resolve("invalid.png"), ByteArray(24))
            rejected { library.read(screenshots.resolve("invalid.png")) }
            ByteBuffer.wrap(png).putInt(16, Int.MAX_VALUE)
            Files.write(screenshots.resolve("huge.png"), png)
            rejected { library.read(screenshots.resolve("huge.png")) }

            val file = directory.resolve("local-notes-$scope.dat")
            val before = Files.readAllBytes(file)
            Files.move(file, directory.resolve("backup.dat"))
            Files.createDirectory(file)
            rejected { store.put(death.copy(text = "Failed write")) }
            Files.delete(file)
            Files.move(directory.resolve("backup.dat"), file)
            check(Files.readAllBytes(file).contentEquals(before))
            check(store.list(LocalNoteKind.DEATH) == listOf(death))
            val corrupt = byteArrayOf(1, 2, 3)
            Files.write(file, corrupt)
            rejected { LocalNotes(directory, scope) }
            rejected { store.put(death.copy(text = "Must not overwrite corruption")) }
            rejected { store.list(LocalNoteKind.DEATH) }
            check(Files.readAllBytes(file).contentEquals(corrupt))
            Files.delete(file)
            Files.createSymbolicLink(file, outside)
            rejected { LocalNotes(directory, scope) }
            rejected { store.put(death) }
            check(Files.readAllBytes(outside).size == 24)
            val lock = directory.resolve("local-notes-$scope.dat.lock")
            Files.delete(lock)
            Files.createSymbolicLink(lock, outside)
            rejected { store.put(death) }
            check(Files.readAllBytes(outside).size == 24)
            check(Files.list(directory).use { paths -> paths.noneMatch { it.fileName.toString().endsWith(".tmp") } })
            println("LocalNotesCheck passed")
        } finally {
            Files.walk(directory).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
        }
    }
}
