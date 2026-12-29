package zone.hory.spotlight.ui

fun main() {
    check(ChatFont.BOLD.convert("Az09 ! é 😀") == "𝐀𝐳𝟎𝟗 ! é 😀")
    check(ChatFont.SANS.convert("Az09") == "𝖠𝗓𝟢𝟫")
    check(ChatFont.SANS_BOLD.convert("Az09") == "𝗔𝘇𝟬𝟵")
    check(ChatFont.MONOSPACE.convert("Az09") == "𝙰𝚣𝟶𝟿")
    check(ChatFont.NORMAL.convert("abc 😀") == "abc 😀")
    check(ChatFont.ITALIC.convert("h") == "ℎ")
    check(ChatFont.SCRIPT.convert("BEFHILMRego") == "ℬℰℱℋℐℒℳℛℯℊℴ")
    check(ChatFont.DOUBLE_STRUCK.convert("CHNPQRZ09") == "ℂℍℕℙℚℝℤ𝟘𝟡")
    check(ChatFont.CIRCLED.convert("Az09") == "Ⓐⓩ⓪⑨")
    check(ChatFont.SUPERSCRIPT.convert("aq09") == "ᵃq⁰⁹")
    check(ChatFont.SUBSCRIPT.convert("aq09") == "ₐq₀₉")
    check(ChatFont.BRACKETED.convert("Az") == "A⒵")
    check(ChatFont.SCRIBBLE.convert("A1!") == "A̸1!")
    val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
    for ((font, start) in listOf(
        ChatFont.NEGATIVE_CIRCLED to 0x1F150, ChatFont.SQUARED to 0x1F130,
        ChatFont.NEGATIVE_SQUARED to 0x1F170, ChatFont.REGIONAL_INDICATOR to 0x1F1E6,
    )) {
        val expected = buildString { repeat(2) { for (i in 0..25) appendCodePoint(start + i) } }
        check(font.convert(alphabet) == expected) { font.label }
        check(font.convert("09 !") == "09 !") { font.label }
    }
    check(ChatFont.INVERTED.convert("ABCDEFGHIJKLMNOPQRSTUVWXYZ") == "∀𐐒ƆᗡƎℲ⅁HIſꓘ˥WNOԀΌᴚS⊥∩ΛMX⅄Z")
    check(ChatFont.INVERTED.convert("abcdefghijklmnopqrstuvwxyz") == "ɐqɔpǝɟƃɥᴉɾʞןɯnodbɹsʇnʌʍxʎz")
    check(ChatFont.FULLWIDTH.convert("Az09") == "Ａｚ０９")
    check(ChatFont.SMALL_CAPS.convert("abcdefghijklmnopqrstuvwxyz") == "ᴀʙᴄᴅᴇꜰɢʜɪᴊᴋʟᴍɴᴏᴘqʀꜱᴛᴜᴠᴡxʏᴢ")
    check(ChatFont.BRACKETED.convert("abcdefghijklmnopqrstuvwxyz") == "⒜⒝⒞⒟⒠⒡⒢⒣⒤⒥⒦⒧⒨⒩⒪⒫⒬⒭⒮⒯⒰⒱⒲⒳⒴⒵")
    for (font in ChatFont.entries) {
        check(font.convert("𝐀😀\uD800") == "𝐀😀\uD800") { font.label }
        check(font.convert(" ! é") == " ! é") { font.label }
    }
}
