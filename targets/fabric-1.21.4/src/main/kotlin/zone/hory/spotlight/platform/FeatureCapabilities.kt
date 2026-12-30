package zone.hory.spotlight.platform

/** Platform features supported by this target, not player permissions. */
internal object FeatureCapabilities {
    enum class Feature { ITEM_COMPONENTS, RESOURCE_PACKS, KEYBINDS, SOUND_PREVIEW }
    private val available = setOf(
        Feature.ITEM_COMPONENTS, Feature.RESOURCE_PACKS, Feature.KEYBINDS, Feature.SOUND_PREVIEW,
    )
    fun supports(feature: Feature): Boolean = feature in available
    fun supportsRegistry(kind: String): Boolean = when (kind) {
        "blocks", "items", "sounds", "effects" -> true
        "components" -> supports(Feature.ITEM_COMPONENTS)
        else -> false
    }
    fun supportsCommand(id: String): Boolean = when (id) {
        "spotlight:components" -> supports(Feature.ITEM_COMPONENTS)
        "spotlight:resources", "spotlight:translations" -> supports(Feature.RESOURCE_PACKS)
        "spotlight:keybinds" -> supports(Feature.KEYBINDS)
        "spotlight:sound_manager" -> supports(Feature.SOUND_PREVIEW)
        else -> true
    }
    fun summary(): String = Feature.values().asList().joinToString("\n") { "$it=${supports(it)}" }
}
