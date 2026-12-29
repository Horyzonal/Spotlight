package zone.hory.spotlight.core

import java.math.BigDecimal
import java.util.Random
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** Offline arithmetic only: no world access, seed discovery, or chunk loading. */
internal object UtilityCalculators {
    data class Tool(val id: String, val title: String, val syntax: String, val example: String)
    val tools = listOf(
        Tool("coords", "Block / chunk / region", "block|chunk|region x z (signed integers; floor division)", "block -1 -513"),
        Tool("time", "Ticks / redstone ticks / time", "value tick|rt|s|m|h|day (day = 24000 ticks; nominal 20 TPS)", "100 rt"),
        Tool("portal", "Portal coordinates / linking conflicts", "overworld|nether x y z; [name dimension x y z; ...] (supplied portal blocks only)", "overworld 800 64 -800; A nether 100 64 -100; B nether 108 70 -100"),
        Tool("map", "Nearest map-color blocks", "#RRGGBB [1..64 results] [base|low|normal|high|lowest]", "#80A060 10 base"),
        Tool("beacon", "Beacon pyramid resources", "levels(1..4) [independent beacons(1..1000000)]", "4 1"),
        Tool("xp", "XP points / levels", "level 0..1000000 | points total | between fromLevel toLevel", "points 1395"),
        Tool("repair", "Anvil repair cost estimate", "prior leftPenalty rightPenalty suppliedWorkLevels | material damage maxDurability materials leftPenalty rightPenalty", "material 900 1561 4 3 1"),
        Tool("brew", "Potion brewing paths", "[potion|splash_potion|lingering_potion@]targetPotion (from drinkable water; native local recipes)", "splash_potion@long_swiftness"),
        Tool("redstone", "Signal / comparator / repeater", "wire strength dustSteps | compare|subtract rear side | container count/maxPerSlot,... (0/64 empty) | repeater delays(1..4),...", "container 64/64,32/64,0/64"),
        Tool("slime", "Slime chunk (supplied seed)", "signedLongSeed chunkX chunkZ (Java edition; no seed lookup)", "12345 -12 34"),
        Tool("armor", "Armor / toughness / EPF damage", "damage armor(0..30) toughness(0..20) effectiveEPF(0..20) physical|bypass|bypass_all", "20 20 8 4 physical"),
    )

    fun tokens(text: String): List<String> = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    fun integer(text: String, min: Int = Int.MIN_VALUE, max: Int = Int.MAX_VALUE): Int {
        val value = text.toIntOrNull()
        require(value != null && value in min..max) { "Expected integer $min..$max: $text" }
        return value
    }
    fun finite(text: String, min: Double, max: Double): Double {
        val value = text.toDoubleOrNull()
        require(value != null && value.isFinite() && value in min..max) { "Expected finite number $min..$max: $text" }
        return value
    }
    private fun arity(args: List<String>, size: Int) = require(args.size == size) { "Expected $size arguments; received ${args.size}" }

    fun calculate(id: String, text: String): String {
        require(text.length <= 32768) { "Input limit: 32768 characters" }
        val a = tokens(text)
        return when (id) {
            "coords" -> { arity(a, 3); coordinates(a[0], integer(a[1]), integer(a[2])) }
            "time" -> { arity(a, 2); time(a[0], a[1]) }
            "portal" -> portalText(text)
            "beacon" -> { require(a.size in 1..2) { "levels [beacons]" }; beacon(integer(a[0], 1, 4), a.getOrNull(1)?.let { integer(it, 1, 1_000_000) } ?: 1) }
            "xp" -> when (a.firstOrNull()) {
                "level" -> { arity(a, 2); val l = integer(a[1], 0, MAX_LEVEL); "Level $l starts at ${xpAtLevel(l)} points; next level needs ${xpToNext(l)} points. No partial bar assumed." }
                "points" -> { arity(a, 2); val p = a[1].toLongOrNull(); require(p != null && p in 0..xpAtLevel(MAX_LEVEL)) { "Points must be 0..${xpAtLevel(MAX_LEVEL)}" }; val l = levelAtXp(p); "Level $l + ${p - xpAtLevel(l)}/${xpToNext(l)} points; total=$p" }
                "between" -> { arity(a, 3); val from = integer(a[1], 0, MAX_LEVEL); val to = integer(a[2], from, MAX_LEVEL); "${xpAtLevel(to) - xpAtLevel(from)} points from level $from to $to (empty bars)." }
                else -> error("Use level, points, or between")
            }
            "redstone" -> redstone(a)
            "slime" -> { arity(a, 3); val seed = requireNotNull(a[0].toLongOrNull()) { "Seed must be a signed 64-bit integer" }; val x = integer(a[1]); val z = integer(a[2]); "Chunk $x,$z: slime=${slime(seed, x, z)}. Java edition algorithm only; not a spawn guarantee (height, light, difficulty, mob cap still apply). Seed supplied by user." }
            "armor" -> armorText(a)
            else -> error("Native calculator required: $id")
        }
    }

    fun coordinates(unit: String, x: Int, z: Int): String {
        val scale = when (unit) { "block" -> 1L; "chunk" -> 16L; "region" -> 512L; else -> error("Use block, chunk, or region") }
        fun axis(n: Int): String {
            val lo = n.toLong() * scale
            val hi = lo + scale - 1
            require(lo >= Int.MIN_VALUE && hi <= Int.MAX_VALUE) { "Block coordinate range exceeds signed 32-bit bounds" }
            return "block=$lo..$hi; chunk=${Math.floorDiv(lo, 16)}..${Math.floorDiv(hi, 16)}; region=${Math.floorDiv(lo, 512)}..${Math.floorDiv(hi, 512)}; local block=${Math.floorMod(lo, 16)}; local chunk=${Math.floorMod(Math.floorDiv(lo, 16), 32)}"
        }
        val bx = x.toLong() * scale
        val bz = z.toLong() * scale
        return "X: ${axis(x)}\nZ: ${axis(z)}\nRegion file: r.${Math.floorDiv(bx, 512)}.${Math.floorDiv(bz, 512)}.mca; ranges inclusive; local values at range start."
    }

    fun time(value: String, unit: String): String {
        require(value.length <= 32 && value.matches(Regex("[+]?[0-9]{1,16}(\\.[0-9]{1,9})?"))) { "Use nonnegative decimal, <=16 integer / 9 fractional digits, no exponent" }
        val factors = linkedMapOf("tick" to 1L, "rt" to 2L, "s" to 20L, "m" to 1200L, "h" to 72000L, "day" to 24000L)
        val ticks = BigDecimal(value).multiply(BigDecimal(requireNotNull(factors[unit]) { "Units: ${factors.keys}" }))
        require(ticks <= BigDecimal("1000000000000000")) { "Limit: 10^15 game ticks" }
        return factors.entries.joinToString("\n") { (name, factor) ->
            "$name=${ticks.divide(BigDecimal(factor), 12, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()}"
        } + "\nNominal 20 TPS; rt=2 game ticks; day=20 real minutes. Fractions allowed; rounded to 12 decimal places, not measured server time."
    }

    data class Portal(val name: String, val dimension: String, val x: Int, val y: Int, val z: Int)
    data class PortalCandidate(val portal: Portal, val distanceSquared: Long)
    fun portalCandidates(source: Portal, portals: List<Portal>): List<PortalCandidate> {
        validatePortal(source)
        require(portals.size <= 256) { "Portal limit: 256" }
        portals.forEach(::validatePortal)
        val toNether = source.dimension == "overworld"
        val x = if (toNether) Math.floorDiv(source.x.toLong(), 8) else source.x.toLong() * 8
        val z = if (toNether) Math.floorDiv(source.z.toLong(), 8) else source.z.toLong() * 8
        val radius = if (toNether) 16 else 128
        return portals.filter { it.dimension != source.dimension && kotlin.math.abs(it.x.toLong() - x) <= radius && kotlin.math.abs(it.z.toLong() - z) <= radius }
            .map { p ->
                val dx = p.x.toLong() - x; val dy = p.y.toLong() - source.y; val dz = p.z.toLong() - z
                PortalCandidate(p, dx * dx + dy * dy + dz * dz)
            }.sortedWith(compareBy({ it.distanceSquared }, { it.portal.y }, { it.portal.name }))
    }
    private fun validatePortal(p: Portal) {
        require(p.dimension in listOf("overworld", "nether")) { "Dimension: overworld or nether" }
        require(p.x in -29_999_984..29_999_984 && p.z in -29_999_984..29_999_984 && p.y in -20_000_000..20_000_000) { "Portal X/Z within +/-29999984, Y within +/-20000000" }
    }
    private fun portalText(text: String): String {
        val parts = text.split(';')
        require(parts.size <= 257 && parts.none { it.isBlank() }) { "Use source; name dimension x y z; ... (<=256 portals, no empty rows)" }
        fun parse(row: String, source: Boolean): Portal {
            val a = tokens(row); arity(a, if (source) 4 else 5)
            val offset = if (source) 0 else 1
            return Portal(if (source) "source" else a[0], a[offset], integer(a[offset + 1]), integer(a[offset + 2]), integer(a[offset + 3])).also(::validatePortal)
        }
        val source = parse(parts[0], true)
        val portals = parts.drop(1).map { parse(it, false) }
        require(portals.map { it.name }.distinct().size == portals.size) { "Portal names must be unique" }
        val nether = source.dimension == "overworld"
        val tx = if (nether) source.x / 8.0 else source.x * 8.0
        val tz = if (nether) source.z / 8.0 else source.z * 8.0
        val candidates = portalCandidates(source, portals)
        val tied = candidates.takeWhile { it.distanceSquared == candidates.first().distanceSquared && it.portal.y == candidates.first().portal.y }
        return "Target ${if (nether) "nether" else "overworld"}: x=$tx y=${source.y} z=$tz; floored block=${floor(tx).toLong()},${source.y},${floor(tz).toLong()}\n" +
            "Search square radius=${if (nether) 16 else 128}; 3D distance, lower Y tie-break.\n" +
            (if (candidates.isEmpty()) "No supplied candidate; vanilla may find an unlisted portal or create one."
            else "Estimated winner=${if (tied.size > 1) "UNRESOLVED TIE: ${tied.joinToString { it.portal.name }}" else candidates.first().portal.name}; ${candidates.size - 1} competing supplied candidates.\n" + candidates.joinToString("\n") { "${it.portal.name}: squared distance=${it.distanceSquared}" }) +
            "\nEstimate only: each entry represents one eligible portal interior/POI block, not frame center. Unknown blocks, border clamping, portal shape, entry offset, eligibility, server changes excluded. No chunks scanned/loaded; reverse linking requires a separate calculation."
    }

    fun beacon(levels: Int, count: Int): String {
        require(levels in 1..4 && count in 1..1_000_000)
        val layers = (1..levels).map { (2L * it + 1) * (2L * it + 1) }
        val blocks = layers.sum() * count
        return "Bottom to top per pyramid: ${layers.reversed().joinToString()} blocks\n$count independent level-$levels pyramids: $blocks mineral blocks (${blocks / 64} stacks + ${blocks % 64}); ${blocks * 9} ingots/gems if crafting all blocks.\nIron/gold/emerald/diamond/netherite blocks may mix; no shared layers assumed. Netherite uses 9 ingots/block, not raw debris.\nBeacon crafting: ${count * 5L} glass, ${count * 3L} obsidian, $count nether stars. Activation payment extra: 1 ingot/gem per selection; beam clearance required."
    }

    const val MAX_LEVEL = 1_000_000
    fun xpAtLevel(level: Int): Long {
        require(level in 0..MAX_LEVEL)
        val l = level.toLong()
        return when { level <= 16 -> l * l + 6 * l; level <= 31 -> (5 * l * l - 81 * l + 720) / 2; else -> (9 * l * l - 325 * l + 4440) / 2 }
    }
    fun xpToNext(level: Int): Long {
        require(level in 0..MAX_LEVEL)
        return when { level <= 15 -> 2L * level + 7; level <= 30 -> 5L * level - 38; else -> 9L * level - 158 }
    }
    fun levelAtXp(points: Long): Int {
        require(points in 0..xpAtLevel(MAX_LEVEL))
        var low = 0; var high = MAX_LEVEL
        while (low < high) { val mid = low + (high - low + 1) / 2; if (xpAtLevel(mid) <= points) low = mid else high = mid - 1 }
        return low
    }

    data class RepairEstimate(val prior: Long, val total: Int, val consumed: Int = 0, val repaired: Int = 0)
    fun repair(left: Int, right: Int, work: Int): RepairEstimate {
        require(left >= 0 && right >= 0 && work >= 0) { "Penalties and supplied work must be nonnegative signed integers" }
        val prior = left.toLong() + right
        return RepairEstimate(prior, if (work == 0) 0 else min(prior + work, Int.MAX_VALUE.toLong()).toInt())
    }
    fun materialRepair(damage: Int, durability: Int, materials: Int, left: Int, right: Int): RepairEstimate {
        require(durability in 1..1_000_000 && damage in 0..durability && materials in 0..1_000_000)
        val quarter = durability / 4
        val used = if (quarter == 0) 0 else min(materials, (damage + quarter - 1) / quarter)
        return repair(left, right, used).copy(consumed = used, repaired = min(damage.toLong(), used.toLong() * quarter).toInt())
    }

    // Native Java arithmetic deliberately wraps int products BEFORE long promotion.
    fun slime(seed: Long, x: Int, z: Int): Boolean {
        val mixed = (seed + (x * x * 4987142).toLong() + (x * 5947611).toLong() + (z * z).toLong() * 4392871L + (z * 389711).toLong()) xor 987234911L
        return Random(mixed).nextInt(10) == 0
    }

    fun colorDistance(rgb: Int, candidate: Int): Int {
        require(rgb in 0..0xFFFFFF && candidate in 0..0xFFFFFF)
        return listOf(16, 8, 0).sumOf { shift -> val d = ((rgb shr shift) and 255) - ((candidate shr shift) and 255); d * d }
    }

    fun wire(strength: Int, steps: Int): Int { require(strength in 0..15 && steps in 0..1_000_000); return max(0, strength - steps) }
    fun comparator(rear: Int, side: Int, subtract: Boolean): Int {
        require(rear in 0..15 && side in 0..15)
        return if (subtract) max(0, rear - side) else if (rear >= side) rear else 0
    }
    fun container(slots: List<Pair<Int, Int>>): Int {
        require(slots.size in 1..4096) { "Supply all slots, including empty; 1..4096 slots" }
        slots.forEach { (count, capacity) -> require(capacity in 1..99 && count in 0..capacity) { "Slots use count/max, max=1..99; count=0..max" } }
        var sum = 0f
        slots.forEach { (count, capacity) -> sum += count.toFloat() / capacity }
        val fullness = sum / slots.size
        return if (fullness == 0f) 0 else floor(fullness * 14f).toInt() + 1
    }
    private fun redstone(a: List<String>): String = when (a.firstOrNull()) {
        "wire" -> { arity(a, 3); "Output=${wire(integer(a[1], 0, 15), integer(a[2], 0, 1_000_000))}. DustSteps counts attenuation after the first powered dust; no repeaters/branches modeled." }
        "compare", "subtract" -> { arity(a, 3); "Output=${comparator(integer(a[1], 0, 15), integer(a[2], 0, 15), a[0] == "subtract")}; side is max(left,right). Comparator delay=1 rt (2 game ticks)." }
        "container" -> { arity(a, 2); val slots = a[1].split(','); require(slots.size <= 4096); val parsed = slots.map { val p = it.split('/'); arity(p, 2); integer(p[0], 0, 99) to integer(p[1], 1, 99) }; "Comparator signal=${container(parsed)}; ordinary inventory fullness only, all slots supplied. Per-slot max=min(container limit,item max); excludes special block outputs (books, cauldrons, etc.)." }
        "repeater" -> { arity(a, 2); val values = a[1].split(','); require(values.size in 1..4096); val rt = values.sumOf { integer(it, 1, 4).toLong() }; "Chain delay=$rt rt = ${rt * 2} game ticks = ${rt / 10.0}s at 20 TPS. Each powered repeater restores signal to 15; no locking/pulse simulation." }
        else -> error("Use wire, compare, subtract, container, repeater")
    }

    fun armor(damage: Double, armor: Double, toughness: Double, epf: Double, type: String): Double {
        require(damage.isFinite() && damage in 0.0..1e9 && armor.isFinite() && armor in 0.0..30.0 && toughness.isFinite() && toughness in 0.0..20.0 && epf.isFinite() && epf in 0.0..20.0)
        require(type in listOf("physical", "bypass", "bypass_all")) { "Type: physical, bypass (armor only), bypass_all (armor + enchantments)" }
        val effectiveArmor = max(armor * 0.2, min(20.0, armor - damage / (2 + toughness / 4)))
        val armored = if (type == "physical") damage * (1 - effectiveArmor / 25) else damage
        return if (type == "bypass_all") armored else armored * (1 - epf / 25)
    }
    fun armorText(a: List<String>): String {
        arity(a, 5)
        val damage = finite(a[0], 0.0, 1e9); val armor = finite(a[1], 0.0, 30.0); val toughness = finite(a[2], 0.0, 20.0); val epf = finite(a[3], 0.0, 20.0)
        val result = armor(damage, armor, toughness, epf, a[4])
        return "Remaining damage=$result health points (${result / 2} hearts).\nPhysical: D*(1-clamp(A-D/(2+T/4),A/5,20)/25); then *(1-EPF/25). Bypass skips armor/toughness only; bypass_all also skips EPF.\nAssumes Java vanilla attributes, zero armor-effectiveness enchantment on attacker, no Resistance/absorption/shield/blocking/invulnerability/difficulty scaling. EPF must be effective for this damage type, capped at 20; raw enchantment level sum is NOT universally EPF. Damage tags/server rules may differ."
    }
}
