package zone.hory.spotlight.platform

import net.minecraft.SharedConstants
import net.minecraft.core.component.TypedDataComponent
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.data.registries.VanillaRegistries
import net.minecraft.nbt.NbtOps
import net.minecraft.nbt.TagParser
import net.minecraft.resources.Identifier
import net.minecraft.server.Bootstrap
import net.minecraft.world.item.ItemStack

object ItemComponentRegistryCheck {
    @JvmStatic fun main(args: Array<String>) {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
        val registries = VanillaRegistries.createWorldLookup()
        BuiltInRegistries.DATA_COMPONENT_INITIALIZERS.build(registries).forEach { it.apply() }
        val ops = registries.createSerializationContext(NbtOps.INSTANCE)
        val draft = ItemNbtEditor.ItemComponentDraft(ops) { text ->
            ItemNbtInputGuard.validate(text)
            val tag = TagParser.parseCompoundFully(text)
            ItemNbtInputGuard.validateTag(tag, stack = true)
            val stack = ItemStack.CODEC.parse(ops, tag).getOrThrow()
            require(!stack.isEmpty)
            ItemStack.validateStrict(stack).getOrThrow()
            require(stack.count in 1..stack.maxStackSize && stack.isItemEnabled(net.minecraft.world.flag.FeatureFlags.DEFAULT_FLAGS))
            ItemNbtInputGuard.validate(ItemStack.CODEC.encodeStart(ops, stack).getOrThrow().toString())
            stack
        }
        val ids = draft.componentIds()
        check(ids == BuiltInRegistries.DATA_COMPONENT_TYPE.keySet().map { it.toString() }.sorted())
        check(ids.isNotEmpty() && ids.size == ids.toSet().size)
        val source = "{id:'minecraft:stone',count:1}"
        var writable = 0
        var readOnly = 0
        for (id in ids) {
            val type = requireNotNull(BuiltInRegistries.DATA_COMPONENT_TYPE.getValue(Identifier.parse(id)))
            val editable = type.codec() != null
            check(draft.componentEditable(id) == editable) { "Codec classification mismatch: $id" }
            if (editable) {
                writable++
                check(draft.componentValue(draft.withComponent(source, id, null), id) == draft.componentValue(source, id))
                // Some required components cannot be removed from this particular item.
                runCatching { draft.withoutComponent(source, id) }.onSuccess { removed ->
                    check(draft.componentValue(removed, id) == null) { "Removal failed: $id" }
                    check(draft.componentValue(draft.withComponent(removed, id, null), id) == draft.componentValue(source, id))
                }.onFailure { failure ->
                    check(failure is IllegalArgumentException || failure is IllegalStateException)
                    println("$id: removal from stone rejected by native constraints: ${failure.message}")
                }
            } else {
                readOnly++
                for (action in listOf<() -> Any?>(
                    { draft.withComponent(source, id, "{}") },
                    { draft.withComponent(source, id, null) },
                    { draft.withoutComponent(source, id) })) {
                    check(runCatching(action).isFailure) { "Read-only component writable: $id" }
                }
            }
            // Backend availability only: dedicated UI coverage must be audited by its owner.
            println("$id: ${if (editable) "advanced-fallback" else "read-only"}")
        }
        var defaults = 0
        val observed = mutableSetOf<String>()
        val samples = mutableMapOf<String, MutableMap<String, String>>()
        fun <T : Any> checkDefault(text: String, component: TypedDataComponent<T>) {
            val id = BuiltInRegistries.DATA_COMPONENT_TYPE.getKey(component.type()).toString()
            check(id in ids) { "Default missing from registry enumeration: $id" }
            val expected = component.type().codec()?.encodeStart(ops, component.value())?.getOrThrow()?.toString()
            check(draft.componentValue(text, id) == expected) { "Effective default mismatch: $id in $text" }
            if (expected != null) {
                val changed = draft.withComponent(text, id, expected)
                check(draft.componentValue(changed, id) == expected) { "Round-trip failed: $id" }
                samples.getOrPut(id) { linkedMapOf() }.putIfAbsent(expected, text)
            }
            observed += id
            defaults++
        }
        for (item in BuiltInRegistries.ITEM) {
            val stack = item.defaultInstance
            if (stack.isEmpty) continue
            val text = ItemStack.CODEC.encodeStart(ops, stack).getOrThrow().toString()
            for (component in stack.components) checkDefault(text, component)
        }
        val setCases = mutableSetOf<String>()
        val editCases = mutableSetOf<String>()
        val removeCases = mutableSetOf<String>()
        val resetCases = mutableSetOf<String>()
        var constraintRejections = 0
        var setOperations = 0
        var editOperations = 0
        var removeOperations = 0
        var resetOperations = 0
        for ((id, values) in samples) {
            for ((value, text) in values) {
                val root = TagParser.parseCompoundFully(text)
                val defaultRoot = TagParser.parseCompoundFully(text)
                defaultRoot.remove("components")
                val expectedDefault = draft.componentValue(defaultRoot.toString(), id)
                root.put("audit_unknown", TagParser.parseCompoundFully("{keep:[I;1,2,3]}"))
                val components = (root.get("components") as? net.minecraft.nbt.CompoundTag) ?: net.minecraft.nbt.CompoundTag()
                // Choose a removal marker unrelated to the component under audit.
                val marker = if (id == "minecraft:lore") "minecraft:custom_name" else "minecraft:lore"
                for (alias in listOf(marker, marker.removePrefix("minecraft:"))) {
                    components.remove(alias)
                    components.remove("!$alias")
                }
                components.put("!$marker", net.minecraft.nbt.CompoundTag())
                root.put("components", components)
                val sourceText = root.toString()
                fun preserved(result: String) {
                    val changed = TagParser.parseCompoundFully(result)
                    check(changed.get("audit_unknown") == root.get("audit_unknown")) { "Unknown root field lost: $id" }
                    check(changed.get("count") == root.get("count")) { "Count changed: $id" }
                    val patch = changed.get("components") as net.minecraft.nbt.CompoundTag
                    for (key in components.keySet()) {
                        if (key.removePrefix("!").let { if (':' in it) it else "minecraft:$it" } != id)
                            check(patch.get(key) == components.get(key)) { "Unrelated patch lost: $id / $key" }
                    }
                }
                val set = draft.withComponent(sourceText, id, value)
                preserved(set)
                check(draft.componentValue(set, id) == value)
                check(draft.withComponent(set, id, value) == set) { "Identical patch changed source: $id" }
                setCases += id
                setOperations++
                val reset = draft.withComponent(set, id, null)
                preserved(reset)
                check(draft.componentValue(reset, id) == expectedDefault) { "Reset mismatch: " + id + " expected=" + expectedDefault + " actual=" + draft.componentValue(reset, id) }
                check(draft.withComponent(reset, id, null) == reset) { "Repeated reset changed source: $id" }
                resetCases += id
                resetOperations++
                val removed = runCatching { draft.withoutComponent(set, id) }
                if (removed.isSuccess) {
                    val result = removed.getOrThrow()
                    preserved(result)
                    check(draft.componentValue(result, id) == null)
                    val patch = TagParser.parseCompoundFully(result).get("components") as net.minecraft.nbt.CompoundTag
                    check(patch.get("!$id") == net.minecraft.nbt.CompoundTag())
                    check(draft.withoutComponent(result, id) == result) { "Repeated removal changed source: $id" }
                    val restored = draft.withComponent(result, id, null)
                    preserved(restored)
                    check(draft.componentValue(restored, id) == expectedDefault) { "Reset after removal mismatch: " + id }
                    removeCases += id
                    removeOperations++
                    resetOperations++
                } else {
                    check(removed.exceptionOrNull() is IllegalArgumentException || removed.exceptionOrNull() is IllegalStateException)
                    constraintRejections++
                }
                for (alternative in values.keys.filter { it != value }) {
                    val edit = runCatching { draft.withComponent(set, id, alternative) }
                    if (edit.isSuccess) {
                        val result = edit.getOrThrow()
                        preserved(result)
                        check(draft.componentValue(result, id) == alternative)
                        editCases += id
                        editOperations++
                        break
                    } else {
                        check(edit.exceptionOrNull() is IllegalArgumentException || edit.exceptionOrNull() is IllegalStateException)
                        constraintRejections++
                    }
                }
                if (id in editCases && id in removeCases) break
            }
        }
        for (id in ids.filter { draft.componentEditable(it) }) {
            println("$id cases: set=${id in setCases}, changed-value edit=${id in editCases}, remove=${id in removeCases}, reset=${id in resetCases}")
        }
        check(setCases.isNotEmpty() && editCases.isNotEmpty() && removeCases.isNotEmpty() && resetCases.isNotEmpty())
        println("Successful native mutation operations: set=$setOperations, changed-value edit=$editOperations, remove=$removeOperations, reset=$resetOperations")
        println("Distinct native mutation coverage: set=${setCases.size}, changed-value edit=${editCases.size}, remove=${removeCases.size}, reset=${resetCases.size}; $constraintRejections native constraint rejections")
        // Bootstrap has frozen the global registry. Never unfreeze it to manufacture modded IDs.
        val synthetic = net.minecraft.core.component.DataComponentType.builder<Int>()
            .persistent(com.mojang.serialization.Codec.INT).build()
        val runtimeOnly = net.minecraft.core.component.DataComponentType.builder<Int>()
            .networkSynchronized(net.minecraft.network.codec.ByteBufCodecs.INT).build()
        check(synthetic.codecOrThrow().parse(ops, net.minecraft.nbt.IntTag.valueOf(7)).getOrThrow() == 7)
        check(synthetic.codecOrThrow().encodeStart(ops, 9).getOrThrow() == net.minecraft.nbt.IntTag.valueOf(9))
        check(synthetic.codecOrThrow().parse(ops, net.minecraft.nbt.StringTag.valueOf("invalid")).error().isPresent)
        check(runtimeOnly.codec() == null)
        check(runCatching { draft.withComponent(source, "spotlight:unregistered_fixture", "7") }.isFailure)
        println("Synthetic coverage: isolated persistent codec/runtime-only types only; registered modded Session integration unavailable after frozen bootstrap")
        for (id in ids.filterNot { it in observed }) println("$id: no default fixture; arbitrary-value codec coverage pending")
        check(defaults > 0 && writable + readOnly == ids.size)
        println("ItemComponentRegistryCheck passed: ${ids.size} IDs, $writable writable, $readOnly read-only, $defaults defaults")
    }
}
