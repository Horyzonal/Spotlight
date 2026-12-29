package zone.hory.spotlight.ui

fun main() {
    val wide = FurnaceCalculatorLayout.calculate(1280, 720)
    check(wide.controlWidth == 1256)
    check(wide.left == 12 && wide.top == 12)
    check(wide.panelHeight == 696)

    val narrow = FurnaceCalculatorLayout.calculate(480, 720)
    check(narrow.controlWidth == 456)
    check(narrow.panelHeight == 696)

    val compact = FurnaceCalculatorLayout.calculate(320, 360)
    check(compact.controlWidth == 296)
    check(compact.panelHeight == 336)
}
