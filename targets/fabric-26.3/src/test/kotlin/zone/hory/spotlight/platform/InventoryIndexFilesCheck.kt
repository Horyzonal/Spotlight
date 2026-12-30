package zone.hory.spotlight.platform

import zone.hory.spotlight.core.InventoryIndexStore
import zone.hory.spotlight.core.InventorySource
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.zip.GZIPOutputStream

/** Filesystem-only checks; InventorySearchIndexCheck can invoke main without bootstrapping a client. */
object InventoryIndexFilesCheck {
    @JvmStatic
    fun main(args: Array<String>) {
        val temporary = Files.createTempDirectory("spotlight-inventory-files-check-").toRealPath()
        fun scope(number: Int) = number.toString(16).padStart(64, '0')
        fun source(key: String, time: Long = 1) = InventorySource(key, "Chest $key", "minecraft:overworld", observedAt = time, items = emptyList())
        fun write(path: Path, sources: List<InventorySource>, enabled: Boolean = true) = InventoryIndexStore(path).apply {
            setEnabled(true)
            replace(sources)
            if (!enabled) setEnabled(false)
        }
        fun archive(path: Path): Path {
            val gzip = path.resolveSibling("${path.fileName}.gz")
            Files.newOutputStream(gzip).use { output ->
                GZIPOutputStream(output).use { compressed -> Files.newInputStream(path).use { it.copyTo(compressed) } }
            }
            return gzip
        }
        fun snapshot(root: Path): Map<String, List<Byte>> = Files.walk(root).use { paths ->
            paths.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }.toList()
                .associate { root.relativize(it).toString() to Files.readAllBytes(it).toList() }
        }
        fun rejected(block: () -> Unit) { check(runCatching(block).isFailure) { "Unsafe inventory operation succeeded" } }
        try {
            val root = temporary.resolve("config/inventory-index")
            inventoryPrepareConfig(root)
            check(Files.readString(root.resolve("README.txt")) == "Manual modification is not recommended")
            inventoryPrepareConfig(root)
            check(Files.list(root).use { it.toList() } == listOf(root.resolve("README.txt")))
            val legacy = Files.createDirectory(temporary.resolve("save"))
            val raw = legacy.resolve("world.bin")
            write(raw, listOf(source("shared", 2), source("raw")))
            archive(raw)
            // Canonical raw plus its journal supersedes its gzip and newer dimension snapshots.
            InventoryIndexStore(raw).upsert(source("journal", 4))
            val dimension = legacy.resolve("${scope(1)}.bin")
            write(dimension, listOf(source("shared", 9), source("dimension")))
            archive(dimension)
            Files.delete(dimension)
            write(legacy.resolve("${scope(2)}.bin"), emptyList(), enabled = false)
            Files.writeString(legacy.resolve("notes.bin"), "not an index")
            val original = snapshot(legacy)
            val migrated = inventoryConfigStore(root, scope(10), legacy)
            check(migrated.enabled)
            check(migrated.sources.map { it.key }.toSet() == setOf("shared", "raw", "journal"))
            check(migrated.sources.single { it.key == "shared" }.observedAt == 2L)
            check(snapshot(legacy) == original) { "Migration modified world-save files" }
            check(Files.readString(root.resolve("README.txt")) == "Manual modification is not recommended")
            check(Files.readString(root.resolve(scope(10)).resolve(".migration-complete")) == "1\n")

            // Missing/incomplete marker after publication must never merge over authoritative data.
            migrated.clear()
            val marker = root.resolve(scope(10)).resolve(".migration-complete")
            Files.delete(marker)
            check(inventoryConfigStore(root, scope(10), legacy).sources.isEmpty())
            Files.writeString(marker, "incomplete")
            check(inventoryConfigStore(root, scope(10), legacy).sources.isEmpty())
            inventoryCompressInactive(root, null)
            check(!Files.exists(root.resolve(scope(10)).resolve("world.bin")))
            Files.delete(marker)
            check(inventoryConfigStore(root, scope(10), legacy).sources.isEmpty())
            check(snapshot(legacy) == original)
            // A completed migration also blocks resurrection if both current representations disappear.
            Files.delete(root.resolve(scope(10)).resolve("world.bin"))
            Files.deleteIfExists(root.resolve(scope(10)).resolve("world.bin.gz"))
            check(inventoryConfigStore(root, scope(10), legacy).sources.isEmpty())

            val readme = root.resolve("README.txt")
            Files.writeString(readme, "Keep my notes")
            inventoryConfigStore(root, scope(11))
            check(Files.readString(readme) == "Keep my notes\nManual modification is not recommended")
            val notes = Files.readAllBytes(readme)
            inventoryConfigStore(root, scope(11))
            check(Files.readAllBytes(readme).contentEquals(notes))

            // Canonical raw/gzip wins even when obsolete files are corrupt or contain newer history.
            for (compressed in listOf(false, true)) for (state in 0..2) {
                val oldRoot = Files.createDirectory(temporary.resolve("canonical-$compressed-$state"))
                val oldPath = oldRoot.resolve("world.bin")
                val expected = if (state == 0) listOf(source("canonical", 2)) else emptyList()
                write(oldPath, expected, enabled = state != 2)
                if (compressed) {
                    archive(oldPath)
                    Files.delete(oldPath)
                } else Files.write(oldRoot.resolve("world.bin.gz"), byteArrayOf(0))
                write(oldRoot.resolve("${scope(1)}.bin"), listOf(source("obsolete", 99)))
                Files.write(oldRoot.resolve("${scope(2)}.bin"), byteArrayOf(0))
                Files.write(oldRoot.resolve("${scope(3)}.bin.gz"), byteArrayOf(0))
                val before = snapshot(oldRoot)
                val canonical = inventoryConfigStore(root, scope(30 + state + if (compressed) 3 else 0), oldRoot)
                check(canonical.enabled == (state != 2) && canonical.sources == expected)
                check(snapshot(oldRoot) == before)
            }
            val dimensionRoot = Files.createDirectory(temporary.resolve("dimension-save"))
            val dimensionRaw = dimensionRoot.resolve("${scope(1)}.bin")
            write(dimensionRaw, listOf(source("shared", 99), source("obsolete-gzip")))
            val obsoleteGzip = archive(dimensionRaw)
            write(dimensionRaw, listOf(source("shared", 2), source("raw-dimension")))
            val gzipDimension = dimensionRoot.resolve("${scope(2)}.bin")
            write(gzipDimension, listOf(source("shared", 9), source("gzip-dimension")))
            archive(gzipDimension)
            Files.delete(gzipDimension)
            val dimensionsBefore = snapshot(dimensionRoot)
            val dimensionsMerged = inventoryConfigStore(root, scope(36), dimensionRoot)
            check(dimensionsMerged.sources.map { it.key }.toSet() == setOf("shared", "raw-dimension", "gzip-dimension"))
            check(dimensionsMerged.sources.single { it.key == "shared" }.observedAt == 9L)
            check(snapshot(dimensionRoot) == dimensionsBefore)
            Files.write(obsoleteGzip, byteArrayOf(0))
            val corruptObsoleteBefore = snapshot(dimensionRoot)
            check(inventoryConfigStore(root, scope(37), dimensionRoot).sources == dimensionsMerged.sources)
            check(snapshot(dimensionRoot) == corruptObsoleteBefore)

            // Interrupted staging never publishes an empty destination or completion marker.
            val retryScope = scope(12)
            var replacements = 0
            InventoryIndexStore.failureInjector = { point ->
                if (point == "replace.beforeReplace" && ++replacements == 2) error("Interrupted migration")
            }
            try { rejected { inventoryConfigStore(root, retryScope, legacy) } }
            finally { InventoryIndexStore.failureInjector = null }
            check(!Files.exists(root.resolve(retryScope).resolve("world.bin")))
            check(!Files.exists(root.resolve(retryScope).resolve(".migration-complete")))
            Files.writeString(root.resolve(retryScope).resolve(".migration-complete"), "incomplete")
            check(inventoryConfigStore(root, retryScope, legacy).sources.size == 3)
            check(snapshot(legacy) == original)

            // Validate every old representation before publishing; a repaired source can retry.
            val badLegacy = Files.createDirectory(temporary.resolve("bad-save"))
            write(badLegacy.resolve("${scope(1)}.bin"), listOf(source("valid")))
            val corrupt = badLegacy.resolve("${scope(3)}.bin.gz")
            Files.write(corrupt, byteArrayOf(1, 2, 3))
            val badOriginal = snapshot(badLegacy)
            rejected { inventoryConfigStore(root, scope(13), badLegacy) }
            check(!Files.exists(root.resolve(scope(13)).resolve("world.bin")))
            check(snapshot(badLegacy) == badOriginal)
            Files.delete(corrupt)
            check(inventoryConfigStore(root, scope(13), badLegacy).sources.single().key == "valid")
            // Once destination exists, even corrupt legacy data must not overwrite it or block reopening.
            Files.write(badLegacy.resolve("world.bin"), byteArrayOf(0))
            check(inventoryConfigStore(root, scope(13), badLegacy).sources.single().key == "valid")


            val activeScope = scope(15)
            val inactiveScope = scope(16)
            val active = root.resolve(activeScope).resolve("world.bin")
            val inactive = root.resolve(inactiveScope).resolve("world.bin")
            inventoryConfigStore(root, activeScope).setEnabled(true)
            inventoryConfigStore(root, inactiveScope).apply { setEnabled(true); upsert(source("inactive-journal")) }
            val activeBytes = Files.readAllBytes(active)
            val unrelated = Files.createDirectory(root.resolve("unrelated"))
            Files.writeString(unrelated.resolve("world.bin"), "leave alone")
            inventoryCompressInactive(root, activeScope)
            check(Files.readAllBytes(active).contentEquals(activeBytes))
            check(!Files.exists(inactive))
            val archived = inactive.resolveSibling("world.bin.gz")
            val gzipBytes = Files.readAllBytes(archived)
            inventoryCompressInactive(root, activeScope)
            check(Files.readAllBytes(archived).contentEquals(gzipBytes))
            check(Files.readString(unrelated.resolve("world.bin")) == "leave alone")
            check(inventoryConfigStore(root, inactiveScope).sources.single().key == "inactive-journal")
            // Orphan raw snapshot after a stopped writer is compressed on the next sweep.
            inventoryCompressInactive(root, activeScope)
            check(!Files.exists(inactive) && Files.exists(archived))

            val outside = Files.createDirectory(temporary.resolve("outside"))
            val outsideFile = outside.resolve("world.bin")
            Files.writeString(outsideFile, "external private data")
            val link = root.resolve(scope(17))
            Files.createSymbolicLink(link, outside)
            rejected { inventoryCompressInactive(root, activeScope) }
            rejected { inventoryConfigStore(root, scope(17)) }
            check(Files.isSymbolicLink(link) && Files.readString(outsideFile) == "external private data")
            Files.delete(link)
            val linkedLegacy = Files.createDirectory(temporary.resolve("linked-save"))
            Files.createSymbolicLink(linkedLegacy.resolve("${scope(4)}.bin"), outsideFile)
            rejected { inventoryConfigStore(root, scope(18), linkedLegacy) }
            check(!Files.exists(root.resolve(scope(18)).resolve("world.bin")))
            Files.delete(linkedLegacy.resolve("${scope(4)}.bin"))
            val linkedFile = root.resolve(scope(18)).resolve("world.bin")
            Files.createSymbolicLink(linkedFile, outsideFile)
            rejected { inventoryCompressInactive(root, activeScope) }
            Files.delete(linkedFile)
            check(Files.readString(outsideFile) == "external private data")
            rejected { inventoryConfigStore(root, "../escape") }
            rejected { inventoryCompressInactive(root, "../escape") }
            rejected { inventoryConfigStore(legacy.resolve("config"), scope(19), legacy) }
            check(!Files.exists(legacy.resolve("config")))

            val damaged = root.resolve(scope(20))
            Files.createDirectory(damaged)
            Files.write(damaged.resolve("world.bin"), byteArrayOf(1, 2, 3))
            rejected { inventoryCompressInactive(root, activeScope) }
            check(Files.readAllBytes(damaged.resolve("world.bin")).contentEquals(byteArrayOf(1, 2, 3)))
            check(!Files.exists(damaged.resolve("world.bin.gz")))
            println("PASS: inventory config migration, README, crash retry, gzip, symlinks, corruption")
            // The bounded migration still supports more than 128 dimensions.
            val manyLegacy = Files.createDirectory(temporary.resolve("many-save"))
            repeat(130) { number -> write(manyLegacy.resolve("${scope(number)}.bin"), listOf(source("dimension-$number"))) }
            val manyOriginal = snapshot(manyLegacy)
            check(inventoryConfigStore(root, scope(21), manyLegacy).sources.size == 130)
            check(snapshot(manyLegacy) == manyOriginal)
            println("PASS: read-only save migration beyond 126 sources / 128 files")
            // Config dimensions use the same limits.
            val dimensions = Files.createDirectory(root.resolve(scope(14)))
            repeat(130) { number -> write(dimensions.resolve("${scope(number)}.bin"), listOf(source("dimension-$number"))) }
            check(inventoryConfigStore(root, scope(14)).sources.size == 130)
            println("PASS: inventory config migration beyond 126 sources / 128 files")

            run {
                val root = Files.createDirectory(temporary.resolve("import-config"))
                // Discovery never creates roots or opens/replays stores, even malformed ones.
                val missing = temporary.resolve("missing-save")
                check(!inventoryLegacyAvailable(missing) && !Files.exists(missing))
                check(inventoryLegacyAvailable(legacy) && snapshot(legacy) == original)
                val malformed = Files.createDirectory(temporary.resolve("malformed-import"))
                Files.write(malformed.resolve("world.bin"), byteArrayOf(1, 2, 3))
                val malformedBefore = snapshot(malformed)
                check(inventoryLegacyAvailable(malformed) && snapshot(malformed) == malformedBefore)
                val discoveryLink = temporary.resolve("discovery-link")
                Files.createSymbolicLink(discoveryLink, legacy)
                rejected { inventoryLegacyAvailable(discoveryLink) }
                Files.createSymbolicLink(malformed.resolve("world.bin.journal"), outside)
                rejected { inventoryImportLegacy(root, scope(40), listOf(malformed)) }
                Files.delete(malformed.resolve("world.bin.journal"))
                check(snapshot(malformed) == malformedBefore)
                check(!Files.exists(root.resolve(scope(40)).resolve("world.bin")))

                val disabledLegacy = Files.createDirectory(temporary.resolve("disabled-save"))
                val disabledPath = disabledLegacy.resolve("world.bin")
                val retained = listOf(source("retained", 8), source("shared", 5))
                write(disabledPath, retained, enabled = false)
                val disabledBefore = snapshot(disabledLegacy)
                val disabledMigration = inventoryConfigStore(root, scope(41), disabledLegacy)
                check(!disabledMigration.enabled && disabledMigration.sources == retained)
                check(snapshot(disabledLegacy) == disabledBefore)
                val disabledDimensions = Files.createDirectory(root.resolve(scope(42)))
                write(disabledDimensions.resolve("${scope(1)}.bin"), retained, enabled = false)
                val disabledDimensionMigration = inventoryConfigStore(root, scope(42))
                check(!disabledDimensionMigration.enabled && disabledDimensionMigration.sources == retained)

                // Explicit import merges journals/multiple roots, never legacy consent. Ties favor destination.
                val importScope = scope(43)
                val destination = root.resolve(importScope).resolve("world.bin")
                val existing = listOf(source("shared", 7), source("local", 11), source("journal", 4).copy(name = "Local journal"), source("raw", 10))
                write(destination, existing, enabled = false)
                val imported = inventoryImportLegacy(root, importScope, listOf(legacy, disabledLegacy, dimensionRoot))
                check(!imported.enabled)
                check(imported.sources.map { it.key }.toSet() == setOf("shared", "local", "journal", "raw", "retained", "raw-dimension", "gzip-dimension"))
                check(imported.sources.single { it.key == "shared" }.observedAt == 9L)
                check(imported.sources.single { it.key == "local" } == existing[1])
                check(imported.sources.single { it.key == "journal" } == existing[2])
                check(imported.sources.single { it.key == "raw" } == existing[3])
                check(snapshot(legacy) == original && snapshot(disabledLegacy) == disabledBefore)
                check(snapshot(dimensionRoot) == corruptObsoleteBefore)
                val importedSources = imported.sources
                inventoryCompressInactive(root, importScope)
                check(inventoryConfigStore(root, importScope).sources == importedSources)
                val newImport = inventoryImportLegacy(root, scope(44), listOf(legacy))
                check(!newImport.enabled && newImport.sources.map { it.key }.toSet() == setOf("shared", "raw", "journal"))
                check(snapshot(legacy) == original)
                inventoryCompressInactive(root, null)
                val reopenedImport = inventoryConfigStore(root, scope(44))
                check(!reopenedImport.enabled && reopenedImport.sources == newImport.sources)

                // Enabled destinations require disabling first; failed inputs/staging preserve every original.
                reopenedImport.setEnabled(true)
                reopenedImport.upsert(source("enabled-journal", 20))
                val enabledBefore = snapshot(root.resolve(scope(44)))
                rejected { inventoryImportLegacy(root, scope(44), listOf(legacy)) }
                check(snapshot(root.resolve(scope(44))) == enabledBefore)
                inventoryCompressInactive(root, null)
                val destinationBefore = snapshot(root.resolve(importScope))
                rejected { inventoryImportLegacy(root, importScope, listOf(disabledLegacy, malformed)) }
                check(snapshot(root.resolve(importScope)) == destinationBefore)
                check(snapshot(malformed) == malformedBefore && snapshot(disabledLegacy) == disabledBefore)
                val oversized = Files.createDirectory(temporary.resolve("oversized"))
                fun overLimit(limit: String, block: () -> Unit) {
                    val failure = runCatching(block).exceptionOrNull()
                    check(failure is IllegalArgumentException && failure.message.orEmpty().contains(limit)) { "Expected $limit, got $failure" }
                    check(snapshot(destination.parent) == destinationBefore)
                    check(Files.list(root).use { paths -> paths.noneMatch { it.fileName.toString().startsWith(".spotlight-inventory-migration-") } })
                }
                fun oversizedFile(path: Path, limit: Long) {
                    RandomAccessFile(path.toFile(), "rw").use { it.setLength(limit + 1) }
                    overLimit("$limit") { inventoryImportLegacy(root, importScope, listOf(oversized)) }
                    check(Files.size(path) == limit + 1)
                    Files.delete(path)
                }
                overLimit("${InventoryIndexStore.MAX_SOURCES} snapshots") {
                    inventoryImportLegacy(root, importScope, List(InventoryIndexStore.MAX_SOURCES / 130 + 1) { manyLegacy })
                }
                check(snapshot(manyLegacy) == manyOriginal)
                oversizedFile(oversized.resolve("world.bin"), InventoryIndexStore.MAX_BYTES)
                oversizedFile(oversized.resolve("world.bin.gz"), InventoryIndexStore.MAX_GZIP_BYTES)
                write(oversized.resolve("world.bin"), listOf(source("valid-base")))
                val entry = Files.createDirectory(oversized.resolve("world.bin.journal")).resolve("00000000000000000001.entry")
                oversizedFile(entry, InventoryIndexStore.MAX_JOURNAL_BYTES)
                Files.write(entry, byteArrayOf(1))
                val brokenJournal = snapshot(oversized)
                rejected { inventoryImportLegacy(root, importScope, listOf(oversized)) }
                check(snapshot(oversized) == brokenJournal && snapshot(destination.parent) == destinationBefore)
                val full = Files.createDirectory(temporary.resolve("full"))
                write(full.resolve("world.bin"), List(InventoryIndexStore.MAX_SOURCES) { source("full-$it") })
                val fullBefore = snapshot(full)
                overLimit("${InventoryIndexStore.MAX_SOURCES} sources") { inventoryImportLegacy(root, importScope, listOf(full)) }
                val pending = Files.createDirectory(root.resolve(scope(49)))
                write(pending.resolve("${scope(1)}.bin"), listOf(source("extra")))
                val pendingBefore = snapshot(pending)
                overLimit("${InventoryIndexStore.MAX_SOURCES} sources") { inventoryConfigStore(root, scope(49), full) }
                check(snapshot(pending) == pendingBefore && snapshot(full) == fullBefore)
                val importReadme = root.resolve("README.txt")
                val savedReadme = Files.readAllBytes(importReadme)
                val largeNotes = ByteArray(65537) { 65 }
                Files.write(importReadme, largeNotes)
                overLimit("README.txt") { inventoryImportLegacy(root, importScope, listOf(legacy)) }
                check(Files.readAllBytes(importReadme).contentEquals(largeNotes))
                Files.write(importReadme, savedReadme)
                println("PASS: oversized import, journal corruption and README preserve originals and archived destination")

                var importReplacements = 0
                InventoryIndexStore.failureInjector = { point ->
                    if (point == "replace.beforeReplace" && ++importReplacements == 3) error("Interrupted explicit import")
                }
                try { rejected { inventoryImportLegacy(root, importScope, listOf(legacy)) } }
                finally { InventoryIndexStore.failureInjector = null }
                check(snapshot(root.resolve(importScope)) == destinationBefore && snapshot(legacy) == original)
                val archivedImport = inventoryImportLegacy(root, importScope, listOf(legacy))
                check(!archivedImport.enabled && archivedImport.sources == importedSources)
                check(snapshot(legacy) == original)
                val damagedImport = Files.createDirectory(root.resolve(scope(20)))
                Files.write(damagedImport.resolve("world.bin"), byteArrayOf(1, 2, 3))
                val damagedBefore = snapshot(damagedImport)
                rejected { inventoryImportLegacy(root, scope(20), listOf(legacy)) }
                check(snapshot(damagedImport) == damagedBefore)
                rejected { inventoryImportLegacy(root, "../escape", listOf(legacy)) }
                rejected { inventoryImportLegacy(legacy.resolve("config"), scope(45), listOf(legacy)) }
                check(!Files.exists(legacy.resolve("config")))
                val siblingRoot = root.resolve(scope(46))
                write(siblingRoot.resolve("world.bin"), listOf(source("old-path-scope", 21)))
                val siblingBefore = snapshot(siblingRoot)
                val siblingImport = inventoryImportLegacy(root, scope(47), listOf(siblingRoot, root.resolve(scope(48))))
                check(!siblingImport.enabled && siblingImport.sources.single().key == "old-path-scope")
                check(snapshot(siblingRoot) == siblingBefore)
                rejected { inventoryImportLegacy(root, scope(47), listOf(root)) }
                rejected { inventoryImportLegacy(root, scope(47), listOf(root.resolve(scope(47)))) }
                println("PASS: explicit disabled import, sibling path scopes, retained history, read-only discovery, failure preservation")
            }
        } finally {
            InventoryIndexStore.failureInjector = null
            Files.walk(temporary).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
        }
    }
}
