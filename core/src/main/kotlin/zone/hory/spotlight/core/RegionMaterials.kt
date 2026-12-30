package zone.hory.spotlight.core

internal data class MaterialCount(val blocks: Long, val stacks: Long, val remainder: Long, val shulkers: Long)

internal fun regionMaterialCount(x: Long, y: Long, z: Long, stackSize: Int, shell: Boolean = false): MaterialCount {
    require(x > 0 && y > 0 && z > 0 && stackSize in 1..99)
    val volume = Math.multiplyExact(Math.multiplyExact(x, y), z)
    val interior = if (shell) Math.multiplyExact(Math.multiplyExact((x - 2).coerceAtLeast(0), (y - 2).coerceAtLeast(0)), (z - 2).coerceAtLeast(0)) else 0
    val blocks = volume - interior
    val capacity = 27L * stackSize
    return MaterialCount(blocks, blocks / stackSize, blocks % stackSize, blocks / capacity + if (blocks % capacity == 0L) 0 else 1)
}

internal fun regionCloneCountQualifier(mask: String): String =
    if (mask == "masked") " · upper bound; only non-air source blocks are copied" else ""
