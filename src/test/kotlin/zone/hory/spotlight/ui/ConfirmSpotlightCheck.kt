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
        InventoryIndexClient().use { fixture ->
            val client = fixture.client
            ContextHeadlessState.install(client)
            val parent = object : Screen(Component.literal("Parent")) {}
            var executions = 0
            fun open(): ConfirmSpotlightScreen {
                val screen = ConfirmSpotlightScreen(parent, "Quit Minecraft?", "Minecraft will close.", "Quit Minecraft") { executions++ }
                client.gui.setScreen(screen)
                check((screen.focused as Button).message.string == "Cancel")
                check(screen.children().filterIsInstance<Button>().all { it is SpotlightButton })
                return screen
            }
            val cancel = open()
            cancel.keyPressed(KeyEvent(InputConstants.KEY_ESCAPE, 0, 0, false))
            check(executions == 0 && client.gui.screen() === parent)
            val accept = open()
            val button = accept.children().filterIsInstance<Button>().single { it.message.string == "Quit Minecraft" }
            button.onPress(KeyEvent(InputConstants.KEY_RETURN, 0, 0, false))
            button.onPress(KeyEvent(InputConstants.KEY_RETURN, 0, 0, false))
            accept.onClose()
            check(executions == 1 && client.gui.screen() === parent)
            for (uri in listOf("file:///tmp/test", "javascript:alert(1)", "https://user:pass@example.com/", "https:///missing-host")) {
                check(runCatching { confirmSpotlightLink(parent, java.net.URI.create(uri)) }.isFailure)
            }
            check(client.gui.screen() === parent)
            confirmSpotlightLink(parent, java.net.URI.create("https://example.com/path"))
            val link = client.gui.screen() as ConfirmSpotlightScreen
            check((link.focused as Button).message.string == "Cancel")
            check(link.narrationMessage.string.contains("https://example.com/path"))
            link.onClose()
            check(client.gui.screen() === parent)
        }
        println("Themed confirmations passed: themed buttons, safe focus, cancel, single execution, link validation")
    }
}
