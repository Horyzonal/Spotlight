package zone.hory.spotlight.platform

import net.minecraft.SharedConstants
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.TagParser
import net.minecraft.network.chat.Component
import net.minecraft.server.Bootstrap
import zone.hory.spotlight.core.*

object ItemNbtNativeCheck {
    @JvmStatic fun main(args: Array<String>) {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
        val text = """{id:"minecraft:diamond_sword",Count:1b,tag:{display:{Name:'{"text":"Sword","bold":true}',Lore:['{"text":"Line"}']},Enchantments:[{id:"minecraft:sharpness",lvl:3s}],CustomModelData:7,Unbreakable:1b,custom:{keep:[I;1,2,3]}}}"""
        val stack = ItemNbtEditor.decode(text)
        check(stack.hoverName.string == "Sword")
        check(stack.tag!!.getInt("CustomModelData") == 7 && stack.tag!!.getBoolean("Unbreakable"))
        val saved = stack.save(CompoundTag())
        check(saved.contains("Count", 1) && saved.contains("tag", 10) && !saved.contains("components"))
        check(ItemNbtEditor.decode(saved.toString()).save(CompoundTag()) == saved)
        val formatted = TextFormatter.format("Name\nLore", TextMode.SOLID, listOf(0xFF0000), TextStyle(bold = true))
        CreativeText.setName(stack, CreativeText.component(formatted))
        CreativeText.setLore(stack, CreativeText.loreLines(formatted))
        val roundTrip = ItemNbtEditor.decode(stack.save(CompoundTag()).toString())
        check(roundTrip.tag!!.getCompound("custom") == TagParser.parseTag(text).getCompound("tag").getCompound("custom"))
        val lore = roundTrip.getTagElement("display")!!.getList("Lore", 8)
        check(lore.map { Component.Serializer.fromJson(it.asString)!!.string } == listOf("Name", "Lore"))
        val schema = ItemNbtSchema.tags(emptyList(), emptyList(), emptyList(),
            BuiltInRegistries.ENCHANTMENT.keySet().map { net.minecraft.nbt.StringTag.valueOf(it.toString()).toString() }, listOf("1b"))
        check("display" in schema && "Unbreakable" in schema && "minecraft:custom_name" !in schema)
        check(NbtCompletion.complete("", 0, schema.getValue("Unbreakable")).map { it.value }.toSet() == setOf("true", "false", "1b", "0b"))
        check(NbtCompletion.expectedType("{Lore:[", schema.getValue("display")) == "string")
        check(NbtCompletion.complete("[{id:\"minecraft:sha", 0, schema.getValue("Enchantments")).single().value == "\"minecraft:sharpness\"")
        val observed = NbtShape("compound", keys = mapOf("custom" to NbtShape("int"), "Unbreakable" to NbtShape("byte")))
        val merged = ItemNbtSchema.merge(observed, NbtShape("compound", keys = schema))
        check(merged.keys.getValue("custom").type == "int" && merged.keys.getValue("Unbreakable").type == "boolean")
        for (bad in listOf("{}", "{id:\"minecraft:stone\",count:1}", "{id:\"minecraft:stone\",Count:0b}",
            "{id:\"minecraft:stone\",Count:65b}", "{id:\"minecraft:air\",Count:1b}",
            "{id:\"minecraft:missing_item\",Count:1b}", "{id:\"minecraft:stone\",Count:1b,tag:1}",
            "{id:\"minecraft:stone\",Count:1b,components:{}}",
            "{id:\"minecraft:stone\",Count:1b,count:1}", "{id:\"minecraft:stone\",Count:1b} trailing", "[".repeat(33) + "]".repeat(33), "é".repeat(16385))) {
            check(runCatching { ItemNbtEditor.decode(bad) }.isFailure) { "Accepted $bad" }
        }
        zone.hory.spotlight.ui.NbtSuggestionsDropdown.checkNavigation()
        println("ItemNbtNativeCheck passed: legacy native round-trip, JSON text, schema, booleans, limits, dropdown")
    }
}
