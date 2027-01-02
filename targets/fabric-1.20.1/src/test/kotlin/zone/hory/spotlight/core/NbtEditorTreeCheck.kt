package zone.hory.spotlight.core

object NbtEditorTreeCheck {
    @JvmStatic
    fun main(args: Array<String>) {
        fun invalid(text: String) {
            check(runCatching { NbtEditorTree.parse(text) }.exceptionOrNull() is IllegalArgumentException) { text.take(80) }
        }
        fun invalidReplacement(text: String, node: NbtEditorNode, value: String) {
            check(runCatching { NbtEditorTree.replace(text, node, value) }.exceptionOrNull() is IllegalArgumentException)
        }

        val text = "  {nested: {items: [1, {name: 'hello,}[]'}]}, keep: 2} \n"
        val nodes = NbtEditorTree.parse(text)
        check(nodes.map { it.path } == listOf(
            emptyList(), listOf("nested"), listOf("nested", "items"),
            listOf("nested", "items", "0"), listOf("nested", "items", "1"),
            listOf("nested", "items", "1", "name"), listOf("keep")
        ))
        check(nodes.map { it.depth } == listOf(0, 1, 2, 3, 3, 4, 1))
        check(nodes.first().let { it.label == "root" && it.start == 2 && it.end == text.lastIndexOf('}') + 1 && it.container && it.type == "compound" })
        check(nodes.last().let { !it.container && it.type == "int" && text.substring(it.start, it.end) == "2" })
        check(nodes[1].let { text.substring(it.start, it.end) == "{items: [1, {name: 'hello,}[]'}]}" })
        check(nodes[5].let { text.substring(it.start, it.end) == "'hello,}[]'" })
        for (node in nodes.drop(1)) {
            val parent = nodes.single { it.path == node.path.dropLast(1) }
            check(node.start >= parent.start && node.end <= parent.end)
        }

        val arrays = NbtEditorTree.parse("{bytes:[B;1b,-2B],ints:[I;1,-2],longs:[L;3L],empty:[B;]}")
        check(arrays.filter { it.depth == 1 }.map { it.type } == listOf("byte_array", "int_array", "long_array", "byte_array"))
        check(arrays.filter { it.depth == 2 }.map { it.type } == listOf("byte", "byte", "int", "int", "long"))
        invalid("[B;1]")
        invalid("[I;1L]")
        invalid("[L;{}]")

        val escaped = "{\"a\\\"b\":\"x\\\"y,}[]\",'c\\\\d':'it\\'s',\"0\":{\"a.b\":[]},list:[0]}"
        val quoted = NbtEditorTree.parse(escaped)
        check(quoted[1].path == listOf("a\"b"))
        check(quoted[2].path == listOf("c\\d"))
        check(quoted.any { it.path == listOf("0", "a.b") })
        check(quoted.any { it.path == listOf("list", "0") })
        check(NbtEditorTree.parse("{'':0}")[1].path == listOf(""))
        invalid("{a:1,'a':2}")
        invalid("{\"a\\q\":1}")

        val functions = "{value:ns:make(1, nested(2), [3,4], {x:'),]'}),keep:0}"
        val native = NbtEditorTree.parse(functions)
        check(native.size == 3 && native[1].type == "primitive" && !native[1].container)
        check(functions.substring(native[1].start, native[1].end) == "ns:make(1, nested(2), [3,4], {x:'),]'})")
        check(NbtEditorTree.parse("[true,1b,2s,3,4L,5f,6d,1e2,word,\"text\"]").drop(1).map { it.type } ==
            listOf("boolean", "byte", "short", "int", "long", "float", "double", "double", "string", "string"))
        check(NbtEditorTree.parse("{}").size == 1)
        check(NbtEditorTree.parse("[]").size == 1)
        check(NbtEditorTree.parse("{x:1,}").size == 2)

        listOf("", " ", "{", "[", "{a:", "{a:1", "[1", "[B;", "\"abc", "'abc\\", "{a 1}",
            "{a:1 b:2}", "[1 2]", "[,1]", "{,}", "[1,,2]", "1 2", "{}garbage", "}",
            "fn(1", "fn([)]", "fn('x)", "fn()suffix", "a:b").forEach(::invalid)

        val target = nodes[1]
        val replaced = NbtEditorTree.replace(text, target, "[I;7,8]")
        check(replaced == text.substring(0, target.start) + "[I;7,8]" + text.substring(target.end))
        check(NbtEditorTree.parse(replaced)[1].type == "int_array")
        check(NbtEditorTree.replace(text, nodes.first(), "[]") == "  [] \n")
        invalidReplacement(text, target.copy(start = -1), "0")
        invalidReplacement(text, target, "{")
        invalidReplacement("[B;1b]", NbtEditorTree.parse("[B;1b]")[1], "1")

        val limit = NbtEditorTree.MAX_INPUT
        check(NbtEditorTree.parse("\"" + "a".repeat(limit - 2) + "\"").size == 1)
        invalid("\"" + "a".repeat(limit - 1) + "\"")
        invalid("\"" + "界".repeat(limit / 3 + 1) + "\"")
        val deep = "[".repeat(NbtEditorTree.MAX_DEPTH) + "0" + "]".repeat(NbtEditorTree.MAX_DEPTH)
        check(NbtEditorTree.parse(deep).last().depth == NbtEditorTree.MAX_DEPTH)
        invalid("[$deep]")
        invalid("f(".repeat(NbtEditorTree.MAX_DEPTH + 1) + "0" + ")".repeat(NbtEditorTree.MAX_DEPTH + 1))
        val wide = List(NbtEditorTree.MAX_NODES - 1) { "0" }.joinToString(",", "[", "]")
        check(NbtEditorTree.parse(wide).size == NbtEditorTree.MAX_NODES)
        invalid(wide.dropLast(1) + ",0]")
        invalidReplacement("[0]", NbtEditorTree.parse("[0]")[1], deep)
        invalidReplacement("[0]", NbtEditorTree.parse("[0]")[1], wide)
        val large = "{a:0,b:\"" + "a".repeat(limit - 12) + "\"}"
        invalidReplacement(large, NbtEditorTree.parse(large)[1], "123456789")
        println("NbtEditorTreeCheck passed")
    }
}
