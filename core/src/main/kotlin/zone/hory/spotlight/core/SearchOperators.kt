package zone.hory.spotlight.core

import java.util.Locale

internal data class SearchOperator(val field: String, val value: String, val excluded: Boolean)
internal data class ParsedSearch(val text: String, val operators: List<SearchOperator>, val error: String? = null)

internal object SearchOperators {
    private val token = Regex("(?U)\\S+")
    private val fields = setOf("mod", "tool", "tier", "light", "stack", "durability", "tag", "color", "is")
    private val tools = setOf("pickaxe", "axe", "shovel", "hoe")
    private val namespace = Regex("[a-z0-9_.-]+")
    private val tag = Regex("(?:[a-z0-9_.-]+:)?[a-z0-9_.-]+(?:/[a-z0-9_.-]+)*+")
    private val limits = mapOf("light" to 15, "stack" to 99, "durability" to Int.MAX_VALUE)
    private val numeric = Regex("(?:<=|>=|=|<|>)?([0-9]+)")
    private val comparisons = listOf("<=", ">=", "<", ">", "=")

    private fun field(raw: String) = raw.removePrefix("-").substringBefore(':', "").lowercase(Locale.ROOT)

    fun withoutFilters(query: String): String {
        if (!query.startsWith('!')) return query
        return token.findAll(query.drop(1)).filterNot { field(it.value) in fields }.joinToString(" ") { it.value }
    }

    fun parse(query: String): ParsedSearch {
        if (!query.startsWith('!')) return ParsedSearch(query, emptyList())
        val source = query.drop(1)
        if (source.isBlank()) return ParsedSearch("", emptyList())
        val operators = mutableListOf<SearchOperator>()
        val text = StringBuilder()
        token.findAll(source).forEach { match ->
            val raw = match.value
            val field = field(raw)
            if (field !in fields) {
                text.append(raw).append(' ')
            } else {
                val value = raw.substringAfter(':').lowercase(Locale.ROOT)
                val error = validationError(field, value)
                if (error != null) return ParsedSearch(text.toString().trim(), operators, "$field: $error")
                operators += SearchOperator(field, value, raw.startsWith('-'))
            }
        }
        return ParsedSearch(if (operators.isEmpty()) query else text.toString().trim(), operators)
    }

    private fun validationError(field: String, value: String): String? {
        if (value.isBlank()) return "needs a value"
        val limit = limits[field]
        if (limit != null) {
            val number = numeric.matchEntire(value)?.groupValues?.get(1)?.toIntOrNull() ?: return "invalid number"
            if (number > limit) return "must be between 0 and $limit"
        }
        return when {
            field == "mod" && !namespace.matches(value) -> "invalid namespace"
            field == "tag" && !tag.matches(value) -> "invalid tag"
            field == "tool" && value !in tools -> "supports ${tools.joinToString()}"
            field == "is" && value != "food" && value != "enchanted" -> "supports food or enchanted"
            else -> null
        }
    }

    fun matches(entry: Entry, operators: List<SearchOperator>): Boolean = operators.all { op ->
        val values = entry.searchMetadata
        val found = when (op.field) {
            "mod" -> {
                val id = when {
                    entry.id.startsWith("item:") || entry.id.startsWith("block:") -> entry.itemId ?: entry.id.substringAfter(':')
                    entry.id == entry.itemId || ':' !in entry.id -> entry.itemId
                    else -> null
                }
                !id.isNullOrBlank() && id.substringBefore(':', "minecraft") == op.value
            }
            "tool", "tier", "color", "is" -> "${op.field}:${op.value}" in values
            "light", "stack", "durability" -> {
                val prefix = "${op.field}:"
                values.any { it.startsWith(prefix) && compare(it.substringAfter(':'), op) }
            }
            "tag" -> values.any { metadata ->
                metadata.startsWith("tag:") && metadata.substringAfter(':').split(',').any {
                    val id = it.trim()
                    if (':' in op.value) id == op.value else id.substringAfter(':') == op.value
                }
            }
            else -> false
        }
        found != op.excluded
    }

    private fun compare(actual: String, op: SearchOperator): Boolean {
        val value = actual.toIntOrNull() ?: return false
        if (value !in 0..limits.getValue(op.field)) return false
        val operator = comparisons.firstOrNull(op.value::startsWith) ?: "="
        val expected = op.value.removePrefix(operator).toIntOrNull() ?: return false
        return when (operator) {
            "<" -> value < expected
            ">" -> value > expected
            "<=" -> value <= expected
            ">=" -> value >= expected
            else -> value == expected
        }
    }
}
