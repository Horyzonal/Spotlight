package zone.hory.spotlight.core

import java.util.Locale
import kotlin.math.cbrt
import kotlin.math.pow
import kotlin.math.roundToInt

/** Encoded sRGB, without alpha. */
data class BlockPaletteColor(val id: String, val rgb: Int)

object BlockPaletteMath {
    fun parseHex(text: String): Int? = text.removePrefix("#").takeIf {
        it.length == 6 && it.all { c -> c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F' }
    }?.toIntOrNull(16)

    fun hex(rgb: Int): String = String.format(Locale.ROOT, "#%06X", rgb and 0xFFFFFF)

    /** Alpha-weighted encoded-sRGB mean; fully transparent pixels contribute nothing. */
    fun average(width: Int, height: Int, pixel: (Int, Int) -> Int): Int? {
        require(width > 0 && height > 0 && width.toLong() * height <= 1_048_576)
        var alpha = 0L
        var red = 0L
        var green = 0L
        var blue = 0L
        for (y in 0 until height) for (x in 0 until width) {
            val p = pixel(x, y)
            val a = (p ushr 24).toLong()
            alpha += a
            red += (p ushr 16 and 255) * a
            green += (p ushr 8 and 255) * a
            blue += (p and 255) * a
        }
        if (alpha == 0L) return null
        fun channel(sum: Long) = ((sum + alpha / 2) / alpha).toInt()
        return (channel(red) shl 16) or (channel(green) shl 8) or channel(blue)
    }

    private fun linear(v: Int): Double = (v / 255.0).let { if (it <= 0.04045) it / 12.92 else ((it + 0.055) / 1.055).pow(2.4) }

    private fun lab(rgb: Int): DoubleArray {
        val r = linear(rgb ushr 16 and 255)
        val g = linear(rgb ushr 8 and 255)
        val b = linear(rgb and 255)
        val l = cbrt(0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b)
        val m = cbrt(0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b)
        val s = cbrt(0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b)
        return doubleArrayOf(0.2104542553 * l + 0.7936177850 * m - 0.0040720468 * s,
            1.9779984951 * l - 2.4285922050 * m + 0.4505937099 * s,
            0.0259040371 * l + 0.7827717662 * m - 0.8086757660 * s)
    }

    private fun rgb(lab: DoubleArray): Int {
        val (l, a, b) = lab
        val x = (l + 0.3963377774 * a + 0.2158037573 * b).pow(3)
        val y = (l - 0.1055613458 * a - 0.0638541728 * b).pow(3)
        val z = (l - 0.0894841775 * a - 1.2914855480 * b).pow(3)
        fun encoded(v: Double): Int = ((if (v <= 0.0031308) 12.92 * v else 1.055 * v.pow(1.0 / 2.4) - 0.055) * 255).roundToInt().coerceIn(0, 255)
        return (encoded(4.0767416621 * x - 3.3077115913 * y + 0.2309699292 * z) shl 16) or
            (encoded(-1.2684380046 * x + 2.6097574011 * y - 0.3413193965 * z) shl 8) or
            encoded(-0.0041960863 * x - 0.7034186147 * y + 1.7076147010 * z)
    }

    fun distance(a: Int, b: Int): Double {
        val x = lab(a)
        val y = lab(b)
        return x.indices.sumOf { (x[it] - y[it]).pow(2) }
    }

    fun similar(colors: List<BlockPaletteColor>, target: Int, limit: Int = 32): List<BlockPaletteColor> {
        require(limit in 1..256)
        return colors.distinctBy { it.id }.sortedWith(compareBy<BlockPaletteColor> { distance(it.rgb, target) }.thenBy { it.id }).take(limit)
    }

    fun targets(from: Int, to: Int, steps: Int): List<Int> {
        require(steps in 2..16)
        val a = lab(from)
        val b = lab(to)
        return List(steps) { i -> when (i) {
            0 -> from and 0xFFFFFF
            steps - 1 -> to and 0xFFFFFF
            else -> rgb(DoubleArray(3) { a[it] + (b[it] - a[it]) * i / (steps - 1) })
        } }
    }

    /** Each step chooses its true nearest block. Repeats are intentional, not forced apart. */
    fun gradient(colors: List<BlockPaletteColor>, from: Int, to: Int, steps: Int): List<BlockPaletteColor> =
        targets(from, to, steps).mapNotNull { target -> colors.minWithOrNull(compareBy<BlockPaletteColor> { distance(it.rgb, target) }.thenBy { it.id }) }
}
