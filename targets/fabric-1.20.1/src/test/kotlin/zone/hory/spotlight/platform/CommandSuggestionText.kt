package zone.hory.spotlight.platform

object CommandSuggestionTextCheck {
    @JvmStatic fun main(args: Array<String>) {
        check(commandTokenStart("/give @a[name=\"A B\",nbt={foo:'C D'}] dia") == 37)
        val selector = "/kill @e[name=\"A \\\"B\",type=minecraft:zombie"
        check(commandTokenStart(selector) == 6)
        check(commandTokenStart("/say \"hello world") == 5)
        check(commandTokenStart("/give @s minecraft:stone[custom_name={text:'A B'}] ") == 51)
        check(commandTokenStart("/give @s ") == 9)
        check(commandTokenStart("/") == 1)
        for ((raw, expected) in listOf(
            "/give  @s   minecraft:stone  64  " to "/give @s minecraft:stone 64",
            "/  time   set  day  " to "/time set day",
            "/kill  @e[name=\"A  B\", nbt={name:'C  D'}]   " to "/kill @e[name=\"A  B\", nbt={name:'C  D'}]",
            "/give @s stone[custom_name={text:'A  B', extra: []}]  2 " to "/give @s stone[custom_name={text:'A  B', extra: []}] 2",
            "/quoted  \"A \\\"  B\"  " to "/quoted \"A \\\"  B\"",
            "/word  don't   next  " to "/word don't next",
            "/quoted \"unfinished  " to "/quoted \"unfinished  ",
            "/say bad\n  " to "/say bad\n  ",
        )) check(commandExecutionText(raw) == expected) { raw }
        for (payload in listOf(
            "time query daytime   ", "say A  B", "say  A   B  ", "say hi\u00a0 ",
            "say don't  collapse  spaces  ", "say 'A  B'  C  ",
            "tellraw @a {\"text\":\"A  B\",  \"extra\":[{\"text\":\"don't  trim\"}]}  "
        )) {
            check(validatedSlash("/$payload") == payload) { "Changed command payload: $payload" }
        }
        check(validatedSlash("/" + "x".repeat(32767)).length == 32767)
        for (text in listOf("", "/", "say hi", "/say hi\r ", "/say hi\n ", "/say hi\r\n", "/say hi\t ",
            "/say\u0000hi", "/say hi\u007f ", "/say hi\u0085",
            "/" + "x".repeat(32768), "/" + " ".repeat(32768), "/ ", "/   ", "//say hi", "///say hi")) {
            check(runCatching { validatedSlash(text) }.isFailure) { "Accepted invalid raw command" }
        }
        for ((alias, selector) in listOf("me" to "@s", "m" to "@s", "ME" to "@s", "M" to "@s",
            "everyone" to "@a", "random" to "@r", "nearest" to "@p", "entities" to "@e")) {
            check(commandAlias(alias) == selector)
        }
        check(commandAlias("\"me\"") == null)
        check(commandAlias("@s") == null)
        val tokens = listOf(
            "/" to "", "/give " to "", "/give  " to "", "/give @s stone" to "stone",
            "/say \"a [ b ] c\"" to "\"a [ b ] c\"",
            "/kill @e[nbt={a:[{b:\"x ] } y\"}],name='a b']" to "@e[nbt={a:[{b:\"x ] } y\"}],name='a b']",
            "/say \"escaped \\\" quote\" next" to "next",
            "/say \"slash \\\\\" next" to "next",
            "/kill @e[name='a b'" to "@e[name='a b'",
            "/give @s stone[foo={bar:[1,2]}] next" to "next",
            "/give @s stone[foo={] still" to "stone[foo={] still",
            "/say a\tb" to "a\tb"
        )
        for ((text, expected) in tokens) check(text.substring(commandTokenStart(text)) == expected) { text }
        check(runCatching { commandTokenStart("") }.isFailure)
        val s = CommandSuggestion("minecraft:diamond", "Diamond", start = 9, end = 12)
        check(replaceCommandSuggestion("/give @s dia 3", s) == "/give @s minecraft:diamond 3")
        check(replaceCommandSuggestion("/", s.copy(start = 1, end = 1)) == "/minecraft:diamond")
        for ((start, end) in listOf(0 to 1, -1 to 1, 3 to 2, 1 to 6)) {
            check(runCatching { replaceCommandSuggestion("/give", s.copy(start = start, end = end)) }.isFailure)
        }
        check(runCatching { replaceCommandSuggestion("give", s.copy(start = 1, end = 2)) }.isFailure)
        val nested = "/kill @e[name=\"A B\",type=zom]"
        val offset = nested.indexOf("zom")
        check(replaceCommandSuggestion(nested, s.copy(value = "minecraft:zombie", start = offset, end = offset + 3)) ==
            "/kill @e[name=\"A B\",type=minecraft:zombie]")
        check(commandMatch("dmnd", "minecraft:diamond") == 3)
        check(commandMatch("gove", "give") == 4)
        check(commandMatch("zzz", "give") == Int.MAX_VALUE)
        for (ip in listOf("127.0.0.1", "0.0.0.0", "255.255.255.255", "::1", "::", "2001:db8::1", "::ffff:192.0.2.1")) {
            check(validCommandIp(ip)) { "Rejected $ip" }
        }
        for (ip in listOf("", "localhost", "example.org", "256.0.0.1", "1.2.3.-1", "127.1", "01.2.3.4",
            "1.2.3.4:25565", "[::1]", "fe80::1%en0", "1::2::3", "2001:db8:1", "::gg", " ::1", "::1\n")) {
            check(!validCommandIp(ip)) { "Accepted $ip" }
        }
        CommandSuggestionRankingCheck.checkRanking()
        println("Command suggestion text checks passed")
    }
}


private object CommandSuggestionRankingCheck {
 fun checkRanking() {
    val random = kotlin.random.Random(4827)
    val rows = (0 until 1800).map { i ->
        val value = if (i < 1400) "entry${i % 350}" else listOf("Alpha", "alpha", "minecraft:stone", "other")[i % 4]
        CommandSuggestion(value, if (i % 7 == 0) "stone" else "Title ${i % 31}",
            if (i % 13 == 0) "player · me" else "detail $i", i % 3 + 1, i % 3 + 2,
            if (i % 13 == 0) SelectionKind.PLAYERS else null, "icon$i")
    }
    val knownRows = rows.associateBy { it.value }.toMap()
    val snapshot = rows.toList()
    val batches = listOf(CommandSuggestionBatch(rows.take(700), 4, 8),
        CommandSuggestionBatch(rows.drop(700).take(600)), CommandSuggestionBatch(rows.drop(1300), 4, 8))
    fun original(query: String, input: List<CommandSuggestionBatch>): List<CommandSuggestion> =
        input.flatMap { batch -> batch.rows.map { row ->
            if (batch.start == null) row else row.copy(start = batch.start, end = batch.end!!)
        } }.mapNotNull { row ->
            val score = minOf(commandMatch(query, row.value), commandMatch(query, row.title),
                if (query.equals("me", true) && row.kind == SelectionKind.PLAYERS && " · me" in row.detail) 0 else Int.MAX_VALUE)
            if (score == Int.MAX_VALUE) null else score to row
        }.sortedWith(compareBy({ it.first }, { it.second.value })).map { it.second }
            .distinctBy { Triple(it.start, it.end, it.value) }.take(128)
    val queries = listOf("", "entry", "stone", "me", "ME", "alpha", "zzz", "etr1", "minecraft:s") +
        List(80) { (0 until random.nextInt(0, 8)).map { "aentry019:"[random.nextInt(10)] }.joinToString("") }
    for (query in queries) {
        check(rankCommandSuggestions(query, batches) == original(query, batches)) { "Ranking differs for $query" }
        val changed = listOf(CommandSuggestionBatch(rows.shuffled(random).take(1000), 9, 10))
        check(rankCommandSuggestions(query, changed) == original(query, changed)) { "Changed ranking differs for $query" }
    }
    val duplicate = listOf(
        CommandSuggestion("zz", "not a match", "first", 1, 2),
        CommandSuggestion("zz", "stone", "better", 1, 2),
        CommandSuggestion("zz", "stone", "later", 1, 2)
    )
    check(rankCommandSuggestions("stone", listOf(CommandSuggestionBatch(duplicate))).single().detail == "better")
    check(rows == snapshot && rows.associateBy { it.value } == knownRows)
 }
}
