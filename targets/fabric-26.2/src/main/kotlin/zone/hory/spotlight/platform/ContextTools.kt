package zone.hory.spotlight.platform

import com.mojang.blaze3d.platform.InputConstants
import net.minecraft.client.KeyMapping
import net.minecraft.client.Minecraft
import net.minecraft.core.BlockPos
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.world.item.ItemStack
import net.minecraft.world.phys.BlockHitResult
import net.minecraft.world.phys.HitResult
import java.math.BigInteger
import kotlin.math.abs
import kotlin.math.hypot

// Pure block-center math; Long subtraction avoids Int overflow at opposite coordinates.
data class ContextPoint(val x: Int, val y: Int, val z: Int) {
    override fun toString() = "$x $y $z"
}

data class ContextMeasurement(val dx: Long, val dy: Long, val dz: Long) {
    val horizontal: Double get() = hypot(dx.toDouble(), dz.toDouble())
    val distance: Double get() = hypot(horizontal, dy.toDouble())
    val width: Long get() = abs(dx) + 1
    val height: Long get() = abs(dy) + 1
    val depth: Long get() = abs(dz) + 1
    val volume: String get() = (BigInteger.valueOf(width) * BigInteger.valueOf(height) * BigInteger.valueOf(depth)).toString()

    fun lines(): List<String> {
        fun number(n: Double) = String.format(java.util.Locale.ROOT, "%.3f", n)
        return listOf("Delta B−A: $dx, $dy, $dz",
            "Block centers: ${number(distance)} blocks · horizontal ${number(horizontal)}",
            "Inclusive bounds: $width × $height × $depth blocks · volume $volume blocks")
    }

    companion object {
        fun between(a: ContextPoint, b: ContextPoint) = ContextMeasurement(
            b.x.toLong() - a.x, b.y.toLong() - a.y, b.z.toLong() - a.z)
    }
}

/** Runnable JVM check: zone.hory.spotlight.platform.ContextToolsMathCheck */
object ContextToolsMathCheck {
    @JvmStatic fun main(args: Array<String>) {
        val a = ContextPoint(-5, 2, -9)
        val b = ContextPoint(-2, 14, -5)
        val m = ContextMeasurement.between(a, b)
        check(m.dx == 3L && m.dy == 12L && m.dz == 4L)
        check(m.horizontal == 5.0 && m.distance == 13.0)
        check(m.width == 4L && m.height == 13L && m.depth == 5L)
        check(m.volume == "260")
        check(ContextMeasurement.between(ContextPoint(Int.MIN_VALUE, Int.MIN_VALUE, Int.MIN_VALUE),
            ContextPoint(Int.MAX_VALUE, Int.MAX_VALUE, Int.MAX_VALUE)).volume == "79228162514264337593543950336")
        check(ContextMeasurement.between(b, a).distance == m.distance)
        check(ContextMeasurement.between(a, a).let { it.distance == 0.0 && it.width == 1L })
        check(ContextMeasurement.between(ContextPoint(Int.MIN_VALUE, 0, 0), ContextPoint(Int.MAX_VALUE, 0, 0)).dx == 4294967295L)
        println("ContextTools coordinate checks passed")
    }
}

object ContextTools {
    class Comparison internal constructor(val held: ItemStack, val baselineSource: String, val candidates: List<Candidate>, private val valid: () -> Boolean) {
        fun isValid() = valid()
    }
    data class Candidate(val source: String, val stack: ItemStack) {
        val id: String = BuiltInRegistries.ITEM.getKey(stack.item).toString()
        val name: String = stack.hoverName.string
        val facts: List<String> = ContextTools.facts(stack)
        fun matches(query: String) = "$source $id $name".contains(query.trim(), ignoreCase = true)
    }

    fun comparison(): Comparison {
        val client = Minecraft.getInstance()
        val level = requireNotNull(client.level) { "Join a world first" }
        val player = requireNotNull(client.player) { "Join a world first" }
        val connection = requireNotNull(client.connection) { "Join a world first" }
        val held = player.mainHandItem.copy()
        val candidates = buildList {
            for (slot in 0 until player.inventory.containerSize) {
                val stack = player.inventory.getItem(slot)
                if (!stack.isEmpty) add(Candidate("Inventory slot ${slot + 1}", stack.copy()))
            }
            for (item in BuiltInRegistries.ITEM) {
                val stack = ItemStack(item)
                if (!stack.isEmpty) add(Candidate("Registry default", stack))
            }
        }
        val fallback = candidates.firstOrNull { it.source == "Registry default" }
        require(!held.isEmpty || fallback != null) { "No comparison items available" }
        return Comparison(if (held.isEmpty) fallback!!.stack.copy() else held,
            if (held.isEmpty) "Registry default (empty hand)" else "Held snapshot", candidates) {
            client.level === level && client.player === player && client.connection === connection
        }
    }

    /** Facts only: no equip, click, packet or inventory write. */
    fun facts(stack: ItemStack): List<String> = listOf(
        "Item: ${BuiltInRegistries.ITEM.getKey(stack.item)}",
        "Name: ${stack.hoverName.string}", "Count: ${stack.count}"
    ) + ItemFacts.describe(stack).map { it.string } + listOf(
        "Enchantments: ${stack.enchantments}",
        "Stored enchantments: ${stack.get(net.minecraft.core.component.DataComponents.STORED_ENCHANTMENTS) ?: "none"}"
    )

    private class Session(val level: Any, val player: Any, val connection: Any) {
        var first: ContextPoint? = null
        var second: ContextPoint? = null
        var selecting = true
        var endpoint: Boolean? = null
    }
    private var session: Session? = null
    private val capturedKeys = mutableSetOf<Int>()
    private val capturedButtons = mutableSetOf<Int>()
    private var enterDown = false
    private var hint = ""

    fun startMeasurement() {
        val client = Minecraft.getInstance()
        val level = requireNotNull(client.level) { "Join a world first" }
        val player = requireNotNull(client.player) { "Join a world first" }
        val connection = requireNotNull(client.connection) { "Join a world first" }
        require(!player.isDeadOrDying && player.level() === level) { "Respawn before measuring" }
        require(!RegionSelection.active()) { "Finish or cancel region selection first" }
        KeyMapping.releaseAll()
        player.stopUsingItem()
        client.gameMode?.stopDestroyBlock()
        client.gui.setScreen(null)
        session = Session(level, player, connection)
        enterDown = enterPressed()
        hint = ""
    }

    fun cancel() { session?.selecting = false; hint = "" }

    private fun current(): Session? {
        val current = session ?: return null
        val client = Minecraft.getInstance()
        if (client.level !== current.level || client.player !== current.player || client.connection !== current.connection ||
            client.player?.isDeadOrDying != false) {
            session = null
            return null
        }
        return current
    }

    fun active(): Boolean {
        val current = current() ?: return false
        val client = Minecraft.getInstance()
        if (client.gui.screen() != null || client.gui.overlay() != null || !client.isWindowActive) cancel()
        return current.selecting
    }

    fun resultUnavailable(): String? = if (current()?.let { it.first != null && it.second != null } == true) null
        else "Measure two blocks first"

    fun swap() {
        require(resultUnavailable() == null) { "Measure two blocks first" }
        val current = current()!!
        val first = current.first
        current.first = current.second
        current.second = first
    }

    fun changeA() = changeEndpoint(true)
    fun changeB() = changeEndpoint(false)

    private fun changeEndpoint(first: Boolean) {
        require(resultUnavailable() == null) { "Measure two blocks first" }
        require(!RegionSelection.active()) { "Finish or cancel region selection first" }
        val client = Minecraft.getInstance()
        KeyMapping.releaseAll()
        client.player?.stopUsingItem()
        client.gameMode?.stopDestroyBlock()
        client.gui.setScreen(null)
        current()!!.apply { selecting = true; endpoint = first }
        enterDown = enterPressed()
        hint = ""
    }

    fun copy() {
        require(resultUnavailable() == null) { "Measure two blocks first" }
        val current = current()!!
        SpotlightClipboard.copy((listOf("A: ${current.first} | B: ${current.second}") +
            ContextMeasurement.between(current.first!!, current.second!!).lines()).joinToString("\n"))
        cancel()
        Minecraft.getInstance().gui.setScreen(null)
        notifySpotlight("Measurement copied")
    }

    /** Call before vanilla key handling. Consume repeats/releases; tick remains an optional fallback. */
    fun keySelect(key: Int, action: Int): Boolean {
        // GLFW reports held keys as REPEAT; PRESS retires a capture whose release was lost.
        if ((action == InputConstants.RELEASE || action == InputConstants.PRESS) && capturedKeys.remove(key)) {
            if (key != InputConstants.KEY_ESCAPE) enterDown = capturedKeys.any {
                it == InputConstants.KEY_RETURN || it == InputConstants.KEY_NUMPADENTER
            }
            if (action == InputConstants.RELEASE) return true
        }
        if (key in capturedKeys) return true
        if (key != InputConstants.KEY_ESCAPE && key != InputConstants.KEY_RETURN && key != InputConstants.KEY_NUMPADENTER) return false
        if (!active()) return false
        if (action == InputConstants.PRESS) {
            capturedKeys.add(key)
            if (key == InputConstants.KEY_ESCAPE) cancel()
            else { if (!enterDown) handleSelect(); enterDown = true }
        }
        return true
    }

    /** Optional hook before vanilla mouse handling: LMB selects A, RMB selects B. */
    fun mouseSelect(button: Int, action: Int): Boolean {
        if (action == InputConstants.RELEASE && capturedButtons.remove(button)) return true
        if (button in capturedButtons) return true
        if (button != InputConstants.MOUSE_BUTTON_LEFT && button != InputConstants.MOUSE_BUTTON_RIGHT) return false
        if (!active() || !Minecraft.getInstance().mouseHandler.isMouseGrabbed) return false
        if (action == InputConstants.PRESS) {
            capturedButtons.add(button)
            handleSelect(button == InputConstants.MOUSE_BUTTON_LEFT)
        }
        return true
    }

    /** Parent calls on client tick. Fallback polling cannot prevent vanilla's Escape pause menu. */
    fun tick() {
        if (!active()) return
        val client = Minecraft.getInstance()
        client.options.keyAttack.setDown(false)
        client.options.keyUse.setDown(false)
        client.player?.stopUsingItem()
        client.gameMode?.stopDestroyBlock()
        if (InputConstants.isKeyDown(Minecraft.getInstance().window, InputConstants.KEY_ESCAPE)) { cancel(); return }
        val pressed = enterPressed()
        if (pressed && !enterDown) handleSelect()
        enterDown = pressed
    }

    /** Optional parent input hook. Returns true when measurement consumed selection. */
    fun handleSelect(): Boolean = handleSelect(null)

    private fun handleSelect(first: Boolean?): Boolean {
        if (!active()) return false
        val client = Minecraft.getInstance()
        val hit = client.hitResult as? BlockHitResult
        if (hit == null || hit.type != HitResult.Type.BLOCK || client.level?.hasChunkAt(hit.blockPos) != true) {
            hint = "Aim at a loaded block within normal reach"
            return true
        }
        val pos: BlockPos = hit.blockPos
        val point = ContextPoint(pos.x, pos.y, pos.z)
        val current = session ?: return false
        val endpoint = current.endpoint ?: first
        when (endpoint) {
            true -> current.first = point
            false -> current.second = point
            null -> if (current.first == null || current.second != null) {
                current.first = point
                current.second = null
            } else current.second = point
        }
        current.endpoint = null
        hint = ""
        if (current.first != null && current.second != null) copy()
        return true
    }

    /** Parent renders these with its native GuiGraphicsExtractor HUD callback. */
    fun hudLines(): List<String> {
        if (!active()) return emptyList()
        val current = session ?: return emptyList()
        return buildList {
            add("Measure · Enter: ${current.endpoint?.let { if (it) "change A" else "change B" } ?: if (current.second != null) "restart" else "select block"} · Esc: cancel")
            add("Optional mouse hook: LMB A · RMB B · commands: swap / change A / change B / copy")
            add("A: ${current.first ?: "unset"} | B: ${current.second ?: "unset"}")
            val a = current.first
            val b = current.second
            if (a != null && b != null) {
                addAll(ContextMeasurement.between(a, b).lines())
            }
            if (hint.isNotEmpty()) add(hint)
        }
    }

    private fun enterPressed() = InputConstants.isKeyDown(Minecraft.getInstance().window, InputConstants.KEY_RETURN) ||
        InputConstants.isKeyDown(Minecraft.getInstance().window, InputConstants.KEY_NUMPADENTER)
}
