package dev.spotlight.platform

import java.nio.file.Files

object ClipboardHistoryCheck {
    @JvmStatic fun main(args: Array<String>) {
        val directory = Files.createTempDirectory("spotlight-clipboard-check")
        try {
            val path = directory.resolve("history.properties")
            var enabled = false
            val history = ClipboardHistory(path) { enabled }
            history.addSpotlightCopy("external data must not enter")
            check(history.list().isEmpty() && !Files.exists(path))
            enabled = true
            history.addSpotlightCopy("minecraft:stone")
            check(history.list().single().value == "minecraft:stone")
            val loaded = ClipboardHistory(path) { true }
            check(loaded.list().single().value == "minecraft:stone")
            loaded.addSpotlightCopy("minecraft:stone")
            check(loaded.list().size == 1)
            repeat(60) { loaded.addSpotlightCopy("value-$it") }
            check(loaded.list().size == 50 && loaded.list().first().value == "value-59")
            loaded.clear()
            check(loaded.list().isEmpty() && !Files.exists(path))
            println("Clipboard history checks passed")
        } finally { directory.toFile().deleteRecursively() }
    }
}
