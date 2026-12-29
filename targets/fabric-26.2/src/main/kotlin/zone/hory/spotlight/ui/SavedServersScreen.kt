package zone.hory.spotlight.ui

import com.mojang.blaze3d.platform.InputConstants
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.screens.ConnectScreen
import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.multiplayer.ServerData
import net.minecraft.client.multiplayer.ServerList
import net.minecraft.client.multiplayer.ServerStatusPinger
import net.minecraft.client.multiplayer.resolver.ServerAddress
import net.minecraft.client.input.KeyEvent
import net.minecraft.network.chat.Component
import net.minecraft.server.network.EventLoopGroupHolder
import java.util.concurrent.Executors

internal class SavedServersScreen(private val parent: Screen) : Screen(Component.literal("Saved servers")) {
    private var servers = emptyList<ServerData>()
    private val pingers = mutableListOf<ServerStatusPinger>()
    private var executor: java.util.concurrent.ExecutorService? = null
    private var generation = 0
    private var selected = 0
    private var offset = 0
    private var count = 1
    private var left = 0
    private var top = 0
    private var panelWidth = 1
    private var panelHeight = 1
    private var rowHeight = 36

    override fun isPauseScreen() = false

    override fun init() {
        if (executor == null) {
            val pool = Executors.newFixedThreadPool(5) { task -> Thread(task, "Spotlight server pinger").apply { isDaemon = true } }
            executor = pool
            val currentGeneration = ++generation
            val list = ServerList(minecraft).apply { load() }
            servers = (0 until list.size()).map { list.get(it).apply { setState(ServerData.State.PINGING) } }
            val nativeTransport = minecraft.options.useNativeTransport()
            servers.forEachIndexed { index, saved ->
                val server = ServerData(saved.name, saved.ip, saved.type()).apply { copyFrom(saved) }
                pool.execute {
                    val pinger = ServerStatusPinger()
                    try {
                        pinger.pingServer(server, { minecraft.execute { if (generation == currentGeneration) ServerList.saveSingleServer(server) } }, {}, EventLoopGroupHolder.remote(nativeTransport))
                    } catch (_: Exception) {
                        server.setState(ServerData.State.UNREACHABLE)
                        server.motd = Component.translatable("multiplayer.status.cannot_connect")
                    }
                    minecraft.execute {
                        if (generation != currentGeneration) {
                            pinger.removeAll()
                        } else {
                            servers = servers.toMutableList().also { it[index] = server }
                            pingers.add(pinger)
                        }
                    }
                }
            }
        }
        panelWidth = minOf(SpotlightTheme.metric("layout.menuWidth", 360, 160), (width - 8).coerceAtLeast(1))
        rowHeight = (height - 36).coerceIn(1, 36)
        count = ((height - 36) / (rowHeight + 2)).coerceIn(1, servers.size.coerceAtLeast(1))
        panelHeight = minOf(height.coerceAtLeast(1), count * (rowHeight + 2) + 36)
        left = ((width - panelWidth) / 2).coerceAtLeast(0)
        top = ((height - panelHeight) / 2).coerceAtLeast(0)
        rebuild()
    }

    private fun rebuild() {
        clearWidgets()
        selected = selected.coerceIn(0, (servers.size - 1).coerceAtLeast(0))
        offset = offset.coerceIn((selected - count + 1).coerceAtLeast(0), selected)
        servers.drop(offset).take(count).forEachIndexed { index, _ ->
            val button = object : Button(left + 4, top + minOf(17, (panelHeight - rowHeight).coerceAtLeast(0)) + index * (rowHeight + 2), (panelWidth - 8).coerceAtLeast(1), rowHeight,
                Component.literal("${servers[offset + index].name}. ${servers[offset + index].ip}"), OnPress { servers.getOrNull(offset + index)?.let { connect(it) } }, CreateNarration { it.get() }) {
                override fun extractContents(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, delta: Float) {
                    val server = servers[offset + index]
                    val highlighted = isHovered || isFocused
                    graphics.fill(x, y, right, bottom, SpotlightTheme.color(if (highlighted) 0xFF293F5B else 0xFF161D29))
                    graphics.outline(x, y, width, height, SpotlightTheme.color(if (highlighted) 0xFF81B8FF else 0xFF415877))
                    val status = when (server.state()) {
                        ServerData.State.INITIAL, ServerData.State.PINGING -> "Pinging..."
                        ServerData.State.UNREACHABLE -> "Offline"
                        ServerData.State.INCOMPATIBLE -> "Incompatible · ${server.version.string}"
                        ServerData.State.SUCCESSFUL -> "${server.ping} ms · ${server.status?.string.orEmpty()}"
                    }
                    val textWidth = (width - 12).coerceAtLeast(0)
                    if (height >= 12) graphics.themeText(font, font.plainSubstrByWidth(server.name, textWidth), x + 6, y + 3, SpotlightTheme.color(0xFFF2F5FC))
                    if (height >= 22) graphics.themeText(font, font.plainSubstrByWidth(server.ip, textWidth), x + 6, y + 13, SpotlightTheme.color(0xFF9DADC3))
                    if (height >= 32) graphics.themeText(font, font.plainSubstrByWidth(status, textWidth), x + 6, y + 23, SpotlightTheme.color(0xFF9DADC3))
                }
            }
            addRenderableWidget(button)
            if (offset + index == selected) setInitialFocus(button)
        }
    }

    private fun connect(server: ServerData) {
        ConnectScreen.startConnecting(this, minecraft, ServerAddress.parseString(server.ip), server, false, null)
    }

    override fun tick() { pingers.forEach { it.tick() } }

    override fun removed() {
        generation++
        executor?.shutdownNow()
        executor = null
        pingers.forEach { it.removeAll() }
        pingers.clear()
    }

    override fun onClose() { minecraft.gui.setScreen(parent) }

    private fun move(direction: Int) {
        if (servers.isEmpty()) return
        selected = (selected + direction).coerceIn(0, servers.lastIndex)
        rebuild()
        triggerImmediateNarration(true)
    }

    override fun keyPressed(event: KeyEvent): Boolean {
        if (event.isEscape) { onClose(); return true }
        if (event.isUp || event.isDown || event.key() == InputConstants.KEY_TAB) {
            move(if (event.isUp || (event.key() == InputConstants.KEY_TAB && event.hasShiftDown())) -1 else 1)
            return true
        }
        if (event.isConfirmation) { servers.getOrNull(selected)?.let { connect(it) }; return true }
        return super.keyPressed(event)
    }

    override fun mouseScrolled(mouseX: Double, mouseY: Double, horizontal: Double, vertical: Double): Boolean {
        if (vertical != 0.0) move(if (vertical > 0) -1 else 1)
        return true
    }

    override fun extractBackground(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, delta: Float) {
        graphics.fill(0, 0, width, height, SpotlightTheme.color(0x99060A12))
    }

    override fun extractRenderState(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, delta: Float) {
        menuBegin(graphics)
        graphics.fill(left, top, left + panelWidth, top + panelHeight, SpotlightTheme.color(0xFA101722))
        graphics.outline(left, top, panelWidth, panelHeight, SpotlightTheme.color(0xFF415877))
        graphics.enableScissor(left, top, left + panelWidth, top + panelHeight)
        if (panelHeight >= 36) graphics.themeText(font, "Saved servers", left + 5, top + 5, SpotlightTheme.color(0xFFF2F5FC))
        if (servers.isEmpty() && panelHeight >= 36) graphics.themeText(font, "No saved servers", left + 6, top + 20, SpotlightTheme.color(0xFF9DADC3))
        super.extractRenderState(graphics, mouseX, mouseY, delta)
        if (panelHeight >= 48) graphics.themeText(font, "↑↓ / Tab Navigate · Enter Join · Esc Back", left + 5, top + panelHeight - 12, SpotlightTheme.color(0xFF9DADC3))
        graphics.disableScissor()
        menuEnd(graphics)
    }
}
