package zone.hory.spotlight.platform

internal fun developerMatches(query: String, vararg fields: String): Boolean =
    query.trim().split(Regex("\\s+")).all { word -> fields.any { it.contains(word, ignoreCase = true) } }

internal fun developerListTarget(selected: Int, size: Int, delta: Int): Int = when {
    size <= 0 -> -1
    selected !in 0 until size -> if (delta < 0) size - 1 else 0
    else -> (selected.toLong() + delta).coerceIn(0L, (size - 1).toLong()).toInt()
}

internal fun developerConflicts(bindings: List<String?>): Map<Int, List<Int>> {
    val groups = bindings.indices.filter { !bindings[it].isNullOrBlank() }.groupBy { bindings[it] }
    return groups.values.filter { it.size > 1 }.flatMap { group ->
        group.map { index -> index to group.filter { it != index } }
    }.toMap()
}

internal fun developerComponentChanges(defaults: Map<String, Any?>, current: Map<String, Any?>): Map<String, String> =
    (defaults.keys + current.keys).sorted().associateWith { key ->
        when {
            key !in defaults -> "Added"
            key !in current -> "Removed"
            defaults[key] != current[key] -> "Modified"
            else -> "Unchanged"
        }
    }

internal fun developerResourceId(input: String): String {
    require(input.length in 1..256) { "Resource ID must contain 1..256 characters" }
    val text = input.trim()
    val namespace = if (':' in text) text.substringBefore(':') else "minecraft"
    val path = text.substringAfter(':', text)
    require(namespace.matches(Regex("[a-z0-9_.-]+")) && path.matches(Regex("[a-z0-9/._-]+"))) {
        "Use namespace:path, e.g. minecraft:textures/block/stone.png or minecraft:lang/en_us.json"
    }
    require(path.split('/').none { it.isEmpty() || it == "." || it == ".." }) { "Resource path cannot contain empty, . or .. segments" }
    return "$namespace:$path"
}

internal fun developerProviderLines(id: String, providers: List<String>, selected: String?): String = buildString {
    appendLine(id)
    appendLine("Providers · low to high priority")
    if (providers.isEmpty()) appendLine("No resource found")
    providers.forEachIndexed { index, provider -> appendLine("${index + 1}. $provider") }
    if (selected != null) appendLine("Selected resource: $selected")
    if (id.substringAfter(':').startsWith("lang/")) appendLine("Language files merge by key; selected file alone does not identify a translation's provider.")
}
