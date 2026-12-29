package zone.hory.spotlight.platform

import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.file.Files
import net.minecraft.core.registries.Registries
import net.minecraft.world.item.DyeColor
import net.minecraft.world.level.block.entity.BannerPatternLayers

object BannerStoreCheck {
    @JvmStatic
    fun main(args: Array<String>) {
        net.minecraft.SharedConstants.tryDetectVersion()
        net.minecraft.server.Bootstrap.bootStrap()
        val registries = net.minecraft.data.registries.VanillaRegistries.createWorldLookup()
        val pattern = registries.lookupOrThrow(Registries.BANNER_PATTERN).listElements().findFirst().orElseThrow()
        val layer = BannerPatternLayers.Layer(pattern, DyeColor.BLUE)
        val maximum = List(BannerStore.MAX_LAYERS) { layer }
        val oversized = maximum + layer
        val root = Files.createTempDirectory("spotlight-banner-store-check-")
        fun rejects(action: () -> Unit) { check(runCatching(action).isFailure) }
        try {
            val path = root.resolve("banners.dat")
            val store = BannerStore(path)
            val mutable = maximum.toMutableList()
            store.saveDraft(DyeColor.RED, mutable)
            mutable.clear()
            check(store.draft.layers == maximum)
            store.addHistory(DyeColor.GREEN, maximum, false)
            store.addHistory(DyeColor.BLUE, maximum, true)
            check(store.history.map { it.shield } == listOf(false, true))
            DataInputStream(Files.newInputStream(path)).use { input ->
                check(input.readUTF() == "spotlight.banners.1")
                check(input.readUTF() == DyeColor.RED.name)
                check(input.readInt() == BannerStore.MAX_LAYERS)
                repeat(BannerStore.MAX_LAYERS) {
                    check(input.readUTF() == pattern.unwrapKey().orElseThrow().identifier().toString())
                    check(input.readUTF() == DyeColor.BLUE.name)
                }
                check(input.readInt() == 2)
            }
            val draft = store.draft
            val history = store.history
            val bytes = Files.readAllBytes(path)
            rejects { BannerStore.validateLayers(oversized) }
            rejects { store.saveDraft(DyeColor.BLACK, oversized) }
            for (shield in listOf(false, true)) rejects { store.addHistory(DyeColor.BLACK, oversized, shield) }
            check(store.draft == draft && store.history == history)
            check(Files.readAllBytes(path).contentEquals(bytes))

            // Nonempty directory cannot be atomically replaced by the store file.
            Files.delete(path)
            Files.createDirectory(path)
            val marker = path.resolve("keep")
            Files.writeString(marker, "preserve")
            rejects { store.saveDraft(DyeColor.BLACK, emptyList()) }
            rejects { store.addHistory(DyeColor.BLACK, emptyList(), true) }
            rejects { store.clearHistory() }
            check(store.draft == draft && store.history == history)
            check(Files.readString(marker) == "preserve")
            Files.delete(marker)
            Files.delete(path)
            Files.write(path, bytes)

            repeat(BannerStore.MAX_HISTORY + 1) { store.addHistory(DyeColor.WHITE, emptyList(), false) }
            check(store.history.size == BannerStore.MAX_HISTORY)
            store.clearHistory()
            store.saveDraft(DyeColor.WHITE, emptyList())
            check(BannerStore(path).draft == BannerDraft(DyeColor.WHITE, emptyList()))
            check(BannerStore(path).history.isEmpty())

            // Reader must reject old oversized files without replacing them.
            DataOutputStream(Files.newOutputStream(path)).use { output ->
                output.writeUTF("spotlight.banners.1")
                output.writeUTF(DyeColor.WHITE.name)
                output.writeInt(BannerStore.MAX_LAYERS + 1)
            }
            val damaged = Files.readAllBytes(path)
            repeat(2) { rejects { BannerStore(path) } }
            check(Files.readAllBytes(path).contentEquals(damaged))
            Files.write(path, byteArrayOf(0))
            rejects { BannerStore(path) }
            check(Files.readAllBytes(path).contentEquals(byteArrayOf(0)))
        } finally {
            Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) } }
        }
        println("Banner storage layer cap, rollback, history and damaged-file checks passed")
    }
}
