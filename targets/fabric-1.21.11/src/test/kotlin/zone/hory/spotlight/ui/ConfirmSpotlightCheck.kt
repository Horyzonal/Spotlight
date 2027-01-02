package zone.hory.spotlight.ui

import com.mojang.blaze3d.platform.InputConstants
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.input.KeyEvent
import net.minecraft.network.chat.Component
import zone.hory.spotlight.platform.InventoryIndexClient

object ConfirmSpotlightCheck {
    @JvmStatic fun main(args: Array<String>) {
        net.minecraft.SharedConstants.tryDetectVersion()
        net.minecraft.server.Bootstrap.bootStrap()
        InventoryIndexClient(ContextHeadlessState.TestClient::class.java).use { fixture ->
            val client = fixture.client
            ContextHeadlessState.install(client)
            val parent = object : Screen(Component.literal("Parent")) {}
            var executions = 0
            fun open(): ConfirmSpotlightScreen {
                val screen = ConfirmSpotlightScreen(parent, "Quit Minecraft?", "Minecraft will close.", "Quit Minecraft") { executions++ }
                client.setScreen(screen)
                check((screen.focused as Button).message.string == "Cancel")
                val buttons = screen.children().filterIsInstance<Button>()
                check(buttons.size == 2 && buttons.all { it is SpotlightButton })
                return screen
            }
            val cancel = open()
            check(cancel.keyPressed(KeyEvent(InputConstants.KEY_ESCAPE, 0, 0)))
            check(executions == 0 && client.screen === parent)
            val accept = open()
            val button = accept.children().filterIsInstance<Button>().single { it.message.string == "Quit Minecraft" }
            button.onPress(KeyEvent(InputConstants.KEY_RETURN, 0, 0))
            button.onPress(KeyEvent(InputConstants.KEY_RETURN, 0, 0))
            accept.onClose()
            check(executions == 1 && client.screen === parent)
            for (uri in listOf("file:///tmp/test", "javascript:alert(1)", "https://user:pass@example.com/", "https:///missing-host")) {
                check(runCatching { confirmSpotlightLink(parent, java.net.URI.create(uri)) }.exceptionOrNull() is IllegalArgumentException) { uri }
                check(client.screen === parent)
            }
            confirmSpotlightLink(parent, java.net.URI.create("https://example.com/path"))
            val link = client.screen as ConfirmSpotlightScreen
            check((link.focused as Button).message.string == "Cancel")
            check(link.narrationMessage.string.contains("https://example.com/path"))
            check(link.narrationMessage.string.contains("Security warning"))
            val buttons = link.children().filterIsInstance<Button>()
            check(buttons.size == 2 && buttons.all { it is SpotlightButton })
            buttons.single { it.message.string == "Cancel" }.onPress(KeyEvent(InputConstants.KEY_RETURN, 0, 0))
            check(client.screen === parent && executions == 1)
        }
        println("Themed confirmations passed: themed buttons, safe focus, cancel, single execution, link validation")
    }
}
