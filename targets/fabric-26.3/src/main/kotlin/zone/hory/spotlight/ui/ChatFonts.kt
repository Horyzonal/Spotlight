package zone.hory.spotlight.ui

import net.minecraft.client.gui.screens.Screen

internal class ChatFontScreen(parent: Screen, private val selected: ChatFont, private val choose: (ChatFont) -> Unit) :
    StorageScreen(parent, "Choose Unicode font") {
    override fun build() {
        ChatFont.entries.forEach { font ->
            row("${if (font == selected) "✓ " else ""}${font.label}") {
                choose(font)
                onClose()
            }
            var line = ""
            for (word in font.convert("The quick brown fox jumps over the lazy dog").split(' ')) {
                val next = if (line.isEmpty()) word else "$line $word"
                if (line.isNotEmpty() && this.font.width(next) > minOf(360, width - left - 4)) {
                    text(line)
                    line = word
                } else line = next
            }
            if (line.isNotEmpty()) text(line)
        }
        row("Back") { onClose() }
    }
}

internal enum class ChatFont(val label: String, private val upper: Int = 0, private val lower: Int = 0, private val digits: Int = 0,
                             private val replacements: String = "", private val exceptions: Map<Char, Int> = emptyMap()) {
    NORMAL("Normal"),
    SUPERSCRIPT("Superscript", replacements = "ᴬᴮꟲᴰᴱꟳᴳᴴᴵᴶᴷᴸᴹᴺᴼᴾ-ᴿ-ᵀᵁⱽᵂ---|ᵃᵇᶜᵈᵉᶠᵍʰⁱʲᵏˡᵐⁿᵒᵖ-ʳˢᵗᵘᵛʷˣʸᶻ|⁰¹²³⁴⁵⁶⁷⁸⁹"),
    SUBSCRIPT("Subscript", replacements = "--------------------------|ₐ---ₑ-----ₖₗₘₙₒₚ-ᵣₛₜᵤᵥ-ₓ--|₀₁₂₃₄₅₆₇₈₉"),
    CIRCLED("Circled", 0x24B6, 0x24D0, replacements = "||⓪①②③④⑤⑥⑦⑧⑨"),
    NEGATIVE_CIRCLED("Negative circled", 0x1F150, 0x1F150),
    SQUARED("Squared", 0x1F130, 0x1F130),
    NEGATIVE_SQUARED("Negative squared", 0x1F170, 0x1F170),
    REGIONAL_INDICATOR("Regional indicator", 0x1F1E6, 0x1F1E6),
    INVERTED("Inverted", replacements = "∀𐐒ƆᗡƎℲ⅁HIſꓘ˥WNOԀΌᴚS⊥∩ΛMX⅄Z|ɐqɔpǝɟƃɥᴉɾʞןɯnodbɹsʇnʌʍxʎz|0ƖᄅƐㄣϛ9ㄥ86"),
    FULLWIDTH("Fullwidth", 0xFF21, 0xFF41, 0xFF10),
    SMALL_CAPS("Small caps", exceptions = mapOf(
        'a' to 0x1D00, 'b' to 0x0299, 'c' to 0x1D04, 'd' to 0x1D05, 'e' to 0x1D07,
        'f' to 0xA730, 'g' to 0x0262, 'h' to 0x029C, 'i' to 0x026A, 'j' to 0x1D0A,
        'k' to 0x1D0B, 'l' to 0x029F, 'm' to 0x1D0D, 'n' to 0x0274, 'o' to 0x1D0F,
        'p' to 0x1D18, 'r' to 0x0280, 's' to 0xA731, 't' to 0x1D1B, 'u' to 0x1D1C,
        'v' to 0x1D20, 'w' to 0x1D21, 'y' to 0x028F, 'z' to 0x1D22)),
    BRACKETED("Bracketed", lower = 0x249C),
    BOLD("Bold", 0x1D400, 0x1D41A, 0x1D7CE),
    ITALIC("Italic", 0x1D434, 0x1D44E, exceptions = mapOf('h' to 0x210E)),
    BOLD_ITALIC("Bold italic", 0x1D468, 0x1D482),
    SCRIPT("Script", 0x1D49C, 0x1D4B6, exceptions = mapOf(
        'B' to 0x212C, 'E' to 0x2130, 'F' to 0x2131, 'H' to 0x210B, 'I' to 0x2110,
        'L' to 0x2112, 'M' to 0x2133, 'R' to 0x211B, 'e' to 0x212F, 'g' to 0x210A, 'o' to 0x2134)),
    BOLD_SCRIPT("Bold script", 0x1D4D0, 0x1D4EA),
    DOUBLE_STRUCK("Double struck", 0x1D538, 0x1D552, 0x1D7D8, exceptions = mapOf(
        'C' to 0x2102, 'H' to 0x210D, 'N' to 0x2115, 'P' to 0x2119, 'Q' to 0x211A, 'R' to 0x211D, 'Z' to 0x2124)),
    BOLD_FRAKTUR("Bold fraktur", 0x1D56C, 0x1D586),
    SANS("Sans", 0x1D5A0, 0x1D5BA, 0x1D7E2),
    SANS_BOLD("Sans bold", 0x1D5D4, 0x1D5EE, 0x1D7EC),
    MONOSPACE("Monospace", 0x1D670, 0x1D68A, 0x1D7F6),
    SCRIBBLE("Scribble"),
    BIG_SCRIPT("Big script", 0x1D4D0, 0x1D4EA);

    fun convert(text: String): String = buildString {
        val groups = replacements.split('|')
        for (char in text) {
            val (base, index, group) = when (char) {
                in 'A'..'Z' -> Triple(upper, char - 'A', 0)
                in 'a'..'z' -> Triple(lower, char - 'a', 1)
                in '0'..'9' -> Triple(digits, char - '0', 2)
                else -> Triple(0, 0, -1)
            }
            val mapped = if (group >= 0) groups.getOrNull(group)?.codePoints()?.toArray()?.getOrNull(index) else null
            val codePoint = exceptions[char] ?: mapped?.takeUnless { it == '-'.code } ?: if (base != 0) base + index else null
            if (codePoint == null) append(char) else appendCodePoint(codePoint)
            if (this@ChatFont == SCRIBBLE && (char in 'A'..'Z' || char in 'a'..'z')) append('\u0338')
        }
    }
}
