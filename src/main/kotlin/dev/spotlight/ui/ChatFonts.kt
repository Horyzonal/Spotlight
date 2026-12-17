package dev.spotlight.ui

internal enum class ChatFont(val label: String, private val upper: Int, private val lower: Int, private val digits: Int) {
    BOLD("Bold", 0x1D400, 0x1D41A, 0x1D7CE),
    SANS("Sans", 0x1D5A0, 0x1D5BA, 0x1D7E2),
    SANS_BOLD("Sans bold", 0x1D5D4, 0x1D5EE, 0x1D7EC),
    MONOSPACE("Monospace", 0x1D670, 0x1D68A, 0x1D7F6);

    fun convert(text: String): String = buildString {
        for (char in text) {
            val codePoint = when (char) {
                in 'A'..'Z' -> upper + (char - 'A')
                in 'a'..'z' -> lower + (char - 'a')
                in '0'..'9' -> digits + (char - '0')
                else -> null
            }
            if (codePoint == null) append(char) else appendCodePoint(codePoint)
        }
    }
}
