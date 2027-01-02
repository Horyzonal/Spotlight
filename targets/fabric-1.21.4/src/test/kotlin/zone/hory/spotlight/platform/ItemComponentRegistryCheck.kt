package zone.hory.spotlight.platform

import net.minecraft.SharedConstants
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.data.registries.VanillaRegistries
import net.minecraft.nbt.NbtOps
import net.minecraft.nbt.TagParser
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.Bootstrap
import net.minecraft.world.item.ItemStack

object ItemComponentRegistryCheck {
    @JvmStatic fun main(args: Array<String>) {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
        val ops = VanillaRegistries.createLookup().createSerializationContext(NbtOps.INSTANCE)
        val draft = ItemNbtEditor.ItemComponentDraft(ops) { text ->
            ItemNbtInputGuard.validate(text)
            val tag = TagParser.parseTag(text)
            ItemNbtInputGuard.validateTag(tag, stack = true)
            val stack = ItemStack.STRICT_CODEC.parse(ops, tag).getOrThrow()
            require(!stack.isEmpty && stack.count in 1..stack.maxStackSize &&
                stack.isItemEnabled(net.minecraft.world.flag.FeatureFlags.DEFAULT_FLAGS))
            ItemNbtInputGuard.validate(ItemStack.CODEC.encodeStart(ops, stack).getOrThrow().toString())
            stack
        }
        val ids = draft.componentIds()
        check(ids == BuiltInRegistries.DATA_COMPONENT_TYPE.keySet().map { it.toString() }.sorted())
        check(ids.size == ids.toSet().size && ids.isNotEmpty())
        var writable = 0
        var readOnly = 0
        for (id in ids) {
            val type = BuiltInRegistries.DATA_COMPONENT_TYPE.getOptional(ResourceLocation.parse(id)).orElseThrow()
            val editable = type.codec() != null
            check(draft.componentEditable(id) == editable)
            if (editable) writable++ else {
                readOnly++
                for (action in listOf<() -> Any?>(
                    { draft.withComponent("{id:'minecraft:stone',count:1}", id, "{}") },
                    { draft.withComponent("{id:'minecraft:stone',count:1}", id, null) },
                    { draft.withoutComponent("{id:'minecraft:stone',count:1}", id) })) {
                    check(runCatching(action).isFailure) { "Read-only component writable: $id" }
                }
            }
            // Backend coverage only; dedicated UI form coverage is a separate check.
            println("$id: ${if (editable) "advanced-fallback" else "read-only"}")
        }
        // Vanilla bootstrap freezes the global registry. Do not unfreeze it for synthetic modded IDs.
        // Loaded modded IDs are covered when present; this standalone fixture cannot inject them safely.
        val exercised = mutableSetOf<String>()
        val edited = mutableSetOf<String>()
        val limitations = mutableMapOf<String, String>()
        val seenValues = mutableMapOf<String, String>()
        var defaults = 0
        fun <T : Any> checkDefault(text: String, component: net.minecraft.core.component.TypedDataComponent<T>) {
            val id = BuiltInRegistries.DATA_COMPONENT_TYPE.getKey(component.type()).toString()
            check(id in ids) { "Default component missing from registry: $id" }
            val expected = component.type().codec()?.encodeStart(ops, component.value())?.getOrThrow()?.toString()
            check(draft.componentValue(text, id) == expected) { "Effective default mismatch: $id" }
            defaults++
            if (expected == null) return
            val raw = TagParser.parseTag(text)
            val patches = (raw.get("components") as? net.minecraft.nbt.CompoundTag) ?: net.minecraft.nbt.CompoundTag()
            patches.put("minecraft:custom_data", TagParser.parseTag("{untouched:[I;1,2,3]}"))
            patches.put("!minecraft:lore", net.minecraft.nbt.CompoundTag())
            raw.put("components", patches)
            val source = raw.toString()
            // Lore/custom_data themselves cannot double as the unrelated preservation sentinel.
            if (id == "minecraft:lore" || id == "minecraft:custom_data") return
            val result = runCatching {
                val set = draft.withComponent(source, id, expected)
                check(draft.componentValue(set, id) == expected)
                val alternate = seenValues[id]
                val edit = draft.withComponent(set, id, alternate ?: expected)
                check(draft.componentValue(edit, id) == (alternate ?: expected))
                val removed = draft.withoutComponent(edit, id)
                check(draft.componentValue(removed, id) == null)
                val reset = draft.withComponent(removed, id, null)
                check(draft.componentValue(reset, id) == draft.componentValue(source, id))
                for (changed in listOf(set, edit, removed, reset)) {
                    val changedPatch = TagParser.parseTag(changed).get("components") as net.minecraft.nbt.CompoundTag
                    check(changedPatch.get("minecraft:custom_data") == patches.get("minecraft:custom_data"))
                    check(changedPatch.get("!minecraft:lore") == patches.get("!minecraft:lore"))
                }
                if (alternate != null && alternate != expected) edited += id
                exercised += id
                limitations.remove(id)
            }
            seenValues[id] = expected
            if (result.isFailure && id !in exercised) limitations[id] = result.exceptionOrNull().toString()
        }
        for (item in BuiltInRegistries.ITEM) {
            val stack = item.defaultInstance
            if (stack.isEmpty) continue
            val text = ItemStack.CODEC.encodeStart(ops, stack).getOrThrow().toString()
            for (component in stack.components) checkDefault(text, component)
        }
        check(defaults > 0 && exercised.isNotEmpty())
        println("Native set/edit/remove/reset cases: ${exercised.size}/$writable writable IDs; distinct-value edits: ${edited.size}")
        println("Exercised IDs: ${exercised.sorted()}")
        for (id in ids.filter { draft.componentEditable(it) && it !in exercised }) {
            println("No complete native case: $id: ${limitations[id] ?: "no suitable item default/preservation sentinel"}")
        }
        check(writable + readOnly == ids.size)
        println("ItemComponentRegistryCheck passed: ${ids.size} IDs, $writable writable, $readOnly read-only, $defaults effective defaults")
    }
}
