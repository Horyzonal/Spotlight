package zone.hory.spotlight.ui

import com.mojang.blaze3d.platform.InputConstants

import com.mojang.authlib.GameProfile
import zone.hory.spotlight.core.Entry
import zone.hory.spotlight.core.Fuzzy
import zone.hory.spotlight.core.requirePlayerName
import zone.hory.spotlight.platform.ChatHistory
import zone.hory.spotlight.platform.ChatMessage
import zone.hory.spotlight.platform.ChatMode
import zone.hory.spotlight.platform.EncryptedChat
import zone.hory.spotlight.platform.chatTimestampNeeded
import zone.hory.spotlight.platform.formatChatTime
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.EditBox
import net.minecraft.client.gui.components.PlayerFaceRenderer
import net.minecraft.client.gui.components.Tooltip
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component
import net.minecraft.util.FormattedCharSequence
import java.util.UUID
import kotlin.math.sign

internal class ChatDrafts(initial: UUID?) {
    var selected: UUID? = initial
        private set
    private val drafts = mutableMapOf<UUID?, String>()
    private var connection: Any? = null
    private var connectionSet = false

    val value: String get() = drafts[selected].orEmpty()
    fun edit(value: String) { drafts[selected] = value }
    fun select(id: UUID?) { selected = id }
    fun updateConnection(current: Any?): Boolean {
        if (connectionSet && connection === current) return false
        val changed = connectionSet
        connectionSet = true
        connection = current
        if (changed) drafts.clear()
        return changed
    }
}

class ChatScreen(private val parent: Screen?) : Screen(catalogText("Chat")) {
    private data class Row(
        val message: ChatMessage,
        val lines: List<FormattedCharSequence>,
        val height: Int,
        val timestamp: String? = null,
    )

    private val drafts = ChatDrafts(ChatHistory.lastChat())
    private val selected get() = drafts.selected
    private var updatingInput = false
    private var status = ""
    private var left = 0
    private var top = 0
    private var panelWidth = 0
    private var panelHeight = 0
    private var sidebarWidth = 0
    private var contentLeft = 0
    private var contentWidth = 0
    private var messagesTop = 0
    private var messagesBottom = 0
    private var tabOffset = 0
    private var scroll = 0
    private var followLatest = true
    private var layoutWidth = -1
    private var rows = emptyList<Row>()
    private var revision = -1
    private var supportTicks = 0
    private val tabButtons = mutableListOf<Button>()
    private val emojiCells = mutableListOf<Button>()
    private val avatars = mutableMapOf<UUID, java.util.function.Supplier<net.minecraft.client.resources.PlayerSkin>>()
    private var emojiOpen = false
    private var emojiQuery = ""
    private var emojiSelected = 0
    private var emojiOffset = 0
    private var emojiColumns = 1
    private var emojiRows = 1
    private var emojiCellWidth = 1
    private lateinit var emojiSearch: EditBox
    private var emojiResultsCache = emptyList<Entry>()
    private var emojiResultsQuery: String? = null

    private lateinit var input: EditBox
    private lateinit var encryptButton: Button
    private var chatFont = ChatFont.NORMAL

    override fun isPauseScreen() = false
    override fun onClose() { minecraft!!.setScreen(parent) }

    override fun init() {
        emojiOpen = false
        drafts.updateConnection(minecraft!!.connection)
        selected?.let { id -> ChatHistory.conversation(id)?.let { drafts.select(ChatHistory.open(it.name)) } }
        panelWidth = minOf(640, (width - 16).coerceAtLeast(1))
        panelHeight = minOf(400, (height - 16).coerceAtLeast(1))
        left = (width - panelWidth) / 2
        top = (height - panelHeight) / 2
        sidebarWidth = minOf(144, panelWidth / 3)
        contentLeft = left + sidebarWidth
        contentWidth = (panelWidth - sidebarWidth).coerceAtLeast(1)
        messagesTop = top + 72
        messagesBottom = top + panelHeight - 48

        addRenderableWidget(catalogButton("Public", left + 10, top + 12, sidebarWidth - 20, 32) { select(null) })
        addRenderableWidget(catalogButton("+ Create chat", left + 10, top + 52, sidebarWidth - 20) { createChat() })
        addRenderableWidget(catalogButton("×", left + panelWidth - 34, top + 12, 24) { onClose() })
        val encryptWidth = minOf(118, (contentWidth - 52).coerceAtLeast(1))
        val encryptX = maxOf(contentLeft + 12, left + panelWidth - 42 - encryptWidth)
        encryptButton = addRenderableWidget(catalogButton("Encrypted", encryptX, top + 14, encryptWidth) {
            val player = selected ?: return@catalogButton
            ChatHistory.cycleEncryption(player)
            updateEncryptionButton()
        })
        updateEncryptionButton()
        input = addRenderableWidget(SpotlightEditBox(font, contentLeft + 12, top + panelHeight - 34,
            (contentWidth - 106).coerceAtLeast(1), 22, catalogText("Message")))
        input.setMaxLength(256)
        input.value = drafts.value
        drafts.edit(input.value)
        val currentInput = input
        input.setResponder {
            if (currentInput === input && !updatingInput) {
                if (syncConnection()) return@setResponder
                drafts.edit(currentInput.value)
            }
        }
        val fontButton = addRenderableWidget(catalogButton("Font: ${chatFont.label}", contentLeft + 12,
            top + 44, (contentWidth - 24).coerceAtLeast(1), 22) {
            minecraft!!.setScreen(ChatFontScreen(this, chatFont) { chatFont = it })
        })
        fontButton.setTooltip(Tooltip.create(catalogText("Choose a Unicode font for newly typed characters")))
        addRenderableWidget(catalogButton("☺", left + panelWidth - 98, top + panelHeight - 34, 32, 22) {
            openEmojiPopup()
        }).setTooltip(Tooltip.create(catalogText("Search and insert emoji")))
        addRenderableWidget(catalogButton("Send", left + panelWidth - 54, top + panelHeight - 34, 44, 22) { send() })
        updateInputHint()
        revision = ChatHistory.revision
        rebuildTabs()
        setInitialFocus(input)
    }

    override fun charTyped(character: Char, modifiers: Int): Boolean {
        val event = CharacterEvent(character.code, modifiers)
        if (!emojiOpen && input.isFocused && event.isAllowedChatCharacter && chatFont != ChatFont.NORMAL) {
            input.insertText(chatFont.convert(event.codepointAsString()))
            return true
        }
        return super.charTyped(event.codepoint().toChar(), event.modifiers())
    }

    private fun syncConnection(): Boolean {
        if (!drafts.updateConnection(minecraft!!.connection)) return false
        if (::input.isInitialized) restoreInput()
        return true
    }

    private fun restoreInput() {
        updatingInput = true
        try { input.value = drafts.value } finally { updatingInput = false }
        drafts.edit(input.value)
    }

    private fun select(player: UUID?) {
        syncConnection()
        drafts.select(player)
        restoreInput()
        ChatHistory.rememberChat(player)
        status = ""
        followLatest = true
        layoutWidth = -1
        rebuildTabs()
        updateInputHint()
        updateEncryptionButton()
        setFocused(input)
        input.isFocused = true
        input.setCursorPosition(input.value.length)
    }

    private fun createChat() {
        val self = minecraft!!.player?.name?.string
        val players = minecraft!!.connection?.onlinePlayers.orEmpty().map { it.profile.name }
            .sortedWith(compareByDescending<String> { it.equals(self, ignoreCase = true) }.then(String.CASE_INSENSITIVE_ORDER))
        minecraft!!.setScreen(CreateChatScreen(this, players) { select(ChatHistory.open(it)) })
    }

    private fun rebuildTabs() {
        tabButtons.forEach(::removeWidget)
        tabButtons.clear()
        val conversations = ChatHistory.conversations()
        if (selected != null && conversations.none { it.id == selected }) {
            drafts.select(null)
            restoreInput()
            ChatHistory.rememberChat(null)
            updateInputHint()
            updateEncryptionButton()
        }
        val visible = ((top + panelHeight - 12 - (top + 88)) / 32).coerceAtLeast(0)
        tabOffset = tabOffset.coerceIn(0, (conversations.size - visible).coerceAtLeast(0))
        conversations.drop(tabOffset).take(visible).forEachIndexed { index, chat ->
            val button = addRenderableWidget(catalogButton(chat.name, left + 10, top + 88 + index * 32,
                sidebarWidth - 20, 28) { select(chat.id) })
            if (selected == chat.id) button.active = false
            tabButtons += button
        }
        layoutWidth = -1
    }

    private fun updateEncryptionButton() {
        if (!::encryptButton.isInitialized) return
        encryptButton.visible = selected != null
        val mode = selected?.let(ChatHistory::encryptionMode)
        encryptButton.message = catalogText(when (mode) {
            null -> "Encrypted: off"
            ChatMode.CC -> "Encrypted: CC"
            ChatMode.SPOTLIGHT -> "Encrypted: Spotlight"
        })
        val unavailable = selected?.let(EncryptedChat::unavailable)
        encryptButton.active = selected != null && unavailable == null
        encryptButton.setTooltip(Tooltip.create(catalogText(unavailable ?: when (mode) {
            ChatMode.CC -> "ClientCommands-compatible encryption. Interoperable with CC, but legacy RSA blocks are malleable by a malicious server. Click for Spotlight mode."
            ChatMode.SPOTLIGHT -> "Spotlight: RSA-OAEP + AES-GCM. Receiving requires Mojang-certified signed chat matching the ciphertext; unsigned/replaced/replayed packets are rejected. Replay protection is bounded to this connection; no forward secrecy. Click to turn off."
            null -> if (selected?.let { it == minecraft!!.player?.uuid } == true)
                "Self-chat can use a local encryption key. Click for ClientCommands-compatible mode." else "Recipient has a Minecraft chat public key. Click for ClientCommands-compatible mode."
        })))
    }

    private fun updateInputHint() {
        if (::input.isInitialized) input.setHint(catalogText(selected?.let {
            "Message ${ChatHistory.conversation(it)?.name}" } ?: "Message public chat"))
    }

    private fun send() {
        if (syncConnection()) return
        val text = drafts.value.trim()
        if (text.isEmpty()) return
        try {
            require(text.length <= 256 && text.none { it < ' ' }) { "Message must be 1..256 characters without control characters" }
            val connection = requireNotNull(minecraft!!.connection) { "Join a world first" }
            val player = selected?.let { ChatHistory.conversation(it) }
            if (player != null) requirePlayerName(player.name)
            val mode = player?.let { ChatHistory.encryptionMode(it.id) }
            if (player != null && mode == null && ChatHistory.requiresPlaintextConfirmation(player.id)) {
                val recipient = player.id
                minecraft!!.setScreen(ConfirmSpotlightScreen(this, "Send an unencrypted message?",
                    "Encryption mode reset after disconnect. This message will be plaintext and visible to the server.", "Send plaintext") {
                    if (minecraft!!.connection !== connection || selected != recipient || drafts.value.trim() != text ||
                        ChatHistory.encryptionMode(recipient) != null || ChatHistory.conversation(recipient)?.name != player.name) {
                        status = "Conversation changed; review before sending"
                    } else {
                        ChatHistory.confirmPlaintext(recipient)
                        send()
                    }
                })
                return
            }
            when {
                selected == null -> connection.sendChat(text)
                player == null -> error("Chat unavailable")
                mode != null -> EncryptedChat.send(player.name, text, mode)
                else -> connection.sendCommand("msg ${player.name} $text")
            }
            input.value = ""
            status = ""
            followLatest = true
        } catch (failure: Exception) {
            status = failure.message ?: failure.javaClass.simpleName
        }
    }

    private val emojiPopupWidth get() = minOf(360, (contentWidth - 24).coerceAtLeast(96))
    private val emojiPopupHeight get() = minOf(244, (panelHeight - 60).coerceAtLeast(120))
    private val emojiPopupLeft get() = left + panelWidth - emojiPopupWidth - 12
    private val emojiPopupTop get() = top + panelHeight - emojiPopupHeight - 42

    private fun openEmojiPopup() {
        closeEmojiPopup()
        isDragging = false
        emojiColumns = ((emojiPopupWidth - 24) / 80).coerceAtLeast(1)
        emojiCellWidth = (emojiPopupWidth - 24) / emojiColumns
        emojiRows = ((emojiPopupHeight - 104) / 42).coerceAtLeast(1)
        emojiSearch = addRenderableWidget(SpotlightEditBox(font, emojiPopupLeft + 12, emojiPopupTop + 10,
            emojiPopupWidth - 24, 20, catalogText("Search emoji names")))
        emojiSearch.setMaxLength(128)
        emojiSearch.setHint(catalogText("Search emoji names"))
        emojiSearch.value = emojiQuery
        emojiSearch.setResponder { emojiQuery = it; emojiSelected = 0; emojiOffset = 0; refreshEmoji() }
        emojiOpen = true
        refreshEmoji()
        setFocused(emojiSearch)
        emojiSearch.isFocused = true
    }

    private fun closeEmojiPopup() {
        if (!emojiOpen) return
        emojiCells.forEach(::removeWidget)
        emojiCells.clear()
        if (::emojiSearch.isInitialized) removeWidget(emojiSearch)
        emojiOpen = false
        isDragging = false
        setFocused(input)
        input.isFocused = true
    }

    private fun emojiMaxOffset(results: List<Entry>): Int =
        (((results.size + emojiColumns - 1) / emojiColumns - emojiRows).coerceAtLeast(0)) * emojiColumns

    private fun emojiResults(): List<Entry> {
        if (emojiResultsQuery != emojiQuery) {
            emojiResultsCache = Fuzzy.search(emojiQuery, emojiEntries(), limit = Int.MAX_VALUE)
            emojiResultsQuery = emojiQuery
        }
        return emojiResultsCache
    }

    private fun refreshEmoji() {
        emojiCells.forEach(::removeWidget)
        emojiCells.clear()
        if (!emojiOpen) return
        val results = emojiResults()
        emojiSelected = emojiSelected.coerceIn(0, (results.size - 1).coerceAtLeast(0))
        emojiOffset = emojiOffset.coerceIn(0, emojiMaxOffset(results))
        results.drop(emojiOffset).take(emojiColumns * emojiRows).forEachIndexed { index, entry ->
            val x = emojiPopupLeft + 12 + index % emojiColumns * emojiCellWidth
            val y = emojiPopupTop + 38 + index / emojiColumns * 42
            val name = (if (emojiOffset + index == emojiSelected) "• " else "") + entry.title
            emojiCells += addRenderableWidget(object : Button(x, y, emojiCellWidth - 4, 36,
                catalogText("${entry.title} ${entry.detail}"), OnPress { insertEmoji(entry.id) }, CreateNarration { it.get() }) {
                override fun renderWidget(graphics: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
                    val pose = graphics.pose()
                    pose.pushPose()
                    pose.translate(x + this.width / 2f, y + 3f, 0f)
                    pose.scale(1.5f, 1.5f, 1f)
                    graphics.themeCenteredText(font, Component.literal(entry.detail), 0, 0, SpotlightTheme.color(0xFFF2F5FC))
                    pose.popPose()
                    graphics.themeCenteredText(font, catalogClip(font, name, this.width - 6), x + this.width / 2, y + 24,
                        SpotlightTheme.color(if (isHovered || isFocused) 0xFF81B8FF else 0xFF9DADC3))
                }
            })
        }
        emojiSearch.message = catalogText("${results.size} emoji · ${results.getOrNull(emojiSelected)?.title ?: "No matches"}")
    }

    private fun moveEmoji(step: Int, cycle: Boolean = false) {
        val results = emojiResults()
        if (results.isEmpty()) return
        emojiSelected = if (cycle) Math.floorMod(emojiSelected + step, results.size)
            else (emojiSelected + step).coerceIn(0, results.lastIndex)
        if (emojiSelected < emojiOffset) emojiOffset = emojiSelected / emojiColumns * emojiColumns
        if (emojiSelected >= emojiOffset + emojiColumns * emojiRows)
            emojiOffset = (emojiSelected / emojiColumns - emojiRows + 1) * emojiColumns
        refreshEmoji()
    }

    private fun insertEmoji(id: String?) {
        val emoji = emojiEntries().find { it.id == id }?.detail ?: return
        if (input.value.length + emoji.length > 256) return
        input.value = input.value + emoji
        closeEmojiPopup()
        input.moveCursorToEnd(false)
    }

    override fun tick() {
        super.tick()
        syncConnection()
        if (revision != ChatHistory.revision) {
            revision = ChatHistory.revision
            rebuildTabs()
        }
        if (++supportTicks % 20 == 0) updateEncryptionButton()
    }

    private fun rebuildRows() {
        val wrapWidth = (contentWidth - 76).coerceAtLeast(1)
        var previous: Long? = null
        rows = ChatHistory.messages(selected).map { message ->
            val timestamp = if (chatTimestampNeeded(previous, message.timestamp)) formatChatTime(message.timestamp) else null
            previous = message.timestamp
            val lines = font.split(message.text, wrapWidth)
            val height = if (message.profile == null) lines.size * font.lineHeight + 10
                else maxOf(38, lines.size * font.lineHeight + 31)
            Row(message, lines, height + if (timestamp == null) 0 else 16, timestamp)
        }
        layoutWidth = contentWidth
    }

    override fun render(graphics: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
        graphics.fill(0, 0, width, height, SpotlightTheme.color(0xC0101722))
        menuBegin(graphics)
        graphics.fill(left, top, left + panelWidth, top + panelHeight, SpotlightTheme.color(0xFF202630))
        graphics.fill(left, top, contentLeft, top + panelHeight, SpotlightTheme.color(0xFF161D29))
        graphics.vLine(contentLeft, top, top + panelHeight, SpotlightTheme.color(0xFF415877))
        graphics.hLine(contentLeft, top + 42, left + panelWidth, SpotlightTheme.color(0xFF415877))
        graphics.hLine(contentLeft, top + panelHeight - 42, left + panelWidth, SpotlightTheme.color(0xFF415877))
        graphics.themeText(font, selected?.let { ChatHistory.conversation(it)?.name } ?: "Public",
            contentLeft + 12, top + 20, SpotlightTheme.color(0xFFF2F5FC))
        if (layoutWidth != contentWidth) rebuildRows()

        val viewportHeight = (messagesBottom - messagesTop).coerceAtLeast(0)
        val contentHeight = rows.sumOf { it.height }
        val maxScroll = (contentHeight - viewportHeight).coerceAtLeast(0)
        scroll = if (followLatest) maxScroll else scroll.coerceIn(0, maxScroll)
        graphics.enableScissor(contentLeft, messagesTop, left + panelWidth, messagesBottom)
        var y = messagesTop - scroll
        rows.forEach { row ->
            if (y + row.height >= messagesTop && y < messagesBottom) drawMessage(graphics, row, y)
            y += row.height
        }
        graphics.disableScissor()
        if (maxScroll > 0 && viewportHeight > 0) {
            val barHeight = maxOf(12, viewportHeight * viewportHeight / contentHeight)
            val barY = messagesTop + (viewportHeight - barHeight) * scroll / maxScroll
            graphics.fill(left + panelWidth - 4, barY, left + panelWidth - 2, barY + barHeight, SpotlightTheme.color(0xFF81B8FF))
        }
        if (status.isNotEmpty()) graphics.themeText(font, catalogClip(font, status, contentWidth - 24),
            contentLeft + 12, top + panelHeight - 58, SpotlightTheme.color(0xFFFFB4A9))
        if (emojiOpen) {
            graphics.fill(emojiPopupLeft, emojiPopupTop, emojiPopupLeft + emojiPopupWidth, emojiPopupTop + emojiPopupHeight,
                SpotlightTheme.color(0xFF161D29))
            graphics.renderOutline(emojiPopupLeft, emojiPopupTop, emojiPopupWidth, emojiPopupHeight, SpotlightTheme.color(0xFF415877))
            graphics.themeText(font, catalogText("Emoji catalog · Enter Insert · Esc Close"), emojiPopupLeft + 12, emojiPopupTop + emojiPopupHeight - 28,
                SpotlightTheme.color(0xFF9DADC3))
        }
        super.render(graphics, mouseX, mouseY, delta)
        menuEnd(graphics)
    }

    private fun drawMessage(graphics: GuiGraphics, row: Row, y: Int) {
        row.timestamp?.let {
            graphics.themeCenteredText(font, Component.literal(it), contentLeft + contentWidth / 2, y,
                SpotlightTheme.color(0xFF9DADC3))
        }
        val messageY = y + if (row.timestamp == null) 0 else 16
        val message = row.message
        val profile = message.profile
        if (profile == null) {
            row.lines.forEachIndexed { index, line ->
                graphics.themeText(font, line, contentLeft + (contentWidth - font.width(line)) / 2,
                    messageY + index * font.lineHeight, SpotlightTheme.color(0xFF9DADC3))
            }
            return
        }
        val own = profile.id == minecraft!!.player?.uuid
        val textWidth = row.lines.maxOfOrNull(font::width) ?: 0
        val bubbleWidth = (textWidth + 16).coerceIn(24, (contentWidth - 64).coerceAtLeast(24))
        val bubbleX = if (own) left + panelWidth - 46 - bubbleWidth else contentLeft + 46
        val headX = if (own) left + panelWidth - 40 else contentLeft + 12
        val online = minecraft!!.connection?.getPlayerInfo(profile.id)
        if (online != null) PlayerFaceRenderer.draw(graphics, online.skin, headX, messageY, 28)
        else PlayerFaceRenderer.draw(graphics,
            avatars.getOrPut(profile.id) { minecraft!!.skinManager.lookupInsecure(profile) }.get(), headX, messageY, 28)
        val sender = message.sender?.string ?: profile.name
        graphics.themeText(font, catalogClip(font, sender, contentWidth - 64), bubbleX + 2, messageY,
            SpotlightTheme.color(if (own) 0xFF9DCCFF else 0xFF9DADC3))
        val bubbleY = messageY + 13
        val bubbleBottom = bubbleY + row.lines.size * font.lineHeight + 12
        if (message.encrypted) graphics.themeText(font, "🔒", bubbleX + bubbleWidth - 12, messageY,
            SpotlightTheme.color(0xFF81B8FF))
        graphics.fill(bubbleX, bubbleY, bubbleX + bubbleWidth, bubbleBottom,
            SpotlightTheme.color(if (own) 0xFF28588C else 0xFF29333F))
        graphics.renderOutline(bubbleX, bubbleY, bubbleWidth, bubbleBottom - bubbleY,
            SpotlightTheme.color(if (own) 0xFF4C83BD else 0xFF41505F))
        row.lines.forEachIndexed { index, line ->
            graphics.themeText(font, line, bubbleX + 8, bubbleY + 6 + index * font.lineHeight, SpotlightTheme.color(0xFFF2F5FC))
        }
    }

    override fun mouseClicked(mouseX: Double, mouseY: Double, button: Int): Boolean {
        if (!emojiOpen) return super.mouseClicked(mouseX, mouseY, button)
        if (emojiSearch.isMouseOver(mouseX, mouseY)) {
            emojiSearch.mouseClicked(mouseX, mouseY, button)
            setFocused(emojiSearch)
        } else {
            emojiCells.firstOrNull { it.isMouseOver(mouseX, mouseY) }?.mouseClicked(mouseX, mouseY, button)
        }
        return true
    }

    override fun mouseReleased(mouseX: Double, mouseY: Double, button: Int): Boolean {
        if (!emojiOpen) return super.mouseReleased(mouseX, mouseY, button)
        emojiSearch.mouseReleased(mouseX, mouseY, button)
        return true
    }

    override fun mouseDragged(mouseX: Double, mouseY: Double, button: Int, dx: Double, dy: Double): Boolean {
        if (!emojiOpen) return super.mouseDragged(mouseX, mouseY, button, dx, dy)
        if (emojiSearch.isFocused) emojiSearch.mouseDragged(mouseX, mouseY, button, dx, dy)
        return true
    }

    override fun mouseMoved(mouseX: Double, mouseY: Double) {
        if (!emojiOpen) { super.mouseMoved(mouseX, mouseY); return }
        emojiSearch.mouseMoved(mouseX, mouseY)
        emojiCells.forEach { it.mouseMoved(mouseX, mouseY) }
    }

    override fun mouseScrolled(mouseX: Double, mouseY: Double, horizontal: Double, vertical: Double): Boolean {
        if (emojiOpen && mouseX >= emojiPopupLeft && mouseX < emojiPopupLeft + emojiPopupWidth &&
            mouseY >= emojiPopupTop + 38 && mouseY < emojiPopupTop + emojiPopupHeight - 38) {
            val results = emojiResults()
            emojiOffset = (emojiOffset - sign(vertical).toInt() * emojiColumns).coerceIn(0, emojiMaxOffset(results))
            refreshEmoji()
            return true
        }
        if (emojiOpen) return true
        if (mouseX < contentLeft && mouseY >= top + 88) {
            tabOffset = (tabOffset - vertical.toInt()).coerceIn(0,
                (ChatHistory.conversations().size - (panelHeight - 100) / 32).coerceAtLeast(0))
            rebuildTabs()
            return true
        }
        if (mouseX >= contentLeft && mouseY in messagesTop.toDouble()..messagesBottom.toDouble()) {
            val maxScroll = (rows.sumOf { it.height } - (messagesBottom - messagesTop)).coerceAtLeast(0)
            scroll = (scroll - (vertical * 24).toInt()).coerceIn(0, maxScroll)
            followLatest = scroll == maxScroll
            return true
        }
        return super.mouseScrolled(mouseX, mouseY, horizontal, vertical)
    }

    override fun keyPressed(keyCode: Int, scanCode: Int, modifiers: Int): Boolean {
        val event = KeyEvent(keyCode, scanCode, modifiers)
        if (emojiOpen) {
            if (event.isEscape) { closeEmojiPopup(); return true }
            if (event.isConfirmation && !event.hasAltDown()) {
                val results = emojiResults()
                insertEmoji(results.getOrNull(emojiSelected)?.id)
                return true
            }
            if (!primaryModifier(event) && !event.hasAltDown()) {
                if (event.isDown || event.isUp) { moveEmoji(if (event.isDown) emojiColumns else -emojiColumns); return true }
                if (event.isLeft || event.isRight) { moveEmoji(if (event.isRight) 1 else -1); return true }
                if (event.key() == InputConstants.KEY_TAB) { moveEmoji(if (event.hasShiftDown()) -1 else 1, cycle = true); return true }
            }
            return super.keyPressed(event.key(), event.scancode(), event.modifiers())
        }
        if (event.isConfirmation && input.isFocused) { send(); return true }
        if (event.isEscape) { onClose(); return true }
        return super.keyPressed(event.key(), event.scancode(), event.modifiers())
    }
}

private class CreateChatScreen(
    private val parent: Screen,
    private val players: List<String>,
    private val select: (String) -> Unit,
) : Screen(catalogText("Create chat")) {
    private var draft = ""
    private var page = 0
    private var left = 0
    private var panelWidth = 0
    private var count = 1
    private val rows = mutableListOf<Button>()
    private lateinit var search: EditBox

    override fun isPauseScreen() = false
    override fun onClose() { minecraft!!.setScreen(parent) }

    override fun init() {
        rows.clear()
        panelWidth = minOf(360, (width - 24).coerceAtLeast(1))
        left = (width - panelWidth) / 2
        count = ((height - 172) / 24).coerceIn(1, 10)
        search = addRenderableWidget(SpotlightEditBox(font, left, 44, panelWidth, 20, catalogText("Search players")))
        search.setMaxLength(16)
        search.setHint(catalogText("Search online players"))
        search.value = draft
        search.setResponder { draft = it; page = 0; rebuildRows() }
        addRenderableWidget(catalogButton("Previous", left, height - 72, panelWidth / 2 - 2) {
            page = (page - 1).coerceAtLeast(0); rebuildRows()
        })
        addRenderableWidget(catalogButton("Next", left + panelWidth / 2 + 2, height - 72, panelWidth / 2 - 2) {
            page++; rebuildRows()
        })
        addRenderableWidget(catalogButton("Back", left, height - 44, panelWidth) { onClose() })
        rebuildRows()
        setInitialFocus(search)
    }

    private fun matches() = players.filter { it.contains(draft.trim(), ignoreCase = true) }

    private fun rebuildRows() {
        rows.forEach(::removeWidget)
        rows.clear()
        val matches = matches()
        page = clampedPage(page, matches.size, count)
        matches.drop(page * count).take(count).forEachIndexed { index, player ->
            val self = player.equals(minecraft!!.player?.name?.string, ignoreCase = true)
            rows += addRenderableWidget(catalogButton(if (self) "• $player · YOU" else player,
                left, 76 + index * 24, panelWidth) { choose(player) })
        }
    }

    private fun choose(player: String) {
        minecraft!!.setScreen(parent)
        select(player)
    }

    override fun keyPressed(keyCode: Int, scanCode: Int, modifiers: Int): Boolean {
        val event = KeyEvent(keyCode, scanCode, modifiers)
        if (event.isEscape) { onClose(); return true }
        if (event.isConfirmation && search.isFocused) {
            matches().firstOrNull()?.let { choose(it); return true }
        }
        return super.keyPressed(event.key(), event.scancode(), event.modifiers())
    }

    override fun render(graphics: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
        graphics.fill(0, 0, width, height, SpotlightTheme.color(0xF0101722))
        menuBegin(graphics)
        graphics.themeText(font, catalogText("Create chat · choose an online player"), left, 20, SpotlightTheme.color(0xFFF2F5FC))
        if (matches().isEmpty()) graphics.themeCenteredText(font, catalogText("No matching online players"),
            left + panelWidth / 2, 86, SpotlightTheme.color(0xFF9DADC3))
        graphics.themeText(font, catalogText("${matches().size} players · page ${page + 1}"), left, height - 94,
            SpotlightTheme.color(0xFF9DADC3))
        super.render(graphics, mouseX, mouseY, delta)
        catalogHints(graphics, font, width, height, "Enter First match · Tab Next · Esc Back")
        menuEnd(graphics)
    }
}
