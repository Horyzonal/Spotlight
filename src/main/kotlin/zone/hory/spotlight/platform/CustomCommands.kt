package zone.hory.spotlight.platform

import com.google.gson.Gson
import com.google.gson.JsonParser
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.client.Minecraft
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale

/**
 * User-defined commands loaded from JSON bundles in `config/spotlight/commands/`.
 * One file may declare many commands (a "bundle"). Bundles hot-reload on the
 * client tick — dropping/editing a file takes effect without restarting the game.
 * Bundles can be enabled/disabled/removed from the Custom Commands screen.
 *
 * Bundle format:
 * ```json
 * { "name": "My Bundle", "commands": [
 *   { "name": "home", "aliases": ["h"], "description": "…",
 *     "template": "/home {args}", "permission": 0, "menuSafe": false }
 * ] }
 * ```
 * `template` lines starting with `/` are sent as commands, others as chat.
 * Placeholders: `{args}` (all typed arguments), `{arg1}`…`{argN}` (single words),
 * `{player}`, `{x}` `{y}` `{z}`, `{dimension}`.
 */
data class CustomCommand(
    val name: String,
    val aliases: List<String>,
    val description: String,
    val template: String,
    val permission: Int,
    val menuSafe: Boolean,
    val source: String,
)

data class BundleInfo(
    val source: String,
    val name: String,
    val commands: List<CustomCommand>,
    val enabled: Boolean,
    val error: String?,
)

object CustomCommands {
    private val dir: Path get() = FabricLoader.getInstance().configDir.resolve("spotlight/commands")
    private val disabledFile: Path get() = dir.parent.resolve("commands-disabled.json")

    @Volatile private var loaded: List<CustomCommand> = emptyList()
    @Volatile private var bundleList: List<BundleInfo> = emptyList()
    private var disabled: MutableSet<String> = mutableSetOf()
    private var initialized = false
    private var fingerprint: String = ""
    private var ticks = 0
    @Volatile internal var generation = 0L
        private set

    fun all(): List<CustomCommand> {
        if (!initialized) reload()
        return loaded
    }

    fun bundles(): List<BundleInfo> {
        if (!initialized) reload()
        return bundleList
    }

    fun commands(): List<SpotlightCommand> = all().map(::spotlightCommand)

    fun byName(name: String): CustomCommand? {
        val n = name.trim().lowercase(Locale.ROOT)
        if (n.isEmpty()) return null
        return all().firstOrNull { c ->
            c.name.lowercase(Locale.ROOT) == n || c.aliases.any { it.lowercase(Locale.ROOT) == n }
        }
    }

    fun run(command: CustomCommand, args: String) {
        Spotlight.run(spotlightCommand(command), CommandContext(text = args))
    }

    fun setEnabled(source: String, enabled: Boolean) {
        if (enabled) disabled.remove(source) else disabled.add(source)
        saveDisabled()
        reload()
    }

    fun remove(source: String) {
        Files.deleteIfExists(dir.resolve("$source.json"))
        disabled.remove(source)
        saveDisabled()
        reload()
    }

    private fun spotlightCommand(c: CustomCommand): SpotlightCommand = SpotlightCommand(
        id = "custom:${c.source}:${c.name}",
        title = "/${c.name}",
        description = c.description.ifBlank { "Custom command (${c.source})" },
        unavailable = if (c.menuSafe) { { null } } else { ::worldUnavailable },
        access = CommandAccess(menuSafe = c.menuSafe, minPermission = c.permission),
    ) { ctx ->
        check(all().any { it == c }) { "Custom command changed; select it again" }
        if (ctx.text.isEmpty() && needsArgs(c.template)) {
            // leave the slash command open so the player can add arguments
            Spotlight.requestedCommandId = null
            Spotlight.requestedQuery = "/${c.name} "
            Spotlight.open()
        } else {
            send(expandForClient(c.template, ctx.text))
        }
    }

    private fun send(expanded: String) {
        check(!SafeMode.active) { "Custom commands are disabled in safe mode" }
        val client = Minecraft.getInstance()
        expanded.lines().map { it.trim() }.filter { it.isNotEmpty() }.forEach { line ->
            if (line.startsWith("/")) Spotlight.executeSlash(line) else client.connection?.sendChat(line)
        }
    }

    /** check once a second, don't reload unless something changed */
    fun tick() {
        if (++ticks < 20) return
        ticks = 0
        val fp = fingerprint()
        if (initialized && fp == fingerprint) return
        reload()
    }

    fun reload() {
        val bundles = mutableListOf<BundleInfo>()
        val errors = mutableListOf<String>()
        try {
            Files.createDirectories(dir)
            shipDefaultBundle()
            loadDisabled()
            Files.list(dir).use { stream ->
                stream.filter { it.toString().endsWith(".json") }.sorted().forEach { path ->
                    val source = path.fileName.toString().removeSuffix(".json")
                    val enabled = source !in disabled
                    try {
                        val text = Files.readString(path)
                        val name = runCatching { JsonParser.parseString(text).asJsonObject.get("name")?.asString }.getOrNull()
                        bundles += BundleInfo(source, name?.takeIf { it.isNotBlank() } ?: source, parseBundle(text, source), enabled, null)
                    } catch (failure: Exception) {
                        val message = failure.message ?: failure.javaClass.simpleName
                        bundles += BundleInfo(source, source, emptyList(), enabled, message)
                        errors += "${path.fileName}: $message"
                    }
                }
            }
        } catch (failure: Exception) {
            errors += failure.message ?: failure.javaClass.simpleName
        }
        val active = bundles.filter { it.enabled }.flatMap { it.commands }
        val changed = active != loaded
        bundleList = bundles
        loaded = active
        if (changed) generation++
        fingerprint = fingerprint()
        initialized = true
        if (errors.isNotEmpty()) {
            notifySpotlight("Custom commands: ${errors.joinToString("; ")}")
        } else if (changed && active.isNotEmpty()) {
            notifySpotlight("Loaded ${active.size} custom command${if (active.size == 1) "" else "s"}")
        }
    }

    private fun loadDisabled() {
        disabled = try {
            JsonParser.parseString(Files.readString(disabledFile)).asJsonArray.map { it.asString }.toMutableSet()
        } catch (failure: Exception) {
            mutableSetOf()
        }
    }

    private fun saveDisabled() {
        try {
            Files.createDirectories(dir.parent)
            Files.writeString(disabledFile, Gson().toJson(disabled.sorted()))
        } catch (failure: Exception) {
            notifySpotlight("Cannot save disabled bundles: ${failure.message}")
        }
    }

    private fun shipDefaultBundle() {
        val target = dir.resolve("essentialsx.json")
        if (Files.exists(target)) return
        val resource = CustomCommands::class.java.getResourceAsStream("/assets/spotlight/commands/essentialsx.json") ?: return
        resource.use { Files.copy(it, target) }
    }

    private fun fingerprint(): String = try {
        val disabledPart = if (Files.exists(disabledFile)) "d${Files.getLastModifiedTime(disabledFile).toMillis()}" else "d0"
        if (!Files.isDirectory(dir)) disabledPart
        else Files.list(dir).use { stream ->
            stream.filter { it.toString().endsWith(".json") }
                .map { "${it.fileName}:${Files.getLastModifiedTime(it).toMillis()}:${Files.size(it)}" }
                .sorted().toList().joinToString("|", prefix = "$disabledPart#")
        }
    } catch (failure: Exception) {
        ""
    }

    private fun expandForClient(template: String, args: String): String {
        val client = Minecraft.getInstance()
        val pos = client.player?.position()
        return expandTemplate(
            template, args,
            client.player?.gameProfile?.name,
            pos?.let { Triple(it.x, it.y, it.z) },
            client.level?.dimension()?.identifier()?.toString(),
        )
    }
}

internal fun needsArgs(template: String): Boolean =
    template.contains("{args}") || Regex("\\{arg\\d+}").containsMatchIn(template)

internal fun expandTemplate(
    template: String,
    args: String,
    playerName: String?,
    pos: Triple<Double, Double, Double>?,
    dimension: String?,
): String {
    val words = args.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    var out = template.replace("{args}", args.trim())
    words.forEachIndexed { i, w -> out = out.replace("{arg${i + 1}}", w) }
    out = out.replace(Regex("\\{arg\\d+}"), "")
    out = out.replace("{player}", playerName ?: "")
    out = out.replace("{x}", pos?.let { fmtCoord(it.first) } ?: "")
    out = out.replace("{y}", pos?.let { fmtCoord(it.second) } ?: "")
    out = out.replace("{z}", pos?.let { fmtCoord(it.third) } ?: "")
    out = out.replace("{dimension}", dimension ?: "")
    return out
}

private fun fmtCoord(v: Double): String =
    if (v == v.toLong().toDouble()) v.toLong().toString() else String.format(Locale.ROOT, "%.2f", v)

internal fun parseBundle(json: String, source: String): List<CustomCommand> {
    val root = JsonParser.parseString(json).asJsonObject
    val arr = root.getAsJsonArray("commands") ?: error("bundle '$source' missing 'commands' array")
    val seen = mutableSetOf<String>()
    return arr.map { element ->
        val o = element.asJsonObject
        val name = o.get("name")?.asString?.trim().orEmpty()
        require(name.isNotEmpty() && name.matches(Regex("[A-Za-z0-9_:.+-]+"))) { "invalid command name '$name' in $source" }
        require(seen.add(name.lowercase(Locale.ROOT))) { "duplicate command '$name' in $source" }
        val template = o.get("template")?.asString ?: error("command '$name' in $source missing 'template'")
        require(template.isNotBlank()) { "command '$name' in $source has a blank template" }
        CustomCommand(
            name = name,
            aliases = o.getAsJsonArray("aliases")?.map { it.asString.trim() }?.filter { it.isNotEmpty() } ?: emptyList(),
            description = o.get("description")?.asString ?: "",
            template = template,
            permission = (o.get("permission")?.asInt ?: 0).coerceIn(0, 4),
            menuSafe = o.get("menuSafe")?.asBoolean ?: false,
            source = source,
        )
    }
}
