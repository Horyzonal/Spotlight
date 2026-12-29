package zone.hory.spotlight.platform

fun main() {
    val phases = listOf("Full moon", "Waning gibbous", "Third quarter", "Waning crescent", "New moon", "Waxing crescent", "First quarter", "Waxing gibbous")
    check(phases.size == 8)
    check(Math.floorMod(0L, 8L).toInt() == 0)
    check(Math.floorMod(1L, 8L).toInt() == 1)
    check(Math.floorMod(-1L, 8L) == 7L)
    check(Math.floorMod(-7L, 8L) == 1L)
}
