package zone.hory.spotlight.core

/** Run main directly; no test framework or Minecraft runtime required. */
object NoteMarkdownCheck {
    @JvmStatic fun main(args: Array<String>) {
        fun plain(text: String) = NoteMarkdown.parse(text).joinToString("") { it.text }
        fun rejected(action: () -> Unit) { check(runCatching(action).isFailure) }

        check(plain("") == "")
        check(plain("one\n\ntwo\n") == "one\n\ntwo\n")
        check(plain("one\r\ntwo\rthree") == "one\ntwo\nthree")
        check(NoteMarkdown.parse("**bold** _italic_ `code`") == listOf(
            NoteMarkdown.Run("bold", bold = true), NoteMarkdown.Run(" "),
            NoteMarkdown.Run("italic", italic = true), NoteMarkdown.Run(" "),
            NoteMarkdown.Run("code", code = true)))
        check(NoteMarkdown.parse("**bold _both_**") == listOf(
            NoteMarkdown.Run("bold ", bold = true), NoteMarkdown.Run("both", bold = true, italic = true)))
        check(NoteMarkdown.parse("# Title").single() == NoteMarkdown.Run("Title", bold = true))
        check(NoteMarkdown.parse("###### _Title_").single() == NoteMarkdown.Run("Title", bold = true, italic = true))
        check(plain("####### literal\n#literal") == "####### literal\n#literal")
        check(plain("- one\n* two\n+ three\n  - indented") == "• one\n• two\n• three\n  - indented")
        check(plain("\\**literal\\** \\_text\\_ \\`code\\`") == "**literal** _text_ `code`")
        check(NoteMarkdown.parse("`**literal** _literal_ <html>`").single() ==
            NoteMarkdown.Run("**literal** _literal_ <html>", code = true))
        check(NoteMarkdown.parse("**`a**b`**").single() == NoteMarkdown.Run("a**b", bold = true, code = true))
        for (literal in listOf("**unfinished", "_unfinished", "`unfinished", "plain_text", "**", "_", "``")) {
            check(plain(literal) == literal) { literal }
        }
        val injection = "<script>alert(1)</script> [click](https://example.test) {\"clickEvent\":{\"action\":\"run_command\",\"value\":\"/op\"}}"
        check(NoteMarkdown.parse(injection) == listOf(NoteMarkdown.Run(injection)))
        check(plain("§khidden\u0000") == "\uFFFDkhidden\uFFFD")
        check(plain("emoji 😀 漢字") == "emoji 😀 漢字")
        check(plain("x".repeat(512)) == "x".repeat(512))
        check(NoteMarkdown.parse("*_**".repeat(128)).isNotEmpty())

        check(NoteMarkdown.wrap("hello world", 6, 11, "**") == NoteMarkdown.Edit("hello **world**", 8, 13))
        check(NoteMarkdown.wrap("hello world", 11, 6, "_") == NoteMarkdown.Edit("hello _world_", 12, 7))
        check(NoteMarkdown.wrap("ab", 1, 1, "**") == NoteMarkdown.Edit("a****b", 3, 3))
        check(NoteMarkdown.wrap("", 0, 0, "_") == NoteMarkdown.Edit("__", 1, 1))
        check(NoteMarkdown.wrap("a\nb", 0, 3, "_") == NoteMarkdown.Edit("_a_\n_b_", 0, 7))
                val multiline = NoteMarkdown.wrap("one\n\ntwo", 0, 8, "**")
                check(plain(multiline.text) == "one\n\ntwo")
                check(NoteMarkdown.parse(multiline.text).filter { it.text.isNotBlank() }.all { it.bold })
        check(NoteMarkdown.wrap("😀", 0, 2, "**") == NoteMarkdown.Edit("**😀**", 2, 4))
        check(NoteMarkdown.wrap("x".repeat(8188), 0, 8188, "**").text.length == 8192)
        rejected { NoteMarkdown.wrap("x".repeat(8189), 0, 8189, "**") }
        rejected { NoteMarkdown.wrap("😀", 1, 2, "_") }
        rejected { NoteMarkdown.wrap("abc", -1, 2, "_") }
        rejected { NoteMarkdown.wrap("abc", 0, 4, "_") }
        rejected { NoteMarkdown.wrap("abc", 0, 3, "<b>") }

        check(NoteMarkdown.MAX_TEXT_LENGTH == 8192)
        NoteMarkdown.validateDraft("a\nb")
        NoteMarkdown.validateDraft("x".repeat(8192))
        NoteMarkdown.validateDraft("😀".repeat(4096))
        for (invalid in listOf("", " \n ", "x".repeat(8193), "😀".repeat(4097), "a\tb", "a\rb", "a\u0000b")) {
            rejected { NoteMarkdown.validateDraft(invalid) }
        }
        println("NoteMarkdownCheck passed")
    }
}
