package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.CommandInput
import zone.hory.spotlight.platform.FindTargets
import zone.hory.spotlight.platform.worldUnavailable

internal fun registerBlocks() {
    registerCommand("find_blocks", "Find blocks", "Highlight the nearest 1–64 loaded matches; stop through Tasks.", CommandInput.BLOCK, ::worldUnavailable) {
        val args = zone.hory.spotlight.ui.blockSearchArguments(it.text)
        FindTargets.blocks(args.block, args.count ?: 1)
    }
}
