package zone.hory.spotlight.ui

import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.screens.inventory.InventoryScreen
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.resources.ResourceLocation
import net.minecraft.world.entity.EntitySpawnReason
import net.minecraft.world.entity.LivingEntity

internal object EntityIcons {
    private var cacheLevel: Any? = null
    private val dummies = mutableMapOf<String, LivingEntity?>()

    fun dummy(typeId: String): LivingEntity? {
        val level = Minecraft.getInstance()?.level ?: return null
        if (cacheLevel !== level) {
            cacheLevel = level
            dummies.clear()
        }
        return dummies.getOrPut(typeId) {
            runCatching {
                val id = ResourceLocation.tryParse(typeId) ?: return@runCatching null
                val preview = BuiltInRegistries.ENTITY_TYPE.getOptional(id).orElse(null)
                    ?.create(level, EntitySpawnReason.COMMAND) as? LivingEntity ?: return@runCatching null
                // Previews never join the level, but the item renderer requires a nonzero entity ID.
                preview.setId(-1 - dummies.size)
                preview
            }.getOrNull()
        }
    }

    fun render(graphics: GuiGraphics, entity: LivingEntity, x: Int, y: Int, size: Int) {
        graphics.enableScissor(x, y, x + size, y + size)
        InventoryScreen.renderEntityInInventoryFollowsMouse(
            graphics, x, y, x + size, y + size, size / 2,
            0f, x + size / 2f, y + size / 2f, entity)
        graphics.disableScissor()
    }
}
