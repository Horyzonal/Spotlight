package zone.hory.spotlight.platform

import zone.hory.spotlight.core.storage.ItemVault
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.NbtIo
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path

/** Standalone main; needs only ItemVault and Minecraft's runtime classpath. */
object ItemVaultStorageCheck {
    @JvmStatic fun main(args: Array<String>) {
        val directory = Files.createTempDirectory("spotlight-vault-bytes")
        try {
            fun seeded(name: String): ItemVault = ItemVault(directory.resolve(name)).also { vault ->
                val random = java.util.Random(7)
                repeat(6) { index ->
                    vault.mutate {
                        it.putByteArray("Payload", ByteArray(4096).also(random::nextBytes))
                        it.putInt("Counter", index)
                    }
                }
            }
            fun nextBytes(vault: ItemVault, edit: (CompoundTag) -> Unit): Int {
                val next = vault.snapshot().apply(edit).apply { putLong("Revision", vault.revision() + 1) }
                return ByteArrayOutputStream().also { NbtIo.writeCompressed(next, it) }.size()
            }
            fun files(path: Path): Map<String, List<Byte>> = Files.list(path).use { paths ->
                paths.toList().associate { it.fileName.toString() to Files.readAllBytes(it).toList() }
            }
            fun usage(vault: ItemVault): Long = Files.walk(vault.directory).use { paths ->
                paths.filter { Files.isRegularFile(it, java.nio.file.LinkOption.NOFOLLOW_LINKS) }.mapToLong { Files.size(it) }.sum()
            }
            val seeded = seeded("eviction")
            val history = seeded.history()
            val edit: (CompoundTag) -> Unit = { it.putInt("Counter", 99) }
            val cap = usage(seeded) + 2L * nextBytes(seeded, edit) - Files.size(seeded.directory.resolve(history.first())) - 1
            val vault = ItemVault(seeded.directory, cap)
            val beforeFailure = files(vault.directory)
            val beforeState = vault.snapshot()
            vault.beforeCurrentWrite = { throw java.io.IOException("Injected current write failure") }
            val failure = runCatching { vault.mutate(edit) }.exceptionOrNull()
            check(failure is java.io.IOException && failure.message == "Injected current write failure")
            check(vault.history() == history && files(vault.directory) == beforeFailure) { "Failed write must preserve all history and current bytes" }
            check(vault.snapshot() == beforeState && ItemVault(vault.directory).snapshot() == beforeState)
            vault.beforeCurrentWrite = {}
            vault.mutate(edit)
            check(vault.history() == history.drop(2) + vault.history().last()) { "Eviction must remove oldest eligible revisions first" }
            check(history.last() in vault.history()) { "Newest existing recovery copy must survive" }
            check(usage(vault) <= cap)
            repeat(20) { index -> vault.mutate { it.putInt("Counter", index) }; check(usage(vault) <= cap) }
            check(ItemVault(vault.directory).snapshot() == vault.snapshot())

            val shrinking = seeded("shrinking")
            val shrink: (CompoundTag) -> Unit = { it.remove("Payload") }
            val recovery = shrinking.history().last()
            val shrinkCap = Files.size(shrinking.directory.resolve("vault.nbt")) +
                Files.size(shrinking.directory.resolve(recovery)) + 2L * nextBytes(shrinking, shrink) + 64
            check(usage(shrinking) > shrinkCap)
            val small = ItemVault(shrinking.directory, shrinkCap)
            small.mutate(shrink)
            check(!small.snapshot().contains("Payload"))
            check(recovery in small.history() && usage(small) <= shrinkCap)
            check(ItemVault(small.directory).snapshot() == small.snapshot())

            val blocked = seeded("cannot-fit")
            val before = blocked.snapshot()
            val beforeFiles = files(blocked.directory)
            val minimum = Files.size(blocked.directory.resolve("vault.nbt")) +
                Files.size(blocked.directory.resolve(blocked.history().last())) + 2L * nextBytes(blocked, shrink)
            val limited = ItemVault(blocked.directory, minimum - 1)
            check(runCatching { limited.mutate(shrink) }.isFailure)
            check(limited.snapshot() == before && ItemVault(blocked.directory).snapshot() == before)
            check(files(blocked.directory) == beforeFiles) { "Cannot-fit preflight must not delete history or current" }

            val current = vault.directory.resolve("vault.nbt")
            val original = Files.readAllBytes(current)
            val target = directory.resolve("original.nbt")
            Files.write(target, original)
            Files.delete(current)
            Files.createSymbolicLink(current, target)
            val protectedHistory = vault.history()
            val protectedState = vault.snapshot()
            check(runCatching { vault.mutate { it.putInt("Counter", 1000) } }.isFailure)
            check(vault.history() == protectedHistory && vault.snapshot() == protectedState)
            check(Files.isSymbolicLink(current) && Files.readAllBytes(target).contentEquals(original))
            Files.delete(current)
            Files.createDirectory(current)
            check(runCatching { vault.mutate { it.putInt("Counter", 1001) } }.isFailure)
            check(vault.history() == protectedHistory && vault.snapshot() == protectedState)
            check(Files.readAllBytes(target).contentEquals(original))
            check(Files.list(vault.directory).use { paths -> paths.noneMatch { it.fileName.toString().startsWith(".vault-") } })
            println("ItemVaultStorageCheck passed: failed commit rollback, byte eviction, shrinking, cannot-fit, recovery, symlink/IO preflight")
        } finally {
            Files.walk(directory).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
        }
    }
}
