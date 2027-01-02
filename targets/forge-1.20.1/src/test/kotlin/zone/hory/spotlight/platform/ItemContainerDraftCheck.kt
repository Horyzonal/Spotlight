package zone.hory.spotlight.platform

import net.minecraft.SharedConstants
import net.minecraft.nbt.*
import net.minecraft.server.Bootstrap
import net.minecraft.world.item.ItemStack

object ItemContainerDraftCheck {
    @JvmStatic fun main(args: Array<String>) {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
        fun decode(text: String): ItemStack {
            ItemNbtInputGuard.validate(text)
            return ItemStack.of(TagParser.parseTag(text)).also {
                require(!it.isEmpty && it.count in 1..it.maxStackSize)
            }
        }
        fun editor(id: String) = ItemContainerDraft(id,
            { text -> ItemContainerDraft.legacyValue(text, id) },
            { text, contents -> ItemContainerDraft.legacyPatch(text, id, contents) }, ::decode)
        fun rejects(action: () -> Any?) { check(runCatching(action).isFailure) }
        val editor = editor("minecraft:container")
        val item = "{id:stone,Count:2b,tag:{keep:1}}"
        val source = "{id:chest,Count:1b,tag:{outer:1,BlockEntityTag:{keep:2,Items:[{id:stone,Count:2b,Slot:7b,tag:{keep:1}}]}}}"
        check(editor.validated(source) == source)
        check(editor.withCount(item, 2) == item)
        check(editor.replace(source, 7, editor.item(source, 7)) == source)
        check(editor.move(source, 7, 7) == source)
        check(editor.facts(source).contains("1/27 usable occupied"))
        check(editor.entries(source).single().slot == 7)
        val changed = editor.replace(source, 7, editor.withCount(item, 3))
        check(editor.preview(editor.item(changed, 7)!!).count == 3)
        check(editor.item(changed, 7)!!.contains("keep"))
        check(editor.item(editor.move(changed, 7, 26), 26) != null)
        check(TagParser.parseTag(changed).getCompound("tag").getInt("outer") == 1)
        check(TagParser.parseTag(changed).getCompound("tag").getCompound("BlockEntityTag").getInt("keep") == 2)
        rejects { editor.entries(source.replace("Slot:7b", "Slot:7b},{id:stone,Count:1b,Slot:7b")) }
        val overflow = source.replace("Slot:7b", "Slot:-1b")
        check(editor.entries(overflow).single().slot == 255)
        check(editor.entries(editor.validated(overflow)).single().slot == 255)
        check(editor.slotCount(overflow) == 256)
        check(editor.validated(overflow) == overflow)
        check(editor.facts(overflow).contains("1 preserved overflow"))
        val recovered = editor.move(overflow, 255, 0)
        check(editor.item(recovered, 255) == null)
        check(editor.item(recovered, 0) == editor.item(overflow, 255))
        rejects { editor.move(source, 7, 27) }
        rejects { editor.withCount(item, 0) }
        rejects { editor.withCount(item, 65) }
        check(editor.entries(source.replace("Slot:7b", "Slot:27b")).single().slot == 27)
        rejects { editor.preview("{a:".repeat(100) + "0" + "}".repeat(100)) }
        val bundle = editor("minecraft:bundle_contents")
        val empty = "{id:bundle,Count:1b}"
        val full = bundle.replace(empty, 0, editor.withCount(item, 64))
        rejects { bundle.replace(full, 1, item) }
        check(bundle.entries(full).size == 1)
        val projectiles = editor("minecraft:charged_projectiles")
        val crossbow = "{id:crossbow,Count:1b,tag:{keep:1}}"
        val loaded = projectiles.replace(crossbow, 0, "{id:arrow,Count:1b}")
        check(projectiles.entries(loaded).size == 1)
        check(TagParser.parseTag(loaded).getCompound("tag").getBoolean("Charged"))
        val cleared = projectiles.replace(loaded, 0, null)
        check(!TagParser.parseTag(cleared).getCompound("tag").getBoolean("Charged"))
        check(TagParser.parseTag(cleared).getCompound("tag").getInt("keep") == 1)
        rejects { editor.entries("{id:stone,Count:1b}") }
        rejects { editor.preview("{id:stone,Count:257}") }
        rejects { editor.preview("{id:stone,Count:1.5d}") }
        val ordered = editor("minecraft:charged_projectiles")
        val first = ordered.replace("{id:crossbow,Count:1b}", 0, """{id:"minecraft:arrow",Count:1b}""")
        val second = ordered.replace(first, 1, """{id:"minecraft:stone",Count:1b}""")
        val reordered = ordered.move(second, 1, 0)
        check(ordered.preview(ordered.item(reordered, 0)!!).item == net.minecraft.world.item.Items.STONE)
        check(ordered.preview(ordered.item(second, 0)!!).item == net.minecraft.world.item.Items.ARROW)
        rejects { ordered.move(second, 0, 2) }
        rejects { ordered.replace(second, 3, """{id:"minecraft:arrow",Count:1b}""") }
        rejects { editor.entries("{id:chest,Count:1b,tag:{BlockEntityTag:{Items:[" + List(257) { "{id:stone,Count:1b,Slot:0b}" }.joinToString(",") + "]}}}") }
        rejects { editor.preview("{id:stone,padding:\"" + "a".repeat(32768) + "\"}") }
        val nestedParent = editor.replace("{id:chest,Count:1b}", 0, source)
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
        rejects { guarded.withCount("{id:chest,Count:1b,tag:{BlockEntityTag:{Items:[{Slot:0b,id:stone,Count:1.5d}]}}}", 2) }
        check(decodes == 0)
        val fallback = ItemContainerDraft("minecraft:container", { "[]" }, { text, _ -> text }, ::decode)
        check(fallback.slotCount("{id:'example:storage'}") == 256)
        check(fallback.capacityDescription("{id:'minecraft:stone'}").contains("no storage behavior implied"))
        val overflowEntries = editor.entries(editor.validated(overflow))
        check(overflowEntries.single().item == editor.entries(overflow).single().item)
        val dirt = "{id:dirt,Count:1b}"
        val fresh = editor.withItems("{id:chest,Count:1b,tag:{BlockEntityTag:{}}}",
            mapOf(0 to item, 26 to dirt), preserveItemText = true)
        check(editor.entries(editor.validated(fresh)).map { it.slot } == listOf(0, 26))
        check(editor.preview(editor.item(fresh, 0)!!).count == 2)
        check(editor.preview(editor.item(fresh, 26)!!).item == net.minecraft.world.item.Items.DIRT)
        val batchSource = source.replace("Items:[", "Items:[{id:dirt,Count:1b,Slot:0b,extra:'dirt'},{id:dirt,Count:1b,Slot:-1b,hidden:1},").replace("Slot:7b", "Slot:7b,extra:'keep'")
        val batchSnapshot = editor.entries(batchSource)
        check(editor.withItems(batchSource, emptyMap()) === batchSource)
        check(editor.withItems(batchSource, mapOf(7 to editor.item(batchSource, 7))) === batchSource)
        val encodedStone = "{id:'minecraft:stone',Count:2b,tag:{keep:1}}"
        check(editor.withItems(batchSource, mapOf(7 to encodedStone)) === batchSource)
        val swapped = editor.withItems(batchSource, linkedMapOf(7 to editor.item(batchSource, 0), 0 to encodedStone))
        check(editor.item(swapped, 0) == editor.item(batchSource, 7))
        check(editor.item(swapped, 7) == editor.item(batchSource, 0))
        check(editor.entries(swapped).first { it.slot == 0 }.wrapper.contains("keep"))
        check(editor.entries(swapped).first { it.slot == 7 }.wrapper.contains("dirt"))
        check(editor.entries(swapped).first { it.slot == 255 } == batchSnapshot.first { it.slot == 255 })
        val rawSource = source.replace("Count:2b", "unknown:42,Count:2b")
        val rawCounted = editor.withItems(rawSource, mapOf(7 to item.replace("Count:2b", "Count:3b")))
        check(editor.item(rawCounted, 7)!!.contains("unknown:42"))
        check(editor.preview(editor.item(rawCounted, 7)!!).count == 3)
        val replaced = editor.withItems(batchSource, mapOf(7 to "{id:arrow,Count:1b}"))
        check(editor.entries(replaced).first { it.slot == 7 }.wrapper.contains("extra"))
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
        val countsSource = batchSource.replace("id:dirt,Count:1b,Slot:0b", "id:stone,Count:3b,Slot:0b,tag:{keep:1}")
        val countsSwapped = editor.withItems(countsSource, mapOf(0 to editor.item(countsSource, 7), 7 to editor.item(countsSource, 0)))
        check(editor.entries(countsSwapped).first { it.slot == 0 }.wrapper.contains("keep"))
        check(editor.entries(countsSwapped).first { it.slot == 7 }.wrapper.contains("dirt"))
        val recoveredBatch = editor.withItems(overflow, mapOf(255 to null, 0 to editor.item(overflow, 255)))
        check(editor.entries(recoveredBatch).single().slot == 0)
        check(editor.item(recoveredBatch, 0) == editor.item(overflow, 255))
        rejects { editor.withItems(batchSource, linkedMapOf(7 to null, 0 to "{bad:")) }
        rejects { editor.withItems(source, mapOf(-1 to null)) }
        rejects { editor.withItems(source, mapOf(256 to null)) }
        rejects { editor.withItems(source, mapOf(27 to dirt)) }
        rejects { editor.withItems(source, mapOf(7 to item.replace("Count:2b", "Count:65b"))) }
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
        val atomic = ItemContainerDraft("minecraft:container", { ItemContainerDraft.legacyValue(it, "minecraft:container") },
            { text, contents -> batchPatches++; ItemContainerDraft.legacyPatch(text, "minecraft:container", contents) }, ::decode)
        atomic.withItems(batchSource, mapOf(7 to dirt, 0 to editor.item(batchSource, 7)))
        check(batchPatches == 1)
        rejects { atomic.withItems(batchSource, linkedMapOf(7 to null, 0 to "{bad:")) }
        check(batchPatches == 1 && editor.entries(batchSource) == batchSnapshot)
        println("ItemContainerDraftCheck legacy passed")
    }
}
