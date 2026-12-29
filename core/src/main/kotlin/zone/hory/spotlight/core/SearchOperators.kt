package zone.hory.spotlight.core

import java.util.Locale

internal data class SearchOperator(val field: String, val value: String, val excluded: Boolean)
internal data class ParsedSearch(val text: String, val operators: List<SearchOperator>, val error: String? = null)

internal object SearchOperators {
    private val token = Regex("\\S+")
    private val fields = setOf("mod", "tool", "tier", "light", "stack", "durability", "tag", "color", "is")
    private val numeric = Regex("(?:<=|>=|=|<|>)?\\d+(?:\\.\\d+)?")

    fun parse(query: String): ParsedSearch {
        if (!query.startsWith('!')) return ParsedSearch(query, emptyList())
        val source = query.drop(1).trimStart()
        val operators = mutableListOf<SearchOperator>()
        val text = StringBuilder()
        token.findAll(source).forEach { match ->
            val raw = match.value
            val negative = raw.startsWith('-')
            val body = if (negative) raw.drop(1) else raw
            val separator = body.indexOf(':')
            val field = if (separator > 0) body.substring(0, separator).lowercase(Locale.ROOT) else ""
            if (field !in fields) {
                text.append(raw).append(' ')
            } else {
                val value = body.substring(separator + 1).lowercase(Locale.ROOT)
                if (value.isBlank()) return ParsedSearch(text.toString().trim(), operators, "$field: needs a value")
                if (field in setOf("light", "stack", "durability") && !numeric.matches(value))
                    return ParsedSearch(text.toString().trim(), operators, "$field: invalid number")
                if (field == "light" && value.removePrefix("<=").removePrefix(">=").removePrefix("<").removePrefix(">").removePrefix("=").toDoubleOrNull()?.let { it !in 0.0..15.0 } == true)
                    return ParsedSearch(text.toString().trim(), operators, "light: must be between 0 and 15")
                if (field == "is" && value !in setOf("food", "enchanted"))
                    return ParsedSearch(text.toString().trim(), operators, "is: supports food or enchanted")
                operators += SearchOperator(field, value, negative)
            }
        }
        return ParsedSearch(text.toString().trim(), operators)
    }

    fun matches(entry: Entry, operators: List<SearchOperator>): Boolean = operators.all { op ->
        val values = entry.searchMetadata
        val found = when (op.field) {
            "mod" -> {
                val id = entry.itemId ?: entry.id.substringAfter(':', "minecraft")
                val separator = id.indexOf(':')
                (if (separator < 0) "minecraft" else id.substring(0, separator)) == op.value
            }
            "tool" -> values.any { it.startsWith("tool:") && op.value in it.removePrefix("tool:") }
            "tier" -> values.any { it == "tier:${op.value}" }
            "light" -> values.any { it.startsWith("light:") && compare(it.removePrefix("light:"), op.value) }
            "stack" -> values.any { it.startsWith("stack:") && compare(it.removePrefix("stack:"), op.value) }
            "durability" -> values.any { it.startsWith("durability:") && compare(it.removePrefix("durability:"), op.value) }
            "tag" -> values.any { it.startsWith("tag:") && op.value in it.removePrefix("tag:").split(',') }
            "color" -> values.any { it.startsWith("color:") && op.value in it.removePrefix("color:") }
            "is" -> values.any { it == "is:${op.value}" }
            else -> false
        }
        found != op.excluded
    }

    private fun compare(actual: String, expression: String): Boolean {
        val operator = listOf("<=", ">=", "<", ">", "=").firstOrNull(expression::startsWith) ?: "="
        val expected = expression.removePrefix(operator).toDoubleOrNull() ?: return false
        val value = actual.toDoubleOrNull() ?: return false
        return when (operator) {
            "<" -> value < expected
            ">" -> value > expected
            "<=" -> value <= expected
            ">=" -> value >= expected
            else -> value == expected
        }
    }
}
