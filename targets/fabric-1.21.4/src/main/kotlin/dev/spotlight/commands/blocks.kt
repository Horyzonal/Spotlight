package dev.spotlight.commands

import dev.spotlight.platform.CommandInput
import dev.spotlight.platform.FindTargets
import dev.spotlight.platform.worldUnavailable

internal fun registerBlocks() {
    registerCommand("find_blocks", "Find blocks", "Choose a block and count (1–64); nearest loaded blocks across render distance; stop in Tasks", CommandInput.BLOCK, ::worldUnavailable) {
        val args = dev.spotlight.ui.blockSearchArguments(it.text)
        FindTargets.blocks(args.block, args.count ?: 1)
    }
}
