package zone.hory.spotlight.platform

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.mojang.blaze3d.platform.NativeImage
import zone.hory.spotlight.core.BlockPaletteColor
import zone.hory.spotlight.core.BlockPaletteMath
import net.minecraft.client.Minecraft
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.data.BlockFamilies
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.packs.resources.ReloadableResourceManager
import net.minecraft.server.packs.resources.ResourceManager
import net.minecraft.server.packs.resources.SimplePreparableReloadListener
import net.minecraft.util.profiling.ProfilerFiller
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** No world access. All colors are representative loaded-pack textures, not rendered block colors. */
object BlockPalette {
    data class Result(val colors: List<BlockPaletteColor>, val family: List<String>, val familySource: String,
        val unavailable: Int, val message: String? = null)

    private val epoch = AtomicLong()
    private var manager: ResourceManager? = null
    private val worker = ThreadPoolExecutor(1, 1, 10, TimeUnit.SECONDS, ArrayBlockingQueue(1),
        { task -> Thread(task, "spotlight-block-palette").apply { isDaemon = true } })
    private var cachedEpoch = -1L // Worker-owned; never retains images or resource handles.
    private val colors = mutableMapOf<String, Int?>()
    private val textures = mutableMapOf<String, Int?>()

    internal fun isFullBlock(id: String): Boolean {
        val key = validId(id) ?: return false
        if (!BuiltInRegistries.BLOCK.containsKey(key)) return false
        val block = BuiltInRegistries.BLOCK.get(key) ?: return false
        return block.defaultBlockState().isCollisionShapeFullBlock(
            net.minecraft.world.level.EmptyBlockGetter.INSTANCE, net.minecraft.core.BlockPos.ZERO)
    }

    fun validId(text: String): ResourceLocation? = text.takeIf { it.length in 1..256 && !it.contains("..") && !it.startsWith('/') }
        ?.let(ResourceLocation::tryParse)?.takeIf { !it.path.contains("//") }

    private var snapshotEpoch = -1L
    private var blockIds: List<ResourceLocation>? = null
    internal var operatorColors: Map<String, String>? = null
        private set
    private enum class ColorRequest { IDLE, QUEUED, BUSY, LOADING }
    private var requestState = ColorRequest.IDLE

    internal fun invalidateRegistry() { epoch.incrementAndGet() }

    /** Call on client thread. Listener invalidates even when the manager object is reused. */
    fun generation(): Long {
        val client: Minecraft? = Minecraft.getInstance()
        val next = client?.resourceManager
        if (manager !== next) {
            manager = next
            epoch.incrementAndGet()
            if (next is ReloadableResourceManager) next.registerReloadListener(object : SimplePreparableReloadListener<Unit>() {
                override fun prepare(resources: ResourceManager, profiler: ProfilerFiller) { epoch.incrementAndGet() }
                override fun apply(value: Unit, resources: ResourceManager, profiler: ProfilerFiller) { epoch.incrementAndGet() }
            })
        }
        val current = epoch.get()
        if (snapshotEpoch != current) {
            snapshotEpoch = current
            blockIds = null
            operatorColors = null
            requestState = ColorRequest.IDLE
        }
        return current
    }

    // Representative texture's alpha-weighted sRGB mean, nearest fixed dye RGB by squared
    // OKLab distance. First anchor wins ties; unsupported textures have no color token.
    private val anchors = linkedMapOf(
        "white" to 0xF9FFFE, "orange" to 0xF9801D, "magenta" to 0xC74EBD, "light_blue" to 0x3AB3DA,
        "yellow" to 0xFED83D, "lime" to 0x80C71F, "pink" to 0xF38BAA, "gray" to 0x474F52,
        "light_gray" to 0x9D9D97, "cyan" to 0x169C9C, "purple" to 0x8932B8, "blue" to 0x3C44AA,
        "brown" to 0x835432, "green" to 0x5E7C16, "red" to 0xB02E26, "black" to 0x1D1D21,
    )
    internal fun colorName(rgb: Int): String = anchors.minBy { BlockPaletteMath.distance(rgb, it.value) }.key

    internal fun requestOperatorColors() {
        generation()
        if (manager != null && operatorColors == null && requestState == ColorRequest.IDLE) requestState = ColorRequest.QUEUED
    }

    internal fun operatorColorStatus(): String? {
        generation()
        return when {
            manager == null -> "Block colors unavailable: no resource manager"
            requestState == ColorRequest.BUSY -> "Block palette busy; retrying…"
            requestState != ColorRequest.IDLE -> "Loading block texture colors…"
            operatorColors == null -> "Block colors not loaded; use !color: to request them"
            operatorColors.isNullOrEmpty() -> "Block colors unavailable; check resource packs and reload"
            else -> null
        }
    }

    internal fun tick() {
        if (requestState != ColorRequest.QUEUED && requestState != ColorRequest.BUSY) return
        val generation = generation()
        if (requestState == ColorRequest.IDLE) return // Reload while waiting for a slot.
        val accepted = submit(generation, { rows, _ -> rows.associate { it.id to colorName(it.rgb) } }) { names ->
            operatorColors = names.orEmpty()
            requestState = ColorRequest.IDLE
        }
        requestState = if (accepted) ColorRequest.LOADING else ColorRequest.BUSY
    }

    /** Callback on client thread; stale reload results are dropped. False means bounded queue busy. */
    fun request(blockId: String, callback: (Result) -> Unit): Boolean {
        val generation = generation()
        val id = validId(blockId)
        if (id == null || !BuiltInRegistries.BLOCK.containsKey(id)) {
            callback(Result(emptyList(), emptyList(), "None", 0, "Invalid or unknown block ID"))
            return true
        }
        val family = family(id.toString())
        return submit(generation, { rows, count ->
            Result(rows, family.first, family.second, count - rows.size,
                "Representative model texture; variants, tint, animation, shaders and special renderers not reproduced. Registry scan capped at 8192 blocks.")
        }) { callback(it ?: Result(emptyList(), family.first, family.second, 0, "Block texture analysis failed")) }
    }

    private fun <T : Any> submit(generation: Long, finish: (List<BlockPaletteColor>, Int) -> T, callback: (T?) -> Unit): Boolean {
        val client = Minecraft.getInstance()
        val resources = client.resourceManager
        val snapshot = blockIds ?: BuiltInRegistries.BLOCK.keySet().toList().also { blockIds = it }
        return try {
            CompletableFuture.supplyAsync<T?>({
                if (epoch.get() != generation) return@supplyAsync null
                val ids = snapshot.map { it.toString() }.sorted().take(8192)
                if (cachedEpoch != generation) {
                    colors.clear()
                    textures.clear()
                    cachedEpoch = generation
                }
                val rows = ArrayList<BlockPaletteColor>()
                for (key in ids) {
                    if (epoch.get() != generation) return@supplyAsync null
                    val rgb = if (colors.containsKey(key)) colors[key] else {
                        val resolver = PaletteTextureResolver { path, cap ->
                            resources.getResource(path).orElse(null)?.open()?.use { stream ->
                                stream.readNBytes(cap + 1).takeIf { it.size <= cap }
                            }
                        }
                        val texture = resolver.texture(key)
                        val value = texture?.let {
                            if (textures.containsKey(it)) textures[it] else {
                                val result = resolver.png(it)?.let(::averagePng)
                                if (textures.size < 8192) textures[it] = result
                                result
                            }
                        }
                        colors[key] = value
                        value
                    }
                    if (rgb != null) rows += BlockPaletteColor(key, rgb)
                }
                finish(rows, ids.size)
            }, worker).whenComplete { result, failure ->
                client.execute(Runnable {
                    if (generation == generation()) {
                        if (failure != null) org.slf4j.LoggerFactory.getLogger("spotlight").warn("Block palette worker failed", failure)
                        callback(result)
                    }
                })
            }
            true
        } catch (_: java.util.concurrent.RejectedExecutionException) { false }
    }

    fun family(blockId: String): Pair<List<String>, String> {
        val id = validId(blockId) ?: return emptyList<String>() to "None"
        if (!BuiltInRegistries.BLOCK.containsKey(id)) return emptyList<String>() to "None"
        val block = BuiltInRegistries.BLOCK.get(id)
        val native = BlockFamilies.getAllFamilies().use { stream -> stream.toList() }.flatMap { f ->
            val members = listOf(f.baseBlock) + f.variants.values
            if (block in members) members else emptyList()
        }.map { BuiltInRegistries.BLOCK.getKey(it).toString() }.distinct().sorted()
        if (native.isNotEmpty()) return native to "Native BlockFamilies"
        val fallback = fallbackFamily(id.toString())
            .filter { validId(it)?.let(BuiltInRegistries.BLOCK::containsKey) == true }
        return (fallback.ifEmpty { listOf(id.toString()) }) to "Vanilla-name fallback (not a native family)"
    }

    internal fun fallbackFamily(id: String): List<String> {
        if (!id.startsWith("minecraft:")) return emptyList()
        val path = id.substringAfter(':')
        val woods = listOf("oak", "dark_oak", "pale_oak", "poplar", "spruce", "birch", "jungle", "acacia", "cherry", "mangrove", "crimson", "warped", "bamboo")
        for (wood in woods) {
            val names = listOf("planks", "stairs", "slab", "fence", "fence_gate", "door", "trapdoor", "button", "pressure_plate", "log", "wood", "stem", "hyphae", "leaves", "sapling", "sign", "wall_sign", "hanging_sign", "wall_hanging_sign").map { "${wood}_$it" } +
                listOf("stripped_${wood}_log", "stripped_${wood}_wood", "stripped_${wood}_stem", "stripped_${wood}_hyphae")
            if (path in names) return names.map { "minecraft:$it" }
        }
        return emptyList()
    }

    internal fun averagePng(bytes: ByteArray): Int? {
        if (!validPng(bytes)) return null
        return try {
            NativeImage.read(ByteArrayInputStream(bytes)).use { image ->
                BlockPaletteMath.average(image.width, image.height, { x, y -> val abgr = image.getPixelRGBA(x, y); (abgr and 0xFF00FF00.toInt()) or ((abgr and 255) shl 16) or ((abgr ushr 16) and 255) })
            }
        } catch (_: Exception) { null }
    }

    internal fun validPng(bytes: ByteArray): Boolean {
        if (bytes.size !in 33..4_194_304) return false
        if (!bytes.copyOfRange(0, 8).contentEquals(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10))) return false
        val b = ByteBuffer.wrap(bytes)
        if (b.getInt(8) != 13 || b.getInt(12) != 0x49484452) return false
        val w = b.getInt(16)
        val h = b.getInt(20)
        return w in 1..4096 && h in 1..4096 && w.toLong() * h <= 1_048_576
    }
}

/** Bounded model fallback reads only ResourceManager resources, never filesystem paths. */
internal class PaletteTextureResolver(private val read: (ResourceLocation, Int) -> ByteArray?) {
    private var reads = 0
    private fun bytes(path: ResourceLocation, cap: Int): ByteArray? = if (++reads > 64) null else read(path, cap)
    private fun json(path: ResourceLocation): JsonObject? = try {
        bytes(path, 65_536)?.toString(Charsets.UTF_8)?.let { JsonParser.parseString(it).asJsonObject }
    } catch (_: Exception) { null }

    private fun resource(id: String, prefix: String, suffix: String): ResourceLocation? = BlockPalette.validId(id)?.let {
        ResourceLocation.fromNamespaceAndPath(it.namespace, "$prefix${it.path}$suffix")
    }

    fun texture(blockId: String): String? = try {
        val state = resource(blockId, "blockstates/", ".json")?.let(::json)
        val model = state?.getAsJsonObject("variants")?.entrySet()?.firstOrNull()?.value?.let {
            if (it.isJsonArray) it.asJsonArray.firstOrNull() else it
        }?.asJsonObject?.get("model")?.asString
            ?: state?.getAsJsonArray("multipart")?.firstOrNull()?.asJsonObject?.get("apply")?.let {
                if (it.isJsonArray) it.asJsonArray.firstOrNull() else it
            }?.asJsonObject?.get("model")?.asString
            ?: return null
        resolve(model)
    } catch (_: Exception) { null }

    internal fun resolve(model: String): String? = try {
        val chain = mutableListOf<JsonObject>()
        val seen = mutableSetOf<String>()
        var next: String? = model
        while (next != null) {
            if (chain.size >= 16 || !seen.add(next)) return null
            val obj = resource(next, "models/", ".json")?.let(::json) ?: return null
            chain += obj
            next = obj.get("parent")?.asString
            if (next?.startsWith("builtin/") == true || next?.startsWith("minecraft:builtin/") == true) return null
        }
        val aliases = mutableMapOf<String, String>()
        chain.asReversed().forEach { obj -> obj.getAsJsonObject("textures")?.entrySet()?.take(128)?.forEach { (key, value) ->
            aliases[key] = value.asString
        } }
        // Prefer an actual face over particle; inherit the nearest elements declaration.
        val elements = chain.firstOrNull { it.has("elements") }?.getAsJsonArray("elements")
        var texture = elements?.firstOrNull()?.asJsonObject?.getAsJsonObject("faces")?.entrySet()?.firstOrNull()
            ?.value?.asJsonObject?.get("texture")?.asString ?: aliases["particle"] ?: return null
        val visited = mutableSetOf<String>()
        repeat(32) {
            if (!texture.startsWith('#')) return BlockPalette.validId(texture)?.toString()
            if (!visited.add(texture)) return null
            texture = aliases[texture.substring(1)] ?: return null
        }
        null
    } catch (_: Exception) { null }

    fun png(texture: String): ByteArray? = try {
        resource(texture, "textures/", ".png")?.let { bytes(it, 4_194_304) }
    } catch (_: Exception) { null }
}
