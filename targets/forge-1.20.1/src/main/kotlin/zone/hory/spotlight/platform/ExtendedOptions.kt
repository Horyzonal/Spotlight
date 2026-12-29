package zone.hory.spotlight.platform

import net.minecraftforge.common.MinecraftForge
import net.minecraftforge.event.TickEvent
import java.util.function.Consumer
import net.minecraftforge.fml.loading.FMLPaths
import net.minecraft.client.Minecraft
import net.minecraft.client.OptionInstance

import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.Properties
import java.util.concurrent.Executors
import kotlin.math.roundToInt

internal fun parseExtendedFov(text: String): Int = requireNotNull(text.toIntOrNull()) {
    "FOV must be an integer between -2147483648 and 2147483647"
}

internal fun parseExtendedGamma(text: String): Double {
    val decimal = text.toBigDecimalOrNull()
    require(decimal != null && decimal >= BigDecimal.valueOf(Int.MIN_VALUE.toLong()) &&
        decimal <= BigDecimal.valueOf(Int.MAX_VALUE.toLong())) {
        "Gamma must be a finite decimal between -2147483648 and 2147483647"
    }
    return decimal.toDouble()
}

internal class ExtendedOptionsStore(private val path: Path) {
    @Volatile var gamma: Double? = null
        private set
    @Volatile var fov: Int? = null
        private set

    init {
        if (Files.exists(path)) {
            val properties = Properties().apply { Files.newBufferedReader(path).use { load(it) } }
            val loadedGamma = properties.getProperty("gamma")?.let(::parseExtendedGamma)
            val loadedFov = properties.getProperty("fov")?.let(::parseExtendedFov)
            gamma = loadedGamma
            fov = loadedFov
        }
    }

    // Only one option can be previewed. Background resets must use the saved pair, never this overlay.
    @Volatile private var preview: Number? = null
    val effectiveGamma get() = preview as? Double ?: gamma
    val effectiveFov get() = preview as? Int ?: fov

    fun previewGamma(current: Double, direction: Int) {
        check(!SafeMode.active) { "Extended options are disabled in safe mode" }
        require(current.isFinite() && (direction == -1 || direction == 1))
        preview = (current * 100 + direction * 5).roundToInt().coerceIn(0, 100) / 100.0
    }

    fun previewFov(current: Int, direction: Int) {
        check(!SafeMode.active) { "Extended options are disabled in safe mode" }
        require(direction == -1 || direction == 1)
        preview = (current.toLong() + direction * 5).coerceIn(30L, 110L).toInt()
    }

    fun cancelPreview() { preview = null }

    @Synchronized
    fun confirmPreview() {
        try {
            check(!SafeMode.active) { "Extended options are disabled in safe mode" }
            if (preview != null) save(effectiveGamma, effectiveFov)
        } finally {
            cancelPreview()
        }
    }

    @Synchronized
    fun save(gamma: Double?, fov: Int?) {
        gamma?.let { parseExtendedGamma(it.toString()) }
        fov?.let { parseExtendedFov(it.toString()) }
        Files.createDirectories(path.parent)
        val temporary = Files.createTempFile(path.parent, "spotlight-options-", ".tmp")
        try {
            val properties = Properties().apply {
                gamma?.let { setProperty("gamma", it.toString()) }
                fov?.let { setProperty("fov", it.toString()) }
            }
            Files.newBufferedWriter(temporary).use { properties.store(it, "Spotlight extended options") }
            Files.move(temporary, path, ATOMIC_MOVE, REPLACE_EXISTING)
            this.gamma = gamma
            this.fov = fov
        } finally {
            Files.deleteIfExists(temporary)
        }
    }
}

object ExtendedOptions {
    @Volatile internal var store: ExtendedOptionsStore? = null
        private set
    @Volatile private var loadFailure: Exception? = null
    @Volatile private var initialized = false
    private val vanillaRead = ThreadLocal.withInitial { false }
    private val writer = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "spotlight-extended-options").apply { isDaemon = true }
    }

    @JvmStatic
    fun vanillaValue(option: OptionInstance<*>): Any? {
        val previous = vanillaRead.get()
        vanillaRead.set(true)
        return try { option.get() } finally { vanillaRead.set(previous) }
    }

    fun initialize() {
        if (initialized) return
        initialized = true
        try {
            store = ExtendedOptionsStore(FMLPaths.CONFIGDIR.get().resolve("spotlight-extended-options.properties"))
        } catch (failure: Exception) {
            loadFailure = failure
            LoggerFactory.getLogger("spotlight").error("Cannot load extended options; original preserved", failure)
            val listener = object : Consumer<TickEvent.ClientTickEvent> {
                override fun accept(event: TickEvent.ClientTickEvent) {
                    if (event.phase != TickEvent.Phase.END || Minecraft.getInstance()?.toasts == null) return
                    MinecraftForge.EVENT_BUS.unregister(this)
                    notifySpotlight("Cannot load extended options: ${failure.message}. Original preserved; overrides disabled.")
                }
            }
            MinecraftForge.EVENT_BUS.addListener(listener)
        }
    }

    private fun settings(): ExtendedOptionsStore {
        initialize()
        return store ?: error("Cannot load extended options: ${loadFailure?.message}. Original preserved.")
    }

    fun setGamma(text: String) {
        check(!SafeMode.active) { "Extended options are disabled in safe mode" }
        val value = parseExtendedGamma(text)
        val settings = settings()
        try { synchronized(settings) { settings.save(value, settings.fov) } } catch (failure: Exception) {
            error("Cannot save gamma: ${failure.message}. Previous value preserved.")
        }
    }

    fun setFov(text: String) {
        check(!SafeMode.active) { "Extended options are disabled in safe mode" }
        val value = parseExtendedFov(text)
        val settings = settings()
        try { synchronized(settings) { settings.save(settings.gamma, value) } } catch (failure: Exception) {
            error("Cannot save FOV: ${failure.message}. Previous value preserved.")
        }
    }


    @Volatile private var vanillaReadsApplied = false

    @JvmStatic
    fun markVanillaReadsApplied() {
        vanillaReadsApplied = true
    }

    private var readbackWarned = false
    private fun warnIfReadbackInactive() {
        if (!readbackWarned && !vanillaReadsApplied) {
            readbackWarned = true
            LoggerFactory.getLogger("spotlight").warn(
                "VanillaOptionReadsMixin did not apply (Options$3 target shifted); extended gamma/FOV may be written into options.txt")
        }
    }

    @JvmStatic
    fun gammaActive(): Boolean = !SafeMode.active && store?.effectiveGamma != null

    @JvmStatic
    fun value(option: OptionInstance<*>): Any? {
        if (SafeMode.active || vanillaRead.get()) return null
        val settings = store ?: return null
        val gamma = settings.effectiveGamma
        val fov = settings.effectiveFov
        if (gamma == null && fov == null) return null
        val options = Minecraft.getInstance()?.options ?: return null
        return when {
            option === options.gamma() -> gamma
            option === options.fov() -> fov
            else -> null
        }
    }

    @JvmStatic
    fun clear(option: OptionInstance<*>) {
        if (SafeMode.active) return
        val settings = store ?: return
        val options = Minecraft.getInstance()?.options ?: return
        val isGamma = option === options.gamma()
        val isFov = option === options.fov()
        if (!isGamma && !isFov) return
        if (settings.gamma == null && settings.fov == null) return
        writer.execute {
            synchronized(settings) {
                val gamma = isGamma && settings.gamma != null
                val fov = isFov && settings.fov != null
                if (!gamma && !fov) return@synchronized
                try {
                    settings.save(if (gamma) null else settings.gamma, if (fov) null else settings.fov)
                } catch (failure: Exception) {
                    notifySpotlight("Cannot reset extended option: ${failure.message}. Previous override preserved.")
                }
            }
        }
    }
}
