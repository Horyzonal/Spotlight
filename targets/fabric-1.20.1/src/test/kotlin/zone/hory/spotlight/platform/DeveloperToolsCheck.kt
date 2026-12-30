package zone.hory.spotlight.platform

/** Run main directly; needs Kotlin stdlib only, no game bootstrap or test framework. */
object DeveloperToolsCheck {
    @JvmStatic fun main(args: Array<String>) {
        check(!FeatureCapabilities.supports(FeatureCapabilities.Feature.ITEM_COMPONENTS))
        check(!FeatureCapabilities.supportsCommand("spotlight:components"))
        listOf("resources", "translations", "keybinds", "sound_manager").forEach {
            check(FeatureCapabilities.supportsCommand("spotlight:$it")) { "Supported command hidden: $it" }
        }
        listOf("blocks", "items", "sounds", "effects").forEach {
            check(FeatureCapabilities.supportsRegistry(it))
        }
        check(!FeatureCapabilities.supportsRegistry("components"))
        listOf("", "unknown", "Items", " components ").forEach {
            check(!FeatureCapabilities.supportsRegistry(it)) { "Accepted unknown registry: $it" }
        }

        check(developerMatches("", "anything"))
        check(developerMatches("  STONE polished ", "minecraft:stone", "Polished block"))
        check(developerMatches("世界", "translation.key", "你好世界"))
        check(!developerMatches("stone missing", "minecraft:stone", "Polished block"))
        check(developerMatches("jump space", "key.jump", "Space"))

        check(developerListTarget(-1, 0, 1) == -1)
        check(developerListTarget(-1, 500, 1) == 0)
        check(developerListTarget(-1, 500, -1) == 499)
        check(developerListTarget(0, 500, -1) == 0)
        check(developerListTarget(499, 500, 1) == 499)
        check(developerListTarget(7, 500, 12) == 19)
        check(developerListTarget(19, 500, -12) == 7)
        check(developerListTarget(7, 500, Int.MAX_VALUE) == 499)
        check(developerListTarget(7, 500, Int.MIN_VALUE) == 0)
        check(developerListTarget(12, 3, 1) == 0)
        check(developerListTarget(-1, 1, -10) == 0)

        val conflicts = developerConflicts(listOf("key.keyboard.a", null, "key.keyboard.a", "key.mouse.left", null, "", "key.keyboard.a"))
        check(conflicts == mapOf(0 to listOf(2, 6), 2 to listOf(0, 6), 6 to listOf(0, 2)))
        check(developerConflicts(listOf(null, null, "", " ", "key.keyboard.b")).isEmpty())
        check(developerConflicts(listOf("key.keyboard.1", "key.mouse.1")).isEmpty())

        val changes = developerComponentChanges(mapOf("same" to 1, "changed" to "old", "removed" to 2), mapOf("same" to 1, "changed" to "new", "added" to 3))
        check(changes == mapOf("added" to "Added", "changed" to "Modified", "removed" to "Removed", "same" to "Unchanged"))
        check(developerComponentChanges(emptyMap(), emptyMap()).isEmpty())
        check(developerComponentChanges(mapOf("nullable" to null), emptyMap())["nullable"] == "Removed")

        check(developerResourceId("textures/block/stone.png") == "minecraft:textures/block/stone.png")
        check(developerResourceId(" mod-id:lang/zh_cn.json ") == "mod-id:lang/zh_cn.json")
        check(developerResourceId("n:" + "a".repeat(254)).length == 256)
        listOf("", " ", "A:texture.png", "n:", ":path", "n:a:b", "n:/absolute", "n:a//b", "n:../b", "n:a/./b", "n:a/..", "n:a\\b", "n:a\nb", "https://example.com/x", "n:" + "a".repeat(255)).forEach { invalid ->
            check(runCatching { developerResourceId(invalid) }.isFailure) { "Accepted invalid resource ID: $invalid" }
        }

        val providers = developerProviderLines("minecraft:textures/block/stone.png", listOf("vanilla", "user pack"), "user pack")
        check("1. vanilla\n2. user pack\nSelected resource: user pack" in providers)
        check("No resource found" in developerProviderLines("minecraft:missing", emptyList(), null))
        check("merge by key" in developerProviderLines("minecraft:lang/en_us.json", listOf("vanilla"), "vanilla"))
        println("DeveloperToolsCheck passed")
    }
}
