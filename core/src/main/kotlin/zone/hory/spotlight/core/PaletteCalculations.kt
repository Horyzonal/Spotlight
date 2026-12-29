package zone.hory.spotlight.core

import java.util.Locale

/** Palette-only recognition. Ordinary searches remain searches. */
internal object PaletteCalculations {
    data class Request(val id: String, val text: String)
    data class Answer(
        val title: String,
        val detail: String,
        val copy: String? = null,
        val example: String? = null,
        val native: Request? = null,
    )

    val examples = linkedMapOf(
        "coords" to "coords block -1 -513",
        "time" to "100 redstone ticks to seconds",
        "portal" to "portal 800 64 -800",
        "map" to "map #80A060 10 base",
        "beacon" to "4 level beacon",
        "xp" to "xp level 30",
        "repair" to "repair material 900 1561 4 3 1",
        "brew" to "brew splash_potion@long_swiftness",
        "redstone" to "redstone container 64/64,32/64,0/64",
        "slime" to "slime 12345 -12 34",
        "armor" to "armor 20 20 8 4 physical",
    )
    private val units = mapOf(
        "tick" to "tick", "ticks" to "tick", "game tick" to "tick", "game ticks" to "tick",
        "rt" to "rt", "redstone tick" to "rt", "redstone ticks" to "rt",
        "s" to "s", "second" to "s", "seconds" to "s",
        "m" to "m", "minute" to "m", "minutes" to "m",
        "h" to "h", "hour" to "h", "hours" to "h", "day" to "day", "days" to "day",
    )
    private val unitLabels = mapOf("tick" to "game ticks", "rt" to "redstone ticks", "s" to "seconds", "m" to "minutes", "h" to "hours", "day" to "Minecraft days")
    private val duration = Regex("([+]?\\d+(?:\\.\\d+)?) (.+?)(?: to (.+))?")
    private val beacon = Regex("(\\d+)[ -](?:level[- ]?|levels? )?beacons?")
    private val points = Regex("(\\d+) (?:xp|experience)(?: points)?")
    private val coordinateUnits = setOf("block", "chunk", "region")
    private val vanillaPotions = setOf(
        "water", "mundane", "thick", "awkward", "night_vision", "invisibility", "leaping", "fire_resistance",
        "swiftness", "slowness", "water_breathing", "healing", "harming", "poison", "regeneration", "strength",
        "weakness", "luck", "turtle_master", "slow_falling", "wind_charged", "weaving", "oozing", "infested",
    ) + setOf("night_vision", "invisibility", "leaping", "fire_resistance", "swiftness", "slowness", "water_breathing", "poison", "regeneration", "strength", "weakness", "turtle_master", "slow_falling").map { "long_$it" } +
        setOf("leaping", "swiftness", "slowness", "healing", "harming", "poison", "regeneration", "strength", "turtle_master").map { "strong_$it" }

    fun evaluate(query: String): Answer? {
        if (query.length > 32768) return null
        val text = query.trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), " ").removeSuffix("?").trimEnd()
        if (text.isEmpty() || text.startsWith('!') || text.startsWith('/')) return null
        Calculator.evaluate(query)?.let { return Answer(it.display, "${it.stacks} · Enter to copy answer", it.display) }
        if (text == "calculators" || text == "calculate") return Answer("Try: 4 level beacon", examples.values.joinToString(" · "), example = examples.getValue("beacon"))
        if (text in examples) return hint(text)
        if (text == "brew:") return hint("brew")
        val a = UtilityCalculators.tokens(text)
        var targetUnit: String? = null
        val request = when {
            beacon.matches(text) -> Request("beacon", beacon.matchEntire(text)!!.groupValues[1])
            points.matches(text) -> Request("xp", "points ${points.matchEntire(text)!!.groupValues[1]}")
            a[0] in coordinateUnits && a.size == 3 && a[1].firstOrNull()?.let { it.isDigit() || it == '-' } == true -> Request("coords", text)
            a[0] == "map" -> if (a.getOrNull(1)?.matches(Regex("#[0-9a-f]{6}")) == true) Request("map", text.substringAfter(' ')) else return null
            text.startsWith("brew:") -> Request("brew", text.removePrefix("brew:").trim())
            a[0] == "brew" -> if (text.substringAfter(' ').substringAfter('@').removePrefix("minecraft:") in vanillaPotions)
                Request("brew", text.substringAfter(' ')) else return null
            a[0] in examples && (
                a[1].firstOrNull()?.let { it.isDigit() || it in "+-" } == true ||
                a[1] in setOf("block", "chunk", "region", "level", "levels", "points", "between", "prior", "material", "wire", "compare", "subtract", "container", "repeater", "overworld", "nether", "to")) -> Request(a[0], text.substringAfter(' '))
            else -> null
        }
        val timeText = if (request?.id == "time") request.text else text
        val time = duration.matchEntire(timeText)
        val sourceUnit = time?.groupValues?.get(2)?.let(units::get)
        val recognized = if (time != null && sourceUnit != null) {
            val target = time.groupValues[3]
            targetUnit = if (target.isEmpty()) "s" else units[target] ?: return if (request?.id == "time") hint("time") else null
            Request("time", "${time.groupValues[1]} $sourceUnit")
        } else request ?: return null
        val normalized = when (recognized.id) {
            "portal" -> {
                var body = recognized.text
                // Source dimension; Y never scales. Candidate-list syntax stays unchanged.
                body = when {
                    body.startsWith("to overworld ") -> "nether ${body.removePrefix("to overworld ")}"
                    body.startsWith("to nether ") -> "overworld ${body.removePrefix("to nether ")}"
                    body.endsWith(" to overworld") -> "nether ${body.removeSuffix(" to overworld")}"
                    body.endsWith(" to nether") -> "overworld ${body.removeSuffix(" to nether")}"
                    body.substringBefore(' ').toIntOrNull() != null -> "overworld $body"
                    else -> body
                }
                recognized.copy(text = body)
            }
            "beacon" -> recognized.copy(text = recognized.text.removePrefix("level ").removePrefix("levels "))
            "xp" -> recognized.copy(text = if (recognized.text.toLongOrNull() != null) "points ${recognized.text}" else recognized.text)
            else -> recognized
        }
        if (normalized.id in setOf("map", "brew")) {
            val valid = if (normalized.id == "map") normalized.text.matches(Regex("#[0-9a-f]{6}(?: \\d+)?(?: (?:base|low|normal|high|lowest))?"))
                else normalized.text.length <= 256 && normalized.text.matches(Regex("(?:(?:potion|splash_potion|lingering_potion)@)?(?:[a-z0-9_.-]+:)?[a-z0-9_./-]+"))
            if (!valid) return hint(normalized.id)
            return Answer("${if (normalized.id == "map") "Map-color matches" else "Brewing path"}: ${normalized.text}",
                "Enter to calculate from native local data; not server datapacks. Enter again copies result.", native = normalized)
        }
        return try {
            val output = if (normalized.id == "repair") repair(normalized.text) else UtilityCalculators.calculate(normalized.id, normalized.text)
            val title = when (normalized.id) {
                "time" -> {
                    val unit = targetUnit ?: "s"
                    "${output.lineSequence().first { it.startsWith("$unit=") }.substringAfter('=')} ${unitLabels.getValue(unit)}"
                }
                "beacon" -> output.lineSequence().drop(1).first().substringAfter(": ").substringBefore(" (")
                "coords" -> output.lineSequence().first { it.startsWith("Region file:") }.substringBefore(';')
                "portal" -> output.lineSequence().first().substringBefore("; floored").removePrefix("Target ")
                "slime" -> "Chunk ${normalized.text.split(' ').drop(1).joinToString(", ")}: ${if (output.contains("slime=true")) "slime chunk" else "not a slime chunk"}"
                else -> output.lineSequence().first().substringBefore(". No partial").substringBefore(". DustSteps")
            }
            val detail = when (normalized.id) {
                "beacon" -> "${normalized.text.substringBefore(' ')} levels · ${normalized.text.substringAfter(' ', "1")} independent pyramids · ${output.lineSequence().drop(1).first().substringAfter("; ")}"
                "portal" -> "Source: ${normalized.text.substringBefore(';')} · Y unchanged; supplied portals only; linking estimate. Reverse: portal nether 100 64 -100"
                "slime" -> "Java edition · supplied seed ${normalized.text.substringBefore(' ')} · not a spawn guarantee"
                "time" -> "${timeText} · nominal 20 TPS; 1 redstone tick = 2 game ticks"
                "armor" -> "Java vanilla estimate · health points, not hearts · no Resistance, absorption or shield"
                else -> output.lineSequence().drop(1).firstOrNull() ?: "Example: ${examples.getValue(normalized.id)}"
            }
            Answer(title, "$detail · Enter to copy answer", output)
        } catch (failure: IllegalArgumentException) {
            hint(normalized.id, failure.message)
        } catch (failure: IllegalStateException) {
            hint(normalized.id, failure.message)
        }
    }

    private fun hint(id: String, reason: String? = null): Answer {
        val tool = UtilityCalculators.tools.first { it.id == id }
        return Answer("Try: ${examples.getValue(id)}", "${reason?.let { "$it · " }.orEmpty()}${tool.syntax} · Enter inserts example", example = examples.getValue(id))
    }

    private fun repair(text: String): String {
        val a = UtilityCalculators.tokens(text)
        fun n(i: Int) = UtilityCalculators.integer(a[i], 0)
        val estimate = when {
            a.firstOrNull() == "prior" && a.size == 4 -> UtilityCalculators.repair(n(1), n(2), n(3))
            a.firstOrNull() == "material" && a.size == 6 -> UtilityCalculators.materialRepair(n(1), n(2), n(3), n(4), n(5))
            else -> throw IllegalArgumentException("Use prior leftPenalty rightPenalty suppliedWorkLevels | material damage maxDurability materials leftPenalty rightPenalty")
        }
        return if (estimate.total == 0) "No output; estimated cost 0 levels\nNo work performed; penalties unchanged; no materials consumed."
        else "Estimated cost: ${estimate.total} levels${if (estimate.total >= 40) " (too expensive in Survival)" else ""}\n" +
            "Prior-work subtotal ${estimate.prior}; ${estimate.consumed} materials; ${estimate.repaired} durability repaired.\n" +
            "Assumes valid ingredients or supplied work cost; no enchantment-combine, rename or eligibility calculation. Levels, not XP points."
    }
}
