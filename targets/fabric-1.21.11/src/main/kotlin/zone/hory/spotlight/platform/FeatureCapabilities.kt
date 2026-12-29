package zone.hory.spotlight.platform

/** Platform features, not player permissions. Missing APIs hide only dependent actions. */
internal object FeatureCapabilities {
    enum class Feature { ITEM_COMPONENTS, RESOURCE_PACKS, KEYBINDS, SOUND_PREVIEW }
    private fun present(name: String): Boolean = try {
        Class.forName(name, false, FeatureCapabilities::class.java.classLoader)
        true
    } catch (_: ClassNotFoundException) { false } catch (_: LinkageError) { false }
    private val available by lazy {
        buildSet {
            if (present("net.minecraft.core.component.DataComponents")) add(Feature.ITEM_COMPONENTS)
            if (present("net.minecraft.server.packs.resources.ResourceManager")) add(Feature.RESOURCE_PACKS)
            if (present("net.minecraft.client.KeyMapping")) add(Feature.KEYBINDS)
            if (present("net.minecraft.client.sounds.SoundManager")) add(Feature.SOUND_PREVIEW)
        }
    }
    fun supports(feature: Feature): Boolean = feature in available
    fun supportsCommand(id: String): Boolean = when (id) {
        "spotlight:components" -> supports(Feature.ITEM_COMPONENTS)
        "spotlight:resources", "spotlight:translations" -> supports(Feature.RESOURCE_PACKS)
        "spotlight:keybinds" -> supports(Feature.KEYBINDS)
        "spotlight:sound_manager" -> supports(Feature.SOUND_PREVIEW)
        else -> true
    }
    fun summary(): String = Feature.values().asList().joinToString("\n") { "$it=${supports(it)}" }
}
