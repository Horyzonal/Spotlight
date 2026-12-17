package dev.spotlight.core

import java.nio.file.Files

object SpotlightSettingsCheck {
    @JvmStatic
    fun main(args: Array<String>) {
        val directory = Files.createTempDirectory("spotlight-settings-check")
        try {
            val path = directory.resolve("spotlight/settings.properties")
            val settings = SpotlightSettings(path)
            check(!settings.replaceCommandKey && settings.closeOnOpenKey && !Files.exists(path))
            check(settings.recommendations)
            settings.setRecommendations(false)
            check(!SpotlightSettings(path).recommendations)
            settings.setRecommendations(true)
            check(SpotlightSettings(path).recommendations)
            check(!settings.gridMode)
            check(!settings.retainChatHistory)
            check(!settings.retainClipboardHistory)
            settings.setRetainClipboardHistory(true)
            check(SpotlightSettings(path).retainClipboardHistory)
            settings.setRetainClipboardHistory(false)
            check(!SpotlightSettings(path).retainClipboardHistory)
            settings.setRetainChatHistory(true)
            check(SpotlightSettings(path).retainChatHistory)
            settings.setRetainChatHistory(false)
            check(!SpotlightSettings(path).retainChatHistory)
            check(!settings.autoRunArgumentFreeMacros)
            settings.setAutoRunArgumentFreeMacros(true)
            check(SpotlightSettings(path).autoRunArgumentFreeMacros)
            settings.setAutoRunArgumentFreeMacros(false)
            check(!SpotlightSettings(path).autoRunArgumentFreeMacros)
            settings.setGridMode(true)
            check(SpotlightSettings(path).gridMode)
            settings.setGridMode(false)
            check(!SpotlightSettings(path).gridMode)
            settings.setCloseOnOpenKey(false)
            check(!SpotlightSettings(path).closeOnOpenKey)
            settings.setCloseOnOpenKey(true)
            check(SpotlightSettings(path).closeOnOpenKey)
            settings.setReplaceCommandKey(true)
            check(settings.replaceCommandKey && SpotlightSettings(path).replaceCommandKey)
            settings.setReplaceCommandKey(false)
            check(!settings.replaceCommandKey && !SpotlightSettings(path).replaceCommandKey)
            Files.writeString(path, "other=preserved\nreplaceCommandKey=true\n")
            SpotlightSettings(path).setReplaceCommandKey(false)
            check(Files.readString(path).contains("other=preserved"))
            for (bad in listOf("TRUE", "yes", "1", "", "false garbage", "\\uZZZZ")) {
                val text = "replaceCommandKey=$bad\n"
                Files.writeString(path, text)
                check(runCatching { SpotlightSettings(path) }.isFailure)
                check(Files.readString(path) == text)
            }
            Files.writeString(path, "replaceCommandKey=true\n")
            val cached = SpotlightSettings(path)
            Files.delete(path)
            Files.createDirectory(path)
            Files.writeString(path.resolve("blocker"), "keep")
            repeat(10) { check(cached.replaceCommandKey) }
            check(runCatching { cached.setReplaceCommandKey(false) }.isFailure)
            check(cached.replaceCommandKey)
            check(Files.readString(path.resolve("blocker")) == "keep")
            val junk = path.resolve("junk.properties")
            Files.writeString(junk, "replaceCommandKey=true\nanimations=false\njunkKey=forever\n")
            val loaded = SpotlightSettings(junk)
            loaded.setAnimations(true)
            check(Files.readString(junk).contains("junkKey"))
            val big = path.resolve("big.properties")
            Files.writeString(big, "x".repeat(65537))
            check(runCatching { SpotlightSettings(big) }.isFailure)
            Files.list(path.parent).use { files -> check(files.noneMatch { it.fileName.toString().endsWith(".tmp") }) }
            println("Spotlight settings checks passed")
        } finally {
            directory.toFile().deleteRecursively()
        }
    }
}
