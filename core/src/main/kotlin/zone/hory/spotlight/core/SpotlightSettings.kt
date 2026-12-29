package zone.hory.spotlight.core

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.Properties

class SpotlightSettings(private val path: Path) {
    private val values = Properties()
    var replaceCommandKey: Boolean = false
        private set
    var animations: Boolean = true
        private set
    var closeOnOpenKey: Boolean = true
        private set
    var recommendations: Boolean = true
        private set
    var gridMode: Boolean = false
        private set
    var sidePreview: Boolean = false
        private set
    var autoRunArgumentFreeMacros: Boolean = false
        private set
    var retainChatHistory: Boolean = false
        private set
    var retainClipboardHistory: Boolean = false
        private set

    init {
        if (Files.exists(path)) {
            require(Files.size(path) <= 65536) { "Settings file too large" }
            Files.newInputStream(path).use { values.load(it) }
            replaceCommandKey = values.getProperty("replaceCommandKey")?.let {
                requireNotNull(it.toBooleanStrictOrNull()) { "replaceCommandKey must be true or false" }
            } ?: false
            retainChatHistory = values.getProperty("retainChatHistory")?.let {
                requireNotNull(it.toBooleanStrictOrNull()) { "retainChatHistory must be true or false" }
            } ?: false
            retainClipboardHistory = values.getProperty("retainClipboardHistory")?.let {
                requireNotNull(it.toBooleanStrictOrNull()) { "retainClipboardHistory must be true or false" }
            } ?: false
            autoRunArgumentFreeMacros = values.getProperty("autoRunArgumentFreeMacros")?.let {
                requireNotNull(it.toBooleanStrictOrNull()) { "autoRunArgumentFreeMacros must be true or false" }
            } ?: false
            recommendations = values.getProperty("recommendations")?.let {
                requireNotNull(it.toBooleanStrictOrNull()) { "recommendations must be true or false" }
            } ?: true
            sidePreview = values.getProperty("sidePreview")?.let {
                requireNotNull(it.toBooleanStrictOrNull()) { "sidePreview must be true or false" }
            } ?: false
            gridMode = values.getProperty("gridMode")?.let {
                requireNotNull(it.toBooleanStrictOrNull()) { "gridMode must be true or false" }
            } ?: false
            closeOnOpenKey = values.getProperty("closeOnOpenKey")?.let {
                requireNotNull(it.toBooleanStrictOrNull()) { "closeOnOpenKey must be true or false" }
            } ?: true
            animations = values.getProperty("animations")?.let {
                requireNotNull(it.toBooleanStrictOrNull()) { "animations must be true or false" }
            } ?: true
        }
    }

    fun setReplaceCommandKey(enabled: Boolean) {
        persist("replaceCommandKey", enabled)
        replaceCommandKey = enabled
    }

    fun setRetainChatHistory(enabled: Boolean) {
        persist("retainChatHistory", enabled)
        retainChatHistory = enabled
    }

    fun setRetainClipboardHistory(enabled: Boolean) {
        persist("retainClipboardHistory", enabled)
        retainClipboardHistory = enabled
    }

    fun setAutoRunArgumentFreeMacros(enabled: Boolean) {
        persist("autoRunArgumentFreeMacros", enabled)
        autoRunArgumentFreeMacros = enabled
    }

    fun setRecommendations(enabled: Boolean) {
        persist("recommendations", enabled)
        recommendations = enabled
    }

    fun setSidePreview(enabled: Boolean) {
        persist("sidePreview", enabled)
        sidePreview = enabled
    }

    fun setGridMode(enabled: Boolean) {
        persist("gridMode", enabled)
        gridMode = enabled
    }

    fun setCloseOnOpenKey(enabled: Boolean) {
        persist("closeOnOpenKey", enabled)
        closeOnOpenKey = enabled
    }

    fun setAnimations(enabled: Boolean) {
        persist("animations", enabled)
        animations = enabled
    }

    val paletteSize get() = values.getProperty("paletteSize")?.toIntOrNull()?.takeIf { it in 50..200 } ?: 100
    val animationSpeed get() = values.getProperty("animationSpeed")?.toIntOrNull()?.takeIf { it in 50..200 } ?: 100

    fun setPaletteSize(percent: Int) {
        require(percent in 50..200)
        persist("paletteSize", percent)
    }

    fun setAnimationSpeed(percent: Int) {
        require(percent in 50..200)
        persist("animationSpeed", percent)
    }

    private fun persist(key: String, value: Any) {
        val next = Properties().also { it.putAll(values); it.setProperty(key, value.toString()) }
        val directory = path.toAbsolutePath().parent
        Files.createDirectories(directory)
        val temporary = Files.createTempFile(directory, "settings-", ".tmp")
        try {
            Files.newOutputStream(temporary).use { next.store(it, "Spotlight settings") }
            Files.move(temporary, path.toAbsolutePath(), ATOMIC_MOVE, REPLACE_EXISTING)
            values.putAll(next)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }
}
