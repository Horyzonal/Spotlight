package zone.hory.spotlight.platform

import net.minecraft.SharedConstants
import net.minecraft.core.component.DataComponents
import net.minecraft.core.component.TypedDataComponent
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.core.registries.Registries
import net.minecraft.data.registries.VanillaRegistries
import net.minecraft.nbt.NbtOps
import net.minecraft.nbt.TagParser
import net.minecraft.server.Bootstrap
import net.minecraft.world.item.ItemStack
import zone.hory.spotlight.core.ItemNbtSchema
import zone.hory.spotlight.core.NbtCompletion

object ItemNbtNativeCheck {
    @JvmStatic fun main(args: Array<String>) {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
        val registries = VanillaRegistries.createLookup()
        val ops = registries.createSerializationContext(NbtOps.INSTANCE)
        val schema = ItemNbtSchema.components(
            BuiltInRegistries.ITEM.keySet().map { it.toString() },
            BuiltInRegistries.ENTITY_TYPE.keySet().map { it.toString() },
            BuiltInRegistries.BLOCK.keySet().map { it.toString() },
            registries.lookupOrThrow(Registries.ENCHANTMENT).listElements().toList().map { it.key().location().toString() },
            BuiltInRegistries.MOB_EFFECT.keySet().map { it.toString() })
        check(schema.keys.all { id -> BuiltInRegistries.DATA_COMPONENT_TYPE.entrySet().any {
            it.key.location().toString() == id && it.value.codec() != null
        } })
        val text = """{id:"minecraft:diamond_sword",count:1,components:{"minecraft:enchantments":{levels:{"minecraft:sharpness":3},show_in_tooltip:false},"minecraft:custom_name":'{"text":"Sword","bold":true}',"minecraft:lore":['{"text":"Line"}'],"minecraft:custom_model_data":7,"minecraft:unbreakable":{show_in_tooltip:0b},"minecraft:dyed_color":{rgb:16711680,show_in_tooltip:1b}}}"""
        ItemNbtInputGuard.validate(text)
        val stack = ItemStack.STRICT_CODEC.parse(ops, TagParser.parseTag(text)).getOrThrow()
        check(stack.get(DataComponents.CUSTOM_NAME)!!.string == "Sword")
        check(stack.get(DataComponents.LORE)!!.lines().single().string == "Line")
        check(stack.get(DataComponents.CUSTOM_MODEL_DATA)!!.value() == 7)
        check(stack.get(DataComponents.ENCHANTMENTS)!!.size() == 1)
        val formatted = zone.hory.spotlight.core.TextFormatter.format("Name\nLore", zone.hory.spotlight.core.TextMode.SOLID,
            listOf(0xFF0000), zone.hory.spotlight.core.TextStyle(bold = true))
        val lines = CreativeText.loreLines(formatted)
        CreativeText.validateTextSize(lines, registries)
        stack.set(DataComponents.LORE, net.minecraft.world.item.component.ItemLore(lines))
        val encoded = ItemStack.STRICT_CODEC.encodeStart(ops, stack).getOrThrow()
        val roundTrip = ItemStack.STRICT_CODEC.parse(ops, encoded).getOrThrow()
        check(roundTrip.get(DataComponents.LORE)!!.lines().map { it.string } == listOf("Name", "Lore"))
        val boolean = NbtSuggestions.componentShape(TypedDataComponent(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, true), registries)!!
        check(boolean.type == "boolean")
        check(NbtCompletion.complete("", 0, boolean).map { it.value } == listOf("false", "true", "0b", "1b"))
        val nested = NbtSuggestions.componentShape(TypedDataComponent(DataComponents.ENCHANTMENTS, stack.get(DataComponents.ENCHANTMENTS)!!), registries)!!
        check(nested.keys.getValue("levels").keys.containsKey("minecraft:sharpness"))
        val completed = NbtCompletion.complete("{levels:{\"minecraft:sha", 0, schema.getValue("minecraft:enchantments"))
        check(completed.single().value == "\"minecraft:sharpness\":")
        println("ItemNbtNativeCheck passed")
    }
}
