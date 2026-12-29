package zone.hory.spotlight.platform

import zone.hory.spotlight.core.CoreStorage
import net.minecraft.core.Holder
import net.minecraft.core.registries.Registries
import net.minecraft.resources.ResourceKey
import net.minecraft.resources.ResourceLocation
import net.minecraft.world.item.DyeColor
import net.minecraft.world.level.block.entity.BannerPattern
import net.minecraft.world.level.block.entity.BannerPatternLayers
import java.nio.file.Path
import java.util.UUID

internal data class BannerDraft(
    val base: DyeColor,
    val layers: List<BannerPatternLayers.Layer>,
)

internal data class BannerHistoryEntry(
    val id: UUID,
    val base: DyeColor,
    val layers: List<BannerPatternLayers.Layer>,
    val shield: Boolean,
    val timestamp: Long,
)

internal class BannerStore(private val path: Path) {
    var draft: BannerDraft = BannerDraft(DyeColor.WHITE, emptyList())
        private set
    var history: List<BannerHistoryEntry> = emptyList()
        private set

    init {
        CoreStorage.read(path, "spotlight.banners.1") { input ->
            draft = readDraft(input)
            val count = CoreStorage.count(input, MAX_HISTORY)
            history = (0 until count).map { readEntry(input) }
        }
    }

    fun saveDraft(base: DyeColor, layers: List<BannerPatternLayers.Layer>) {
        validateLayers(layers)
        val next = BannerDraft(base, layers.toList())
        persist(draft = next)
        draft = next
    }

    fun addHistory(base: DyeColor, layers: List<BannerPatternLayers.Layer>, shield: Boolean) {
        validateLayers(layers)
        val next = (history + BannerHistoryEntry(UUID.randomUUID(), base, layers.toList(), shield, System.currentTimeMillis())).takeLast(MAX_HISTORY)
        persist(history = next)
        history = next
    }

    fun clearHistory() {
        persist(history = emptyList())
        history = emptyList()
    }

    private fun persist(draft: BannerDraft = this.draft, history: List<BannerHistoryEntry> = this.history) {
        CoreStorage.write(path, "spotlight.banners.1") { output ->
            writeDraft(output, draft)
            output.writeInt(history.size)
            history.forEach { writeEntry(output, it) }
        }
    }

    companion object {
        const val MAX_HISTORY = 50
        const val MAX_LAYERS = CreativeBanner.MAX_LAYERS

        fun validateLayers(layers: List<BannerPatternLayers.Layer>) {
            require(layers.size <= MAX_LAYERS) { "Editor limit: $MAX_LAYERS layers; remove layers first" }
        }

        private fun writeLayer(output: java.io.DataOutputStream, layer: BannerPatternLayers.Layer) {
            output.writeUTF(layer.pattern().unwrapKey().orElseThrow().location().toString())
            output.writeUTF(layer.color().name)
        }

        private fun readLayer(input: java.io.DataInputStream): BannerPatternLayers.Layer {
            val id = ResourceLocation.parse(input.readUTF().also { CoreStorage.text(it, "Pattern ID", 256) })
            val color = DyeColor.valueOf(input.readUTF().also { CoreStorage.text(it, "Dye color", 32) })
            val registry = net.minecraft.client.Minecraft.getInstance().connection?.registryAccess()?.lookup(Registries.BANNER_PATTERN)?.orElseThrow()
                ?: error("Banner pattern registry unavailable")
            val pattern = registry.get(ResourceKey.create(Registries.BANNER_PATTERN, id)).orElseThrow()
            return BannerPatternLayers.Layer(pattern, color)
        }

        private fun writeDraft(output: java.io.DataOutputStream, draft: BannerDraft) {
            output.writeUTF(draft.base.name)
            output.writeInt(draft.layers.size)
            draft.layers.forEach { writeLayer(output, it) }
        }

        private fun readDraft(input: java.io.DataInputStream): BannerDraft {
            val base = DyeColor.valueOf(input.readUTF().also { CoreStorage.text(it, "Base color", 32) })
            val count = CoreStorage.count(input, MAX_LAYERS)
            val layers = (0 until count).map { readLayer(input) }
            return BannerDraft(base, layers)
        }

        private fun writeEntry(output: java.io.DataOutputStream, entry: BannerHistoryEntry) {
            output.writeUTF(entry.id.toString())
            writeDraft(output, BannerDraft(entry.base, entry.layers))
            output.writeBoolean(entry.shield)
            output.writeLong(entry.timestamp)
        }

        private fun readEntry(input: java.io.DataInputStream): BannerHistoryEntry {
            val id = UUID.fromString(input.readUTF().also { CoreStorage.text(it, "History ID", 36) })
            val draft = readDraft(input)
            val shield = input.readBoolean()
            val timestamp = input.readLong()
            return BannerHistoryEntry(id, draft.base, draft.layers, shield, timestamp)
        }
    }
}
