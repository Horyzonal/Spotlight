package zone.hory.spotlight.ui

import com.mojang.blaze3d.platform.InputConstants
import com.mojang.brigadier.StringReader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import net.minecraft.SharedConstants
import net.minecraft.client.KeyMapping
import net.minecraft.commands.arguments.selector.EntitySelectorParser
import net.minecraft.server.Bootstrap
import net.minecraft.world.item.Items

// Compiled with extracted production methods by palette-audit-check.py, not a Gradle test.
object PaletteAuditCheck {
    @JvmStatic
    fun main(args: Array<String>) {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
        inputLifecycle()
        quantityCaps()
        selectorLifecycle()
        customReload()
        println("Palette audit: extracted logic and native 1.21.4 assertions passed")
    }

    private fun inputLifecycle() {
        SpotlightClient.openKeyMapping = null
        check(!SpotlightClient.isOpenKeyDown())
        for ((type, code) in listOf(InputConstants.Type.KEYSYM to 96, InputConstants.Type.MOUSE to 4)) {
            val mapping = KeyMapping("audit.$type", type, code, "audit")
            SpotlightClient.openKeyMapping = mapping
            mapping.setDown(true)
            check(SpotlightClient.isOpenKeyDown())
            KeyMapping.click(type.getOrCreate(code))
            mapping.setDown(false)
            check(!SpotlightClient.isOpenKeyDown() && mapping.consumeClick())
            check(!mapping.consumeClick())
            // Tick-delivered click after release: no opener character is pending.
            val queued = PaletteHarness(openedByKey = true)
            check(queued.openingKeyReleased && !queued.openingCharacterPending)
            check("stone".none { queued.character() })
            check(!queued.closeOnOpenKeyArmed)

            mapping.setDown(true)
            val held = PaletteHarness(openedByKey = true)
            check(!held.openingKeyReleased && !held.openingCharacterPending)
            check(!held.character())
            val synchronous = PaletteHarness(openedByKey = true, suppressOpeningCharacter = true)
            check(!synchronous.openingKeyReleased && synchronous.openingCharacterPending)
            check(synchronous.character())
            check(synchronous.press(openKey = true) && synchronous.character())
            check(synchronous.minecraft.screen === synchronous)
            synchronous.release(openKey = false)
            check(synchronous.openingCharacterPending && !synchronous.openingKeyReleased)
            check(!synchronous.press(openKey = false))
            check(!synchronous.openingCharacterPending && !synchronous.character())

            val released = PaletteHarness(openedByKey = true, suppressOpeningCharacter = true)
            mapping.setDown(false)
            released.release(openKey = true)
            check(released.openingKeyReleased && !released.openingCharacterPending)
            check(!released.character())
            val close = PaletteHarness(openedByKey = true)
            check(close.press(openKey = true) && close.minecraft.screen == null)
            val programmatic = PaletteHarness()
            check(!programmatic.character())
            Spotlight.closeOnOpenKey = false
            val disabled = PaletteHarness(openedByKey = true, suppressOpeningCharacter = true)
            check(!disabled.character() && !disabled.press(openKey = true))
            Spotlight.closeOnOpenKey = true
        }
    }

    private fun quantityCaps() {
        val palette = PaletteHarness()
        for ((id, expected) in listOf("minecraft:diamond_sword" to 100, "minecraft:ender_pearl" to 1600, "minecraft:stone" to 6400)) {
            for (give in listOf(null, "@s")) {
                palette.flow.state.give = give
                palette.flow.state.commandId = if (give == null) "spotlight:command_give" else "other"
                palette.flow.state.itemId = id
                check(palette.quantityLimit() == expected)
                for (n in listOf(1, expected)) check(parseQuantity(n.toString(), palette.quantityLimit()) == n)
                check(parseQuantity((expected + 1).toString(), palette.quantityLimit()) == null)
            }
        }
        palette.flow.state.commandId = "spotlight:command_give"
        palette.flow.state.itemId = "missing"
        check(palette.quantityLimit() == 0 && parseQuantity("1", palette.quantityLimit()) == null)
        palette.flow.state.itemId = null
        check(palette.quantityLimit() == 0)
        palette.flow.state.give = null
        palette.flow.state.commandId = "other"
        check(palette.quantityLimit() == 2304)
        for (bad in listOf("", "0", "-1", "1.5", "2147483648", " 1", "１")) check(parseQuantity(bad) == null)
        check(Items.DIAMOND_SWORD.defaultInstance.maxStackSize == 1)
    }

    private fun selectorLifecycle() {
        for (text in listOf("/give @s minecraft:stone 2", "/tp @s @p")) {
            val palette = PaletteHarness()
            palette.setQuery(text, text.indexOf('@') + 1)
            val capturedText = palette.input.value
            val capturedCursor = palette.input.cursorPosition
            // CommandMenuScreen restores parent first; EditBox.setValue moves cursor to end.
            palette.minecraft.setScreen(palette)
            check(palette.input.cursorPosition == text.length)
            check(palette.openSelector(capturedText, capturedCursor))
            val editor = palette.minecraft.screen as SelectorScreen
            check(editor.original == "@s")
            palette.minecraft.setScreen(palette)
            editor.accept("@e[tag=test]")
            val expected = text.replaceFirst("@s", "@e[tag=test]")
            check(palette.input.value == expected && palette.flow.state.query == expected)
            check(palette.input.cursorPosition == text.indexOf('@') + "@e[tag=test]".length)
            check(palette.input.highlight == palette.input.cursorPosition && !palette.changingInput)
            check(palette.queryChanges == 2 && palette.focusedInput)
            check(!palette.openSelector(capturedText, capturedCursor))
        }
        for (invalidate in 0..4) {
            val palette = PaletteHarness()
            val text = "/tp @s @p"
            palette.setQuery(text, 5)
            check(palette.openSelector())
            val editor = palette.minecraft.screen as SelectorScreen
            palette.minecraft.setScreen(palette)
            when (invalidate) {
                0 -> palette.minecraft.connection = FixtureConnection()
                1 -> palette.minecraft.connection!!.commands = Any()
                2 -> palette.removalGeneration++
                3 -> palette.flow.state.stage = PaletteStage.QUANTITY
                4 -> palette.minecraft.setScreen(null)
            }
            editor.accept("@e")
            check(palette.input.value == text && palette.flow.state.query == text)
        }
        val reader = StringReader("@e[tag=]")
        EntitySelectorParser(reader, true).parse()
        check(!reader.canRead())
        check(SelectorModel.parse("@e[tag=]").text() == "@e[tag=]")
        check(SelectorModel.parse("@n").text() == "@n")
        check(selectorSpan("/tp @n", 6) == 4..5)
    }

    private fun customReload() {
        val file = Path.of("fixtures/commands/test.json")
        Files.createDirectories(file.parent)
        var timestamp = 1_700_000_000_000L
        fun write(template: String, description: String = "before") {
            Files.writeString(file, """{"commands":[{"name":"hello","description":"$description","template":"$template"}]}""")
            Files.setLastModifiedTime(file, FileTime.fromMillis(timestamp))
            timestamp += 2000
        }
        fun poll() = repeat(20) { CustomCommands.tick() }
        fun reject(command: SpotlightCommand) {
            recorded = ""
            val failure = runCatching { command.execute(Context()) }.exceptionOrNull()
            check(failure is IllegalStateException && failure.message == "Custom command changed; select it again")
            check(recorded.isEmpty() && Spotlight.requestedQuery == null)
        }
        write("OLD")
        val palette = PaletteHarness()
        palette.commands = listOf(SpotlightCommand("builtin", "Built-in", "", { null }, CommandAccess(true, 0)) {}) + CustomCommands.commands()
        palette.customCommandGeneration = CustomCommands.generation
        val old = palette.command("custom:test:hello")!!
        val rows = listOf(Entry(old.id, old.description), Entry("builtin", "keep"))
        old.execute(Context())
        check(recorded == "OLD")
        val initial = CustomCommands.generation
        poll()
        check(CustomCommands.generation == initial)
        palette.refreshCustomCommands()
        check(palette.refreshes == 0)

        write("UPDATED-LONGER", "after")
        repeat(19) { CustomCommands.tick() }
        check(CustomCommands.generation == initial)
        CustomCommands.tick()
        check(CustomCommands.generation == initial + 1)
        reject(old)
        palette.refreshCustomCommands()
        check(palette.refreshes == 1 && palette.customCommandGeneration == CustomCommands.generation)
        check(palette.commands.count { it.id == "builtin" } == 1)
        val updated = palette.command(old.id)!!
        updated.execute(Context())
        check(recorded == "UPDATED-LONGER")
        val narrowed = palette.narrowed(rows)
        check(narrowed.map { it.id } == rows.map { it.id })
        check(narrowed.first().detail == "after")
        check(palette.narrowed(rows, activeFilters = true).isEmpty())
        palette.refreshCustomCommands()
        check(palette.refreshes == 1)
        SafeMode.active = true
        palette.customCommandGeneration = -1L
        palette.refreshCustomCommands()
        check(palette.commands.map { it.id } == listOf("builtin"))
        check(palette.narrowed(rows).map { it.id } == listOf("builtin"))
        SafeMode.active = false
        palette.customCommandGeneration = -1L
        palette.refreshCustomCommands()
        check(palette.command(old.id) != null)

        CustomCommands.setEnabled("test", false)
        reject(updated)
        palette.refreshCustomCommands()
        check(palette.narrowed(rows).map { it.id } == listOf("builtin"))
        CustomCommands.setEnabled("test", true)
        palette.refreshCustomCommands()
        val enabled = palette.command(old.id)!!
        enabled.execute(Context())
        check(recorded == "UPDATED-LONGER")
        Files.delete(file)
        poll()
        reject(enabled)
        palette.refreshCustomCommands()
        check(palette.command(old.id) == null && palette.narrowed(rows).map { it.id } == listOf("builtin"))

        write("{args}")
        poll()
        palette.refreshCustomCommands()
        val prefill = palette.command(old.id)!!
        Files.delete(file)
        poll()
        reject(prefill) // Stale argument-prefill closures must fail before opening a screen.
        check(CustomCommands.byName("hello") == null)
    }
}
