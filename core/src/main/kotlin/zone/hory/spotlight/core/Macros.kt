package zone.hory.spotlight.core

import java.nio.file.Path


data class Macro(val id: String, val name: String, val template: String)
data class MacroArgument(val name: String, val type: MacroArgumentType)
enum class MacroArgumentType { TEXT, NUMBER, PLAYER, LOCATION, ITEM, BLOCK, ENTITY }

object MacroTemplates {
    private const val MAX_LENGTH = 32768
    private val identifier = Regex("[\\p{L}_][\\p{L}\\p{N}_-]{0,63}")
    private val number = Regex("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?")
    private val builtins = setOf("Clipboard", "Look", "LookEntity", "Position", "Player", "Dimension")
    private data class Placeholder(
        val start: Int, val end: Int, val argument: MacroArgument?, val variable: String?,
        val raw: Boolean, val quote: Char?, val quoteStart: Int, val structured: Boolean,
    ) {
        val literal get() = !raw && (variable == "Clipboard" || argument?.type == MacroArgumentType.TEXT)
    }

    fun placeholderOptions(): List<String> = MacroArgumentType.entries.flatMap {
        val type = it.name.lowercase()
        val name = when (it) { MacroArgumentType.TEXT -> "message"; MacroArgumentType.PLAYER -> "target"; else -> type }
        listOf("{Argument=$type}", "{Argument=$name:$type}")
    } + builtins.map { "{$it}" } + listOf("{Clipboard:raw}", "{Argument=message:text:raw}")

    fun arguments(template: String): List<MacroArgument> = parse(template).mapNotNull { it.argument }.distinct()


    fun preview(template: String, arguments: Map<String, String>, variables: Map<String, String> = emptyMap()): String =
        render(template, arguments, variables, preview = true)

    fun expand(template: String, arguments: Map<String, String>, variables: Map<String, String>): String =
        render(template, arguments, variables, preview = false)

    private fun render(template: String, arguments: Map<String, String>, variables: Map<String, String>, preview: Boolean): String {
        val placeholders = parse(template)
        val result = StringBuilder()
        var offset = 0
        for (placeholder in placeholders) {
            result.append(template, offset, placeholder.start)
            val argument = placeholder.argument
            val name = argument?.name ?: placeholder.variable!!
            val value = if (argument != null) arguments[name] else variables[name]
            if (preview && (value == null || value.isEmpty())) {
                result.append(template, placeholder.start, placeholder.end)
                offset = placeholder.end
                continue
            }
            requireNotNull(value) { "Missing macro value: $name" }
            CoreStorage.text(value, "Macro value $name", MAX_LENGTH)
            if (!preview && argument?.type == MacroArgumentType.NUMBER) {
                require(finiteNumber(value)) { "Argument $name must be a finite number" }
            }
            if (!preview && argument?.type == MacroArgumentType.LOCATION) {
                val coordinates = value.trim().split(Regex(" +"))
                require(coordinates.size == 3 && coordinates.all { coordinate ->
                    val suffix = coordinate.drop(1)
                    if (coordinate.startsWith('~') || coordinate.startsWith('^')) {
                        suffix.isEmpty() || finiteNumber(suffix)
                    } else finiteNumber(coordinate)
                } && (coordinates.all { it.startsWith('^') } || coordinates.none { it.startsWith('^') })) {
                    "Argument $name must contain three finite coordinates; local coordinates cannot be mixed"
                }
            }
            val replacement = if (placeholder.literal) literalValue(template, placeholder, value) else value
            require(result.length + replacement.length <= MAX_LENGTH) { "Expanded command exceeds $MAX_LENGTH characters" }
            result.append(replacement)
            offset = placeholder.end
        }
        result.append(template, offset, template.length)
        return result.toString().also { validateCommand(it) }
    }

    private fun literalValue(template: String, placeholder: Placeholder, value: String): String {
        // Greedy message arguments and plain chat do not decode quote escapes.
        val greedy = !template.startsWith('/') || template.startsWith("/say ") || template.startsWith("/me ")
        if (greedy) return value
        val quote = placeholder.quote
        if (quote != null) return buildString {
            for (char in value) {
                if (char == '\\' || char == quote) append('\\')
                append(char)
            }
        }
        throw IllegalArgumentException("Literal macro value requires an unambiguous quoted string; use :raw only for trusted fragments")
    }

    private fun finiteNumber(value: String): Boolean =
        number.matches(value) && value.toDoubleOrNull()?.isFinite() == true

    private fun validateCommand(template: String) {
        CoreStorage.text(template, "Macro command", MAX_LENGTH)
        require(template.isNotBlank() && template != "/" &&
            (!template.startsWith('/') || template.length > 1 && !template[1].isWhitespace())) {
            "Macro must be a chat message or slash command"
        }
    }

    private fun parse(template: String): List<Placeholder> {
        validateCommand(template)
        val result = mutableListOf<Placeholder>()
        val types = linkedMapOf<String, MacroArgumentType>()
        var index = 0
        var quote: Char? = null
        var quoteStart = -1
        var depth = 0
        var escaped = false
        while (index < template.length) {
            val char = template[index]
            if (escaped) { escaped = false; index++; continue }
            if (quote != null && char == '\\') { escaped = true; index++; continue }
            if (char == quote) { quote = null; index++; continue }
            if (quote == null && (char == '"' || char == '\'') &&
                (index == 0 || template[index - 1].isWhitespace() || template[index - 1] in "[{:,=")) {
                quote = char; quoteStart = index; index++; continue
            }
            if (char != '{') {
                if (quote == null) {
                    if (char == '[') depth++
                    if (char == ']' || char == '}') depth--
                }
                index++; continue
            }
            var end = index + 1
            while (end < template.length && template[end] != '{' && template[end] != '}') end++
            val token = template.substring(index + 1, end)
            if (end == template.length || template[end] != '}') {
                require(!token.startsWith("Argument=")) { "Unclosed argument placeholder" }
                if (quote == null) depth++
                index++
                continue
            }
            val raw = token.endsWith(":raw")
            val body = if (raw) token.removeSuffix(":raw") else token
            val argument = if (body.startsWith("Argument=")) {
                val parts = body.removePrefix("Argument=").split(':')
                require(parts.size in 1..2 && identifier.matches(parts[0])) { "Invalid argument placeholder: {$token}" }
                val type = if (parts.size == 2) {
                    MacroArgumentType.entries.firstOrNull { it.name.equals(parts[1], ignoreCase = true) }
                        ?: throw IllegalArgumentException("Unknown macro argument type: ${parts[1]}")
                } else {
                    MacroArgumentType.entries.firstOrNull { it.name.equals(parts[0], ignoreCase = true) }
                        ?: MacroArgumentType.TEXT
                }
                require(types.put(parts[0], type).let { it == null || it == type }) {
                    "Conflicting types for argument: ${parts[0]}"
                }
                MacroArgument(parts[0], type)
            } else null
            val variable = body.takeIf { it in builtins }
            if (argument != null || variable != null) {
                result += Placeholder(index, end + 1, argument, variable, raw, quote, quoteStart, depth != 0)
                index = end + 1
            } else {

                require(quote != null || (!identifier.matches(token) &&
                    !identifier.matches(token.substringBefore('=')))) { "Unknown macro placeholder: {$token}" }
                if (quote == null) depth++
                index++
            }
        }
        val greedy = !template.startsWith('/') || template.startsWith("/say ") || template.startsWith("/me ")
        for (placeholder in result.filter { !greedy && it.literal && it.quote != null }) {
            val end = template.indexOf(placeholder.quote!!, placeholder.quoteStart + 1)
            val authored = buildString {
                var offset = placeholder.quoteStart + 1
                for (part in result.filter { it.start > placeholder.quoteStart && it.start < end }) {
                    append(template, offset, part.start)
                    offset = part.end
                }
                if (end >= offset) append(template, offset, end)
            }
            require(end >= placeholder.end && authored.none { it in "\\{}[]" } &&
                (end + 1 == template.length || template[end + 1].isWhitespace() || template[end + 1] in ",:}]=\"")) {
                "Unsupported nested or ambiguous macro quoting"
            }
        }
        return result
    }
}

class MacroStore(private val path: Path) {
    private var macros = linkedMapOf<String, Macro>()

    init {
        CoreStorage.read(path, "spotlight.macros.1") { input ->
            repeat(CoreStorage.count(input, 1024)) {
                val id = input.readUTF()
                val name = input.readUTF()
                val template = buildString {
                    repeat(CoreStorage.count(input, 32768)) { append(input.readChar()) }
                }
                val macro = Macro(id, name, template)
                validate(macro)
                require(id !in macros) { "Duplicate macro ID: $id" }
                macros[id] = macro
            }
        }
    }

    fun list(): List<Macro> = macros.values.sortedWith(compareBy({ it.name }, { it.id }))

    fun put(macro: Macro) {
        validate(macro)
        val next = LinkedHashMap(macros)
        next[macro.id] = macro
        save(next)
        macros = next
    }

    fun remove(id: String) {
        validateId(id)
        if (id !in macros) return
        val next = LinkedHashMap(macros)
        next.remove(id)
        save(next)
        macros = next
    }

    private fun save(next: Map<String, Macro>) {
        require(next.size <= 1024) { "Too many macros (maximum 1024)" }
        CoreStorage.write(path, "spotlight.macros.1") { output ->
            output.writeInt(next.size)
            for (macro in next.values) {
                output.writeUTF(macro.id)
                output.writeUTF(macro.name)
                output.writeInt(macro.template.length)
                output.writeChars(macro.template)
            }
        }
    }

    private fun validate(macro: Macro) {
        validateId(macro.id)
        CoreStorage.text(macro.name, "Macro name", 128)
        MacroTemplates.arguments(macro.template)
    }

    private fun validateId(id: String) {
        CoreStorage.text(id, "Macro ID", 128)
        require(id != "." && id != ".." && '/' !in id && '\\' !in id) { "Macro ID must not be a path" }
    }
}
