package zone.hory.spotlight.ui

object SelectorModelCheck {
    @JvmStatic fun main(args: Array<String>) {
        val raw = "@e[type=minecraft:zombie,name=\"A \\\"B\",future={a:[1,2]}]"
        val model = SelectorModel.parse(raw)
        check(model.text() == raw)
        check(model.set("type", "minecraft:pig").text() == raw.replace("minecraft:zombie", "minecraft:pig"))
        val command = "/execute as $raw run say hello"
        val span = requireNotNull(selectorSpan(command, 15))
        check(command.replaceRange(span.first, span.last + 1, "@s") == "/execute as @s run say hello")
        check(selectorSpan("/say \"@e[type=pig]\"", 12) == null)
        check(selectorSpan("/kill @e[type=", 14) == 6..13)
        for (bad in listOf("@e[name=\"bad]", "@e[tag=x\n]", "@e[tag={a:1]]", "@e[tag=x,]", "@e[tag=foo\\]")) {
            check(runCatching { SelectorModel.parse(bad) }.isFailure) { bad }
        }
        check(runCatching { model.set("tag", "x,limit=1") }.isFailure)
        for (base in "seapr") {
            val selector = "@$base"
            for (value in listOf("", "!", "test", "!test")) {
                val text = "$selector[tag=$value]"
                val parsed = SelectorModel.parse(text)
                check(parsed.text() == text)
                check(parsed.options == listOf(SelectorOption("tag", "tag=$value")))
                check(SelectorModel.parse(selector).set("tag", value).text() == text)
                check(SelectorModel.parse("$selector[tag=old]").set("tag", value).text() == text)
                check(model.set("tag", value).text() == raw.dropLast(1) + ",tag=$value]")
                check(parsed.set("tag", "updated").text() == "$selector[tag=updated]")
                val command = "/execute as $text run say hello"
                val span = requireNotNull(selectorSpan(command, 13))
                check(command.substring(span) == text)
                check(command.replaceRange(span.first, span.last + 1, parsed.text()) == command)
            }
        }
        for (key in listOf("name", "type", "limit", "tags", "future")) {
            check(runCatching { model.set(key, "") }.isFailure) { key }
            check(runCatching { SelectorModel.parse("@e[$key=]") }.isFailure) { key }
        }
        for (value in listOf(" ", "\t", "\n", ",test", "test,,other", "test,")) {
            check(runCatching { model.set("tag", value) }.isFailure) { value }
            check(runCatching { SelectorModel.parse("@e[tag=$value]") }.isFailure) { value }
        }
        check(runCatching { model.set("bad-key", "") }.isFailure)
        check(runCatching { SelectorModel.parse("@x") }.isFailure)
        check(selectorSpan("/kill @x", 8) == null)
        for (text in listOf("@n", "@n[tag=]", "@n[tag=!]")) {
            check(runCatching { SelectorModel.parse(text) }.isFailure) { text }
            check(selectorSpan("/kill $text", 8) == null)
        }
        check(selectorSpan("/kill @n[type=", 14) == null)
        println("Selector model checks passed")
    }
}
