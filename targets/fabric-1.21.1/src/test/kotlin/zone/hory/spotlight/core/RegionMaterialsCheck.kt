package zone.hory.spotlight.core

object RegionMaterialsCheck {
    @JvmStatic fun main(args: Array<String>) {
        check(regionMaterialCount(10, 10, 10, 64) == MaterialCount(1000, 15, 40, 1))
        check(regionMaterialCount(10, 10, 10, 64, true).blocks == 488L)
        check(regionMaterialCount(1, 10, 10, 64, true).blocks == 100L)
        check(regionMaterialCount(1728, 1, 1, 64).shulkers == 1L)
        check(regionMaterialCount(1729, 1, 1, 64).shulkers == 2L)
        check(regionMaterialCount(28, 1, 1, 1).shulkers == 2L)
        check(runCatching { regionMaterialCount(Long.MAX_VALUE, 2, 2, 64) }.isFailure)
        check(runCatching { regionMaterialCount(0, 2, 2, 64) }.isFailure)
        println("RegionMaterialsCheck passed")
    }
}
