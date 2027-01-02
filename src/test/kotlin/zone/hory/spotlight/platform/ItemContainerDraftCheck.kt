package zone.hory.spotlight.platform

import net.minecraft.SharedConstants
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.data.registries.VanillaRegistries
import net.minecraft.nbt.*
import net.minecraft.server.Bootstrap
import net.minecraft.world.item.ItemStack

object ItemContainerDraftCheck {
    @JvmStatic fun main(args: Array<String>) {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
        val registries = VanillaRegistries.createWorldLookup()
        BuiltInRegistries.DATA_COMPONENT_INITIALIZERS.build(registries).forEach { it.apply() }
        val ops = registries.createSerializationContext(NbtOps.INSTANCE)
        fun decode(text: String): ItemStack {
            ItemNbtInputGuard.validate(text)
            return ItemStack.CODEC.parse(ops, TagParser.parseCompoundFully(text)).getOrThrow().also {
                require(!it.isEmpty && it.count in 1..it.maxStackSize)
                ItemStack.validateStrict(it).getOrThrow()
            }
        }
        val backend = ItemNbtEditor.ItemComponentDraft(ops, ::decode)
        fun editor(id: String) = ItemContainerDraft(id, { backend.componentValue(it, id) },
            { text, contents -> backend.withComponent(text, id, contents) }, ::decode)
        fun rejects(action: () -> Any?) { check(runCatching(action).isFailure) }
        val editor = editor("minecraft:container")
        val item = """{id:"minecraft:stone",count:2,components:{"minecraft:custom_data":{keep:[I;1,2]}}}"""
        val source = """{id:"minecraft:chest",count:1,components:{"minecraft:custom_data":{outer:1},"minecraft:container":[{slot:7,item:$item,extra:"keep"}]}}"""
        check(editor.validated(source) == source)
        check(editor.withCount(item, 2) == item)
        check(editor.replace(source, 7, editor.item(source, 7)) == source)
        check(editor.move(source, 7, 7) == source)
        check(editor.facts(source).contains("1/27 usable occupied"))
        check(editor.entries(source).single().slot == 7)
        val unsorted = source.replace("[{slot:7", "[{slot:20,item:{id:'minecraft:dirt',count:1}},{slot:7")
        check(editor.validated(unsorted) == unsorted)
        val editedUnsorted = editor.replace(unsorted, 7, editor.withCount(item, 3))
        check(editor.entries(editedUnsorted).map { it.slot } == listOf(20, 7))
        val opening = TagParser.parseCompoundFully(source)
        val countedOuter = editor.replace(source, 7, editor.withCount(item, 3))
        check((TagParser.parseCompoundFully(countedOuter).get("components") as CompoundTag).get("minecraft:custom_data") ==
            (opening.get("components") as CompoundTag).get("minecraft:custom_data"))
        val counted = editor.replace(source, 7, editor.withCount(item, 3))
        check(editor.preview(editor.item(counted, 7)!!).count == 3)
        check(editor.item(counted, 7)!!.contains("keep"))
        check(editor.entries(counted).single().wrapper.contains("extra"))
        rejects { editor.move(counted, 7, 255) }
        val overflow = source.replace("slot:7", "slot:255")
        check(editor.slotCount(overflow) == 256)
        check(editor.validated(overflow) == overflow)
        check(editor.facts(overflow).contains("1 preserved overflow"))
        val recovered = editor.move(overflow, 255, 0)
        check(editor.item(recovered, 255) == null)
        check(editor.item(recovered, 0) == editor.item(overflow, 255))
        check(editor.entries(editor.validated(overflow)).single().slot == 255)
        val moved = editor.move(counted, 7, 26)
        check(editor.item(moved, 7) == null && editor.item(moved, 26) != null)
        check(editor.entries(editor.replace(moved, 26, null)).isEmpty())
        rejects { editor.move(source, 7, 256) }
        rejects { editor.withCount(item, 0) }
        rejects { editor.withCount(item, 65) }
        rejects { editor.entries(source.replace("slot:7", "slot:256")) }
        rejects { editor.entries(source.replace("slot:7", "slot:7.5d")) }
        rejects { editor.preview(item.replace("count:2", "count:1.5d")) }
        rejects { editor.preview(item.replace("count:2", "count:257")) }
        rejects { editor.entries(source.replace("slot:7,item:$item,extra:\"keep\"", "slot:7,item:$item},{slot:7,item:$item")) }
        rejects { editor.preview("{a:".repeat(100) + "0" + "}".repeat(100)) }
        val bundle = editor("minecraft:bundle_contents")
        val empty = """{id:"minecraft:bundle",count:1}"""
        val full = bundle.replace(empty, 0, editor.withCount(item, 64))
        rejects { bundle.replace(full, 1, item) }
        check(bundle.entries(full).size == 1)
        val projectiles = editor("minecraft:charged_projectiles")
        val crossbow = """{id:"minecraft:crossbow",count:1}"""
        val loaded = projectiles.replace(crossbow, 0, """{id:"minecraft:arrow",count:1}""")
        check(projectiles.entries(loaded).size == 1)
        check(editor.preview(item).count == 2) // Source immutable; no player/menu objects exist here.
        val ordered = editor("minecraft:charged_projectiles")
        val first = ordered.replace("""{id:"minecraft:crossbow",count:1}""", 0, """{id:"minecraft:arrow",count:1}""")
        val second = ordered.replace(first, 1, """{id:"minecraft:stone",count:1}""")
        val reordered = ordered.move(second, 1, 0)
        check(ordered.preview(ordered.item(reordered, 0)!!).item == net.minecraft.world.item.Items.STONE)
        check(ordered.preview(ordered.item(second, 0)!!).item == net.minecraft.world.item.Items.ARROW)
        rejects { ordered.move(second, 0, 2) }
        rejects { ordered.replace(second, 3, """{id:"minecraft:arrow",count:1}""") }
        rejects { editor.entries("""{id:"minecraft:chest",count:1,components:{"minecraft:container":[""" + List(257) { """{slot:0,item:{id:"minecraft:stone",count:1}}""" }.joinToString(",") + "]}}") }
        rejects { editor.preview("{id:stone,padding:\"" + "a".repeat(32768) + "\"}") }
        val nestedParent = editor.replace("""{id:"minecraft:chest",count:1}""", 0, source)
        val childOpening = editor.item(nestedParent, 0)!!
        val editedChild = editor.replace(childOpening, 7, editor.withCount(item, 4))
        // Child edits remain isolated until the parent explicitly accepts their returned draft.
        check(editor.preview(editor.item(editor.item(nestedParent, 0)!!, 7)!!).count == 2)
        val acceptedChild = editor.replace(nestedParent, 0, editedChild)
        check(editor.preview(editor.item(editor.item(acceptedChild, 0)!!, 7)!!).count == 4)
        rejects { editor.preview("{id:stone,padding:\"" + "é".repeat(18000) + "\"}") }
        val snapshot = editor.entries(source)
        rejects { editor.replace(source, 7, "{bad:") }
        check(editor.entries(source) == snapshot)
        val preview = editor.preview(item)
        preview.count = 1
        check(editor.preview(item).count == 2)
        check(editor.usableSlots(source) == 27)
        check(editor.slotCount(source) == 27)
        check(editor.usableSlots("{id:'minecraft:hopper'}") == 5)
        check(editor.usableSlots("{id:'minecraft:dropper'}") == 9)
        check(editor.usableSlots("{id:'minecraft:furnace'}") == 3)
        check(editor.usableSlots("{id:'example:storage'}") == null)
        check(editor.usableSlots("{id:'minecraft:stone'}") == null)
        check(bundle.usableSlots(empty) == null)
        check(projectiles.usableSlots(crossbow) == null)
        rejects { editor.withCount("{id:stone,padding:" + "{a:".repeat(40) + "0" + "}".repeat(40) + "}", 1) }
        var decodes = 0
        val guarded = ItemContainerDraft("minecraft:container", { "[]" }, { text, _ -> text }, {
            decodes++; error("Decoder must not run for rejected structure")
        })
        val deep = "{id:stone,padding:" + "{a:".repeat(40) + "0" + "}".repeat(40) + "}"
        rejects { guarded.preview(deep) }
        rejects { guarded.withCount(deep, 2) }
        rejects { guarded.withCount("""{id:"minecraft:stone",count:1,components:{"minecraft:container":[{slot:0,item:{id:"minecraft:stone",count:1.5d}}]}}""", 2) }
        check(decodes == 0)
        val fallback = ItemContainerDraft("minecraft:container", { "[]" }, { text, _ -> text }, ::decode)
        check(fallback.slotCount("{id:'example:storage'}") == 256)
        check(fallback.capacityDescription("{id:'minecraft:stone'}").contains("no storage behavior implied"))
        val overflowEntries = editor.entries(editor.validated(overflow))
        check(overflowEntries.single().item == editor.entries(overflow).single().item)
        check(overflowEntries.single().wrapper.contains("extra"))
        val unknown = source.replace("minecraft:chest", "minecraft:stone")
        check(editor.entries(editor.move(unknown, 7, 255)).single().slot == 255)
        val dirt = """{id:"minecraft:dirt",count:1}"""
        val fresh = editor.withItems("""{id:"minecraft:chest",count:1,components:{}}""",
            mapOf(0 to item, 26 to dirt), preserveItemText = true)
        check(editor.entries(editor.validated(fresh)).map { it.slot } == listOf(0, 26))
        check(editor.preview(editor.item(fresh, 0)!!).count == 2)
        check(editor.preview(editor.item(fresh, 26)!!).item == net.minecraft.world.item.Items.DIRT)
        check(TagParser.parseCompoundFully("{}").isEmpty)
        val batchSource = source.replace("[{slot:7", "[{slot:0,item:$dirt,extra:'dirt'},{slot:255s,item:$dirt,hidden:1},{slot:7")
        val batchSnapshot = editor.entries(batchSource)
        check(editor.withItems(batchSource, emptyMap()) === batchSource)
        check(editor.withItems(batchSource, mapOf(7 to editor.item(batchSource, 7))) === batchSource)
        val encodedStone = editor.item(batchSource, 7)!!.replace("minecraft:stone", "stone")
        check(editor.withItems(batchSource, mapOf(7 to encodedStone)) === batchSource)
        val swapped = editor.withItems(batchSource, linkedMapOf(7 to editor.item(batchSource, 0), 0 to encodedStone))
        check(editor.item(swapped, 0) == editor.item(batchSource, 7))
        check(editor.item(swapped, 7) == editor.item(batchSource, 0))
        check(editor.entries(swapped).first { it.slot == 0 }.wrapper.contains("keep"))
        check(editor.entries(swapped).first { it.slot == 7 }.wrapper.contains("dirt"))
        check(editor.entries(swapped).first { it.slot == 255 } == batchSnapshot.first { it.slot == 255 })
        val rawSource = source.replace("count:2", "unknown:42,count:2")
        val rawCounted = editor.withItems(rawSource, mapOf(7 to item.replace("count:2", "count:3")))
        check(editor.item(rawCounted, 7)!!.contains("unknown:42"))
        check(editor.preview(editor.item(rawCounted, 7)!!).count == 3)
        val opaqueEdit = editor.item(rawSource, 7)!!.replace("unknown:42", "unknown:99")
        check(editor.withItems(rawSource, mapOf(7 to opaqueEdit)) === rawSource)
        val opaqueChanged = editor.withItems(rawSource, mapOf(7 to opaqueEdit), preserveItemText = true)
        check(editor.item(opaqueChanged, 7) == opaqueEdit)
        val preservedSwap = editor.withItems(batchSource,
            mapOf(7 to editor.item(batchSource, 0), 0 to editor.item(batchSource, 7)), preserveItemText = true)
        check(editor.entries(preservedSwap) == editor.entries(swapped))
        val splitRaw = editor.withCount(editor.item(rawSource, 7)!!, 1)
        val splitLeft = splitRaw.replace("unknown:42", "unknown:101")
        val splitRight = splitRaw.replace("unknown:42", "unknown:102")
        val split = editor.withItems(rawSource, mapOf(7 to splitLeft, 8 to splitRight), preserveItemText = true)
        check(editor.item(split, 7) == splitLeft && editor.item(split, 8) == splitRight)
        check(editor.preview(editor.item(split, 7)!!).count == 1 && editor.preview(editor.item(split, 8)!!).count == 1)
        rejects { editor.withItems(rawSource, mapOf(7 to "{bad:"), preserveItemText = true) }
        check(editor.item(rawSource, 7)!!.contains("unknown:42"))
        val replaced = editor.withItems(source, mapOf(7 to dirt))
        check(editor.entries(replaced).single().wrapper.contains("extra"))
        val countsSource = batchSource.replace("slot:0,item:$dirt", "slot:0,item:${editor.withCount(item, 3)}")
        val countsSwapped = editor.withItems(countsSource, mapOf(0 to editor.item(countsSource, 7), 7 to editor.item(countsSource, 0)))
        check(editor.entries(countsSwapped).first { it.slot == 0 }.wrapper.contains("keep"))
        check(editor.entries(countsSwapped).first { it.slot == 7 }.wrapper.contains("dirt"))
        val recoveredBatch = editor.withItems(overflow, mapOf(255 to null, 0 to editor.item(overflow, 255)))
        check(editor.entries(recoveredBatch).single().slot == 0)
        check(editor.entries(recoveredBatch).single().wrapper.contains("extra"))
        rejects { editor.withItems(batchSource, linkedMapOf(7 to null, 0 to "{bad:")) }
        rejects { editor.withItems(source, mapOf(-1 to null)) }
        rejects { editor.withItems(source, mapOf(256 to null)) }
        rejects { editor.withItems(source, mapOf(27 to dirt)) }
        rejects { editor.withItems(source, mapOf(7 to item.replace("count:2", "count:65"))) }
        check(editor.entries(batchSource) == batchSnapshot)
        // Adding first would temporarily overfill; only the final bundle is validated.
        val transferred = bundle.withItems(full, linkedMapOf(1 to bundle.item(full, 0), 0 to null))
        check(bundle.entries(transferred) == bundle.entries(full))
        rejects { bundle.withItems(full, mapOf(1 to dirt)) }
        val compacted = ordered.withItems(second, linkedMapOf(2 to ordered.item(second, 0), 0 to null, 1 to null))
        check(ordered.entries(compacted).single().slot == 0)
        check(ordered.item(compacted, 0) == ordered.item(second, 0))
        check(ordered.withItems(second, mapOf(255 to null)) === second)
        val appended = ordered.withItems(second, linkedMapOf(3 to ordered.item(second, 0), 2 to dirt))
        check(ordered.entries(appended).map { it.slot } == listOf(0, 1, 2, 3))
        check(ordered.entries(appended).take(2) == ordered.entries(second))
        check(ordered.preview(ordered.item(appended, 2)!!).item == net.minecraft.world.item.Items.DIRT)
        check(ordered.item(appended, 3) == ordered.item(second, 0))
        val gapped = ordered.withItems(second, linkedMapOf(255 to ordered.item(second, 0), 3 to null, 4 to dirt))
        check(ordered.entries(gapped) == ordered.entries(appended))
        rejects { ordered.withItems(second, mapOf(-1 to null)) }
        rejects { ordered.withItems(second, mapOf(256 to null)) }
        var batchPatches = 0
        val atomic = ItemContainerDraft("minecraft:container", { backend.componentValue(it, "minecraft:container") },
            { text, contents -> batchPatches++; backend.withComponent(text, "minecraft:container", contents) }, ::decode)
        atomic.withItems(batchSource, mapOf(7 to dirt, 0 to editor.item(batchSource, 7)))
        check(batchPatches == 1)
        rejects { atomic.withItems(batchSource, linkedMapOf(7 to null, 0 to "{bad:")) }
        check(batchPatches == 1 && editor.entries(batchSource) == batchSnapshot)
        println("ItemContainerDraftCheck passed")
    }
}
