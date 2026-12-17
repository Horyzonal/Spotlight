package dev.spotlight.ui

fun main() {
    check(ChatFont.BOLD.convert("Az09 ! é 😀") == "𝐀𝐳𝟎𝟗 ! é 😀")
    check(ChatFont.SANS.convert("Az09") == "𝖠𝗓𝟢𝟫")
    check(ChatFont.SANS_BOLD.convert("Az09") == "𝗔𝘇𝟬𝟵")
    check(ChatFont.MONOSPACE.convert("Az09") == "𝙰𝚣𝟶𝟿")
    for (font in ChatFont.entries) {
        check(font.convert("𝐀😀\uD800") == "𝐀😀\uD800")
        check(font.convert("abc").length == 6)
    }
}
