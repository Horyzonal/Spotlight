package zone.hory.spotlight.platform

import com.google.gson.JsonObject
import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.builder.LiteralArgumentBuilder.literal
import com.mojang.brigadier.builder.RequiredArgumentBuilder.argument
import com.mojang.brigadier.arguments.BoolArgumentType
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.LongArgumentType
import com.mojang.brigadier.arguments.FloatArgumentType
import com.mojang.brigadier.arguments.DoubleArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import net.minecraft.commands.arguments.EntityArgument
import net.minecraft.commands.arguments.GameProfileArgument
import net.minecraft.SharedConstants
import net.minecraft.commands.CommandBuildContext
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.arguments.ResourceArgument
import net.minecraft.commands.arguments.SerializableArgument
import net.minecraft.commands.arguments.SerializableArgumentTypes
import net.minecraft.commands.ParseContext
import net.minecraft.server.permissions.PermissionSet
import com.mojang.serialization.JsonOps
import net.minecraft.core.registries.Registries
import net.minecraft.data.registries.VanillaRegistries
import net.minecraft.server.Bootstrap
import net.minecraft.server.commands.GameRuleCommand
import net.minecraft.world.flag.FeatureFlags
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit


object CommandSuggestionTreeCheck {
    @JvmStatic fun main(args: Array<String>) {
        CommandSuggestionTextCheck.main(emptyArray())
        val dispatcher = CommandDispatcher<Boolean>()
        val root = dispatcher.register(literal<Boolean>("give").then(argument<Boolean, Int>("count", IntegerArgumentType.integer())))
        dispatcher.register(literal<Boolean>("secret").requires { it })
        dispatcher.register(literal<Boolean>("alias").redirect(root))
        dispatcher.register(literal<Boolean>("locked").requires { it }.redirect(root))
        fun names(text: String, allowed: Boolean = false) = commandSuggestionChildren(dispatcher, allowed, text, commandTokenStart(text)).map { it.name }
        check(names("/").toSet() == setOf("give", "alias"))
        check("secret" in names("/", true))
        check(names("/gove").contains("give"))
        check(names("/give ") == listOf("count")) { "give children: ${names("/give ")}" }
        check(names("/alias ") == listOf("count"))
                check(names("/give  ") == listOf("count"))
                check(names("/ ").toSet() == setOf("give", "alias"))
        check(names("/locked ").isEmpty())
        check(names("/unknown ").isEmpty())
        check(names("/give nope ").isEmpty())
        check(commandRegistryId(JsonObject().also { it.add("registry", JsonObject()) }) == null)
        check(commandRegistryId(JsonObject().also { it.addProperty("registry", true) }) == null)

        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
        val lookup = VanillaRegistries.createWorldLookup()
        fun context(allowed: Boolean): ParseContext = java.lang.reflect.Proxy.newProxyInstance(
            ParseContext::class.java.classLoader, arrayOf(ParseContext::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "holderGetters" -> lookup
                "allowsSelectors" -> true
                "enabledFeatures" -> FeatureFlags.DEFAULT_FLAGS
                "permissions" -> if (allowed) PermissionSet.ALL_PERMISSIONS else PermissionSet.NO_PERMISSIONS
                else -> error("Unexpected parse-context method: ${method.name}")
            }
        } as ParseContext
        val source = context(false)
        val aliases = CommandDispatcher<ParseContext>()
        val targets = aliases.register(literal<ParseContext>("target")
            .then(argument<ParseContext, net.minecraft.commands.arguments.selector.EntitySelector>("who", EntityArgument.entities())))
        aliases.register(literal<ParseContext>("redirect").redirect(targets))
        aliases.register(literal<ParseContext>("player").then(argument("who", EntityArgument.player())))
        aliases.register(literal<ParseContext>("profile").then(argument("who", GameProfileArgument.gameProfile())))
        aliases.register(literal<ParseContext>("say").then(argument("message", StringArgumentType.greedyString())))
        aliases.register(literal<ParseContext>("locked").requires { it.permissions() === PermissionSet.ALL_PERMISSIONS }.redirect(targets))
        fun expand(text: String, cursor: Int = text.length) = expandCommandAlias(aliases, source, text, cursor) { argument, selector ->
            when (commandArgument(argument)) {
                is EntityArgument -> selector
                is GameProfileArgument -> if (selector == "@s") "LocalPlayer" else null
                else -> null
            }
        }
        for ((alias, selector) in listOf("me" to "@s", "m" to "@s", "ME" to "@s", "M" to "@s",
            "everyone" to "@a", "random" to "@r", "nearest" to "@p", "entities" to "@e")) {
            val result = "/target $selector "
            check(expand("/target $alias ") == result to result.length)
        }
        check(expand("/redirect me ")?.first == "/redirect @s ")
        check(expand("/player me ")?.first == "/player @s ")
        check(expand("/player everyone ") == null)
        check(expand("/player entities ") == null)
        check(expand("/profile m ")?.first == "/profile LocalPlayer ")
        check(expand("/profile everyone ") == null)
        check(expand("/target me  tail", 11) == "/target @s  tail" to 11)
        check(expand("/target  me ")?.first == "/target  @s ")
        check(expand("/profile me ")?.let { expand(it.first, it.second) } == null)
        check(commandExecutionText(dispatcher, false, "/give  2   ") == "/give 2")
        check(commandExecutionText(dispatcher, false, "/alias   2 ") == "/alias 2")
        check(commandExecutionText(aliases, source, "/say don't change  spaces ") == "/say don't change  spaces ")
        check(commandExecutionText(aliases, source, "/say  A   B  ") == "/say A   B  ")
        check(commandExecutionText(aliases, source, "/say hi\r\n ") == "/say hi\r\n ")
        for (text in listOf("/target me", "/target @s ", "/target \"me\" ", "/target @e[name=me ",
            "/target {name:me ", "/say me ", "/say hello me ", "/unknown me ", "/locked me ",
            "/target nope me ", "/target me\n ")) {
            check(expand(text) == null) { "Unexpected expansion: $text" }
        }
        check(expand("/target me trailing", 11) == null)
        check(expand("/target me ", -1) == null)
        check(expand("/target me ", 100) == null)
        val completion = CommandDispatcher<ParseContext>()
        completion.register(literal<ParseContext>("tp").then(argument("who", StringArgumentType.word())))
        completion.register(literal<ParseContext>("target").then(argument("who", EntityArgument.player())))
        completion.register(literal<ParseContext>("profile").then(argument("who", GameProfileArgument.gameProfile())))
        completion.register(literal<ParseContext>("say").then(argument("message", StringArgumentType.greedyString())))
        completion.register(literal<ParseContext>("quote").then(argument("message", StringArgumentType.string())))
        completion.register(literal<ParseContext>("message").then(argument("message", net.minecraft.commands.arguments.MessageArgument.message())))
        completion.register(literal<ParseContext>("component").then(argument("value", net.minecraft.commands.arguments.ComponentArgument.textComponent())))
        completion.register(literal<ParseContext>("mode").then(literal<ParseContext>("creative")))
        completion.register(literal<ParseContext>("bool").then(argument("value", BoolArgumentType.bool())))
        completion.register(literal<ParseContext>("number").then(argument("value", IntegerArgumentType.integer())))
        completion.register(literal<ParseContext>("tell").then(argument<ParseContext, String>("target", StringArgumentType.word())
            .then(argument<ParseContext, String>("message", StringArgumentType.greedyString()))))
        completion.register(literal<ParseContext>("locked").requires { it.permissions() === PermissionSet.ALL_PERMISSIONS }.then(argument("who", StringArgumentType.word())))
        for ((raw, expected) in listOf(
            "/mode  creative " to "/mode creative",
            "/number   12  " to "/number 12",
            "/quote  \"two  words\"   " to "/quote \"two  words\"",
            "/tell  Alex   A  B  " to "/tell Alex A  B  ",
            "/message  hello  @s  " to "/message hello  @s  ",
            "/target   @s  " to "/target @s",
        )) {
            val normalized = commandExecutionText(completion, source, raw)
            check(normalized == expected) { "$raw became $normalized" }
            val parsed = completion.parse(com.mojang.brigadier.StringReader(normalized).also { it.cursor = 1 }, source)
            check(!parsed.reader.canRead()) { "Unparsed whitespace: $normalized" }
        }
        fun complete(text: String, value: String = "Player778", cursor: Int = text.length): Pair<String, Int>? {
            val end = cursor - 1
            val start = commandTokenStart(text.substring(0, end))
            return completeCommandOnSpace(completion, source, text, cursor,
                listOf(CommandSuggestion(value, value, start = start, end = end)))
        }
        check(complete("/tp Pl ") == "/tp Player778 " to 14)
        check(complete("/target Pl ")?.first == "/target Player778 ")
        check(complete("/profile Pl ")?.first == "/profile Player778 ")
        check(complete("/tp pL ")?.first == "/tp Player778 ")
        check(complete("/tp Plyr778 ")?.first == "/tp Player778 ")
        check(complete("/mode cr ", "creative")?.first == "/mode creative ")
        check(complete("/bool tr ", "true")?.first == "/bool true ")
        check(complete("/number 1 ", "10") == null)
        check(complete("/tp Pl tail", cursor = 7) == "/tp Player778 tail" to 14)
        check(complete("/tp Pl  tail", cursor = 7) == "/tp Player778  tail" to 14)
        check(complete("/tp Player778 ") == null)
        for (text in listOf("/say hi ", "/say hi there ", "/quote Pl ", "/message Pl ", "/component Pl ",
            "/tp \"Pl\" ", "/tp @e[name=Pl ", "/tp stone[foo=Pl ", "/tp {name:Pl ", "/locked Pl ",
            "/unknown Pl ", "/tp Pl next ", "/tp  ", "/Pl ")) {
            check(complete(text) == null) { "Unsafe space completion: $text" }
        }
        check(complete("/tp zzz ") == null)
        check(complete("/tp Pl ", "Player778 extra") == null)
        check(complete("/tp Pl ", "Player778[foo]") == null)
        check(completeCommandOnSpace(completion, source, "/tp Pl ", 7,
            listOf(CommandSuggestion("Player778", "Player778", start = 4, end = 5))) == null)
        check(completeCommandOnSpace(completion, source, "/tp Pl ", 7,
            listOf(CommandSuggestion("Player778", "Player778", start = 0, end = 0))) == null)
        check(completeCommandOnSpace(completion, source, "/tp Pl ", 7) { query ->
            check(query == "/tp Pl")
            listOf(CommandSuggestion("Player778", "Player778", start = 4, end = 6))
        }?.first == "/tp Player778 ")
        check(expand("/target m ")?.first == "/target @s ")
        check(singleTokenCommandArgument(ResourceArgument.resource(Registries.RECIPE)))
        check(!singleTokenCommandArgument(net.minecraft.commands.arguments.CompoundTagArgument.compoundTag()))
        check(commandArgumentHint(dispatcher, false, "/give ") == "Enter a number")
        check(commandArgumentHint(dispatcher, false, "/give nope") == "Enter a number")
        check(commandArgumentHint(dispatcher, false, "/give 2 ") == null)
        check(commandArgumentHint(dispatcher, false, "/give nope ") == null)
        check(commandArgumentHint(dispatcher, false, "/unknown ") == null)
        check(commandArgumentHint(dispatcher, false, "/give \n") == null)
        for (numeric in listOf(LongArgumentType.longArg(), FloatArgumentType.floatArg(), DoubleArgumentType.doubleArg())) {
            val numbers = CommandDispatcher<Boolean>()
            numbers.register(literal<Boolean>("number").then(argument("value", numeric)))
            check(commandArgumentHint(numbers, false, "/number ") == "Enter a number")
            check(commandArgumentHint(numbers, false, "/number 2 ") == null)
        }
        val type = ResourceArgument.resource(Registries.RECIPE)
        val serialized = SerializableArgumentTypes.CODEC.encodeStart(
            JsonOps.INSTANCE, SerializableArgument.unwrapOrThrow(type)
        ).getOrThrow().asJsonObject
        check(commandRegistryId(serialized) == "minecraft:recipe")
        val rules = CommandDispatcher<CommandSourceStack>()
        GameRuleCommand.register(rules, CommandBuildContext.simple(FeatureFlags.DEFAULT_FLAGS))
        val types = rules.root.getChild("gamerule").children.flatMap { it.children }.mapNotNull {
            (it as? com.mojang.brigadier.tree.ArgumentCommandNode<*, *>)?.type?.let(::commandArgument)
        }
        check(types.any { it is BoolArgumentType } && types.any { it is IntegerArgumentType })

        val unresolved = CompletableFuture<String>()
        check(boundedCommandCompletion(unresolved, 20).get(1, TimeUnit.SECONDS) == null)
        check(!unresolved.isDone)
                unresolved.complete("late")
                check(unresolved.get(1, TimeUnit.SECONDS) == "late")
        check(boundedCommandCompletion(CompletableFuture.completedFuture("ready")).get(1, TimeUnit.SECONDS) == "ready")
        val cancelled = CompletableFuture<String>().also { it.cancel(false) }
        check(boundedCommandCompletion(cancelled).get(1, TimeUnit.SECONDS) == null)
        println("Command suggestion tree checks passed")
    }
}
