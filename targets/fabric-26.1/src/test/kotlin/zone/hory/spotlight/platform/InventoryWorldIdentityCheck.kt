package zone.hory.spotlight.platform

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/** Filesystem-only; safe to invoke from the existing check main without Minecraft initialization. */
object InventoryWorldIdentityCheck {
    @JvmStatic
    fun main(args: Array<String>) {
        val temporary = Files.createTempDirectory("spotlight-inventory-identity-check-").toRealPath()
        fun rejected(block: () -> Unit) { check(runCatching(block).isFailure) { "Unsafe inventory identity operation succeeded" } }
        fun snapshot(root: Path): Map<String, List<Byte>> = Files.walk(root).use { paths ->
            paths.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }.toList()
                .associate { root.relativize(it).toString() to Files.readAllBytes(it).toList() }
        }
        fun remove(root: Path) = Files.walk(root).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
        try {
            val absent = temporary.resolve("absent")
            check(readInventoryWorldId(absent) == null)
            check(!Files.exists(absent, NOFOLLOW_LINKS))
            rejected { createInventoryWorldId(absent) }
            check(!Files.exists(absent, NOFOLLOW_LINKS))

            val save = Files.createDirectory(temporary.resolve("save"))
            Files.writeString(save.resolve("level.dat"), "vanilla metadata must remain untouched")
            val before = snapshot(save)
            check(readInventoryWorldId(save) == null)
            check(snapshot(save) == before)
            val id = createInventoryWorldId(save)
            check(UUID.fromString(id).toString() == id)
            check(readInventoryWorldId(save) == id && createInventoryWorldId(save) == id)
            val identity = save.resolve(".spotlight-inventory-id")
            check(Files.size(identity) <= 128)
            check(snapshot(save).filterKeys { it != ".spotlight-inventory-id" } == before)
            val scope = inventoryWorldScope(id)
            check(scope.matches(Regex("[0-9a-f]{64}")))
            check(inventoryWorldScope("00000000-0000-0000-0000-000000000000") ==
                "ec8f277eac1fb6b6977efe3c5d7a1fe8bfa19b5b7606d7fe7d9d3319753def04")
            rejected { inventoryWorldScope("../escape") }

            val moved = Files.move(save, temporary.resolve("moved"))
            check(readInventoryWorldId(moved) == id && createInventoryWorldId(moved) == id)
            Files.createDirectory(save)
            val replacement = createInventoryWorldId(save)
            check(replacement != id && inventoryWorldScope(replacement) != scope)

            // Concurrent consented creators must all observe the same fully published UUID.
            val concurrent = Files.createDirectory(temporary.resolve("concurrent"))
            val executor = Executors.newFixedThreadPool(4)
            try {
                val results = executor.invokeAll(List(12) { Callable { createInventoryWorldId(concurrent) } }).map { it.get() }
                check(results.distinct().size == 1 && readInventoryWorldId(concurrent) == results.first())
                check(Files.list(concurrent).use { it.count() } == 1L)
            } finally {
                executor.shutdownNow()
            }

            val invalid = Files.createDirectory(temporary.resolve("invalid"))
            val invalidIdentity = invalid.resolve(".spotlight-inventory-id")
            for (text in listOf("", "not-a-uuid", "1-1-1-1-1", "AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA", "$id\n\n", "x".repeat(129))) {
                Files.writeString(invalidIdentity, text)
                val original = Files.readAllBytes(invalidIdentity)
                rejected { readInventoryWorldId(invalid) }
                rejected { createInventoryWorldId(invalid) }
                check(Files.readAllBytes(invalidIdentity).contentEquals(original))
            }
            Files.delete(invalidIdentity)
            Files.createDirectory(invalidIdentity)
            rejected { readInventoryWorldId(invalid) }
            rejected { createInventoryWorldId(invalid) }
            Files.delete(invalidIdentity)

            val linkedSave = temporary.resolve("linked-save")
            Files.createSymbolicLink(linkedSave, moved)
            rejected { readInventoryWorldId(linkedSave) }
            rejected { createInventoryWorldId(linkedSave) }
            val linkedParent = temporary.resolve("linked-parent")
            Files.createSymbolicLink(linkedParent, temporary)
            rejected { readInventoryWorldId(linkedParent.resolve("moved")) }
            rejected { createInventoryWorldId(linkedParent.resolve("new-save")) }
            check(!Files.exists(temporary.resolve("new-save")))
            rejected { readInventoryWorldId(linkedParent.resolve("../moved")) }
            rejected { createInventoryWorldId(linkedParent.resolve("../moved")) }
            Files.createSymbolicLink(invalidIdentity, moved.resolve(".spotlight-inventory-id"))
            rejected { readInventoryWorldId(invalid) }
            rejected { createInventoryWorldId(invalid) }
            Files.delete(invalidIdentity)
            Files.createSymbolicLink(invalidIdentity, temporary.resolve("missing-target"))
            rejected { readInventoryWorldId(invalid) }
            rejected { createInventoryWorldId(invalid) }
            check(Files.isSymbolicLink(invalidIdentity))
            check(!Files.exists(temporary.resolve("missing-target")))

            val config = temporary.resolve("config")
            val cacheRoot = Files.createDirectories(config.resolve("spotlight/inventory-index"))
            val cache = Files.createDirectory(cacheRoot.resolve(scope))
            Files.writeString(cache.resolve("world.bin"), "snapshot")
            Files.writeString(Files.createDirectory(cache.resolve("world.bin.journal")).resolve("1"), "journal")
            val other = Files.createDirectory(cacheRoot.resolve(inventoryWorldScope(replacement)))
            Files.writeString(other.resolve("world.bin.gz"), "other world")
            Files.writeString(cacheRoot.resolve("README.txt"), "leave alone")
            val cachesBefore = snapshot(cacheRoot)
            // Cancelled or failed deletion leaves the save root (even an empty root) present.
            deleteInventoryWorldCache(config, moved, id)
            check(snapshot(cacheRoot) == cachesBefore)
            deleteInventoryWorldCache(config, Files.createDirectory(temporary.resolve("empty-save")), id)
            check(snapshot(cacheRoot) == cachesBefore)
            deleteInventoryWorldCache(config, linkedSave, id)
            check(snapshot(cacheRoot) == cachesBefore)
            remove(moved)
            deleteInventoryWorldCache(config, moved, null)
            check(snapshot(cacheRoot) == cachesBefore)
            rejected { deleteInventoryWorldCache(config, moved, "../escape") }
            check(snapshot(cacheRoot) == cachesBefore)
            deleteInventoryWorldCache(config, moved, id)
            check(!Files.exists(cache, NOFOLLOW_LINKS))
            check(Files.readString(other.resolve("world.bin.gz")) == "other world")
            check(Files.readString(cacheRoot.resolve("README.txt")) == "leave alone")
            deleteInventoryWorldCache(config, moved, id)
            check(readInventoryWorldId(save) == replacement)

            val outside = Files.createDirectory(temporary.resolve("outside"))
            val outsideFile = Files.writeString(outside.resolve("private"), "external private data")
            val outsideBefore = snapshot(outside)
            Files.createSymbolicLink(cache, outside)
            rejected { deleteInventoryWorldCache(config, moved, id) }
            check(Files.isSymbolicLink(cache) && snapshot(outside) == outsideBefore)
            Files.delete(cache)
            Files.createDirectory(cache)
            Files.writeString(cache.resolve("world.bin"), "keep on preflight failure")
            Files.createSymbolicLink(cache.resolve("linked-directory"), outside)
            rejected { deleteInventoryWorldCache(config, moved, id) }
            check(Files.readString(cache.resolve("world.bin")) == "keep on preflight failure")
            check(snapshot(outside) == outsideBefore)
            Files.delete(cache.resolve("linked-directory"))
            Files.createSymbolicLink(cache.resolve("linked-file"), outsideFile)
            rejected { deleteInventoryWorldCache(config, moved, id) }
            check(snapshot(outside) == outsideBefore)
            Files.delete(cache.resolve("linked-file"))
            val configLink = temporary.resolve("config-link")
            Files.createSymbolicLink(configLink, config)
            rejected { deleteInventoryWorldCache(configLink, moved, id) }
            val spotlightLinkConfig = Files.createDirectory(temporary.resolve("linked-config-component"))
            Files.createSymbolicLink(spotlightLinkConfig.resolve("spotlight"), config.resolve("spotlight"))
            rejected { deleteInventoryWorldCache(spotlightLinkConfig, moved, id) }
            rejected { deleteInventoryWorldCache(config, linkedParent.resolve("deleted-save"), id) }
            check(Files.readString(cache.resolve("world.bin")) == "keep on preflight failure")
            check(snapshot(outside) == outsideBefore)
            deleteInventoryWorldCache(config, moved, id)
            check(!Files.exists(cache, NOFOLLOW_LINKS) && Files.exists(other))

            val missingConfig = temporary.resolve("missing-config")
            deleteInventoryWorldCache(missingConfig, moved, id)
            check(!Files.exists(missingConfig))
            println("PASS: inventory world identity, atomic creation, moved/replaced saves, guarded cleanup, symlinks, scope isolation")
        } finally {
            remove(temporary)
        }
    }
}
