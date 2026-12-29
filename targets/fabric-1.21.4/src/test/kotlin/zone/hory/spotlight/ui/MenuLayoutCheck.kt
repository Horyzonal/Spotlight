package zone.hory.spotlight.ui

object MenuLayoutCheck {
    @JvmStatic fun main(args: Array<String>) {
        for (size in 0..25) for (pageSize in 1..10) for (page in -1..30) {
            check(clampedPage(page, size, pageSize) == page.coerceIn(0, ((size - 1) / pageSize).coerceAtLeast(0)))
        }
        check(menuRows(emptyList()).isEmpty())
        check(menuOffset(emptyList(), 0, 0, 1) == 0)
        check(menuRows(listOf("", "")).map { it.actionIndex } == listOf(0, 1))
        val rows = menuRows(listOf("Navigation", "Command", "Locations", "Tools", "Navigation"))
        check(rows.filter { it.actionIndex < 0 }.map { it.heading } == listOf("Navigation", "Command", "Locations", "Tools"))
        check(rows.filter { it.actionIndex >= 0 }.map { it.actionIndex } == listOf(0, 4, 1, 2, 3))
        for (count in 1..rows.size) {
            for (selected in 0..4) {
                for (offset in 0..rows.size) {
                    val start = menuOffset(rows, selected, offset, count)
                    val row = rows.indexOfFirst { it.actionIndex == selected }
                    check(row in start until start + count)
                    check(start in 0..rows.size - count)
                    if (count > 1 && rows[row - 1].actionIndex < 0) check(start < row)
                }
            }
        }
        val first = java.util.UUID.randomUUID()
        val second = java.util.UUID.randomUUID()
        val drafts = ChatDrafts(null)
        val connection = Any()
        check(!drafts.updateConnection(connection))
        drafts.edit("public")
        drafts.select(first)
        check(drafts.value == "")
        drafts.edit("first")
        drafts.select(second)
        drafts.edit("second")
        drafts.select(first)
        check(drafts.value == "first")
        drafts.edit("")
        drafts.select(null)
        check(drafts.value == "public")
        drafts.select(second)
        check(drafts.value == "second")
        check(!drafts.updateConnection(connection))
        check(drafts.updateConnection(null))
        check(drafts.value == "")
        drafts.select(null)
        check(drafts.value == "")
        drafts.select(first)
        check(drafts.value == "")
        drafts.edit("offline")
        check(drafts.updateConnection(Any()))
        check(drafts.value == "")
        println("Menu layout and chat draft checks passed")
    }
}
