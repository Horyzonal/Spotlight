package zone.hory.spotlight.core

object MiningEstimateCheck {
    @JvmStatic
    fun main(args: Array<String>) {
        check(MiningEstimate.ticks(1.5f, 8f, true) == 6L) // 5.625 ticks, not 5.
        check(MiningEstimate.ticks(1.5f, 8f, false) == 19L)
        check(MiningEstimate.ticks(1f, 30f, true) == 1L)
        check(MiningEstimate.ticks(1f, 60f, true) == 1L)
        check(MiningEstimate.ticks(0f, 1f, true) == 1L)
        check(MiningEstimate.ticks(-1f, Float.POSITIVE_INFINITY, true) == null)
        listOf(0f, -1f, Float.NaN).forEach { check(MiningEstimate.ticks(1f, it, true) == null) }
        check(MiningEstimate.ticks(Float.NaN, 1f, true) == null)
        check(MiningEstimate.ticks(Float.POSITIVE_INFINITY, 1f, true) == null)
        check(MiningEstimate.ticks(1f, Float.MIN_VALUE, true) == null)
        check(MiningEstimate.ticks(1f, Float.POSITIVE_INFINITY, true) == 1L)
        check(MiningEstimate.ticks(1.5f, 1.6f, true)!! > MiningEstimate.ticks(1.5f, 8f, true)!!)
        println("MiningEstimateCheck passed")
    }
}
