package zone.hory.spotlight.ui

internal object CatalogThemeCheck {
    @JvmStatic fun main(args: Array<String>) {
        checkCatalogTheme()
        println("Catalog theme default checks passed")
    }
}

internal fun checkCatalogTheme() {
    val defaults = zone.hory.spotlight.core.Theme.defaults
    listOf("selectorWidth" to 520, "locationWidth" to 360, "promptWidth" to 440,
        "editorWidth" to 620, "paletteWidth" to 560, "compactRowHeight" to 24,
        "widgetHeight" to 20, "borderThickness" to 1).forEach { (key, original) ->
        check(defaults.metric(key, original) == original) { "$key changes original $original" }
    }
    check(defaults.metric("editorWidth", 520) == 620) 
    check(defaults.metric("compactRowHeight", 24) + 2 == 26) 
    check(catalogNativeColor(-1, 0xFFFFB4A9) == -1) 
    check(catalogNativeColor(-2039584, 0xFFF2F5FC) == -2039584)
    check(catalogNativeColor(-3092272, 0xFFF2F5FC) == -3092272)
    check(catalogNativeColor(-1, 0xFFF2F5FC) == -1)
    check(!catalogCustomFrame())
    check(catalogText("preview").string == "preview")
    check(colorPickerArgb(0x123456, null) == 0x123456)
    for (alpha in listOf(0, 1, 127, 254, 255)) {
        val color = colorPickerArgb(0xABCDEF, alpha)
        check(color ushr 24 == alpha)
        check(color and 0xFFFFFF == 0xABCDEF)
    }
    check(colorPickerArgb(0xABCDEF, 0x12345678 ushr 24) == 0x12ABCDEF)
    check(colorPickerArgb(0xABCDEF, 0) == 0x00ABCDEF)
    check(colorPickerArgb(0xABCDEF, 255) == 0xFFABCDEF.toInt())
    listOf(-1, 256).forEach { alpha ->
        check(runCatching { colorPickerArgb(0, alpha) }.exceptionOrNull() is IllegalArgumentException)
    }
    listOf(-1, 0x1000000).forEach { rgb ->
        check(runCatching { colorPickerArgb(rgb, null) }.exceptionOrNull() is IllegalArgumentException)
    }
}
