package zone.hory.spotlight.platform

object CustomCommandsCheck {
    @JvmStatic fun main(args: Array<String>) {
        // Placeholder expansion.
        check(expandTemplate("/home {args}", "base", null, null, null) == "/home base")
        check(expandTemplate("/tp {player} {x} {y} {z}", "", "Steve", Triple(1.0, 64.0, -3.5), "minecraft:overworld")
            == "/tp Steve 1 64 -3.50")
        check(expandTemplate("/msg {arg1} {arg2}", "Alex hello there", null, null, null) == "/msg Alex hello")
        check(expandTemplate("/give {player} {arg1}", "stone", "Steve", null, null) == "/give Steve stone")
        // Unfilled {argN} collapse to empty; {args} trims.
        check(expandTemplate("/warp {arg1}", "", null, null, null) == "/warp ")
        check(expandTemplate("/say {args}", "  hi  ", null, null, null) == "/say hi")
        check(expandTemplate("/dim {dimension}", "", null, null, "minecraft:the_nether") == "/dim minecraft:the_nether")

        check(needsArgs("/home {args}"))
        check(needsArgs("/tp {arg1}"))
        check(!needsArgs("/spawn"))

        // Bundle parsing: many commands in one file.
        val json = """
            { "name": "Test", "commands": [
                { "name": "home", "aliases": ["h"], "description": "go home", "template": "/home {args}" },
                { "name": "setwarp", "template": "/setwarp {args}", "permission": 2, "menuSafe": true }
            ] }
        """.trimIndent()
        val bundle = parseBundle(json, "test")
        check(bundle.size == 2)
        check(bundle[0].name == "home" && bundle[0].aliases == listOf("h") && bundle[0].permission == 0 && !bundle[0].menuSafe)
        check(bundle[1].permission == 2 && bundle[1].menuSafe && bundle[1].source == "test")

        // Invalid bundles rejected.
        check(runCatching { parseBundle("""{"commands":[{"name":"bad name","template":"/x"}]}""", "t") }.isFailure)
        check(runCatching { parseBundle("""{"commands":[{"name":"x"}]}""", "t") }.isFailure) // missing template
        check(runCatching { parseBundle("""{"name":"no commands"}""", "t") }.isFailure)
        check(runCatching { parseBundle("""{"commands":[{"name":"x","template":"/x"},{"name":"X","template":"/y"}]}""", "t") }.isFailure) // dup case-insensitive
        // Permission clamped to 0..4.
        check(parseBundle("""{"commands":[{"name":"x","template":"/x","permission":9}]}""", "t")[0].permission == 4)

        // The shipped EssentialsX bundle parses and is non-trivial.
        val ess = CustomCommandsCheck::class.java.getResourceAsStream("/assets/spotlight/commands/essentialsx.json")!!
            .bufferedReader().use { it.readText() }
        val essentials = parseBundle(ess, "essentialsx")
        check(essentials.size >= 30)
        check(essentials.any { it.name == "home" })
        check(essentials.any { it.name == "tpa" })
        check(essentials.all { it.template.isNotBlank() })

        println("Custom commands: bundle parsing, placeholder expansion, hot-reload helpers and EssentialsX bundle passed")
    }
}
